(ns tools.agents.mcp.http-host-test
  "http/serve! on a real socket: handlers in parallel, clients that are slow
   or silent, the limit on a body, and the end of it all."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.http :as transport]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.http :as http]
            [tools.agents.mcp.server :as server]))

(defn- call-message [tool] (mcp/request 1 "tools/call" {"name" tool "_meta" (mcp/request-meta {})}))

(defn- post
  ([port message] (post port message nil))
  ([port message headers]
   (transport/request! {:method :post :url (str "http://127.0.0.1:" port "/mcp") :timeout-ms 20000
                        :headers (merge (http/request-headers message) headers)
                        :body (mcp/write-json message)})))

(defn- post-text [port body]
  (transport/request! {:method :post :url (str "http://127.0.0.1:" port "/mcp") :timeout-ms 20000
                       :headers {"content-type" "application/json"} :body body}))

(defn- text-of [response] (mcp/output-text (get (mcp/read-json (:body response)) "result")))

(defmacro ^:private with-server
  "Runs body with name bound to a started server, and stops it."
  {:clj-kondo/lint-as 'clojure.core/let}
  [[name started] & body]
  `(let [~name ~started]
     (try ~@body (finally ((:stop! ~name))))))

(deftest handlers-run-beside-each-other
  ;; Every "wait" handler returns only when "open" was called, so a server
  ;; with fewer threads than waiting calls never gets to it.
  (let [n 40
        gate (promise)
        waiting (java.util.concurrent.CountDownLatch. n)
        srv (server/server {:name "s" :tools [{:name "wait" :handler (fn [_ _] (.countDown waiting) (deref gate 15000 "gave up"))}
                                              {:name "open" :handler (fn [_ _] (deliver gate "opened") "ok")}]})]
    (with-server [s (http/serve! srv nil)]
      (let [calls (mapv (fn [_] (let [p (promise)]
                                  (doto (Thread. (fn [] (deliver p (try (text-of (post (:port s) (call-message "wait")))
                                                                        (catch Exception e (class e))))))
                                    (.setDaemon true) (.start))
                                  p))
                        (range n))]
        (is (.await waiting 10 java.util.concurrent.TimeUnit/SECONDS) "all handlers run at once")
        (is (= "ok" (text-of (post (:port s) (call-message "open")))))
        (is (= (repeat n "opened") (map #(deref % 20000 :timeout) calls)))))))

(defn- half-request [port text]
  (let [socket (java.net.Socket. "127.0.0.1" (int port))]
    (.write (.getOutputStream socket) (.getBytes ^String text "UTF-8"))
    (.flush (.getOutputStream socket))
    socket))

(deftest silent-clients-keep-nobody-waiting
  (let [srv (server/server {:name "s" :tools [{:name "t" :handler (fn [_ _] "ran")}]})]
    (with-server [s (http/serve! srv nil)]
      (let [sockets (mapv (fn [i]
                            (half-request (:port s)
                                          (case (int (mod i 3))
                                            0 ""
                                            1 "POST /mcp HTTP/1.1\r\nHost: x\r\n"
                                            2 "POST /mcp HTTP/1.1\r\nHost: x\r\nContent-Length: 100\r\n\r\n{\"a\"")))
                          (range 60))]
        (try
          (dotimes [_ 5]
            (is (= "ran" (text-of (post (:port s) (call-message "t"))))))
          (finally (run! #(.close ^java.net.Socket %) sockets)))))))

(deftest a-body-over-the-limit-is-refused-with-a-json-rpc-error
  (let [srv (server/server {:name "s" :tools [{:name "t" :handler (fn [_ _] "ran")}]})
        code (fn [r] [(:status r) (get-in (mcp/read-json (:body r)) ["error" "code"]) (contains? (mcp/read-json (:body r)) "id")])
        text (fn [n] (str/join (repeat n "x")))
        chunked (fn [n] (java.io.ByteArrayInputStream. (.getBytes ^String (text n) "UTF-8")))]
    (with-server [s (http/serve! srv {:max-body-bytes 1000})]
      ;; not JSON, so a body that is let through is a parse error
      (doseq [[body expected] [[(text 1000) [400 -32700 false]] [(text 1001) [413 -32600 false]] [(text 1900) [413 -32600 false]]
                               [(chunked 1000) [400 -32700 false]] [(chunked 1001) [413 -32600 false]]]]
        (is (= expected (code (post-text (:port s) body)))))
      (testing "and the server serves on"
        (is (= "ran" (text-of (post (:port s) (call-message "t")))))))
    (testing "the limit is 4 MiB unless it is given"
      (with-server [s (http/serve! srv nil)]
        (is (= [400 -32700 false] (code (post-text (:port s) (text 4194304)))))
        (is (= [413 -32600 false] (code (post-text (:port s) (text 4194305)))))))))

(deftest a-limit-that-is-none-is-refused
  (doseq [bad [0 -1 1.5 "10" nil :none]]
    (let [e (try ((:stop! (http/serve! (server/server {:name "s"}) {:max-body-bytes bad}))) nil (catch Exception e e))]
      (is (= [:tools.agents.mcp.error/invalid-options :max-body-bytes] ((juxt :type :option) (ex-data e))) (pr-str bad)))))

(deftest stop!-ends-the-handlers-and-may-be-called-again
  (let [started (promise)
        ended (promise)
        srv (server/server {:name "s" :tools [{:name "t" :handler (fn [_ _]
                                                                    (deliver started true)
                                                                    (try (Thread/sleep 60000) (deliver ended :slept)
                                                                         (catch InterruptedException _ (deliver ended :interrupted)))
                                                                    "x")}]})
        {:keys [port stop!]} (http/serve! srv)]
    (doto (Thread. (fn [] (try (post port (call-message "t")) (catch Exception _ nil))))
      (.setDaemon true) (.start))
    (is (true? (deref started 10000 false)))
    (stop!)
    (is (= :interrupted (deref ended 10000 :still-running)))
    (is (nil? (stop!)))
    (is (thrown? java.io.IOException (post port (call-message "t"))))))

(deftest stop!-does-its-work-on-an-interrupted-thread
  (let [started (promise)
        ended (promise)
        srv (server/server {:name "s" :tools [{:name "t" :handler (fn [_ _]
                                                                    (deliver started true)
                                                                    (try (Thread/sleep 60000) (deliver ended :slept)
                                                                         (catch InterruptedException _ (deliver ended :interrupted)))
                                                                    "x")}]})
        {:keys [port stop!]} (http/serve! srv)
        done (promise)]
    (doto (Thread. (fn [] (try (post port (call-message "t")) (catch Exception _ nil))))
      (.setDaemon true) (.start))
    (is (true? (deref started 10000 false)))
    (doto (Thread. (fn []
                     (.interrupt (Thread/currentThread))
                     (deliver done [(try (stop!) (catch Throwable e (class e))) (.isInterrupted (Thread/currentThread))])))
      (.setDaemon true) (.start))
    (is (= [nil true] (deref done 10000 :blocked)) "the flag is set again")
    (is (= :interrupted (deref ended 10000 :still-running)))
    (is (nil? (stop!)))
    (is (thrown? java.io.IOException (post port (call-message "t"))))))

(deftest a-header-sent-twice-does-not-pass-for-one
  (let [srv (server/server {:name "s" :tools [{:name "t" :handler (fn [_ _] "ran")
                                               :input-schema {"type" "object" "properties" {"r" {"type" "string" "x-mcp-header" "R"}}}}]})
        message (assoc-in (call-message "t") ["params" "arguments"] {"r" "eu"})]
    (with-server [s (http/serve! srv nil)]
      (is (= 200 (:status (post (:port s) message {"Mcp-Param-R" "eu"}))))
      (doseq [twice [["eu" "us"] ["us" "eu"]]]
        (is (= 400 (:status (post (:port s) message {"Mcp-Param-R" twice}))) (pr-str twice))))))
