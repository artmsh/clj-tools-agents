(ns tools.agents.simulation
  "Random cases against a model: the driver of the tests in
   tools.agents.simulation.*-test.

   A simulation is {:gen (fn [java.util.Random]) -> case, plain data
                    :check (fn [case]) -> nil or {:class k :detail x}
                    :smaller (fn [case]) -> simpler cases to try
                    :n how many cases a run of the suite takes}.
   Case i is made from the seed SIM_SEED + i, so a failure names the seed that
   repeats it. The first failing case of each class is shrunk while its class
   stays the same.

   Two environment variables, for longer runs of one suite (script/check.sh
   passes neither on):
     SIM_SEED    the first seed, 1 when unset
     SIM_FACTOR  multiplies every :n, 1 when unset. When it is set, each
                 simulation also prints what its cases covered
   for example SIM_SEED=1000000 SIM_FACTOR=50 bb test-core"
  (:require [clojure.test :refer [is]]))

(defn- env-long [name] (some-> (System/getenv name) parse-long))
(def first-seed (or (env-long "SIM_SEED") 1))
(def long-run? (some? (env-long "SIM_FACTOR")))
(def factor (or (env-long "SIM_FACTOR") 1))

(defn pick "One of xs." [^java.util.Random r xs] (nth xs (.nextInt r (count xs))))

(defn weighted "One x of [[weight x] ...]." [^java.util.Random r pairs]
  (loop [n (.nextInt r (int (reduce + (map first pairs)))) [[w x] & more] pairs]
    (if (< n w) x (recur (- n w) more))))

(defn many "A vector of lo to hi results of f." [^java.util.Random r lo hi f]
  (vec (repeatedly (+ lo (.nextInt r (int (inc (- hi lo))))) f)))

(defn one-in? "True once in n times." [^java.util.Random r n] (zero? (.nextInt r (int n))))

(defn drop-each "v without some of its elements, large pieces first." [v]
  (concat (when (> (count v) 3)
            (let [half (quot (count v) 2)] [(subvec v 0 half) (subvec v half)]))
          (map #(into (subvec v 0 %) (subvec v (inc %))) (range (count v)))))

(def ^:private covered (atom {}))
(defn cover! "Counts what a case covered." [k] (swap! covered update k (fnil inc 0)) nil)

(defn- run-check [check c]
  (try (check c) (catch Throwable e {:class [:threw (class e)] :detail (str e)})))

(defn- shrink [{:keys [check smaller]} c cls]
  (let [end (+ (System/currentTimeMillis) 20000)]
    (loop [c c]
      (if-let [c2 (first (filter #(and (< (System/currentTimeMillis) end) (= cls (:class (run-check check %)))) (smaller c)))]
        (recur c2)
        c))))

(defn- in-short [x] (let [s (pr-str x)] (subs s 0 (min 1500 (count s)))))

(defn check!
  "Runs a simulation as one clojure.test assertion."
  [label {:keys [gen check n] :as sim}]
  (reset! covered {})
  (let [n        (* n factor)
        t0       (System/currentTimeMillis)
        failures (reduce (fn [acc i]
                           (let [seed (+ first-seed i)
                                 c    (gen (java.util.Random. seed))
                                 {cls :class :keys [detail]} (run-check check c)
                                 acc  (cond (nil? cls) acc
                                            (acc cls)  (update-in acc [cls :count] inc)
                                            :else      (assoc acc cls {:count 1 :seed seed :case c :detail detail}))]
                             ;; A failing case may have waited long: a minute of them is enough.
                             (if (and (seq acc) (> (- (System/currentTimeMillis) t0) 60000)) (reduced acc) acc)))
                         {} (range n))]
    (when long-run?
      (println "simulation" label "seeds" (str first-seed "-" (+ first-seed n -1))
               "ms" (- (System/currentTimeMillis) t0) "failing" (reduce + 0 (map :count (vals failures))))
      (println " " (in-short (into (sorted-map-by #(compare (str %1) (str %2))) @covered))))
    (is (empty? failures)
        (apply str label ": "
               (for [[cls {:keys [count seed case detail]}] failures
                     :let [small (shrink sim case cls)
                           again (run-check check small)]]
                 (str cls ", " count " cases, first SIM_SEED=" seed
                      "\n  case   " (in-short small)
                      "\n  detail " (in-short (if again (:detail again) detail))
                      (when-not again " (the first time; it did not fail again)") "\n"))))))
