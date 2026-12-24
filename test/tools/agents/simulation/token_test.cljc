(ns tools.agents.simulation.token-test
  "tools.agents.token/token-cache against a model of its docstring."
  (:require [clojure.test :refer [deftest]]
            [tools.agents.simulation :as sim :refer [pick weighted many drop-each cover!]]
            [tools.agents.token :as token]))

(defn- fewer-ops [c] (map #(assoc c :ops %) (drop-each (:ops c))))

;; ---------------------------------------------------------------------------
;; One caller and a clock that goes both ways
;; ---------------------------------------------------------------------------

(defn- clock-case [r]
  {:skew (pick r [0 50 60000 nil])
   :ops  (many r 1 25
               #(weighted r [[8 [:token]]
                             [6 [:clock (pick r [1 10 49 50 51 100 1000 60000 3600000])]]
                             [2 [:clock (- (pick r [1 50 1000 3600000]))]]
                             [2 [:invalidate (pick r [:any :current :stale])]]
                             [6 [:next {:life (pick r [nil nil 0 -5 1 100 1000 120000 200000]) :takes (pick r [0 0 10 500])}]]
                             [2 [:next (pick r [:throws nil {:token ""} {:token "x" :expires-at 1.5} {}])]]]))})

(defn- fresh?
  "The rule: a token is served until its end minus the skew, which is at most
   half its lifetime, and never when the clock is behind the time of the fetch."
  [{:keys [token end at]} now skew]
  (and token
       (or (nil? end)
           (and (>= now at) (< now (- end (min skew (quot (max 0 (- end at)) 2))))))))

