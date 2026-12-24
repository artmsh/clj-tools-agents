(ns tools.agents.simulation.data-test
  "Laws of JSON Lines, of a caller's codec and of the schema builders."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest]]
            [tools.agents.json :as json]
            [tools.agents.schema :as schema]
            [tools.agents.simulation :as sim :refer [pick weighted many one-in? cover!]]))

;; ---------------------------------------------------------------------------
;; JSON Lines
;; ---------------------------------------------------------------------------

(defn- lines-case [r]
  {:lines (many r 0 6 #(weighted r [[6 [:value (sim/json r 2)]] [2 [:blank (pick r ["" "  " "\t"])]] [1 [:bad (pick r ["{" "nul" "1 2" "[1,]" "\"a"])]]]))
   :end   (pick r ["\n" "\r\n" "\r"])
   :last? (one-in? r 2)
   :cut   (inc (.nextInt ^java.util.Random r 5))})

(defn- slow-reader "A Reader that hands out at most n characters at a time." [^String s n]
  (java.io.InputStreamReader.
   (java.io.SequenceInputStream.
    (java.util.Collections/enumeration
     (mapv (fn [part] (java.io.ByteArrayInputStream. (byte-array part))) (partition-all n (.getBytes s "UTF-8")))))
   "UTF-8"))

(defn- read-all "[values error-line]: the values before the first bad line." [src]
  (loop [s (json/read-jsonl src) acc []]
    (let [more (try (seq s) (catch clojure.lang.ExceptionInfo e e))]
      (cond (nil? more)                 [acc nil]
            (instance? Exception more)  [acc (select-keys (ex-data more) [:type :line])]
            :else                       (recur (rest more) (conj acc (first more)))))))

(defn- check-lines [{:keys [lines end last? cut]}]
  (let [text  (str (str/join end (map (fn [[kind x]] (if (= :value kind) (json/write-json x) x)) lines)) (when last? end))
        good  (take-while #(not= :bad (first %)) lines)
        want  [(mapv #(json/read-json (json/write-json (second %))) (filter #(= :value (first %)) good))
               (when (< (count good) (count lines)) {:type ::json/parse-error :line (inc (count good))})]
        whole (read-all text)
        slow  (read-all (slow-reader text cut))]
    (cover! [(some? (second want)) (min 3 (count (first want)))])
    (cond (not= want whole) {:class :string :detail [want whole]}
          (not= want slow)  {:class :reader :detail [want slow]})))

(deftest json-lines-are-the-values-line-by-line
  (sim/check! "json, lines" {:gen (sim/mixed lines-case) :check check-lines :smaller (fn [c] (map #(assoc c :lines %) (sim/drop-each (:lines c)))) :n 250}))

;; ---------------------------------------------------------------------------
;; Codecs
;; ---------------------------------------------------------------------------

(def ^:private contract {:prefix "p" :parse-type ::parse :encode-type ::encode})

(def ^:private endings
  {:value    (fn [x] [x])
   :runtime  (fn [_] (throw (RuntimeException. "why")))
   :silent   (fn [_] (throw (NullPointerException.)))
   :info     (fn [_] (throw (ex-info "why" {:type ::other})))
   :parse    (fn [_] (throw (ex-info "own" {:type ::parse})))
   :encode   (fn [_] (throw (ex-info "own" {:type ::encode})))
   :too-deep (fn deeper [x] (inc (deeper x)))})

(defn- outcome [f x]
  (try [:value (f x)]
       (catch clojure.lang.ExceptionInfo e [(:type (ex-data e)) (ex-message e)])))

(defn- check-codec [{:keys [read write x]}]
  (let [codec (json/wrap-codec {:read (endings read) :write (endings write)} contract)
        twice (json/wrap-codec codec contract)]
    (cover! [read write])
    (some (fn [[k ending type label]]
            (let [got  (outcome (k codec) x)
                  want (if (= :value ending) [:value [x]] type)]
              (cond (not= want (if (= :value ending) got (first got)))   {:class k :detail got}
                    (not= got (outcome (k twice) x))                     {:class [:twice k] :detail [got (outcome (k twice) x)]}
                    (and (keyword? (first got)) (not= :value (first got)) (not= "own" (second got)) (not (str/starts-with? (second got) label)))
                    {:class [:message k] :detail got})))
          [[:read read ::parse "p/read-json: "] [:write write ::encode "p/write-json: "]])))

(deftest a-codec-keeps-one-error-contract
  (sim/check! "json, codecs" {:gen (sim/mixed (fn [r] (let [ending #(weighted r [[14 (pick r (vec (keys (dissoc endings :too-deep))))] [1 :too-deep]])]
                                                         {:read (ending) :write (ending) :x (sim/json r 1)})))
                              :check check-codec :n 50}))

;; ---------------------------------------------------------------------------
;; Schemas
;; ---------------------------------------------------------------------------

(defn- thrown-or "What f returns, or the exception it throws." [f] (try (f) (catch Exception e e)))

(defn- schema-case "[form schema]: a builder call as data, and what it has to give." [r depth]
  (let [opts  (when (one-in? r 2) (into {} (many r 0 2 #(vector (pick r ["description" "type" "items" "properties" "required" "enum" "x-a"]) (sim/json r 1)))))
        built (fn [f args own] [(if opts (apply f (conj args opts)) (apply f args)) (merge own opts)])
        kind  (pick r (into [:string :number :integer :boolean :enum] (when (pos? depth) [:array :object])))]
    (case kind
      :string  (built schema/string [] {"type" "string"})
      :number  (built schema/number [] {"type" "number"})
      :integer (built schema/integer [] {"type" "integer"})
      :boolean (built schema/boolean [] {"type" "boolean"})
      :enum    (let [vs (many r 0 3 #(sim/json r 1))] (built schema/enum [(if (one-in? r 2) (seq vs) vs)] {"enum" vs}))
      :array   (let [[got want] (schema-case r (dec depth))] (built schema/array [got] {"type" "array" "items" want}))
      :object  (let [children (into {} (many r 0 3 #(vector (pick r ["a" "b" "c-d"]) (schema-case r (dec depth)))))
                     required (when (one-in? r 2) (vec (keys children)))
                     as-key   #(if (one-in? r 2) (keyword %) %)]
                 (built schema/object [(into {} (map (fn [[k [got _]]] [(as-key k) got])) children) (when required (mapv as-key required))]
                        (cond-> {"type" "object" "properties" (update-vals children second)} required (assoc "required" required)))))))

(deftest a-schema-loses-no-property
  (sim/check! "schema, names"
              {:gen     (sim/mixed (fn [r] (vec (distinct (many r 1 3 #(pick r ["a" :a 'a "b" :b :x/b]))))))
               :check   (fn [names]
                          (let [made (thrown-or #(schema/object (into {} (map-indexed (fn [i n] [n {"title" (str i)}])) names)))
                                want (count (distinct (map name names)))]
                            (cover! (if (= want (count names)) :built :refused))
                            (if (= want (count names))
                              (when (not= want (count (get made "properties"))) {:class :lost :detail made})
                              (when (not= ::schema/duplicate-property (:type (ex-data made))) {:class :taken :detail made}))))
               :smaller sim/drop-each
               :n       100}))

(deftest a-schema-holds-all-it-was-given-and-options-win
  (sim/check! "schema, builders" {:gen   (sim/mixed #(schema-case % 3))
                                  :check (fn [[got want]]
                                           (cover! (get got "type"))
                                           (cond (not= want got) {:class :schema :detail [want got]}
                                                 (not= (json/read-json (json/write-json want)) (json/read-json (json/write-json got))) {:class :json :detail got}))
                                  :n     400}))
