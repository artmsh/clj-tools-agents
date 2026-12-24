(ns tools.agents.mcp.http-client-rules-test
  "http/connect!: options that would show or misplace a credential, answers
   that are none, cancellation at every moment, and tools with a header
   annotation. The http_client_test beside it covers SSE and timeouts."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.client :as client]
            [tools.agents.mcp.http :as http]))

(def ^:private url "http://127.0.0.1:9/mcp")
(def ^:private mark "MARK-41c2")

(defn- failure
  "What f throws: [:type status-or-option cause?]; or [:returned v]."
  [f]
  (try [:returned (f)]
       (catch Throwable e
         (let [d (ex-data e)]
           [(or (:type d) (class e)) (or (:status d) (:option d)) (some? (ex-cause e))]))))

(defn- everything-said
  "Message, data and causes of what f throws, as one string."
  [f]
  (try (f) "nothing was thrown"
       (catch Throwable e
         (str/join " " (mapcat (juxt str ex-message (comp pr-str ex-data)) (take-while some? (iterate ex-cause e)))))))

;; ---------------------------------------------------------------------------
;; Options (R9, R25, R74)
;; ---------------------------------------------------------------------------

(deftest a-url-that-cannot-be-used-is-refused-without-showing-it
  (doseq [bad [nil "" 5 "/mcp" "mcp" "ftp://h/mcp" "http:///mcp" "http://" "file:///etc/passwd" "http:h"
               (str "http://u:" mark "@h/mcp") (str "http://u:" mark "@bad host/mcp") (str "http://" mark " x/")
               (str "https://" mark "@h/")]]
    (is (= [:tools.agents.mcp.error/invalid-options :url false] (failure #(http/connect! bad))) (pr-str bad))
    (is (not (str/includes? (everything-said #(http/connect! bad)) mark))))
  (doseq [good ["http://127.0.0.1/mcp" "https://h.example" "HTTPS://h.example:8443/a/b?c=d" "http://[::1]:80/mcp"]]
    (is (= :returned (first (failure #(http/connect! good)))) good)))

(deftest a-header-that-cannot-be-sent-is-refused-without-showing-it
  (doseq [bad [{"Authorization" (str "Bearer " mark "\nx")} {"Authorization" (str "Bearer " mark "\r\nEvil: 1")}
               {"Authorization" (str mark (char 0))} {"Authorization" (str mark (char 0x20ac))} {"X-Name" (str mark (char 0xe9))}
               {"Authorization" ["ok" (str mark "\n")]}
               {(str "X-" mark "\n") "v"} {(str mark " x") "v"} {"" mark} {"X:" mark}]]
    (is (= [:tools.agents.mcp.error/invalid-options :headers false] (failure #(http/connect! url {:headers bad}))) (pr-str bad))
    (is (not (str/includes? (everything-said #(http/connect! url {:headers bad})) mark))))
  (doseq [good [nil {} {"Authorization" "Bearer x"} {:authorization "Bearer x"} {"X-N" 5} {"X-Nil" nil} {"X-Two" ["a" "b"]}]]
    (is (= :returned (first (failure #(http/connect! url {:headers good})))) (pr-str good))))

(deftest a-request-that-cannot-be-built-is-an-invalid-option
  (doseq [[problem option] [[{:problem :header :header "X-Y"} :headers] [{:problem :url} :url] [{:option :timeout-ms} :timeout-ms]]]
    (let [t (http/connect! url {:http (fn [_] (throw (ex-info "cannot be sent" (merge {:type :tools.agents.http/invalid-request} problem))))})]
      (is (= [:tools.agents.mcp.error/invalid-options option false] (failure #((:send! t) (mcp/request 1 "x/y"))))))))

;; ---------------------------------------------------------------------------
;; Failures and answers (R24, R36, R47, R69)
;; ---------------------------------------------------------------------------

(defn- answering
  "A transport whose every POST gets this response."
  [status content-type body]
  (http/connect! url {:http (fn [_] {:status status :headers {"content-type" content-type} :body body})}))

(defn- sse [& messages] (str/join (map #(str "data: " (if (string? %) % (mcp/write-json %)) "\n\n") messages)))

(def ^:private transport-error :tools.agents.mcp.error/transport)
(def ^:private protocol-violation :tools.agents.mcp.error/protocol-violation)

(deftest a-post-that-fails-is-a-transport-error-with-its-cause
  (doseq [e [(java.net.ConnectException. "x") (java.io.IOException. "header parser received no bytes") (RuntimeException. "x")]
          message [(mcp/request 1 "x/y") (mcp/cancelled-notification 1)]]
    (is (= [transport-error nil true] (failure #((:send! (http/connect! url {:http (fn [_] (throw e))})) message)))))
  (testing "over a real socket: nobody listens on the port"
    (is (= [transport-error nil true] (failure #((:send! (http/connect! url)) (mcp/request 1 "x/y")))))))

(deftest an-interruption-is-no-transport-error
  (doseq [e [(InterruptedException. "x") (java.io.IOException. "x" (InterruptedException. "y"))]]
    (is (= [InterruptedException nil false]
           (failure #((:send! (http/connect! url {:http (fn [_] (throw e))})) (mcp/request 1 "x/y")))))))

(deftest an-answer-that-is-none-says-what-is-wrong
  (let [json "application/json"
        ok (mcp/result-response 1 {"a" 1})
        other (mcp/result-response 99 {"a" 1})
        error (fn [id] (mcp/error-response id -32601 "no"))
        w mcp/write-json]
    (doseq [[status ctype body expected]
            [[200 json (w ok) [:returned ok]]
             [200 nil (w ok) [:returned ok]]
             [400 json (w (error 1)) [:returned (error 1)]]
             [400 json (w (error nil)) [:returned (error nil)]]
             [200 json "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32700,\"message\":\"x\"}}"
              [:returned {"jsonrpc" "2.0" "id" nil "error" {"code" -32700 "message" "x"}}]]
             [502 "text/html" "<html>Bad gateway</html>" [transport-error 502 false]]
             [401 "text/plain" "who are you" [transport-error 401 false]]
             [500 json "" [transport-error 500 false]]
             [404 json "{\"detail\":\"not found\"}" [transport-error 404 false]]
             [503 json "[]" [transport-error 503 false]]
             [200 json "" [transport-error 200 false]]
             [200 "text/html" "<html>" [:tools.agents.mcp.error/json-parse nil false]]
             [200 json (w other) [protocol-violation nil false]]
             [400 json (w (error 99)) [protocol-violation nil false]]
             [200 json "[]" [protocol-violation nil false]]
             [200 json "5" [protocol-violation nil false]]
             [200 json "{}" [protocol-violation nil false]]
             [200 json (w {"jsonrpc" "2.0" "id" 1}) [protocol-violation nil false]]
             [200 "text/event-stream" (sse ok) [:returned ok]]
             [200 "text/event-stream" (sse (error nil)) [:returned (error nil)]]
             [200 "text/event-stream" (sse other ok) [protocol-violation nil false]]
             [200 "text/event-stream" (sse "5" ok) [protocol-violation nil false]]
             [200 "text/event-stream" (sse (mcp/notification "notifications/x") ok) [:returned ok]]
             [500 "text/event-stream" (sse (error 1)) [:returned (error 1)]]
             [500 "text/event-stream" "" [transport-error 500 false]]]]
      (is (= expected (failure #((:send! (answering status ctype body)) (mcp/request 1 "x/y")))) (pr-str status body)))))

(deftest a-notification-is-answered-by-any-2xx
  (let [note (mcp/cancelled-notification 1)
        refused (mcp/error-response nil -32020 "Header mismatch")]
    (doseq [[status ctype body expected]
            [[202 nil "" [:returned nil]] [200 nil "" [:returned nil]] [204 nil nil [:returned nil]]
             [200 "application/json" "{}" [:returned nil]] [200 "text/html" "<html>" [:returned nil]]
             [200 "text/event-stream" "" [:returned nil]]
             [400 "application/json" (mcp/write-json refused) [:returned refused]]
             [500 "text/html" "<html>" [transport-error 500 false]]
             [404 nil "" [transport-error 404 false]]]]
      (is (= expected (failure #((:send! (answering status ctype body)) note))) (pr-str status body)))))

;; ---------------------------------------------------------------------------
;; cancel! and :close! (R45, R69)
;; ---------------------------------------------------------------------------

(defn- in-thread [f]
  (let [p (promise)]
    (doto (Thread. (fn [] (deliver p (try (f) (catch Throwable e e))))) (.setDaemon true) (.start))
    p))

(defn- with-half-server
  "Calls f with the URL of a server that reads a request head, writes text,
   and says no more, and with a promise that is delivered then."
  [text f]
  (let [server (java.net.ServerSocket. 0 50 (java.net.InetAddress/getByName "127.0.0.1"))
        sockets (atom [])
        said (promise)]
    (doto (Thread. (fn []
                     (try
                       (loop []
                         (let [socket (.accept server)]
                           (swap! sockets conj socket)
                           (.read (.getInputStream socket) (byte-array 8192))
                           (.write (.getOutputStream socket) (.getBytes ^String text "UTF-8"))
                           (.flush (.getOutputStream socket))
                           (deliver said true)
                           (recur)))
                       (catch java.io.IOException _ nil))))
      (.setDaemon true) (.start))
    (try (f (str "http://127.0.0.1:" (.getLocalPort server) "/mcp") said)
         (finally
           (.close server)
           (run! #(.close ^java.net.Socket %) @sockets)))))

(def ^:private half-answers
  {"before the headers" ""
   "inside a JSON body" "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 500\r\n\r\n{\"jsonrpc\""
   "inside an error body" "HTTP/1.1 500 Oops\r\nContent-Type: text/plain\r\nContent-Length: 500\r\n\r\nsorry"
   "inside an SSE body" "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: 500\r\n\r\ndata: {\"json"})

(deftest a-request-can-be-ended-at-any-moment
  (doseq [[moment text] half-answers
          [how end!] {"cancel!" (fn [t] (client/cancel! (client/client {:name "c" :send! (:send! t)}) 1 "enough"))
                      ":close!" (fn [t] ((:close! t)))}]
    (testing (str how " " moment)
      (with-half-server text
        (fn [url said]
          (let [t (http/connect! url {:timeout-ms 30000})
                pending (in-thread #((:send! t) (mcp/request 1 "x/y")))]
            (is (true? (deref said 10000 false)))
            ;; The cancellation is a POST to the same silent server: it is not waited for.
            (in-thread #(end! t))
            (is (nil? (deref pending 5000 :still-waiting)))
            ((:close! t))))))))

(deftest a-cancelled-thread-is-not-left-interrupted
  (let [sending (promise)
        t (http/connect! url {:http (fn [req]
                                      (if (str/includes? (:body req) "cancelled")
                                        {:status 202 :headers {} :body nil}
                                        (do (deliver sending true) (deref (promise)))))})
        pending (in-thread (fn [] [((:send! t) (mcp/request 1 "x/y")) (.isInterrupted (Thread/currentThread))]))]
    (is (true? (deref sending 10000 false)))
    (is (nil? ((:send! t) (mcp/cancelled-notification 7))))
    (is (= :still-waiting (deref pending 100 :still-waiting)) "another id is not cancelled")
    (is (nil? ((:send! t) (mcp/cancelled-notification 1))))
    (is (= [nil false] (deref pending 5000 :still-waiting)))))

(deftest a-body-that-does-not-end-is-a-timeout
  (doseq [moment ["inside a JSON body" "inside an error body"]]
    (with-half-server (half-answers moment)
      (fn [url _]
        (let [e (deref (in-thread #((:send! (http/connect! url {:timeout-ms 300})) (mcp/request 1 "x/y"))) 10000 nil)]
          (is (= [transport-error true] ((juxt :type :timeout?) (ex-data e))) moment))))))

;; ---------------------------------------------------------------------------
;; Tools with a header annotation (R70)
;; ---------------------------------------------------------------------------

(defn- tool [name header]
  {"name" name "inputSchema" {"type" "object" "properties" {"a" {"type" "string" "x-mcp-header" header}}}})

(defn- tool-server
  "[transport requests]: a server that lists tools and answers every call."
  [tools opts]
  (let [requests (atom [])]
    [(http/connect! url (merge {:http (fn [req]
                                        (swap! requests conj req)
                                        (let [m (mcp/read-json (:body req))]
                                          {:status 200 :headers {"content-type" "application/json"}
                                           :body (mcp/write-json (mcp/result-response (get m "id")
                                                                                      (if (= "tools/list" (get m "method")) {"tools" @tools} (mcp/tool-result "ran"))))}))}
                               opts))
     requests]))

(deftest a-tool-with-an-invalid-annotation-is-left-out-and-cannot-be-called
  (let [tools (atom [(tool "evil" "X\r\nEvil: 1") (tool "good" "Good") {"name" "plain" "inputSchema" {"type" "object"}}])
        rejected (atom [])
        [t requests] (tool-server tools {:on-rejected-tool #(swap! rejected conj %)})
        c (client/client {:name "c" :send! (:send! t)})]
    (is (= ["good" "plain"] (map #(get % "name") (client/list-all-tools! c))))
    (is (= ["evil"] (map :name @rejected)))
    (is (= [1] (map (comp count :problems) @rejected)))
    (let [before (count @requests)]
      (is (= [:tools.agents.mcp.error/invalid-options nil false] (failure #(client/call-tool! c "evil" {"a" "v"}))))
      (is (= before (count @requests)) "nothing was sent"))
    (testing "a definition in :tools-by-name is held to the same rule"
      (let [[t requests] (tool-server tools {:tools-by-name {"evil" (first @tools)}})]
        (is (= :tools.agents.mcp.error/invalid-options
               (first (failure #((:send! t) (mcp/request 1 "tools/call" {"name" "evil" "arguments" {"a" "v"}}))))))
        (is (= [] @requests))))
    (testing "and the name is free again when the server lists a valid tool under it"
      (reset! tools [(tool "evil" "Fine")])
      (client/list-tools! c)
      (is (= "ran" (mcp/output-text (client/call-tool! c "evil" {"a" "v"})))))))

(deftest a-listed-tool-gets-its-headers-without-tools-by-name
  (let [[t requests] (tool-server (atom [(tool "good" "Good")]) nil)
        c (client/client {:name "c" :send! (:send! t)})
        header (fn [] (get (:headers (last @requests)) "Mcp-Param-Good"))]
    (client/call-tool! c "good" {"a" "v"})
    (is (nil? (header)) "nothing is known of the tool yet")
    (client/list-tools! c)
    (client/call-tool! c "good" {"a" "v"})
    (is (= "v" (header)))))
