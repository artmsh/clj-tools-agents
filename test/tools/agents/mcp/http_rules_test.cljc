(ns tools.agents.mcp.http-rules-test
  "The rules of Streamable HTTP that need many small cases, one table per
   rule, and the paths and ports of serve!."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.http :as transport]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.client :as client]
            [tools.agents.mcp.http :as http]
            [tools.agents.mcp.server :as server]
            [tools.agents.test-support :as ts]))

(def ^:private srv
  (server/server
   {:name "s" :logging? true
    :tools [{:name "echo" :handler (fn [_ args] (str (get args "m")))}
            {:name "é ü" :handler (fn [_ _] "umlaut")}
            {:name "noisy" :handler (fn [ctx _] ((:log! ctx) "error" "one\r\ntwo\n\ndata: three") ((:progress! ctx) 1) "done")}]}))

(defn- call
  ([tool] (call tool nil))
  ([tool meta] (mcp/request 1 "tools/call" {"name" tool "_meta" (merge (mcp/request-meta {}) meta)})))

(defn- handle
  "[status error-code-or-nil response] of one request."
  [method headers body]
  (let [r (http/handle-http srv {:request-method method :headers headers :body body})]
    [(:status r) (when (and (seq (:body r)) (str/starts-with? (:body r) "{")) (get-in (mcp/read-json (:body r)) ["error" "code"])) r]))

(defn- failure [f]
  (try [:returned (f)] (catch Throwable e (or (:type (ex-data e)) (class e)))))

(deftest only-post-reaches-the-server
  (let [message (call "echo")]
    (doseq [method [:get :head :put :delete :patch :options]]
      (let [[status _ r] (handle method (http/request-headers message) (mcp/write-json message))]
        (is (= [405 "POST"] [status (get-in r [:headers "Allow"])]) (name method))))
    (is (= [200 nil] (take 2 (handle :post (http/request-headers message) (mcp/write-json message)))))))

;; ---------------------------------------------------------------------------
;; Header values (MCP-69, 83)
;; ---------------------------------------------------------------------------

(deftest every-standard-header-has-to-agree
  (let [message (call "é ü") headers (http/request-headers message) body (mcp/write-json message)]
    (is (= 200 (first (handle :post headers body))) "an encoded name equals the plain one of the body")
    (doseq [header ["MCP-Protocol-Version" "Mcp-Method" "Mcp-Name"]]
      (is (contains? headers header))
      (is (= [400 -32020] (take 2 (handle :post (dissoc headers header) body))) (str "without " header))
      (is (= 200 (first (handle :post (-> headers (dissoc header) (assoc (str/upper-case header) (get headers header))) body))))
      (doseq [other ["" "other" (str (get headers header) "x") (str/upper-case (str (get headers header) "a"))]]
        (is (= [400 -32020] (take 2 (handle :post (assoc headers header other) body))) (str header " " other))))
    (doseq [broken ["=?base64?w6kgw7w?=x" "=?base64?%%%?=" "=?base64?w6kgw?=" "=?base64?w6kgww==?=" "=?base64??="]]
      (is (= [400 -32020] (take 2 (handle :post (assoc headers "Mcp-Name" broken) body))) broken))))

(def ^:private annotated
  {"type" "object" "properties" {"s" {"type" "string" "x-mcp-header" "S"} "n" {"type" "integer" "x-mcp-header" "N"}
                                 "b" {"type" "boolean" "x-mcp-header" "B"}
                                 "o" {"type" "object" "properties" {"in" {"type" "string" "x-mcp-header" "In"}}}}})

