(ns tools.agents.mcp.survival-test
  "Whatever a handler does and whatever arrives, the server answers and goes
   on: in process here, and against a real child process at the end."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.hostile :as hostile]
            [tools.agents.mcp.http :as http]
            [tools.agents.mcp.server :as server]
            [tools.agents.mcp.stdio :as stdio]))

(def srv (hostile/hostile-server))

(defn stdio-replies
  "The messages written for one message or line."
  ([message] (stdio-replies srv stdio/handle-line! message))
  ([srv handle-line! message]
   (let [written (atom [])
         conn (stdio/connection srv {:write-fn #(swap! written conj %)})]
     (handle-line! conn (if (string? message) message (mcp/write-json message)))
     (mapv mcp/read-json @written))))

(defn http-reply
  "handle-http's answer to one message, its body decoded under :json."
  ([message] (http-reply message nil))
  ([message headers]
   (let [r (http/handle-http srv {:request-method :post
                                  :headers (merge (http/request-headers message) headers)
                                  :body (mcp/write-json message)})]
     (assoc r :json (when (seq (:body r)) (mcp/read-json (:body r)))))))

(deftest a-handler-that-throws-anything-gets-one-answer
  (doseq [n ["assert" "recurse" "boom" "nilmsg" "npe"]
          [way message] (hostile/requests n)
          :let [replies (stdio-replies message)
                reply (first replies)
                over-http (http-reply message)]]
    (testing (str n " in a " (name way))
      (is (= 1 (count replies)))
      (is (= 1 (get reply "id")))
      (if (= :tool way)
        (is (true? (get-in reply ["result" "isError"])))
        (is (= mcp/internal-error (get-in reply ["error" "code"]))))
      (is (= reply (:json over-http)))
      (is (= (if (= :tool way) 200 500) (:status over-http))))))

(deftest a-result-json-cannot-hold-gets-an-error-answer
  (doseq [n ["date" "set" "ratio" "fn"]
          way [:tool :method]
          :let [message (get (hostile/requests n) way)
                replies (stdio-replies message)
                over-http (http-reply message)]]
    (testing (str n " in a " (name way))
      (is (= [[1 mcp/internal-error]] (mapv (juxt #(get % "id") #(get-in % ["error" "code"])) replies)))
      (is (= [500 1 mcp/internal-error]
             [(:status over-http) (get-in over-http [:json "id"]) (get-in over-http [:json "error" "code"])])))))

(deftest a-notification-json-cannot-hold-fails-the-tool-not-the-server
  (let [message (assoc-in (hostile/request 1 "tools/call" {"name" "log-date"})
                          ["params" "_meta" mcp/meta-log-level] "debug")
        replies (stdio-replies message)]
    (is (= 1 (count replies)))
    (is (true? (get-in replies [0 "result" "isError"])))))

(deftest ex-data-never-reaches-a-client
  (doseq [n ["boom" "nilmsg" "lazy"]
          [way message] (hostile/requests n)]
    (testing (str n " in a " (name way))
      (is (not (str/includes? (pr-str (stdio-replies message)) hostile/marker)))
      (is (not (str/includes? (str (:body (http-reply message))) hostile/marker)))))
  (testing "an exception without a message is named by its class"
    (is (str/includes? (mcp/output-text (get-in (server/handle srv (:tool (hostile/requests "nilmsg")))
                                                [:response "result"]))
                       "ExceptionInfo"))))

(deftest a-handler-that-prints-does-not-write-on-stdout
  (let [err (java.io.StringWriter.)
        out (binding [*err* err]
              (with-out-str
                (with-in-str (str (mcp/write-json (hostile/request 1 "tools/call" {"name" "print"})) "\n")
                  (stdio/serve! srv {:on-start (fn [_] (println "starting"))}))))]
    (is (= ["printed"] (mapv #(mcp/output-text (get (mcp/read-json %) "result")) (str/split-lines out))))
    (is (= "starting\ndebug!\n" (str err)))))

;; ---------------------------------------------------------------------------
;; Messages of the wrong shape (R5, R35, R41)
;; ---------------------------------------------------------------------------

(def m hostile/full-meta)

(def misshapen
  "[line code id], id :none when it cannot be read. True in both stdio modes
   and over HTTP."
  (let [w mcp/write-json
        call (fn [& kvs] (w (into {"jsonrpc" "2.0" "id" 5 "method" "tools/call" "params" {"name" "echo" "_meta" m}} (map vec (partition 2 kvs)))))]
    [["5" -32600 :none] ["\"x\"" -32600 :none] ["true" -32600 :none] ["null" -32600 :none] ["1.5" -32600 :none]
     ["[]" -32600 :none] ["{}" -32600 :none] [(str "[" (call) "]") -32600 :none]
     [(call "id" nil) -32600 :none] [(call "id" {"a" 1}) -32600 :none] [(call "id" [1]) -32600 :none] [(call "id" true) -32600 :none]
     [(w {"jsonrpc" "2.0" "method" 5}) -32600 :none]
     [(w {"jsonrpc" "2.0" "id" 5}) -32600 5] [(call "method" 5) -32600 5] [(call "method" nil) -32600 5]
     [(call "jsonrpc" "1.0") -32600 5] [(call "jsonrpc" 2.0) -32600 5]
     [(w {"id" "a" "method" "tools/list" "params" {"_meta" m}}) -32600 "a"]
     [(call "params" [1]) -32602 5] [(call "params" "x") -32602 5] [(call "params" 5) -32602 5]
     [(call "params" {"name" "echo" "_meta" "x"}) -32602 5] [(call "params" {"name" "echo" "_meta" [1]}) -32602 5]
     [(call "params" {"name" "echo" "_meta" (assoc m "progressToken" {"a" 1})}) -32602 5]
     [(call "params" {"name" "echo" "_meta" (assoc m "progressToken" true)}) -32602 5]
     [(call "params" {"name" "echo" "arguments" [1] "_meta" m}) -32602 5]
     [(call "params" {"name" "echo" "arguments" "x" "_meta" m}) -32602 5]
     [(call "params" {"name" "echo" "arguments" 5 "_meta" m}) -32602 5]
     [(call "params" {"name" "echo" "arguments" nil "_meta" m}) -32602 5]
     [(w (hostile/request 5 "prompts/get" {"name" "date" "arguments" "who"})) -32602 5]
     [(w (hostile/request 5 "prompts/get" {"name" "date" "arguments" 5})) -32602 5]]))

(def good-line (mcp/write-json (hostile/request "next" "tools/call" {"name" "echo"})))

(deftest a-message-of-the-wrong-shape-gets-one-error-and-the-next-is-served
  (doseq [[mode handle-line!] {:plain stdio/handle-line! :legacy stdio/handle-line-legacy!}
          [line code id] misshapen]
    (testing (str (name mode) " " line)
      (let [replies (stdio-replies srv handle-line! line)]
        (is (= [code] (mapv #(get-in % ["error" "code"]) replies)))
        (is (= id (get (first replies) "id" :none)))
        (is (= ["next"] (mapv #(get % "id") (stdio-replies srv handle-line! good-line))))))))

(deftest over-http-the-shape-is-checked-before-the-headers
  (doseq [[line code id] misshapen
          headers [{} {"MCP-Protocol-Version" "wrong" "Mcp-Method" "wrong" "Mcp-Name" "wrong"}]
          :when (not (str/includes? line "\"arguments\""))]
    (testing (str line " with " headers)
      (let [r (http/handle-http srv {:request-method :post :headers headers :body line})
            reply (mcp/read-json (:body r))]
        (is (= [400 code id] [(:status r) (get-in reply ["error" "code"]) (get reply "id" :none)])))))
  (testing "missing fields of _meta come before the headers, the version after them"
    (let [ask (fn [meta headers]
                (let [r (http/handle-http srv {:request-method :post :headers headers
                                               :body (mcp/write-json {"jsonrpc" "2.0" "id" 1 "method" "tools/list" "params" {"_meta" meta}})})]
                  (get-in (mcp/read-json (:body r)) ["error" "code"])))
          old (assoc m mcp/meta-protocol-version "2025-06-18")]
      (is (= -32602 (ask {} {})))
      (is (= -32020 (ask old {"MCP-Protocol-Version" mcp/latest-protocol-version "Mcp-Method" "tools/list"})))
      (is (= -32022 (ask old {"MCP-Protocol-Version" "2025-06-18" "Mcp-Method" "tools/list"}))))))

(def silent
  "Messages with a method and no id: whatever is wrong with them, no reply."
  [{"jsonrpc" "2.0" "method" "nope"} {"jsonrpc" "2.0" "method" "nope" "params" [1]}
   {"jsonrpc" "1.0" "method" "nope"} {"method" "nope"}
   {"jsonrpc" "2.0" "method" "notifications/cancelled"} {"jsonrpc" "2.0" "method" "notifications/cancelled" "params" "x"}
   {"jsonrpc" "2.0" "method" "notifications/cancelled" "params" {"requestId" {"a" 1}}}
   {"jsonrpc" "2.0" "method" "initialize"} {"jsonrpc" "2.0" "method" "ping"}
   {"jsonrpc" "2.0" "method" "tools/call" "params" {"name" "assert" "_meta" m}}])

(deftest a-message-without-an-id-is-never-answered
  (doseq [[mode handle-line!] {:plain stdio/handle-line! :legacy stdio/handle-line-legacy!}
          message silent]
    (is (= [] (stdio-replies srv handle-line! message)) (str (name mode) " " message))))

(deftest a-message-with-an-id-is-always-answered
  (doseq [[mode handle-line!] {:plain stdio/handle-line! :legacy stdio/handle-line-legacy!}]
    (is (= [[1 -32601]] (mapv (juxt #(get % "id") #(get-in % ["error" "code"]))
                              (stdio-replies srv handle-line! (hostile/request 1 "notifications/initialized"))))
        (name mode)))
  (is (= [-32600] (mapv #(get-in % ["error" "code"])
                        (stdio-replies srv stdio/handle-line-legacy! {"jsonrpc" "1.0" "id" 1 "method" "initialize" "params" {}})))))

(deftest an-initialize-without-the-older-handshake-names-the-revision
  (let [[reply] (stdio-replies {"jsonrpc" "2.0" "id" 1 "method" "initialize" "params" {"protocolVersion" "2025-06-18"}})]
    (is (= -32602 (get-in reply ["error" "code"])))
    (is (str/includes? (get-in reply ["error" "message"]) mcp/latest-protocol-version))))

(deftest a-notification-whose-headers-contradict-it-is-refused
  (let [post (fn [message headers]
               (let [r (http/handle-http srv {:request-method :post :headers headers :body (mcp/write-json message)})]
                 [(:status r) (when (seq (:body r)) (get-in (mcp/read-json (:body r)) ["error" "code"]))]))
        cancel (mcp/cancelled-notification 1 "x")]
    (is (= [202 nil] (post cancel {"Mcp-Method" "notifications/cancelled" "MCP-Protocol-Version" mcp/latest-protocol-version})))
    (is (= [400 -32020] (post cancel {"Mcp-Method" "tools/call"})))
    (is (= [400 -32020] (post (assoc-in cancel ["params" "_meta"] m) {"Mcp-Method" "notifications/cancelled" "MCP-Protocol-Version" "2025-06-18"})))
    (testing "this revision defines no headers for a notification, so none are asked for"
      (is (= [202 nil] (post cancel {}))))))

(deftest text-the-codec-cannot-read-is-a-parse-error
  (let [deep (fn [open close] (str (str/join (repeat 20000 open)) (str/join (repeat 20000 close))))
        broken (hostile/hostile-server {:json {:read (fn [_] (assert false "codec")) :write mcp/write-json}})
        ;; a call that is served when text is fine
        call-with (fn [text] (str/replace good-line "\"echo\"" (str "\"echo\",\"arguments\":{\"m\":\"" text "\"}")))]
    (is (= ["fine"] (map #(mcp/output-text (get % "result")) (stdio-replies (call-with "fine")))))
    (doseq [[label srv line] [["not JSON" srv "{not json"] ["cut off" srv "{\"jsonrpc\":\"2.0\",\"id\":1"]
                              ["20,000 arrays" srv (deep "[" "]")] ["20,000 objects" srv (str (deep "{\"a\":" "") "1")]
                              ["20,000 arrays as an argument" srv
                               (str "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"echo\",\"arguments\":{\"m\":" (deep "[" "]") "}}}")]
                              ["a codec that fails with an Error" broken "{}"]
                              ["an unknown escape" srv (call-with "\\x41")]
                              ["an escape without its digits" srv (call-with (str (char 92) "u12"))]
                              ["an escape with other letters" srv (call-with (str (char 92) "u12g4"))]
                              ["an escaped closing quote" srv (call-with "\\")]]
            [mode reply] {:plain  #(stdio-replies srv stdio/handle-line! line)
                          :legacy #(stdio-replies srv stdio/handle-line-legacy! line)
                          :http   #(let [r (http/handle-http srv {:request-method :post :headers {} :body line})]
                                     (when (= 400 (:status r)) [(mcp/read-json (:body r))]))}]
      (testing (str (name mode) ": " label)
        (is (= [[-32700 false]] (mapv (juxt (fn [e] (get-in e ["error" "code"])) (fn [e] (contains? e "id"))) (reply))))))))

;; ---------------------------------------------------------------------------
;; The older handshake (R37, R38) and the end of serve! (R43)
;; ---------------------------------------------------------------------------

(defn- initialize [srv version]
  (get (first (stdio-replies srv stdio/handle-line-legacy!
                             {"jsonrpc" "2.0" "id" 1 "method" "initialize"
                              "params" (cond-> {"capabilities" {}} version (assoc "protocolVersion" version))}))
       "result"))

(deftest initialize-names-a-revision-that-had-it
  (doseq [v ["2025-11-25" "2025-06-18" "2025-03-26" "2024-11-05"]]
    (is (= v (get (initialize srv v) "protocolVersion"))))
  (doseq [v ["1900-01-01" "2024-10-07" "2026-07-28" "2027-01-01" "" 5 nil]]
    (is (= "2025-11-25" (get (initialize srv v) "protocolVersion")) (pr-str v))))

(deftest initialize-tells-what-the-server-has
  (let [f (fn [& _] "x")]
    (doseq [[opts expected] [[{} {}]
                             [{:tools [{:name "t" :handler f}]} {"tools" {}}]
                             [{:resources [{:name "r" :uri "x://1" :handler f}]} {"resources" {}}]
                             [{:resource-templates [{:name "r" :uri-template "x://{a}" :handler f}]} {"resources" {}}]
                             ;; listen, and so list_changed, is not part of the older revisions
                             [{:prompts [{:name "p" :handler f}] :prompts-list-changed? true :logging? true :completions f
                               :experimental {"a" {}} :extensions {"b" {}}}
                              {"prompts" {} "completions" {}}]]]
      (is (= expected (get (initialize (server/server (merge {:name "s"} opts)) "2025-06-18") "capabilities")) (pr-str (keys opts)))))
  (is (= "Read this" (get (initialize (server/server {:name "s" :instructions "Read this"}) "2025-06-18") "instructions")))
  (is (not (contains? (initialize srv "2025-06-18") "instructions"))))

(defn- serve-with-failing-writes
  "Serves lines to a client that is gone after ok-writes messages. What
   happened, in order."
  [ok-writes lines opts]
  (let [events (atom [])
        event! #(swap! events conj %)
        conn (stdio/connection srv {:write-fn (fn [_]
                                                (if (< (count (filter #{:write} @events)) ok-writes)
                                                  (event! :write)
                                                  (do (event! :failed) (throw (java.io.IOException. "Broken pipe")))))})]
    (binding [*err* (java.io.StringWriter.)]
      (event! (try (with-in-str (str/join "\n" lines)
                     (stdio/serve! srv (merge {:conn conn :on-stop (fn [_] (event! :on-stop))} opts)))
                   :returned
                   (catch Throwable t (class t)))))
    @events))

(deftest a-client-that-is-gone-ends-serve!-which-still-runs-on-stop
  (is (= [:write :failed :on-stop :returned] (serve-with-failing-writes 1 [good-line good-line good-line] nil)))
  (is (= [:write :failed :on-stop :returned] (serve-with-failing-writes 1 [good-line "{bad" good-line] {:legacy-handshake? true})))
  (testing "also with a stream open, whose closing message cannot be written either"
    (is (= [:write :failed :on-stop :failed :returned]
           (serve-with-failing-writes 1 [(mcp/write-json (hostile/request 1 "subscriptions/listen" {"notifications" {}})) good-line good-line] nil))))
  (testing "an :on-stop that throws does not keep the streams open"
    (is (= [:write :write clojure.lang.ExceptionInfo]
           (serve-with-failing-writes 9 [(mcp/write-json (hostile/request 1 "subscriptions/listen" {"notifications" {}}))]
                                      {:on-stop (fn [_] (throw (ex-info "stop" {})))})))))
