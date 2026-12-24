(ns tools.agents.mcp.stdio-client-test
  "stdio/connect! against children that misbehave. Each child is a few lines
   of sh, which start fast and say exactly what a test needs."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.client :as client]
            [tools.agents.mcp.stdio :as stdio]))

(defn- answer
  "The line a server writes for request id."
  [id] (mcp/write-json (mcp/result-response id {"id" id})))

(defn- say
  "sh that writes lines to stdout."
  [& lines] (str/join "\n" (map #(str "printf '%s\\n' '" % "'") lines)))

(defmacro ^:private with-child
  "Runs body with name bound to the transport of a child. The child is ended
   whatever happens; body has 30 s."
  {:clj-kondo/lint-as 'clojure.core/let}
  [[name transport] & body]
  `(let [~name ~transport
         done# (promise)]
     (doto (Thread. (fn [] (when (= :late (deref done# 30000 :late)) (.destroyForcibly ^Process (:process ~name)))))
       (.setDaemon true) (.start))
     (try ~@body
          (finally
            (deliver done# true)
            (run! #(.destroyForcibly ^java.lang.ProcessHandle %)
                  (iterator-seq (.iterator (.descendants (.toHandle ^Process (:process ~name))))))
            (.destroyForcibly ^Process (:process ~name))))))

(defn- sh
  "A transport to a sh running script."
  [script opts] (stdio/connect! ["sh" "-c" script] opts))

(defn- outcome
  "The value of f, or [:type cause?] of what it throws."
  [f]
  (try (f) (catch Exception e [(or (:type (ex-data e)) (class e)) (some? (ex-cause e))])))

(defn- in-thread
  "A promise of (outcome f), run on a thread of its own."
  [f]
  (let [p (promise)]
    (doto (Thread. (fn [] (deliver p (outcome f)))) (.setDaemon true) (.start))
    p))

(defn- ask [t id] ((:send! t) (mcp/request id "x/y")))

(def ^:private transport-error :tools.agents.mcp.error/transport)
(def ^:private protocol-violation :tools.agents.mcp.error/protocol-violation)

;; ---------------------------------------------------------------------------
;; What the child writes
;; ---------------------------------------------------------------------------

(deftest lines-that-are-no-message-are-skipped
  (with-child [t (sh (str "read l\n" (say "Debugger listening on port 5" "" "   " "5" "[]" "null" "{not json" (answer 1))
                      "\nread l\n" (say (answer 2))) nil)]
    (is (= {"id" 1} (dissoc (get (ask t 1) "result") "resultType")))
    (is (= 2 (get (ask t 2) "id")))))

(deftest an-answer-nobody-asked-for-is-a-violation
  (with-child [t (sh (str "read l\n" (say (answer 77)) "\nread l\n" (say (answer 1) (answer 2)) "\nread l") nil)]
    (is (= [protocol-violation false] (outcome #(ask t 1))))
    (testing "and the next request gets its own answer"
      (is (= 2 (get (ask t 2) "id"))))))

(deftest an-error-without-an-id-answers-the-one-request-that-waits
  (with-child [t (sh (str "read l\n" (say (mcp/write-json (mcp/error-response nil -32700 "Parse error"))) "\nread l") nil)]
    (is (= -32700 (get-in (ask t 1) ["error" "code"])))))

(deftest notifications-arrive-before-the-answer-they-precede
  (let [seen (atom [])
        note (fn [i] (mcp/write-json (mcp/notification "notifications/x" {"i" i})))]
    (with-child [t (sh (str "read l\n" (apply say (concat (map note (range 50)) [(answer 1)])) "\nread l")
                 {:on-notification #(swap! seen conj (get-in % ["params" "i"]))})]
      (ask t 1)
      (is (= (range 50) @seen)))))

(deftest an-on-notification-that-throws-reaches-the-caller-and-no-other-request
  (let [thrown? (atom false)]
    (with-child [t (sh (str "read l\n" (say (mcp/write-json (mcp/notification "notifications/x")) (answer 1)) "\nread l\n" (say (answer 2)) "\nread l")
                 {:on-notification (fn [_] (when (compare-and-set! thrown? false true) (throw (ex-info "mine" {:type ::mine}))))})]
      (is (= [::mine false] (outcome #(ask t 1))))
      (is (= 2 (get (ask t 2) "id"))))))

;; ---------------------------------------------------------------------------
;; stderr
;; ---------------------------------------------------------------------------

(deftest an-on-stderr-that-throws-does-not-stop-the-child
  (let [lines (atom 0)]
    (with-child [t (sh (str "read l\nyes 0123456789012345678901234567890123456789 | head -c 1000000 >&2\n" (say (answer 1)) "\nread l")
                 {:on-stderr (fn [_] (swap! lines inc) (throw (ex-info "x" {})))})]
      (is (= 1 (get (deref (in-thread #(ask t 1)) 15000 {}) "id")))
      (is (< 1000 @lines)))))

;; ---------------------------------------------------------------------------
;; Failures of the transport
;; ---------------------------------------------------------------------------

(deftest a-child-that-is-gone-is-a-transport-error
  (with-child [t (sh "exit 3" nil)]
    (.waitFor ^Process (:process t))
    (is (= transport-error (first (outcome #(ask t 1)))))
    (is (= transport-error (first (outcome #(ask t 2)))))
    (is (= 3 ((:close! t)))))
  (with-child [t (sh "read l" nil)]
    (is (= transport-error (first (outcome #(ask t 1)))))))

(deftest a-command-that-cannot-be-started
  (is (= [transport-error true] (outcome #(stdio/connect! ["/nonexistent/mcp-server"] nil))))
  (doseq [bad [nil [] "sh" [5] ["sh" nil] {}]]
    (is (= [:tools.agents.mcp.error/invalid-options false]
           (outcome #(let [t (stdio/connect! bad nil)] ((:close! t))))) (pr-str bad))))

;; ---------------------------------------------------------------------------
;; cancel! and close!
;; ---------------------------------------------------------------------------

(defn- wait-until [f]
  (loop [n 0] (cond (f) true (= n 1000) false :else (do (Thread/sleep 10) (recur (inc n))))))

(deftest a-cancelled-request-returns-nil-at-once-and-its-late-answer-is-skipped
  ;; The child answers request 1 only after it has read the cancellation and request 2.
  (let [reading (promise)]
    (with-child [t (sh (str "read l\necho reading >&2\nread cancel\nread l\n" (say (answer 1) (answer 2)) "\nread l")
                 {:on-stderr (fn [_] (deliver reading true))})]
      (let [c (client/client {:name "c" :send! (:send! t)})
            pending (in-thread #(ask t 1))]
        (is (true? (deref reading 10000 false)))
        (is (nil? (deref (in-thread #(client/cancel! c 1 "enough")) 5000 :blocked)))
        (is (nil? (deref pending 5000 :blocked)))
        (is (= 2 (get (ask t 2) "id")))))))

(deftest close!-ends-what-waits-and-returns-the-exit-code
  (with-child [t (sh "while read l; do echo reading >&2; done; exit 4" nil)]
    (let [pending (in-thread #(ask t 1))
          closed (in-thread #((:close! t)))]
      (is (= 4 (deref closed 10000 :blocked)))
      (is (contains? #{nil [transport-error false]} (deref pending 5000 :blocked)))
      (testing "again, and a request after it"
        (is (= 4 ((:close! t))))
        (is (= transport-error (first (outcome #(ask t 2)))))))))

(deftest close!-during-a-request-returns-nil-from-it
  (let [reading (promise)]
    (with-child [t (sh "read l; echo reading >&2; read l" {:on-stderr (fn [_] (deliver reading true))})]
      (let [pending (in-thread #(ask t 1))]
        (is (true? (deref reading 10000 false)))
        ((:close! t))
        (is (nil? (deref pending 5000 :blocked)))))))

(deftest close!-ends-a-child-that-does-not-want-to
  (doseq [[label trap] [["ignores the end of its input" ""] ["and SIGTERM as well" "trap '' TERM\n"]]]
    (testing label
      (let [pid (promise)]
        ;; the loop's sleep is a process of its own, which must go too
        (with-child [t (sh (str trap "sleep 300 &\necho $! >&2\nwhile :; do sleep 0.1; done")
                     {:on-stderr (fn [l] (deliver pid (parse-long (str/trim l)))) :close-timeout-ms 200})]
          (let [grandchild (deref pid 10000 nil)]
            (is (integer? (deref (in-thread #((:close! t))) 10000 :blocked)))
            (is (not (.isAlive ^Process (:process t))))
            (is (wait-until #(not (.isPresent (.filter (java.lang.ProcessHandle/of (long grandchild))
                                                       (reify java.util.function.Predicate
                                                         (test [_ handle] (.isAlive ^java.lang.ProcessHandle handle)))))))
                "nothing it started is left")))))))

(deftest an-interrupted-request-throws-and-leaves-the-connection-usable
  (let [reading (promise)
        result (promise)]
    (with-child [t (sh (str "read l\necho reading >&2\nread l\n" (say (answer 1) (answer 2)) "\nread l")
                 {:on-stderr (fn [_] (deliver reading true))})]
      (let [thread (doto (Thread. (fn [] (deliver result (try (ask t 1) (catch InterruptedException _ :interrupted) (catch Throwable e e)))))
                     (.setDaemon true) (.start))]
        (is (true? (deref reading 10000 false)))
        (.interrupt thread)
        (is (= :interrupted (deref result 5000 :blocked)))
        (is (= 2 (get (deref (in-thread #(ask t 2)) 10000 {}) "id")))))))
