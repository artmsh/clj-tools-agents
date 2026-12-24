(ns tools.agents.mcp.stdio-dispatch-test
  "The order in which stdio/connect! handles notifications and returns
   answers, whatever thread does it and whatever a handler does. The server is
   `cat`: a message of the client carries what the server says to it."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.stdio :as stdio]))

(def ^:private patience 20000)

(defn- echo-server
  "A transport to a server that writes the messages under \"says\" of what it
   is sent, and nothing else."
  [on-notification]
  (stdio/connect! ["cat"] {:on-notification on-notification
                           :json {:read mcp/read-json
                                  :write (fn [m] (str/join "\n" (map mcp/write-json (get m "says"))))}}))

(defn- note [i] (mcp/notification "notifications/x" {"i" i}))
(defn- answer [id] (mcp/result-response id {"id" id}))
(defn- number-of [m] (get-in m ["params" "i"]))

(defn- ask
  "The id in the answer to request id, or what :send! returned instead."
  [t id says]
  (let [r ((:send! t) (assoc (mcp/request id "x/y") "says" says))]
    (if (map? r) (get r "id") r)))

(defn- in-thread
  "[thread promise-of-what-f-returns-or-throws]"
  [f]
  (let [p (promise)
        thread (Thread. (fn [] (deliver p (try (f) (catch Throwable e (or (:type (ex-data e)) (class e)))))))]
    (.setDaemon thread true)
    (.start thread)
    [thread p]))

(defn- result [[_ p]] (deref p patience :blocked))

(defn- with-transport
  "Calls (f t log waiting) and closes t. handle is called as (handle t i) for
   notification i; log gets [:start i] and [:end i] around it. Request :first
   waits on a thread of its own from the beginning; waiting is that thread."
  [handle f]
  (let [log (atom [])
        transport (promise)
        ready (promise)
        t (echo-server (fn [m]
                         (let [i (number-of m)]
                           (if (= 0 i)
                             (deliver ready true)
                             (do (swap! log conj [:start i])
                                 (try (handle @transport i)
                                      (finally (swap! log conj [:end i]))))))))]
    (deliver transport t)
    (try
      (let [waiting (in-thread #(ask t "first" [(note 0)]))]
        (is (true? (deref ready patience false)))
        (f t log waiting))
      (finally (.destroyForcibly ^Process (:process t)) ((:close! t))))))

(defn- one-after-the-other [& is] (vec (mapcat (fn [i] [[:start i] [:end i]]) is)))

(deftest notifications-are-handled-one-at-a-time-and-before-the-answer-after-them
  ;; Two threads wait. The first notification is held, so a second handler or
  ;; an early answer has all the time it needs to show itself.
  (let [started (promise) release (promise)]
    (with-transport (fn [_ i] (when (= 1 i) (deliver started true) (deref release patience nil)))
      (fn [t log waiting]
        (let [second-request (in-thread #(let [r (ask t 2 [(note 1) (note 2) (answer 2)])] [r @log]))]
          (is (true? (deref started patience false)))
          (is (= :waiting (deref (second second-request) 300 :waiting)))
          (is (= [[:start 1]] @log))
          (deliver release true)
          (is (= [2 (one-after-the-other 1 2)] (result second-request)))
          (is (= :waiting (deref (second waiting) 0 :waiting))))))))

(deftest a-notification-after-an-answer-does-not-hold-it-up
  (let [started (promise) release (promise)]
    (with-transport (fn [_ _] (deliver started true) (deref release patience nil))
      (fn [t _ _]
        ;; another thread is in the handler of 1 while 3 is asked and answered
        (is (= 2 (ask t 2 [(answer 2) (note 1)])))
        (is (true? (deref started patience false)))
        (let [third (in-thread #(ask t 3 [(answer 3)]))]
          (is (= :waiting (deref (second third) 200 :waiting)) "1 came before the answer to 3")
          (deliver release true)
          (is (= 3 (result third))))))))

;; ---------------------------------------------------------------------------
;; Handlers that use the transport
;; ---------------------------------------------------------------------------

(deftest a-handler-may-send-a-request-of-its-own
  (doseq [[label nested] {"on its thread" (fn [f] (f)) "on a future it waits for" (fn [f] @(future (f)))}]
    (testing label
      (let [answers (atom [])]
        (with-transport (fn [t i] (when (= 1 i)
                                    (swap! answers conj (nested #(ask t "nested" [(note 3) (answer "nested")])))))
          (fn [t log _]
            (is (= 2 (result (in-thread #(ask t 2 [(note 1) (note 2) (answer 2)])))))
            (is (= ["nested"] @answers))
            (is (= (one-after-the-other 1 2) (vec (take 4 @log))) "the next one waits until the handler is done")
            (is (= 4 (result (in-thread #(ask t 4 [(answer 4)])))))
            (is (= (one-after-the-other 1 2 3) @log))))))))

(deftest every-handler-on-every-thread-may-send-a-request
  (with-transport (fn [t i] (ask t (str "nested" i) [(answer (str "nested" i))]))
    (fn [t log _]
      (let [n 40
            asked (mapv (fn [i] (in-thread #(ask t i [(note i) (answer i)]))) (range 1 (inc n)))]
        (is (= (range 1 (inc n)) (map result asked)))
        (is (= (one-after-the-other) (reduce (fn [open [what i]] (if (= :start what) (conj open i) (vec (remove #{i} open)))) [] @log)))
        (is (every? (fn [[[a i] [b j]]] (and (= [:start :end] [a b]) (= i j))) (partition 2 @log)))
        (is (= n (count (set (map second @log)))))))))

(deftest a-handler-may-ask-behind-more-messages-than-the-reader-keeps
  (let [handled (atom 0)]
    (with-transport (fn [t i] (swap! handled inc) (when (= 1 i) (ask t "nested" (conj (mapv note (range 2 3002)) (answer "nested")))))
      (fn [t _ _]
        (is (= 2 (result (in-thread #(ask t 2 [(note 1) (answer 2)])))))
        (is (= 3 (result (in-thread #(ask t 3 [(answer 3)])))))
        (is (= 3001 @handled))))))

(deftest a-handler-that-throws-ends-one-request-and-no-other
  (with-transport (fn [_ i] (when (= 1 i) (throw (ex-info "mine" {:type ::mine}))))
    (fn [t log waiting]
      (let [second-request (in-thread #(ask t 2 [(note 1) (note 2) (answer 2) (answer "first")]))
            results #{(result second-request) (result waiting)}]
        (is (contains? #{#{::mine "first"} #{::mine 2}} results))
        (is (= (one-after-the-other 1 2) @log))
        (is (= 3 (ask t 3 [(answer 3)])))))))

(deftest a-handler-that-is-interrupted-ends-its-own-request-only
  (let [handler (promise)]
    (with-transport (fn [_ i] (when (= 1 i) (deliver handler (Thread/currentThread)) (deref (promise))))
      (fn [t log waiting]
        (let [second-request (in-thread #(ask t 2 [(note 1) (note 2) (answer 2) (answer "first")]))]
          (.interrupt ^Thread (deref handler patience nil))
          (is (contains? #{#{InterruptedException "first"} #{InterruptedException 2}} #{(result second-request) (result waiting)}))
          (is (= (one-after-the-other 1 2) @log)))))))

(deftest a-handler-may-close-the-transport
  (let [exit (promise)]
    (with-transport (fn [t _] (deliver exit ((:close! t))))
      (fn [t log waiting]
        (let [second-request (in-thread #(ask t 2 [(note 1) (note 2) (answer 2)]))]
          (is (= [nil nil] [(result second-request) (result waiting)]))
          (is (= 0 (deref exit patience :blocked)))
          (is (= (one-after-the-other 1) @log) "nothing is handled after :close!"))))))

(deftest a-handler-may-cancel-any-request
  (doseq [target ["first" 2]]
    (with-transport (fn [t _] ((:send! t) (assoc (mcp/cancelled-notification target) "says" [(answer target)])))
      (fn [t _ waiting]
        (let [second-request (in-thread #(ask t 2 [(note 1)]))
              cancelled (if (= 2 target) second-request waiting)
              other (if (= 2 target) waiting second-request)]
          (is (nil? (result cancelled)) (pr-str target))
          ;; the late answer to the cancelled one is dropped
          (is (= 3 (ask t 3 [(answer (if (= 2 target) "first" 2)) (answer 3)])))
          (is (= (if (= 2 target) "first" 2) (result other))))))))
