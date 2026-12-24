(ns tools.agents.json
  "The one JSON codec shared by every client in this repo (anthropic, openai,
   gemini, mcp). Pure, portable clojure.core: runs unmodified on JVM Clojure
   and Babashka, with no dependency — Babashka bundles a JSON library, JVM
   Clojure does not, and adding one would break the zero-dependency contract.

   It supports exactly what the wire protocols need:
   nil/bool/number/string/keyword/vector/seq/map. Map keys are strings,
   keywords or symbols, passed through VERBATIM (no kebab<->snake
   conversion — callers type wire keys like \"max_tokens\" literally).
   Decoding yields maps with STRING keys, vectors, and numbers that stay
   numbers (integers stay integers).

   `write-json` \\u00XX-escapes EVERY character below 0x20, not only the five
   with short escapes: RFC 8259 §7 forbids raw control characters inside a
   string, and the MCP stdio transport's newline framing depends on an
   encoded message never containing a raw newline.

   STRICT both ways (RFC 8259): what is no JSON is refused and never guessed
   at, and nothing but JSON is written. Arrays and objects may be nested 1,000
   levels deep (`max-depth`), on every thread of both runtimes: neither
   direction recurses, so the size of the stack does not matter. An integer
   that is read may have 4,300 digits (`max-digits`).

   ERROR CONTRACT. Every failure is an ex-info whose message starts with
   `<prefix>/write-json: `, `<prefix>/read-json: ` or `<prefix>/read-jsonl: `
   and whose ex-data carries `:type` — `:encode-type` for encoding,
   `:parse-type` for decoding. Each client namespace documents its own
   prefix and type keywords, so it passes them as `opts`:

       (json/codec {:prefix      \"tools.agents.openai\"
                    :encode-type :tools.agents.openai/json-encode-error
                    :parse-type  :tools.agents.openai/json-parse-error})

   Every public fn takes `opts` as an optional first argument; without it,
   `default-opts` applies."
  (:require [clojure.string :as str]))

(def default-opts
  "Error prefix and ex-data `:type` keywords used when no opts are given."
  {:prefix      "tools.agents.json"
   :encode-type ::encode-error
   :parse-type  ::parse-error})

;; ---------------------------------------------------------------------------
;; Encoding
;; ---------------------------------------------------------------------------

(def max-depth
  "How many arrays and objects may be nested in one another, for reading and
   for writing, on both runtimes. One level more is a typed error."
  1000)

(defn- encode-error! [{:keys [prefix encode-type]} msg]
  (throw (ex-info (str prefix "/write-json: " msg) {:type encode-type})))

(defn- rethrow-unless-overflow!
  "For a catch of VirtualMachineError, which every supported Babashka can name:
   StackOverflowError it knows only from 1.12.216 to 1.12.218 on."
  [^Throwable e]
  (when-not (= "java.lang.StackOverflowError" (.getName (class e)))
    (throw e)))

(defn- unsupported!
  "Names the class and never the value: it may hold a credential."
  [opts v]
  (encode-error! opts (str "unsupported value: " (if (nil? v) "nil" (.getName (class v))))))

(defn json-key->str
  "Coerce a map key (string/keyword/symbol) to its wire string form, verbatim
   — no case conversion. Throws the same typed encode ex-info as the rest of
   `write-json` on anything else."
  ([k] (json-key->str default-opts k))
  ([opts k]
   (cond
     (string? k) k
     (keyword? k) (name k)
     (symbol? k) (name k)
     :else (unsupported! opts k))))

