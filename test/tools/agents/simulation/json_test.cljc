(ns tools.agents.simulation.json-test
  "tools.agents.json against Python's json module, on random texts and values.

   test/resources/json/verdicts.txt holds texts with Python's verdict, so that
   the suite needs no Python; (write-verdicts! 2000) makes it anew. A long run
   (SIM_FACTOR) also asks python3 about texts and values it makes itself."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [tools.agents.json :as json]
            [tools.agents.simulation :as sim :refer [pick weighted many one-in? drop-each cover!]]))

(def ^:private dir "test/resources/json/")

;; ---------------------------------------------------------------------------
;; The notation of verdicts.py
;; ---------------------------------------------------------------------------

(defn- hex [n width] (let [h (Long/toHexString n)] (str (subs "0000000000000000" 0 (- width (count h))) h)))

(defn- show [s]
  (apply str (map (fn [c] (let [n (int c)] (if (and (<= 0x21 n 0x7d) (not= n 0x22)) c (str "~" (hex n 4))))) s)))

(defn- unshow [s]
  (str/replace s #"~([0-9a-f]{4})" (fn [[_ h]] (java.util.regex.Matcher/quoteReplacement (str (char (Long/parseLong h 16)))))))

(defn- key-text [k] (if (string? k) k (name k)))

(defn- canon [v]
  (cond (or (nil? v) (boolean? v))  (json/write-json v)
        (or (string? v) (ident? v)) (str "\"" (show (key-text v)) "\"")
        (integer? v)                (str v)
        ;; Python reads 12 as an integer and 1.10 as a double.
        (and (decimal? v) (re-matches #"-?[0-9]+" (str v))) (str v)
        ;; By its text, so that a float is the double it is written as.
        (number? v)                 (str "#" (hex (Double/doubleToLongBits (Double/parseDouble (str v))) 16))
        (map? v)                    (str "{" (str/join "," (sort (map (fn [[k x]] (str (canon k) ":" (canon x))) v))) "}")
        :else                       (str "[" (str/join "," (map canon v)) "]")))

(defn- verdict [text]
  (try (str "ok " (canon (json/read-json text)))
       (catch clojure.lang.ExceptionInfo e (if (= ::json/parse-error (:type (ex-data e))) "bad" (str e)))))

;; ---------------------------------------------------------------------------
;; Texts: JSON, mostly spoilt a little
;; ---------------------------------------------------------------------------

(def ^:private backslash (str (char 92)))
(def ^:private high (str (char 0xd83c)))
(def ^:private low (str (char 0xdf89)))

(def ^:private escapes
  (concat (map #(str backslash %) ["\"" backslash "/" "n" "r" "t" "b" "f"])
          (map #(str backslash "u" %) ["0041" "00e9" "D83C" "df89" "d83c" "0000" "2028" "ffff"])
          [(str backslash "ud83c" backslash "udf89")]))

(def ^:private plain
  ["a" "key" " " (str (char 0xe9)) (str high low) (str (char 0x2028)) (str (char 127)) "{" "]" "," ":" "0" (str (char 0xfeff)) high low])

(def ^:private numbers
  ["0" "-0" "7" "-12" "1.5" "-0.0" "1e5" "1E-7" "2.5e+3" "9223372036854775808" "123456789012345678901234567890" "0.1" "5e-324"
   "1.7976931348623157e308" "1e-400" "0e999" "0.30000000000000004" "100000000000000000000000.5"])

(def ^:private junk
  (concat ["-" "--1" "-.5" "1." "01.5" "-01.5" "00.1" "1.e5" "1e" "1e+" "1-2" "+1" ".5" "1e400" "-1e999" "NaN" "Infinity" "-Infinity"
           "010" "0x10" "1_0" "2r1" "1/2" "1N" "1M" "-e"]
          ["\n" "\t" " " "," ":" "]" "}" "[" "{" "\"" "null" "tru" "nullx" "'" "//" "x" "\"a\nb\"" backslash]
          (map #(str (char %)) [0 0xa0 0x661 0xfeff])
          (map #(str backslash %) ["u+123" "u00 1" "u-123" "u12" "x"])))

(defn- string-text [r]
  (str "\"" (apply str (many r 0 4 #(if (one-in? r 3) (pick r escapes) (pick r plain)))) "\""))

(defn- space [r] (weighted r [[8 ""] [1 " "] [1 "\n\t "] [1 "\r\n"]]))

(defn- value-text [r depth]
  (let [inner   #(value-text r (inc depth))
        list    (fn [item] (str/join "," (many r 0 3 item)))
        key-of  #(if (one-in? r 2) (pick r ["\"a\"" "\"b\"" "\"id\""]) (string-text r))
        nesting (if (> depth 5) 0 2)]
    (str (space r)
         (case (weighted r [[2 :string] [2 :number] [2 :word] [nesting :array] [nesting :object]])
           :string (string-text r)
           :number (pick r numbers)
           :word   (pick r ["true" "false" "null"])
           :array  (str "[" (list inner) (space r) "]")
           :object (str "{" (list #(str (space r) (key-of) (space r) ":" (inner))) (space r) "}"))
         (space r))))

(defn- spoil [^java.util.Random r s]
  (let [n (count s) i (.nextInt r (int (inc n))) k (min n (+ i (.nextInt r 4)))]
    (case (.nextInt r 6)
      0 (str (subs s 0 i) (subs s k))
      1 (str (subs s 0 i) (pick r junk) (subs s i))
      2 (str (subs s 0 i) (pick r junk) (subs s k))
      3 (subs s 0 i)
      4 (str s (pick r junk))
      (str (subs s 0 k) (subs s i)))))

(defn- text-case [r]
  (nth (iterate #(spoil r %) (value-text r 0)) (weighted r [[4 0] [5 1] [2 2] [1 3]])))

(defn- shorter-text [s]
  (for [n [(quot (count s) 2) 6 4 2 1] :when (pos? n) i (range (max 0 (- (count s) (dec n))))]
    (str (subs s 0 i) (subs s (+ i n)))))

;; ---------------------------------------------------------------------------
;; Values: what JSON can say, and a few things it cannot
;; ---------------------------------------------------------------------------

(defn- string-value [r]
  (apply str (many r 0 4 #(pick r (into plain ["\n" "\r" "\t" "\b" "\f" "\"" backslash "/" (str (char 0)) (str (char 31))])))))

(defn- value-case [r depth]
  (let [inner #(value-case r (inc depth))]
    (case (weighted r [[2 :string] [2 :number] [1 :word] [1 :double] [1 :bad] [(if (> depth 4) 0 2) :list] [(if (> depth 4) 0 2) :map]])
      :string (string-value r)
      :number (pick r [0 -1 Long/MAX_VALUE Long/MIN_VALUE 12345678901234567890N (biginteger 5) (int 3)
                       0.1 -0.0 1e21 1e-7 5e-324 1.7976931348623157E308 100.0 (float 0.1) 1.10M 1E+3M 12M])
      :word   (pick r [true false nil :kw :ns/kw])
      :double (.nextDouble ^java.util.Random r)
      :bad    (weighted r [[8 "x"] [1 ##NaN] [1 ##Inf] [1 ##-Inf] [1 1/3] [1 \c] [1 #{1}]])
      :list   ((pick r [identity #(apply list %) #(map identity %)]) (many r 0 3 inner))
      :map    (into {} (many r 0 3 #(vector (weighted r [[5 (string-value r)] [2 "a"] [2 :a] [1 :x/a] [1 'a] [1 "id"] [1 :id]]) (inner)))))))

(defn- unwritable? [v]
  (cond (map? v)        (or (not= (count v) (count (distinct (map key-text (keys v))))) (some unwritable? (vals v)))
        (sequential? v) (some unwritable? v)
        (float? v)      (or (Double/isNaN (double v)) (Double/isInfinite (double v)))
        :else           (or (ratio? v) (char? v) (set? v))))

(defn- smaller-value [v]
  (cond (map? v)        (concat (vals v) (map #(dissoc v %) (keys v)) (for [[k x] v y (smaller-value x)] (assoc v k y)))
        (sequential? v) (let [v (vec v)] (concat v (drop-each v) (for [i (range (count v)) y (smaller-value (v i))] (assoc v i y))))
        (string? v)     (map #(str (subs v 0 %) (subs v (inc %))) (range (count v)))))

(defn- check-value
  "ask: the verdict of a reader on a text."
  [ask]
  (fn [v]
    (let [text (try (json/write-json v) (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))
          wire (when (string? text) (String. (.getBytes ^String text "UTF-8") "UTF-8"))]
      (cover! (if (unwritable? v) :refused :written))
      (cond (unwritable? v)                     (when (not= ::json/encode-error text) {:class :accepts :detail text})
            (nil? wire)                         {:class :refuses :detail text}
            (re-find #"[\x00-\x1f]" wire)       {:class :raw-control :detail wire}
            (not= (str "ok " (canon v)) (ask wire)) {:class :value :detail [text (ask wire)]}))))

;; ---------------------------------------------------------------------------

(defn- with-python
  "Calls f with a function that gives Python's verdict on a text."
  [f]
  (let [process (.start (ProcessBuilder. ^java.util.List ["python3" "-I" (str dir "verdicts.py")]))]
    (try
      (with-open [in (io/reader (.getInputStream process)) out (io/writer (.getOutputStream process))]
        (f (fn [text]
             (.write out (str (show text) "\n"))
             (.flush out)
             (second (str/split (.readLine ^java.io.BufferedReader in) #"\t")))))
      (finally (.destroy process)))))

(defn write-verdicts! "Makes verdicts.txt anew from n texts." [n]
  (with-python
    (fn [ask]
      (spit (str dir "verdicts.txt")
            (apply str (for [text (distinct (map #(text-case (java.util.Random. %)) (range n)))]
                         (str (show text) "\t" (ask text) "\n")))))))

(deftest texts-are-read-as-python-reads-them
  (let [lines (str/split-lines (slurp (str dir "verdicts.txt")))]
    (is (< 1000 (count lines)))
    (is (= [] (take 10 (for [line lines
                             :let [[text expected] (str/split line #"\t") actual (verdict (unshow text))]
                             :when (not= expected actual)]
                         {:text text :expected expected :actual actual})))))
  (when sim/long-run?
    (with-python
      (fn [ask]
        (sim/check! "json, texts" {:gen text-case :smaller shorter-text :n 1000
                                   :check (fn [text]
                                            (let [expected (ask text) actual (verdict text)]
                                              (cover! (subs expected 0 2))
                                              (when (not= expected actual) {:class (subs expected 0 2) :detail [expected actual]})))})))))

(deftest values-survive-being-written-and-read
  (let [values {:gen #(value-case % 0) :smaller smaller-value :n 3000}]
    (sim/check! "json, values" (assoc values :check (check-value verdict)))
    (when sim/long-run?
      (with-python (fn [ask] (sim/check! "json, values, read by Python" (assoc values :check (check-value ask) :n 1000)))))))
