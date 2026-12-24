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