(def ^:private escaped-char
  "Whether a string needs any escape at all: a quote, a backslash, or an
   unwritable-char."
  #"[\"\\\x00-\x1f\x{D800}-\x{DFFF}]")

(def ^:private unwritable-char
  "What is left to escape after the short escapes: the other characters below
   0x20, and a surrogate without its other half, which no encoding of the text
   could carry. Java matches by code point, so a complete pair is no match."
  #"[\x00-\x1f\x{D800}-\x{DFFF}]")

(defn- encode-string [s]
  (if-not (re-find escaped-char s)
    (str "\"" s "\"")
    (str "\""
         (-> s
             (str/replace "\\" "\\\\")   ;; MUST run first — later rules insert backslashes
             (str/replace "\"" "\\\"")
             (str/replace "\n" "\\n")
             (str/replace "\r" "\\r")
             (str/replace "\t" "\\t")
             (str/replace "\b" "\\b")
             (str/replace "\f" "\\f")
             (str/replace unwritable-char #(format "\\u%04x" (int (first %)))))
         "\"")))

(defn- encode-scalar [opts v]
  (cond
    (string? v)  (encode-string v)
    (int? v)     (str v)
    (nil? v)     "null"
    (true? v)    "true"
    (false? v)   "false"
    (keyword? v) (encode-string (name v))
    (ratio? v)   (unsupported! opts v)
    (float? v)   (if (or (Double/isNaN (double v)) (Double/isInfinite (double v)))
                   (encode-error! opts "unsupported value: a number that is not finite")
                   (str v))
    (number? v)  (str v)
    :else        (unsupported! opts v)))

(defn- check-keys!
  "The keys of an object must differ as text. Strings always do."
  [opts m]
  (let [ks (keys m)]
    (when-not (or (every? string? ks)
                  (= (count m) (count (into #{} (map #(json-key->str opts %)) ks))))
      (encode-error! opts "two keys of one object have the same text, as :a and \"a\" do"))))

(defn- write-value
  "Encode v without recursion. items are what is left of the open container,
   entries when it is an object; sep goes before the next of them, and close
   ends it. stack has the [close items] of the containers around it."
  [opts v]
  (let [out  (StringBuilder.)
        ;; The objects of a list mostly have the same keys.
        seen (java.util.HashMap.)
        text (fn [k] (or (.get seen k)
                         (let [s (str (encode-string (json-key->str opts k)) ":")] (.put seen k s) s)))]
    (loop [close "", items (list v), object? false, sep "", stack ()]
      (if-let [items (seq items)]
        (let [item (first items)
              v    (if object? (val item) item)]
          (.append out ^String sep)
          (when object? (.append out ^String (text (key item))))
          (if (or (map? v) (vector? v) (seq? v))
            (let [inner-object? (map? v)]
              (when (= max-depth (count stack))
                (encode-error! opts (str "nested deeper than " max-depth " levels")))
              (when inner-object? (check-keys! opts v))
              (if (and (vector? v) (not-any? coll? v))
                ;; Nothing to descend into: much quicker on Babashka.
                (do (.append out "[")
                    (.append out ^String (str/join "," (map #(encode-scalar opts %) v)))
                    (.append out "]")
                    (recur close (rest items) object? "," stack))
                (do (.append out (if inner-object? "{" "["))
                    (recur (if inner-object? "}" "]") v inner-object? "" (conj stack [close (rest items) object?])))))
            (do (.append out ^String (encode-scalar opts v))
                (recur close (rest items) object? "," stack))))
        (do (.append out ^String close)
            (if-let [[close items object?] (first stack)]
              (recur close items object? "," (rest stack))
              (str out)))))))

(defn write-json
  "Encode a Clojure value as a JSON string. Map keys may be strings, keywords
   or symbols (encoded via `name`, verbatim, so without a namespace). Keyword
   values are encoded the same way as strings.

   Only valid JSON leaves this function. Refused with the typed encode
   ex-info, which names the class of a value and never the value: a ratio, NaN
   and the infinities, two keys of one map with the same text (:a and \"a\",
   :x/id and :y/id), nesting deeper than `max-depth`, and any type not listed
   in the ns docstring. The output never contains a raw character below 0x20,
   and a surrogate without its other half is written as an escape."
  ([v] (write-json default-opts v))
  ([opts v]
   (try
     (write-value opts v)
     ;; Not from the nesting; a lazy seq of the caller can still overflow.
     (catch VirtualMachineError e
       (rethrow-unless-overflow! e)
       (encode-error! opts "the value is too deeply nested")))))

;; ---------------------------------------------------------------------------
;; Decoding. Every helper takes `fail`, a fn of one message that throws the
;; caller's typed parse ex-info.
;; ---------------------------------------------------------------------------

;; Both patterns start with \G, where the match before ended, or the region of the matcher begins: re-find goes from
;; one to the next and skips nothing. Java methods are called once a string at most: before 1.13 Babashka takes
;; microseconds for each call.

(def ^:private token
  "One token and the white space before it. Groups: 1 the text of a string up
   to its end or its first escape, 2 the closing quote if it came to that;
   3 punctuation; 4 the integer part of a number, 5 the rest of it; 6 a
   literal. The quantifiers are possessive: linear, and without recursion."
  (re-pattern (str "\\G[ \\t\\n\\r]*+(?:"
                   "\"([^\"\\\\\\x00-\\x1f]*+)(\"?+)"
                   "|([\\[\\]{},:])"
                   "|(-?+(?:0|[1-9][0-9]*+))((?:\\.[0-9]++)?+(?:[eE][+-]?+[0-9]++)?+)"
                   "|(true|false|null))")))

(def ^:private escape
  "One escape of a string and the plain text after it. Groups: 1 a short
   escape, 2 four hexadecimal digits, 3 the text, 4 the closing quote."
  (re-pattern (str "\\G\\\\(?:([\"\\\\/bfnrt])|u([0-9a-fA-F]{4}))"
                   "([^\"\\\\\\x00-\\x1f]*+)(\"?+)")))

(def ^:private short-escapes
  {"n" "\n" "\"" "\"" "\\" "\\" "/" "/" "r" "\r" "t" "\t" "b" "\b" "f" "\f"})

(defn- go-to!
  "The next match of m, a matcher on s, starts at i."
  [^java.util.regex.Matcher m ^String s i]
  (.region m (int i) (.length s)))

(defn- unexpected! [fail s i]
  (let [i (loop [i i] (if (contains? #{\space \tab \newline \return} (get s i)) (recur (inc i)) i))]
    (fail (if (< i (count s))
            (str "unexpected character at position " i)
            "unexpected end of input"))))

(defn- parse-escapes
  "The rest of a string whose escape-free beginning is `text` and whose first
   escape stands at i, as [string end]. A surrogate pair needs no special case:
   its two halves decode to two UTF-16 chars whose concatenation IS the
   supplementary code point."
  [fail s text i]
  (let [m (re-matcher escape s)]
    (go-to! m s i)
    (loop [i i, pieces [text]]
      (let [[whole short-escape hex plain quote]
            (or (re-find m)
                (fail (cond
                        (>= i (count s)) "unterminated string"
                        (= \\ (get s i)) (str "invalid escape at position " i)
                        :else            (str "unescaped control character at position " i))))
            end    (+ i (count whole))
            pieces (conj pieces
                         (if short-escape (get short-escapes short-escape) (str (char (Integer/parseInt hex 16))))
                         plain)]
        (if (= "" quote)
          (recur end pieces)
          [(str/join pieces) end])))))

(def max-digits
  "How many digits an integer may have to be read, on both runtimes. Python's
   limit too. A number with a fraction or an exponent has none, and neither has
   a number that is written."
  4300)

(defn- parse-number [fail ^String integer rest-of-it i]
  ;; Before BigInteger, which takes quadratic time; a double takes linear time.
  (when (and (= "" rest-of-it)
             (< max-digits (if (str/starts-with? integer "-") (dec (count integer)) (count integer))))
    (fail (str "an integer of more than " max-digits " digits at position " i)))
  (if (= "" rest-of-it)
    (if (< (count integer) 19)
      (Long/parseLong integer)
      (let [n (BigInteger. integer)]
        (if (< (.bitLength n) 64) (.longValue n) (bigint n))))
    (let [n (Double/parseDouble (str integer rest-of-it))]
      (when (Double/isInfinite n)
        (fail (str "number out of range at position " i)))
      n)))

(defn- parse
  "Decode the one JSON value s holds, without recursion: `acc` is the
   container being filled, nil outside of any; k the key its next value
   belongs to; `stack` the [acc k] of the containers around it. `state` says
   what may come next:
     :value  :item (a value or ])  :key  :member (a key or })
     :colon  :next (a comma or the closing bracket)  :end"
  [fail s]
  (let [m (re-matcher token s)]
    (loop [i 0, state :value, acc nil, k nil, stack ()]
      (if (= :end state)
        (if (re-matches #"[ \t\n\r]*+" (subs s i))
          acc
          (fail (str "text after the value, at position " i)))
        (let [[whole text quote punct integer rest-of-it literal] (or (re-find m) (unexpected! fail s i))
              end    (+ i (count whole))
              value? (or (= :value state) (= :item state))]
          (cond
            ;; a string, number or literal
            (nil? punct)
            (let [[v end] (cond
                            (nil? text)     [(if integer
                                               (parse-number fail integer rest-of-it i)
                                               (case literal "true" true "false" false nil))
                                             end]
                            (not= "" quote) [text end]
                            :else           (let [[_ end :as string] (parse-escapes fail s text end)]
                                              (go-to! m s end)
                                              string))
                  end     (long end)]
              (cond
                value?
                (cond
                  (nil? acc)    (recur end :end v nil stack)
                  (vector? acc) (recur end :next (conj acc v) nil stack)
                  :else         (recur end :next (assoc acc k v) nil stack))

                (and text (or (= :key state) (= :member state)))
                (recur end :colon acc v stack)

                :else (unexpected! fail s i)))

            (and value? (or (= "{" punct) (= "[" punct)))
            (do (when (= max-depth (count stack))
                  (fail (str "nested deeper than " max-depth " levels at position " i)))
                (if (= "{" punct)
                  (recur end :member {} nil (conj stack [acc k]))
                  (recur end :item [] nil (conj stack [acc k]))))

            (and (= "," punct) (= :next state))
            (recur end (if (vector? acc) :value :key) acc nil stack)

            (and (= ":" punct) (= :colon state))
            (recur end :value acc k stack)

            (or (and (= "}" punct) (or (= :member state) (and (= :next state) (map? acc))))
                (and (= "]" punct) (or (= :item state) (and (= :next state) (vector? acc)))))
            (let [[outer k] (first stack)
                  stack     (rest stack)]
              (cond
                (nil? outer)    (recur end :end acc nil stack)
                (vector? outer) (recur end :next (conj outer acc) nil stack)
                :else           (recur end :next (assoc outer k acc) nil stack)))

            :else (unexpected! fail s i)))))))

(defn read-json
  "Decode a JSON string into a Clojure value: objects become maps with STRING
   keys, arrays become vectors, numbers stay numbers (integers stay
   integers; one with a fraction or an exponent is a double).

   Strict RFC 8259: s holds one value and white space, nothing else. Throws a
   typed parse ex-info on anything else, on a number beyond the range of a
   double, on an integer of more than `max-digits` digits, and on nesting
   deeper than `max-depth` — never returns a partial result."
  ([s] (read-json default-opts s))
  ([{:keys [prefix parse-type]} s]
   (let [fail (fn [msg] (throw (ex-info (str prefix "/read-json: " msg) {:type parse-type})))]
     (when-not (string? s)
       (fail (str "not a String: " (if (nil? s) "nil" (.getName (class s))))))
     (try
       (parse fail s)
       (catch VirtualMachineError e
         (rethrow-unless-overflow! e)
         (fail "nested too deeply"))))))

(declare ^:private read-lines)

(defn read-jsonl
  "Decode JSON Lines (one JSON value per line) from a String or a
   java.io.Reader into a LAZY seq of decoded values. Blank (whitespace-only)
   lines are skipped. A malformed line throws, when that element is realized,
   a typed parse ex-info whose message starts with `<prefix>/read-jsonl: line
   N: ` (N is 1-based and counts blank lines) and whose ex-data also carries
   `:line`. A Reader is consumed lazily and is NOT closed here — the caller
   owns it and must realize the seq before closing it."
  ([src] (read-jsonl default-opts src))
  ([opts src] (read-lines (partial read-json opts) opts src)))

(defn- read-lines
  [read-fn {:keys [prefix parse-type]} src]
  (let [rdr (java.io.BufferedReader.
             (if (string? src) (java.io.StringReader. ^String src) ^java.io.Reader src))]
    (->> (line-seq rdr)
         (map-indexed vector)
         (remove (fn [[_ line]] (str/blank? line)))
         (map (fn [[idx line]]
                (try
                  (read-fn line)
                  (catch Exception e
                    (throw (ex-info (str prefix "/read-jsonl: line " (inc idx) ": " (ex-message e))
                                    {:type parse-type :line (inc idx)}
                                    e)))))))))

(defn codec
  "A codec map for one error contract (see the ns docstring):
   {:read f :write f :read-jsonl f :key->str f}, each fn of one argument."
  ([] (codec default-opts))
  ([opts]
   (let [opts (merge default-opts opts)]
     {:read       (partial read-json opts)
      :write      (partial write-json opts)
      :read-jsonl (partial read-jsonl opts)
      :key->str   (partial json-key->str opts)})))

;; ---------------------------------------------------------------------------
;; Caller-supplied codecs (a client's :json option)
;; ---------------------------------------------------------------------------

(defn codec-map?
  "True when x can serve as a client's `:json` option: a map whose :read and
   :write are fns (:read String -> value, :write value -> String)."
  [x]
  (boolean (and (map? x)
                (let [ok? (fn [f] (or (fn? f) (var? f)))]
                  (and (ok? (:read x)) (ok? (:write x)))))))

(defn- wrap-errors [f prefix fn-name type]
  (fn [x]
    (try
      (f x)
      (catch VirtualMachineError e
        (rethrow-unless-overflow! e)
        (throw (ex-info (str prefix "/" fn-name ": nested too deeply for this codec") {:type type})))
      (catch Exception e
        (if (= type (:type (ex-data e)))
          (throw e)
          (throw (ex-info (str prefix "/" fn-name ": " (or (ex-message e) (.getName (class e))))
                          {:type type}
                          e)))))))

(defn wrap-codec
  "Bind a caller-supplied codec {:read (fn [s]) :write (fn [v])} to one error
   contract (opts as for `codec`), returning a full codec map. Any exception,
   and any stack overflow, of the caller's fns becomes this contract's typed
   ex-info (message `<prefix>/read-json: ` / `<prefix>/write-json: `, an
   exception as cause);
   one already carrying the contract's :type passes through. :read-jsonl is
   derived from :read with `read-jsonl`'s laziness, blank-line and `:line`
   rules. :key->str stays the built-in coercion. Wrapping twice is harmless."
  [user-codec opts]
  (let [{:keys [prefix encode-type parse-type] :as opts} (merge default-opts opts)
        rd (wrap-errors (:read user-codec) prefix "read-json" parse-type)]
    {:read       rd
     :write      (wrap-errors (:write user-codec) prefix "write-json" encode-type)
     :read-jsonl (partial read-lines rd opts)
     :key->str   (partial json-key->str opts)}))
