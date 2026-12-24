(ns tools.agents.simulation
  "Random cases against a model: the driver of every simulation and property
   test but tools.agents.mcp.simulation.

   A simulation is {:gen (fn [java.util.Random]) -> case, plain data
                    :check (fn [case]) -> nil or {:class k :detail x}
                    :smaller (fn [case]) -> simpler cases to try, optional
                    :reaches what cover! has to count at least once, optional,
                     so that a generator that no longer gets there is noticed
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

(defn random
  "The Random that makes the case of seed. It has drawn a few numbers already:
   the first ones of seeds next to each other are nearly the same, so a pick
   made with them would always take the same few elements."
  ^java.util.Random [seed]
  (let [r (java.util.Random. seed)] (dotimes [_ 4] (.nextInt r)) r))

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

(defn shuffled "xs in a random order." [^java.util.Random r xs]
  (vec (doto (java.util.ArrayList. ^java.util.Collection xs) (java.util.Collections/shuffle r))))

(def ^:private pieces
  (into ["a" "B" "0" "_" " " "  " "\t" "\n" "\r\n" "\"" "'" "\\" "%" "%41" "&" "=" "+" "/" "?" "#" "[" "]" "{" ";" ":" "," "." ".." "--"]
        (map #(apply str (map char %)) [[0xe9] [0xd83c 0xdf89] [0x2028] [0x85] [0]])))

(defn text "Up to n pieces of what formats stumble over, no lone surrogate." [r n]
  (apply str (many r 0 n #(pick r pieces))))

(defn json "A decoded JSON value with containers in at most depth levels." [^java.util.Random r depth]
  (case (weighted r [[2 :text] [1 :key] [2 :integer] [1 :double] [2 :word] [(if (pos? depth) 3 0) :array] [(if (pos? depth) 3 0) :object]])
    :text    (text r 4)
    :key     (pick r ["text" "a" "function"])
    :integer (pick r [0 1 -1 7 Long/MAX_VALUE 123456789012345678901234567890N])
    :double  (.nextDouble r)
    :word    (pick r [nil true false])
    :array   (many r 0 3 #(json r (dec depth)))
    :object  (into {} (many r 0 3 #(vector (pick r ["text" "type" "content" "index" "a" (text r 2)]) (json r (dec depth)))))))

(defn damage "v with the value at one random place replaced by any JSON." [r v]
  (let [ks (when (coll? v) (vec (if (map? v) (keys v) (range (count v)))))]
    (if (or (empty? ks) (one-in? r 6))
      (json r 2)
      (let [k (pick r ks)] (assoc v k (damage r (get v k)))))))

(defn smaller "Simpler data than v: something left out, at any depth." [v]
  (cond (map? v)    (concat (map #(dissoc v %) (keys v)) (for [[k x] v y (smaller x)] (assoc v k y)))
        (vector? v) (concat (drop-each v) (for [i (range (count v)) y (smaller (v i))] (assoc v i y)))
        (string? v) (map #(str (subs v 0 %) (subs v (inc %))) (range (count v)))))

(defn smaller-parts "The map c with one of its values made simpler, for a case whose keys all have to stay." [c]
  (for [[k x] c y (smaller x)] (assoc c k y)))

(def ^:private covered (atom {}))
(defn cover! "Counts what a case covered." [k] (swap! covered update k (fnil inc 0)) nil)

(defn- run-check [check c]
  (try (check c) (catch Throwable e {:class [:threw (class e)] :detail (str e)})))

(defn- shrink [{:keys [check smaller]} c cls]
  (let [end (+ (System/currentTimeMillis) 20000)]
    (loop [c c]
      (if-let [c2 (first (filter #(and (< (System/currentTimeMillis) end) (= cls (:class (run-check check %)))) ((or smaller (constantly nil)) c)))]
        (recur c2)
        c))))

(defn- in-short [x] (let [s (pr-str x)] (subs s 0 (min 1500 (count s)))))

(defn check!
  "Runs a simulation as a clojure.test assertion, and one more for :reaches."
  [label {:keys [gen check n reaches] :as sim}]
  (reset! covered {})
  (let [n        (* n factor)
        t0       (System/currentTimeMillis)
        failures (reduce (fn [acc i]
                           (let [seed (+ first-seed i)
                                 c    (gen (random seed))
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
    (when (and reaches (empty? failures))
      (is (= [] (remove @covered reaches)) (str label " never reached these")))
    (is (empty? failures)
        (apply str label ": "
               (for [[cls {:keys [count seed case detail]}] failures
                     :let [small (shrink sim case cls)
                           again (run-check check small)]]
                 (str cls ", " count " cases, first SIM_SEED=" seed
                      "\n  case   " (in-short small)
                      "\n  detail " (in-short (if again (:detail again) detail))
                      (when-not again " (the first time; it did not fail again)") "\n"))))))
