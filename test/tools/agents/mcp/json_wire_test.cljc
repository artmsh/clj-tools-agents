(ns tools.agents.mcp.json-wire-test
  "The strict JSON of tools.agents.json, seen from the wire of both
   transports: what a server reads, writes and refuses."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.http :as transport]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.http :as http]
            [tools.agents.mcp.server :as server]
            [tools.agents.mcp.stdio :as stdio]))

(def ^:private srv
  (server/server
   {:name "s" :logging? true
    :tools [{:name "echo" :handler (fn [_ args] (mcp/tool-result [] {:structured-content {"v" (get args "v")}}))}
            {:name "infinity" :handler (fn [_ _] {"structuredContent" {"v" ##Inf}})}
            {:name "nan" :handler (fn [_ _] {"structuredContent" {"v" ##NaN}})}
            {:name "twice" :handler (fn [_ _] {"structuredContent" {"a" 1 :a 2}})}
            {:name "log-infinity" :handler (fn [ctx _] ((:log! ctx) "error" ##Inf) "logged")}]}))

(defn- over-stdio [line]
  (let [written (atom [])]
    (stdio/handle-line! (stdio/connection srv {:write-fn #(swap! written conj %)}) line)
    (is (= 1 (count @written)))
    (first @written)))

(defn- over-http [line headers]
  (:body (http/handle-http srv {:request-method :post :headers headers :body line})))

(defn- call-line [id-text tool args-text]
  (str "{\"jsonrpc\":\"2.0\",\"id\":" id-text ",\"method\":\"tools/call\",\"params\":{\"name\":\"" tool "\",\"arguments\":" args-text
       ",\"_meta\":" (mcp/write-json (mcp/request-meta {:log-level "debug"})) "}}"))

(defn- headers-for [tool]
  (http/request-headers (mcp/request 1 "tools/call" {"name" tool "_meta" (mcp/request-meta {})})))

(deftest text-that-is-not-json-is-a-parse-error
  (doseq [line ["-" "+1" ".5" "1." "01" "NaN" "Infinity" "{} {}" "{}x" "[1,]" "{\"a\":1,}" "'a'"
                (str (call-line "1" "echo" "{}") " x")
                (call-line "1e999" "echo" "{}")
                (call-line "1" "echo" "{\"v\":1e999}")
                (call-line "1" "echo" "{\"v\":-}")
                (call-line "1" "echo" (str "{\"v\":\"a" (char 1) "b\"}"))]
          reply [(over-stdio line) (over-http line (headers-for "echo"))]]
    (is (= [-32700 false] ((juxt #(get-in % ["error" "code"]) #(contains? % "id")) (mcp/read-json reply))) line)))

(deftest a-result-that-is-not-json-is-an-internal-error-with-the-id
  (doseq [tool ["infinity" "nan" "twice"]
          :let [line (call-line "7" tool "{}")]
          reply [(over-stdio line) (over-http line (headers-for tool))]]
    (is (= [7 -32603] ((juxt #(get % "id") #(get-in % ["error" "code"])) (mcp/read-json reply))) tool)
    (is (not (re-find #"Infinity|NaN" reply))))
  (testing "a notification that is not fails the tool"
    (is (true? (get-in (mcp/read-json (over-stdio (call-line "7" "log-infinity" "{}"))) ["result" "isError"])))))

(deftest an-id-comes-back-as-it-was
  (doseq [id ["1" "0" "-5" "9007199254740993" "123456789012345678901234567890" "\"\"" "\"a\\nb\""
              ;; a lone surrogate, escaped, which no UTF-8 can carry
              (str "\"" (char 92) "ud800\"")]
          :let [line (call-line id "echo" "{\"v\":1}")]
          reply [(over-stdio line) (over-http line (headers-for "echo"))]]
    (is (= (mcp/read-json id) (get (mcp/read-json reply) "id")) id)
    (is (str/includes? reply (str "\"id\":" id)) id)))

(defn- nested
  "Text of a call that is n levels deep in all."
  [n]
  ;; the request, its params and the arguments are three levels
  (call-line "1" "echo" (str "{\"v\":" (str/join (repeat (- n 3) "[")) (str/join (repeat (- n 3) "]")) "}")))

(defn- on-thread
  "The value of f on a thread of the default stack size."
  [f]
  (let [p (promise)]
    (doto (Thread. (fn [] (deliver p (try (f) (catch Throwable t t))))) (.setDaemon true) (.start))
    (deref p 20000 :timeout)))

(deftest an-integer-of-a-megabyte-is-refused-at-once ; R120
  (let [digits (str/join (repeat 1000000 "7"))
        {:keys [port stop!]} (http/serve! srv)
        code   (fn [body] (get-in (mcp/read-json body) ["error" "code"]))
        ways   {"handle-http" #(http/handle-http srv {:request-method :post :headers (headers-for "echo") :body %})
                "serve!"      #(transport/request! {:method :post :url (str "http://127.0.0.1:" port "/mcp") :headers (headers-for "echo") :body %})
                "stdio"       #(hash-map :status 400 :body (over-stdio %))}]
    (try
      (doseq [[way send!] ways
              line        [(call-line "1" "echo" (str "{\"v\":" digits "}")) (call-line digits "echo" "{}")]]
        (testing way
          (let [{:keys [status body]} (deref (future (send! line)) 5000 {:status :too-slow})]
            (is (= [400 -32700] [status (when body (code body))]))
            (is (not (str/includes? (str body) "777"))))))
      (testing "one with a fraction is an argument like any other"
        (doseq [[way send!] ways]
          (testing way
            (let [{:keys [status body]} (deref (future (send! (call-line "1" "echo" (str "{\"v\":-0." digits "e7}")))) 5000 {:body "null"})
                  answer (mcp/read-json body)]
              (when-not (= "stdio" way) (is (= 200 status)))
              (is (= 1 (get answer "id")))
              (is (str/includes? (str (get answer "result")) "-7777777.77777777"))))))
      (finally (stop!)))))

(deftest a-thousand-levels-are-read-and-no-more
  (let [{:keys [port stop!]} (http/serve! srv)
        over-socket (fn [line] (:body (transport/request! {:method :post :url (str "http://127.0.0.1:" port "/mcp")
                                                           :headers (headers-for "echo") :body line})))]
    (try
      (doseq [[way send!] {"stdio" (fn [line] (on-thread #(over-stdio line))) "http" over-socket}]
        (testing way
          ;; the answer has one level more around the value than the 998 it takes
          (is (= 1 (get (mcp/read-json (send! (nested 998))) "id")))
          (is (contains? (mcp/read-json (send! (nested 998))) "result"))
          (is (= -32700 (get-in (mcp/read-json (send! (nested 1001))) ["error" "code"])))
          (testing "what can be read but not written is an internal error, and the server goes on"
            (is (contains? #{nil -32603} (get-in (mcp/read-json (send! (nested 1000))) ["error" "code"])))
            (is (contains? (mcp/read-json (send! (nested 5))) "result")))))
      (finally (stop!)))))