(deftest any-text-fits-in-a-header
  (doseq [text ["plain" "" " " " outer " "a\r\nEvil: 1" (str "nul" (char 0)) (str (char 127)) "\t"
                (str "smile " (char 0xd83d) (char 0xde00)) "=?base64?" "=?base64?Zm9v?=" "?=" "a,b" "\"q\""]
          :let [encoded (http/encode-header-value text)]]
    (is (= text (http/decode-header-value encoded)) (pr-str text))
    (is (re-matches #"[!-~]([ -~]*[!-~])?|" encoded) (pr-str encoded))
    (is (= {"Mcp-Param-S" encoded} (http/x-mcp-header-values annotated {"s" text}))))
  (testing "a lone surrogate, which has no UTF-8, still gives a header that is one"
    (is (re-matches #"[!-~]+" (http/encode-header-value (str "a" (char 0xd83d)))))
    (is (= "a?" (http/decode-header-value (http/encode-header-value (str "a" (char 0xd83d))))) "and one that can be read")))

(deftest a-header-per-argument-that-is-there
  (doseq [[expected args] [[{} {}] [{} {"s" nil "o" nil}] [{} {"o" {}}] [{"Mcp-Param-N" "42" "Mcp-Param-B" "true"} {"n" 42 "b" true}]
                           [{"Mcp-Param-B" "false" "Mcp-Param-In" "x"} {"b" false "o" {"in" "x"}}]]]
    (is (= expected (http/x-mcp-header-values annotated args)) (pr-str args))))

(deftest what-is-wrong-with-an-annotation
  (doseq [[property-type annotation] [["string" ""] ["string" "a b"] ["string" "X\r\nEvil: 1"] ["string" "é"] ["string" 5] ["string" nil]
                                      ["number" "X"] ["object" "X"] ["array" "X"] [nil "X"]]
          :let [schema {"type" "object" "properties" {"a" (cond-> {"x-mcp-header" annotation} property-type (assoc "type" property-type))}}]]
    (is (= 1 (count (http/validate-x-mcp-headers schema))) (pr-str property-type annotation))
    (is (= {} (http/x-mcp-header-values schema {"a" "v"})))))

;; ---------------------------------------------------------------------------
;; Status codes and streams (MCP-73, 76)
;; ---------------------------------------------------------------------------

(deftest each-error-has-its-status
  (let [ask (fn [method params meta] (let [m (mcp/request 1 method (assoc params "_meta" (merge (mcp/request-meta {}) meta)))]
                                       (take 2 (handle :post (http/request-headers m) (mcp/write-json m)))))]
    (is (= [400 -32022] (ask "tools/list" {} {mcp/meta-protocol-version "2025-06-18"})))
    (is (= [404 -32601] (ask "x/y" {} nil)))
    (is (= [400 -32602] (ask "tools/list" {"cursor" "zz"} nil)))
    (is (= [400 -32602] (ask "tools/call" {"name" "nobody"} nil)))))

(deftest an-empty-body-is-a-parse-error-whatever-the-headers
  (doseq [body ["" "  " "\r\n" nil]
          headers [{} (http/request-headers (call "echo")) {"MCP-Protocol-Version" "wrong" "Mcp-Method" "wrong"}]
          :let [[status code r] (handle :post headers body)]]
    (is (= [400 -32700 false] [status code (contains? (mcp/read-json (:body r)) "id")]) (pr-str body headers))))

(deftest a-notification-with-line-ends-is-one-event
  (let [message (call "noisy" {mcp/meta-log-level "debug" "progressToken" 0})
        [status _ r] (handle :post (http/request-headers message) (mcp/write-json message))
        events (str/split (:body r) #"\n\n")]
    (is (= [200 "no"] [status (get-in r [:headers "X-Accel-Buffering"])]))
    (is (= 3 (count events)))
    (is (every? #(= 1 (count (re-seq #"(?m)^data:" %))) events))
    (is (= ["notifications/message" "notifications/progress" nil]
           (map #(get (mcp/read-json (str/replace (last (str/split-lines %)) #"^data: ?" "")) "method") events)))))

;; ---------------------------------------------------------------------------
;; serve! on a socket (MCP-76, 80, 102, 106)
;; ---------------------------------------------------------------------------

(defn- with-server [f]
  (let [{:keys [port stop!]} (http/serve! srv)]
    (try (f port) (finally (stop!)))))

(deftest paths-and-ports
  (with-server
    (fn [port]
      (let [message (call "echo")
            status (fn [path] (:status (transport/request! {:method :post :url (str "http://127.0.0.1:" port path) :timeout-ms 20000
                                                            :headers (http/request-headers message) :body (mcp/write-json message)})))]
        (doseq [[path expected] [["/mcp" 200] ["/mcp?a=1" 200] ["/other" 404] ["/" 404] ["/mcpx" 404] ["/mcpx/mcp" 404]
                                 ["/mcp/x" 404] ["/mcp/" 404] ["/MCP" 404] ["/%6dcp" 404]]]
          (is (= expected (status path)) path)))
      (is (instance? java.io.IOException
                     (try (let [again (http/serve! srv {:port port})] ((:stop! again)) nil)
                          (catch Exception e (if (instance? java.io.IOException e) e (ex-cause e)))))
          "a port in use"))))

(defn- connects? [host port]
  (try (with-open [socket (java.net.Socket.)]
         (.connect socket (java.net.InetSocketAddress. ^String host (int port)) 2000)
         true)
       (catch java.io.IOException _ false)))

(deftest serve!-listens-on-one-address-only
  ;; ::1 is another address of this machine: it answers when a server is bound
  ;; to it, or to all of them.
  (with-server
    (fn [port]
      (is (true? (connects? "127.0.0.1" port)))
      (is (false? (connects? "::1" port)))))
  (let [{:keys [port stop!]} (http/serve! srv {:host "::1"})]
    (try
      (is (true? (connects? "::1" port)))
      (is (false? (connects? "127.0.0.1" port)))
      (finally (stop!)))))

(deftest a-callback-that-throws-reaches-the-caller-and-the-transport-goes-on
  (with-server
    (fn [port]
      (let [t (http/connect! (str "http://127.0.0.1:" port "/mcp") {:on-notification (fn [_] (throw (ex-info "mine" {:type ::mine})))})
            c (client/client {:name "c" :send! (:send! t)})]
        (is (= ::mine (failure #((:send! t) (call "noisy" {"progressToken" 1})))))
        (is (= "hi" (mcp/output-text (client/call-tool! c "echo" {"m" "hi"}))))))))

(deftest a-listen-over-serve!-ends-after-its-acknowledgment
  (with-server
    (fn [port]
      (let [notes (atom [])
            t (http/connect! (str "http://127.0.0.1:" port "/mcp") {:on-notification #(swap! notes conj (get % "method"))})
            c (client/client {:name "c" :send! (:send! t)})]
        (is (= :tools.agents.mcp.error/transport (failure #((:send! t) (client/listen! c {})))))
        (is (= ["notifications/subscriptions/acknowledged"] @notes))))))

(deftest a-json-body-cut-off-is-a-transport-error
  (let [{:keys [port stop!]} (ts/start-abort-server! 0 {:headers {"content-type" "application/json"} :chunks ["{\"jsonrpc\":"]})]
    (try
      (let [e (try ((:send! (http/connect! (str "http://127.0.0.1:" port "/mcp"))) (call "echo")) (catch Exception e e))]
        (is (= [:tools.agents.mcp.error/transport nil] ((juxt :type :timeout?) (ex-data e))))
        (is (instance? java.io.IOException (ex-cause e))))
      (finally (stop!)))))