(defn- check-clock [{:keys [skew ops]}]
  (let [now    (atom 1000000000)
        n      (atom 0)
        script (atom {:life 1000 :takes 0})
        fetch! (fn []
                 (let [i (swap! n inc) {:keys [life takes] :as s} @script at @now]
                   (cond (= s :throws) (throw (ex-info "boom" {:n i}))
                         takes         (do (swap! now + takes) {:token (str "t" i) :expires-at (when life (+ at life))})
                         :else         s)))
        cache  (token/token-cache (cond-> {:fetch! fetch! :now-ms #(deref now)} skew (assoc :refresh-skew-ms skew)))]
    (loop [[[op x] & more] ops held nil fetches 0]
      (case op
        nil         nil
        :clock      (do (swap! now + x) (recur more held fetches))
        :next       (do (reset! script x) (recur more held fetches))
        :invalidate (do (token/invalidate! cache (case x :any nil :current (:token held "none") :stale "old"))
                        (recur more (when (= x :stale) held) fetches))
        :token
        (let [asked  @now
              s      @script
              fresh  (fresh? held asked (or skew 60000))
              total  (if fresh fetches (inc fetches))
              actual (try [:ok (token/token! cache)] (catch Exception e [:ex (or (:n (ex-data e)) (:type (ex-data e)))]))
              model  (cond fresh         [:ok (:token held)]
                           (:takes s)    [:ok (str "t" total)]
                           (= s :throws) [:ex total]
                           :else         [:ex ::token/invalid-fetch-result])]
          (cover! (cond fresh :served (:takes s) :fetched :else :fetch-failed))
          (if (not= [model total] [actual @n])
            {:class [:token (first model) (first actual)] :detail {:model [model total] :actual [actual @n]}}
            (recur more
                   (cond fresh held
                         (:takes s) {:token (second model) :end (when (:life s) (+ asked (:life s))) :at @now}
                         :else held)
                   total)))))))

(deftest one-caller-and-a-clock-that-goes-both-ways
  (sim/check! "token, clock" {:gen clock-case :check check-clock :smaller fewer-ops :n 2000}))

;; ---------------------------------------------------------------------------
;; Real threads. fetch! waits for the driver, and after every step the cache
;; has to settle into the one state the model allows.
;; ---------------------------------------------------------------------------

(defn- threads-case [r]
  {:ops (many r 2 14 #(weighted r [[8 [:call]] [3 [:finish :ok]] [2 [:finish :fail]] [1 [:finish :malformed]] [1 [:finish :error]]
                                   [2 [:interrupt-waiter]] [3 [:interrupt-fetcher]] [2 [:invalidate]]]))})

(defn- settles? "Whether ok? turns true. The bound only matters for a failure." [ok?]
  (let [end (+ (System/currentTimeMillis) 10000)]
    (loop [] (cond (ok?) true (> (System/currentTimeMillis) end) false :else (do (Thread/sleep 1) (recur))))))

(defn- step
  "The model: what op does in a state of {:pending ids of callers without a
   result, :fetcher the one of them in fetch!, :cached token}. Returns [act
   results-of-callers state], or nil when op has nothing to act on."
  [[op x] {:keys [pending fetcher cached] :as state} {:keys [id fetches start! finish! interrupt! invalidate!]}]
  (let [waiter (first (sort (disj pending fetcher)))
        alone  (fn [caller] [#(interrupt! caller) {caller [:ex :interrupted]} (update state :pending disj caller)])]
    (case op
      :call              (if cached
                           [#(start! id) {id [:ok cached]} state]
                           [#(start! id) {} (update state :pending conj id)])
      :finish            (when fetcher
                           (let [result (case x
                                          :ok        [:ok (str "t" fetches)]
                                          :fail      [:ex fetches]
                                          :malformed [:ex ::token/invalid-fetch-result]
                                          :error     [:ex :error])]
                             [#(finish! x) (zipmap pending (repeat result)) {:pending #{} :cached (when (= x :ok) (second result))}]))
      :interrupt-waiter  (when waiter (alone waiter))
      :interrupt-fetcher (when fetcher (alone fetcher))
      :invalidate        [invalidate! {} (assoc state :cached nil)])))

(def ^:private blocker
  "What a thread is parked on, as a function, or nil: Babashka has getBlocker only from 1.13.219."
  (try (let [f (eval '(fn [^Thread t] (java.util.concurrent.locks.LockSupport/getBlocker t)))]
         (f (Thread/currentThread))
         f)
       (catch Exception _ nil)))

(defn- check-threads [{:keys [ops]}]
  (let [gate     (java.util.concurrent.LinkedBlockingQueue.)
        me       (ThreadLocal.)
        fetching (atom [])
        fetches  (atom 0)
        overlap  (atom 0)
        results  (atom {})
        threads  (atom {})
        fetch!   (fn []
                   (let [caller (.get me) i (swap! fetches inc)]
                     (swap! overlap max (count (swap! fetching conj caller)))
                     (try
                       (case (.take gate)
                         :ok        {:token (str "t" i)}
                         :fail      (throw (ex-info "boom" {:n i}))
                         :malformed {}
                         :error     (throw (AssertionError. "boom")))
                       (finally (swap! fetching #(vec (remove #{caller} %)))))))
        cache    (token/token-cache {:fetch! fetch!})
        outcome  #(try [:ok (token/token! cache)]
                       (catch Throwable e
                         [:ex (cond (instance? InterruptedException e) :interrupted
                                    (instance? AssertionError e)       :error
                                    :else                              (or (:n (ex-data e)) (:type (ex-data e))))]))
        start!   (fn [id]
                   (let [t (Thread. (fn [] (.set me id) (let [o (outcome)] (swap! results assoc id o))))]
                     (.setDaemon t true)
                     (swap! threads assoc id t)
                     (.start t)))
        waiting? #(contains? #{"WAITING" "TIMED_WAITING"} (str (.getState ^Thread (@threads %))))
        ;; What the callers behind the fetching one are parked on: the promise of the fetch they joined.
        joined   (fn [pending] (set (map #(blocker (@threads %)) (disj pending (first @fetching)))))]
    (try
      (loop [[op & more] ops state {:pending #{} :cached nil} id 0]
        (when op
          (let [state (assoc state :fetcher (first @fetching))
                [act done {:keys [pending] :as state2}]
                (step op state {:id id :fetches @fetches :start! start! :finish! #(.put gate %)
                                :interrupt! #(.interrupt ^Thread (@threads %)) :invalidate! #(token/invalidate! cache)})
                ;; The interrupted fetch. Until a waiter has left it, it is no waiter of the next one.
                left (if (and blocker (= op [:interrupt-fetcher])) (joined (:pending state)) #{})]
            (cond
              (nil? act) (recur more state id)
              ;; Whether the second waiter has left the interrupted fetch cannot be seen without blocker.
              (and (nil? blocker) (= op [:interrupt-fetcher]) (> (count (:pending state)) 2)) (recur more state id)
              (do (cover! (if (and (= op [:interrupt-fetcher]) (next (:pending state))) :interrupt-fetcher-with-waiters op))
                  (act)
                  (settles? #(and (= done (select-keys @results (keys done)))
                                  (= (min 1 (count pending)) (count @fetching))
                                  (every? waiting? pending)
                                  (or (nil? blocker) (let [fetches (joined pending)] (and (<= (count fetches) 1) (not-any? left fetches) (not (contains? fetches nil)))))
                                  (not-any? @results pending))))
              (recur more state2 (inc id))
              :else {:class  (first op)
                     :detail {:expected done :pending pending :results @results :fetching @fetching}}))))
      (finally
        (run! (fn [^Thread t] (.interrupt t)) (vals @threads))
        (when (> @overlap 1) (throw (ex-info "two fetches at once" {})))))))

(deftest many-threads-interruptions-and-failures
  (sim/check! "token, threads" {:gen threads-case :check check-threads :smaller fewer-ops :n 150}))
