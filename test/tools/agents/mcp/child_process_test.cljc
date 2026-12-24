(ns tools.agents.mcp.child-process-test
  "Servers in a process of their own, over real pipes and a real socket: what
   the hostile server survives, and that each example starts, serves and ends."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.client :as client]
            [tools.agents.mcp.hostile :as hostile]
            [tools.agents.mcp.http :as http]
            [tools.agents.mcp.stdio :as stdio]
            [tools.agents.mcp.survival-test :as survival]))

(defn- command
  "Starts -main of a namespace on this runtime (see stdio-test/child-command)."
  [main & args]
  (into #?(:bb ["bb" "-cp" "src:test:." "-m" main]
           :clj [(str (System/getProperty "java.home") "/bin/java") "-cp" (System/getProperty "java.class.path") "clojure.main" "-m" main])
        args))

(defn- in-thread
  "A promise of what f returns or throws, run on a thread of its own."
  [f]
  (let [p (promise)]
    (doto (Thread. (fn [] (deliver p (try (f) (catch Throwable t t))))) (.setDaemon true) (.start))
    p))

(def ^:private patience "How long a child may take for anything." 60000)

(defn- with-process
  "(f process stderr), stderr a promise of all of it. The process does not
   outlive the call."
  [command f]
  (let [^Process p (.start (ProcessBuilder. ^java.util.List command))]
    (try (f p (in-thread #(slurp (.getErrorStream p))))
         (finally (.destroyForcibly p)))))

(defn- exit-code [^Process p]
  (when (.waitFor p (long patience) java.util.concurrent.TimeUnit/MILLISECONDS) (.exitValue p)))

(defn- converse
  "What a child writes when it is given these bytes and then the end of its
   input: {:out :err :exit}."
  [command chunks]
  (with-process command
    (fn [^Process p err]
      (let [out (in-thread #(slurp (.getInputStream p)))]
        (with-open [in (.getOutputStream p)]
          (doseq [c chunks] (.write in (if (string? c) (.getBytes ^String c "UTF-8") ^bytes c))))
        {:out (deref out patience nil) :err (deref err patience nil) :exit (exit-code p)}))))

;; ---------------------------------------------------------------------------
;; Hostile lines (MCP-49, 51, 52, 54)
;; ---------------------------------------------------------------------------

(def ^:private parse-error [-32700 :none])

(def ^:private lines
  "[bytes [error-code or :result, id]] in the order they are sent."
  (concat
   (for [[line code id] survival/misshapen] [(str line "\n") [code id]])
   [["{not json\n" parse-error]
    ["{\"jsonrpc\":\"2.0\",\"id\":1\n" parse-error]
    [(str (str/join (repeat 20000 "[")) (str/join (repeat 20000 "]")) "\n") parse-error]
    [(byte-array [123 -1 -2 125 10]) parse-error]
    ["\n  \n\r\n" nil]
    [(str (mcp/write-json (hostile/request "crlf" "tools/call" {"name" "echo"})) "\r\n") [:result "crlf"]]]
   (for [tool ["assert" "recurse" "boom" "nilmsg" "npe" "print" "log-date"]]
     [(str (mcp/write-json (hostile/request tool "tools/call" {"name" tool})) "\n") [:result tool]])
   (for [tool ["date" "set" "ratio" "fn"]]
     [(str (mcp/write-json (hostile/request tool "tools/call" {"name" tool})) "\n") [-32603 tool]])
   [[(str (mcp/write-json (mcp/notification "notifications/x" {"_meta" 5})) "\n") nil]]
   (for [id ["s1" "s2"]]
     [(str (mcp/write-json (hostile/request id "subscriptions/listen" {"notifications" {}})) "\n") [:notification id]])
   ;; the last line has no line end
   [[(mcp/write-json (hostile/request "last" "tools/call" {"name" "echo"})) [:result "last"]]]))

(defn- summary [m]
  (cond
    (contains? m "error")  [(get-in m ["error" "code"]) (get m "id" :none)]
    (contains? m "method") [:notification (get-in m ["params" "_meta" mcp/meta-subscription-id])]
    :else                  [:result (get m "id")]))

(deftest hostile-lines-end-no-server
  (doseq [mode ["plain" "legacy"]]
    (testing mode
      (let [{:keys [out err exit]} (converse (command "tools.agents.mcp.hostile" mode) (map first lines))
            replies (map (comp summary mcp/read-json) (str/split-lines out))
            [answers closing] (split-at (count (keep second lines)) replies)]
        (is (= (keep second lines) answers))
        (is (= #{[:result "s1"] [:result "s2"]} (set closing)))
        (is (= 2 (count closing)) "each open stream is closed once")
        (is (= 0 exit))
        (is (= 1 (count (re-seq #"on-stop" err))))
        (is (str/includes? err "debug!") "what a handler prints is on stderr")
        (is (not (str/includes? out hostile/marker)))))))

(deftest no-input-is-an-end-too
  (let [{:keys [out err exit]} (converse (command "tools.agents.mcp.hostile") [])]
    (is (= ["" 0] [out exit]))
    (is (= 1 (count (re-seq #"on-stop" err))))))

(deftest a-server-ends-when-nobody-reads-its-answers
  ;; stdin stays open: only the failing write tells the server
  (with-process (command "tools.agents.mcp.hostile")
    (fn [^Process p err]
      (.close (.getInputStream p))
      (let [in (.getOutputStream p)
            line (.getBytes (str (mcp/write-json (hostile/request 1 "tools/call" {"name" "echo"})) "\n") "UTF-8")]
        ;; more than one, since the first may still fit in a buffer; the pipe
        ;; breaks here as soon as the server is gone
        (try (dotimes [_ 20] (.write in line) (.flush in)) (catch java.io.IOException _ nil))
        (is (= 0 (exit-code p)))
        (is (= 1 (count (re-seq #"on-stop" (deref err patience "")))))))))

;; ---------------------------------------------------------------------------
;; Text through real pipes, and one client for many threads (MCP-53, 94)
;; ---------------------------------------------------------------------------

(defn- with-server
  "(f client process) with a client of a child process, which is ended."
  [command f]
  (let [t (stdio/connect! command {:close-timeout-ms 20000})]
    (try (f (client/client {:name "child-process-test" :send! (:send! t)}) t)
         (finally ((:close! t))))))

(defn- echo [c text] (mcp/output-text (client/call-tool! c "echo" {"m" text})))

(defn- answers-of-many-threads
  "Every thread calls echo with its own texts through one client. The texts
   that did not come back, and how many request ids were used."
  [send! threads calls]
  (let [ids (atom [])
        c (client/client {:name "t" :send! (fn [m] (swap! ids conj (get m "id")) (send! m))})
        results (mapv (fn [t] (in-thread #(vec (for [i (range calls) :let [text (str t "-" i)]] [text (echo c text)])))) (range threads))]
    [(vec (remove (fn [r] (and (vector? r) (= calls (count r)) (every? #(apply = %) r)))
                  (map #(deref % patience :late) results)))
     (count (distinct @ids))]))

(deftest text-and-threads-over-real-pipes
  (with-server (command "tools.agents.mcp.hostile")
    (fn [c t]
      (doseq [text ["" "a\nb\r\nc" (str/join (map char (range 0 32))) (str (char 0x7f) (char 0x85) (char 0x2028) (char 0x2029))
                    (str "é" (char 0xd83d) (char 0xde00) "日本") "\"\\/" (str/join (repeat 5000000 "x"))]]
        (is (= text (echo c text)) (subs text 0 (min 20 (count text)))))
      (testing "a lone surrogate, which UTF-8 cannot carry, does not break the line"
        (is (= 3 (count (echo c (str "a" (char 0xd83d) "b"))))))
      (testing "20 threads"
        (is (= [[] 200] (answers-of-many-threads (:send! t) 20 10)))))))

(deftest threads-over-http
  (let [{:keys [port stop!]} (http/serve! (hostile/hostile-server))]
    (try
      (is (= [[] 200] (answers-of-many-threads (:send! (http/connect! (str "http://127.0.0.1:" port "/mcp"))) 20 10)))
      (finally (stop!)))))

;; ---------------------------------------------------------------------------
;; The examples (MCP-114)
;; ---------------------------------------------------------------------------

(deftest small-examples-start-and-end
  (doseq [[main tools] {"examples.mcp.weather" ["get_alerts" "get_forecast"] "examples.mcp.search" ["search"]}]
    (testing main
      (with-server (command main)
        (fn [c t]
          (is (= ["2026-07-28"] (get (client/discover! c) "supportedVersions")))
          (is (= tools (mapv #(get % "name") (client/list-all-tools! c))))
          (is (= 0 ((:close! t)))))))))

(deftest everything-tells-a-listener-over-stdio
  (let [notes (atom []) seen (promise) open (promise)
        t (stdio/connect! (command "examples.mcp.everything")
                          {:close-timeout-ms 20000
                           :on-notification (fn [n]
                                              (swap! notes conj (get n "method"))
                                              (deliver open true)
                                              (when (= "notifications/resources/updated" (get n "method"))
                                                (deliver seen (get-in n ["params" "uri"]))))})
        c (client/client {:name "t" :send! (:send! t)})]
    (try
      (let [link (client/call-tool! c "register-resource" {"name" "n" "text" "hello"})
            uri (some #(get % "uri") (get link "content"))
            handle (last (str/split uri #"/"))
            listening (in-thread #((:send! t) (client/listen! c {"resourceSubscriptions" [uri]})))]
        (is (= "hello" (get-in (client/read-resource! c uri) ["contents" 0 "text"])))
        (is (true? (deref open patience false)))
        (client/call-tool! c "touch-resource" {"handle" handle})
        (is (= uri (deref seen patience :late)))
        (is (= 0 ((:close! t))))
        (is (nil? (deref listening patience :late)))
        (is (= ["notifications/subscriptions/acknowledged" "notifications/resources/updated"] @notes)))
      (finally ((:close! t))))))

(deftest everything-serves-http-until-its-input-ends
  ;; its stderr, where it says the port, goes to the pipe read here
  (with-process (into ["sh" "-c" "exec \"$@\" 2>&1" "sh"] (command "examples.mcp.everything" "--http"))
    (fn [^Process p _]
      (let [out (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream p) "UTF-8"))
            url (re-find #"http://\S+" (str (deref (in-thread #(.readLine out)) patience nil)))
            c (client/client {:name "t" :send! (:send! (http/connect! url))})]
        (is (= "Echo: hi" (mcp/output-text (client/call-tool! c "echo" {"message" "hi"}))))
        (is (= 107 (count (client/list-all-resources! c))))
        (.close (.getOutputStream p))
        (is (= 0 (exit-code p)))
        (is (= :tools.agents.mcp.error/transport
               (try (client/discover! c) (catch Exception e (:type (ex-data e))))))))))
