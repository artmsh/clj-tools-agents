(ns tools.agents.json-test
  "The shared JSON codec. Pure logic — zero I/O, identical on JVM Clojure and
   Babashka. Run by the core suite (tools.agents.test-runner); each
   client suite keeps one test pinning its own error `:type` keywords and
   message prefixes."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.json :as json]))

(defn- thrown
  "The exception `f` throws, or nil."
  [f]
  (try (f) nil (catch Exception e e)))

;; ---------------------------------------------------------------------------
;; Encoding
;; ---------------------------------------------------------------------------

(deftest write-json-scalars
  (is (= "null" (json/write-json nil)))
  (is (= "true" (json/write-json true)))
  (is (= "false" (json/write-json false)))
  (is (= "42" (json/write-json 42)))
  (is (= "-7" (json/write-json -7)))
  (is (= "1.5" (json/write-json 1.5)))
  (is (= "\"hi\"" (json/write-json "hi")))
  (is (= "\"hi\"" (json/write-json :hi))))

(deftest write-json-collections
  (is (= "[1,2,3]" (json/write-json [1 2 3])))
  (is (= "[1,2,3]" (json/write-json '(1 2 3))))
  (is (= "[1,2,3]" (json/write-json (map inc [0 1 2]))))
  (is (= "{}" (json/write-json {})))
  (is (contains? #{"{\"a\":1,\"b\":2}" "{\"b\":2,\"a\":1}"} (json/write-json {:a 1 "b" 2})))
  (is (= "{\"max_tokens\":10}" (json/write-json {:max_tokens 10})))
  (is (= "{\"maxOutputTokens\":10}" (json/write-json {:maxOutputTokens 10})))
  (is (= "{\"sym\":1}" (json/write-json {'sym 1}))))

(deftest write-json-string-escaping
  (is (= "\"a\\nb\"" (json/write-json "a\nb")))
  (is (= "\"a\\rb\"" (json/write-json "a\rb")))
  (is (= "\"a\\tb\"" (json/write-json "a\tb")))
  (is (= "\"a\\bb\"" (json/write-json "a\bb")))
  (is (= "\"a\\fb\"" (json/write-json "a\fb")))
  (is (= "\"a\\\"b\"" (json/write-json "a\"b")))
  (is (= "\"a\\\\b\"" (json/write-json "a\\b"))))

(deftest write-json-escapes-every-control-character
  ;; RFC 8259 §7: a raw character below 0x20 inside a string is invalid JSON.
  ;; The MCP stdio transport also frames one message per LINE, so no encoded
  ;; message may contain a raw newline.
  (is (= "\"a\\u0000b\"" (json/write-json (str "a" (char 0) "b"))))
  (is (= "\"a\\u0001b\"" (json/write-json (str "a" (char 1) "b"))))
  (is (= "\"a\\u001fb\"" (json/write-json (str "a" (char 31) "b"))))
  (is (= "{\"k\\u0002\":\"\\u000b\"}" (json/write-json {(str "k" (char 2)) (str (char 11))})))
  (testing "no character below 0x20 survives encoding"
    (let [all-c0 (apply str (map char (range 0x20)))
          out    (json/write-json {"s" all-c0 "v" [all-c0]})]
      (is (not-any? #(< (int %) 0x20) out))
      (is (= {"s" all-c0 "v" [all-c0]} (json/read-json out)))))
  (testing "0x20 and above pass through unescaped"
    (is (= "\" ~ä\"" (json/write-json " ~ä")))))

(deftest write-json-rejects-unsupported
  (doseq [bad [(fn []) 2/3 {"max_tokens" 2/3} [#{1}] {1 "numeric key"}]]
    (testing (pr-str bad)
      (let [e (thrown #(json/write-json bad))]
        (is (some? e))
        (is (= ::json/encode-error (:type (ex-data e))))
        (is (str/starts-with? (ex-message e) "tools.agents.json/write-json: unsupported value: "))))))

(deftest write-json-handles-long-strings
  (let [payload (str/join (repeat 50000 "x"))]
    (is (= payload (json/read-json (json/write-json payload))))))

(deftest json-key->str-coerces-verbatim
  (is (= "a" (json/json-key->str :a)))
  (is (= "a" (json/json-key->str "a")))
  (is (= "a_b" (json/json-key->str 'a_b)))
  (is (= "max-tokens" (json/json-key->str :max-tokens)))
  (is (= ::json/encode-error (:type (ex-data (thrown #(json/json-key->str 1)))))))

;; ---------------------------------------------------------------------------
;; Decoding
;; ---------------------------------------------------------------------------

(deftest read-json-scalars
  (is (= nil (json/read-json "null")))
  (is (= true (json/read-json "true")))
  (is (= false (json/read-json "false")))
  (is (= 42 (json/read-json "42")))
  (is (integer? (json/read-json "42")))
  (is (= -7 (json/read-json " -7 ")))
  (is (= 1.5 (json/read-json "1.5")))
  (is (= 100.0 (json/read-json "1e2")))
  (is (= "hi" (json/read-json "\"hi\""))))

(deftest read-json-string-escapes
  (is (= "a\nb" (json/read-json "\"a\\nb\"")))
  (is (= "a\tb" (json/read-json "\"a\\tb\"")))
  (is (= "a\"b" (json/read-json "\"a\\\"b\"")))
  (is (= "a\\b" (json/read-json "\"a\\\\b\"")))
  (is (= "a/b" (json/read-json "\"a\\/b\"")))
  (is (= "é" (json/read-json "\"\\u00e9\"")))
  (is (= "a\nb" (json/read-json "\"a\\u000ab\"")))
  (is (= "ä" (json/read-json "\"ä\""))))

(deftest read-json-decodes-surrogate-pairs
  ;; A code point above the BMP arrives as a surrogate PAIR of escapes; the
  ;; two decoded halves concatenate to the one supplementary character.
  (is (= "🎉" (json/read-json "\"\\ud83c\\udf89\"")))
  (is (= "a🎉b" (json/read-json "\"a\\ud83c\\udf89b\"")))
  (let [s (json/read-json "\"\\ud83c\\udf89\"")]
    (is (= 1 (.codePointCount ^String s 0 (count s))))))

(deftest read-json-collections
  (is (= [1 2 3] (json/read-json "[1,2,3]")))
  (is (vector? (json/read-json "[1,2,3]")))
  (is (= {} (json/read-json "{}")))
  (is (= [] (json/read-json "[ ]")))
  (is (= {"a" 1 "b" [1 2 {"c" true}]} (json/read-json "{\"a\":1,\"b\":[1,2,{\"c\":true}]}")))
  (is (= {"a" 1} (json/read-json " { \"a\" : 1 } "))))

(deftest read-json-object-keys-are-strings
  (let [decoded (json/read-json "{\"model\":\"x\"}")]
    (is (= "x" (get decoded "model")))
    (is (not (contains? decoded :model)))))

(deftest read-json-round-trips
  (doseq [v [nil true false 42 -7 1.5 "hi" "a\nb" "äöü" "日本語" "🎉" []
             [1 "two" nil] {} {"a" 1 "b" [true nil]}
             {"model" "m" "max_tokens" 10 "messages" [{"role" "user" "content" "hi"}]
              "temperature" 1.0 "ok" true "nothing" nil}]]
    (is (= v (json/read-json (json/write-json v))) (pr-str v))))

(deftest read-json-rejects-leading-zero-numbers
  ;; JSON forbids a leading zero followed by more digits; Clojure's reader
  ;; would otherwise misread such a token as OCTAL ("010" -> 8).
  (doseq [bad ["010" "-010" "{\"input_tokens\":010}"]]
    (testing bad
      (is (= ::json/parse-error (:type (ex-data (thrown #(json/read-json bad)))))))))

(deftest read-json-handles-long-strings
  ;; Regression: parse-string used to spread one argument per character
  ;; through `(apply str pieces)`. Both the escape-free fast path and the
  ;; escaped slow path are exercised at length.
  (doseq [n [600 5000 50000]]
    (testing (str "plain, " n " chars")
      (let [text (str/join (repeat n "x"))]
        (is (= text (get (json/read-json (str "{\"t\":" (json/write-json text) "}")) "t")))))
    (testing (str "escaped, " n " chars")
      (let [text (str/join (repeat (quot n 10) "abcdefghi\n"))]
        (is (= text (get (json/read-json (str "{\"t\":" (json/write-json text) "}")) "t")))))))

(deftest read-json-malformed-throws
  (doseq [bad ["" "{" "{bad" "[1,2" "\"unterminated" "\"bad \\q escape\"" "\"\\u00\""
               "not json at all" "{\"a\":}" "{\"a\" 1}" "[1 2]" "tru"]]
    (testing (pr-str bad)
      (let [e (thrown #(json/read-json bad))]
        (is (some? e))
        (is (= ::json/parse-error (:type (ex-data e))))
        (is (str/starts-with? (ex-message e) "tools.agents.json/read-json: "))))))

(defn- outcome "[:ok v], or the :type and class of what f throws, an Error too." [f]
  (try [:ok (f)] (catch Throwable e [(:type (ex-data e)) (.getName (class e))])))

(defn- nested-text [open middle close n]
  (str (str/join (repeat n open)) middle (str/join (repeat n close))))

(defn- depth "Without recursion, unlike = on such a value." [v]
  (loop [v v n 0]
    (cond (map? v) (recur (get v "a") (inc n)) (vector? v) (recur (first v) (inc n)) :else n)))

(deftest nesting-is-limited-to-1000-levels-on-every-thread
  ;; The stack of a pooled thread is much smaller than that of the main one.
  (doseq [[where run] {"this thread" #(%) "a pooled thread" #(deref (future (%)))}
          [kind text value]
          [["arrays" #(nested-text "[" "" "]" %) #(nth (iterate vector []) (dec %))]
           ["objects" #(nested-text "{\"a\":" "1" "}" %) #(nth (iterate (partial hash-map "a") 1) %)]
           ["both" #(nested-text "[{\"a\":" (if (odd? %) "[]" "1") "}]" (quot % 2))
            #(nth (iterate (fn [v] [{"a" v}]) (if (odd? %) [] 1)) (quot % 2))]]]
    (testing (str kind " on " where)
      (is (= [:ok 1000] (run (fn [] (outcome #(depth (json/read-json (text 1000))))))))
      (is (= [:ok (text 1000)] (run (fn [] (outcome #(json/write-json (value 1000)))))))
      (doseq [n [1001 100000]]
        (is (= [::json/parse-error "clojure.lang.ExceptionInfo"] (run (fn [] (outcome #(depth (json/read-json (text n))))))) n)
        (is (= [::json/encode-error "clojure.lang.ExceptionInfo"] (run (fn [] (outcome #(count (json/write-json (value n))))))) n))))
  (testing "containers beside one another do not add up"
    (is (= (vec (repeat 3000 [])) (json/read-json (json/write-json (repeat 3000 []))))))
  (testing "100,000 open brackets and nothing else"
    (is (= ::json/parse-error (first (outcome #(json/read-json (str/join (repeat 100000 "["))))))))
  (testing "a codec of the caller that overflows"
    (letfn [(overflow [x] (inc (overflow x)))]
      (let [c (json/wrap-codec {:read overflow :write overflow} {})]
        (is (= ::json/parse-error (first (outcome #((:read c) "1")))))
        (is (= ::json/encode-error (first (outcome #((:write c) 1)))))))))

(deftest an-encoding-error-names-the-class-not-the-value
  (doseq [v [#{"SECRET"} (java.util.HashMap. {"api_key" "SECRET"}) {["SECRET"] 1} {"tool" (java.util.ArrayList. ["SECRET"])}
             (with-meta #{1} {:type "SECRET"})]]
    (let [e (thrown #(json/write-json v))]
      (is (= ::json/encode-error (:type (ex-data e))))
      (is (not (str/includes? (str (ex-message e) (ex-data e)) "SECRET"))))
    (is (str/starts-with? (str (ex-message (thrown #(json/write-json #{1})))) "tools.agents.json/write-json: unsupported value: clojure.lang."))))

(deftest read-json-accepts-one-rfc-8259-value-and-nothing-else
  (doseq [bad (concat
               ;; text after the value
               ["{\"a\":1} x" "{\"a\":1}{\"b\":2}" "1 2" "[1]]" "nullx" "truefalse" "0x10" "2r1" "\"a\"\"b\"" "{}," "1 //"]
               ;; numbers outside of the grammar, or out of range
               (for [n ["-" "--1" "-.5" "-e" "1." "1.e5" "01.5" "-01.5" "00.1" "1e" "1e+" "1-2" "+1" ".5" "1.5.5" "1e5e5"
                        "00" "NaN" "Infinity" "-Infinity" "1e400" "-1e400" "1N" "1/2"]
                     form [n (str "[" n "]") (str "{\"a\":" n "}")]]
                 form)
               ;; strings
               ["\"\\u+123\"" "\"\\u-123\"" "\"\\u00 1\"" "\"\\u12G4\"" "\"\\u\"" "\"a\nb\"" "\"a\tb\"" "\"\\n\n\"" "{\"a\nb\":1}"
                (str "\"" (char 0) "\"") (str "\"\\u" (apply str (repeat 4 (char 0x661))) "\"")]
               ;; punctuation, and what JSON does not have
               ["[,]" "[1,]" "{,}" "{\"a\":1,}" "{\"a\"}" "{1:2}" "[1 2]" "[1:2]" "[}" "{]" "]" ":" "'a'" "[1}" "{\"a\":1]"
                "True" (str (char 0xfeff) "{}") (str (char 0xa0) "1") "\f1"])]
    (is (= ::json/parse-error (:type (ex-data (thrown #(json/read-json bad))))) (pr-str bad)))
  (testing "what is left is accepted"
    (doseq [[text v] {" \t\r\n1 \t\r\n" 1 "-0" 0 "0" 0 "-0.0" -0.0 "1E+2" 100.0 "1e-2" 0.01 "0e999" 0.0 "1e308" 1e308 "1e-400" 0.0
                      "9223372036854775807" Long/MAX_VALUE "-9223372036854775808" Long/MIN_VALUE
                      "9223372036854775808" 9223372036854775808N "-123456789012345678901" -123456789012345678901N
                      (str "\"" (char 127) (char 0x2028) "\"") (str (char 127) (char 0x2028))}]
      (is (= v (json/read-json text)) (pr-str text)))
    (is (= "-0.0" (str (json/read-json "-0.0"))))
    (is (= [Long Long] (map (comp class json/read-json) ["9223372036854775807" "-9223372036854775808"])))))

(deftest write-json-refuses-what-json-cannot-say
  (testing "numbers that are not finite"
    (doseq [v [##NaN ##Inf ##-Inf Float/NaN Float/POSITIVE_INFINITY]
            form [v [v] {"a" v}]]
      (is (= ::json/encode-error (:type (ex-data (thrown #(json/write-json form))))) (pr-str form))))
  (testing "two keys with the same text"
    (doseq [m [{:a 1 "a" 2} {:x/id 1 :y/id 2} {'a 1 :a 2} {"m" [{:a 1 "a" 1}]}]]
      (is (= ::json/encode-error (:type (ex-data (thrown #(json/write-json m))))) (pr-str m)))
    (is (= "{\"id\":1}" (json/write-json {:x/id 1})) "a namespace alone is dropped, as documented")))

(deftest a-surrogate-without-its-other-half-survives-utf-8
  (let [high (str (char 0xd83c)) low (str (char 0xdf89))
        utf8 (fn [^String s] (String. (.getBytes s "UTF-8") "UTF-8"))]
    (doseq [v [(str "a" high "b") low (str low high) (str high high low) (str high low low) {high 1} (str high "\n")]]
      (is (= v (json/read-json (utf8 (json/write-json v)))) (pr-str (map int (if (map? v) high v)))))
    (is (= (str "\"" high low "\"") (json/write-json (str high low))) "a pair is written as it is")))

;; ---------------------------------------------------------------------------
;; JSON Lines
;; ---------------------------------------------------------------------------

(deftest read-jsonl-decodes-one-value-per-line
  (is (= [{"a" 1} [2] "three" nil]
         (json/read-jsonl "{\"a\":1}\n[2]\n\"three\"\nnull\n")))
  (testing "no trailing newline, CRLF line endings"
    (is (= [1 2] (json/read-jsonl "1\r\n2"))))
  (testing "blank and whitespace-only lines are skipped"
    (is (= [1 2] (json/read-jsonl "\n1\n\n   \n\t\n2\n\n"))))
  (testing "empty input"
    (is (= [] (json/read-jsonl "")))))

(deftest read-jsonl-reads-from-a-reader
  (with-open [r (java.io.StringReader. "{\"id\":\"a\"}\n\n{\"id\":\"b\"}\n")]
    (is (= ["a" "b"] (mapv #(get % "id") (json/read-jsonl r))))))

(deftest read-jsonl-is-lazy
  ;; A malformed later line must not stop earlier values from being consumed.
  (let [s (json/read-jsonl "1\n2\n{bad\n")]
    (is (= [1 2] (take 2 s)))
    (is (some? (thrown #(doall s))))))

(deftest read-jsonl-errors-carry-the-line-number
  (let [e (thrown #(doall (json/read-jsonl "{\"ok\":1}\n\n{bad\n")))]
    (is (= ::json/parse-error (:type (ex-data e))))
    (is (= 3 (:line (ex-data e))))
    (is (str/starts-with? (ex-message e) "tools.agents.json/read-jsonl: line 3: "))))

;; ---------------------------------------------------------------------------
;; Per-caller error contract
;; ---------------------------------------------------------------------------

(deftest codec-carries-the-callers-error-contract
  (let [{:keys [read write read-jsonl key->str]}
        (json/codec {:prefix "my.ns" :encode-type :my.ns/enc :parse-type :my.ns/parse})]
    (is (= {"a" [1 "x\u0001"]} (read (write {:a [1 (str "x" (char 1))]}))))
    (is (= [1 2] (read-jsonl "1\n2")))
    (is (= "k" (key->str :k)))
    (testing "encode"
      (doseq [f [#(write 2/3) #(key->str 1)]]
        (let [e (thrown f)]
          (is (= :my.ns/enc (:type (ex-data e))))
          (is (str/starts-with? (ex-message e) "my.ns/write-json: ")))))
    (testing "parse"
      (let [e (thrown #(read "{bad"))]
        (is (= :my.ns/parse (:type (ex-data e))))
        (is (str/starts-with? (ex-message e) "my.ns/read-json: "))))
    (testing "jsonl"
      (let [e (thrown #(doall (read-jsonl "1\nnope")))]
        (is (= {:type :my.ns/parse :line 2} (ex-data e)))
        (is (str/starts-with? (ex-message e) "my.ns/read-jsonl: line 2: "))))))

(deftest codec-fills-missing-opts-from-defaults
  (let [{:keys [read]} (json/codec {:prefix "only.prefix"})
        e (thrown #(read "{bad"))]
    (is (= ::json/parse-error (:type (ex-data e))))
    (is (str/starts-with? (ex-message e) "only.prefix/read-json: "))))

;; ---------------------------------------------------------------------------
;; Caller-supplied codecs (#10)
;; ---------------------------------------------------------------------------

(def ^:private opts {:prefix "p" :encode-type ::enc :parse-type ::parse})

(deftest codec-map?-requires-read-and-write-fns
  (is (json/codec-map? {:read json/read-json :write json/write-json}))
  (is (json/codec-map? {:read #'json/read-json :write #'json/write-json}))
  (doseq [x [nil {} {:read json/read-json} {:read "x" :write "y"} [json/read-json json/write-json]]]
    (is (not (json/codec-map? x)) (pr-str x))))

(deftest wrap-codec-delegates-and-types-errors
  (let [c (json/wrap-codec {:read (fn [s] [:read s]) :write (fn [v] (str "<" v ">"))} opts)]
    (is (= [:read "x"] ((:read c) "x")))
    (is (= "<1>" ((:write c) 1)))
    (is (= "a" ((:key->str c) :a)) ":key->str stays the built-in"))
  (let [boom (IllegalStateException. "boom")
        c    (json/wrap-codec {:read (fn [_] (throw boom)) :write (fn [_] (throw boom))} opts)
        r    (thrown #((:read c) "x"))
        w    (thrown #((:write c) 1))]
    (is (= {:type ::parse} (ex-data r)))
    (is (= "p/read-json: boom" (ex-message r)))
    (is (identical? boom (ex-cause r)) "cause preserved")
    (is (= {:type ::enc} (ex-data w)))
    (is (= "p/write-json: boom" (ex-message w)))
    (is (identical? boom (ex-cause w))))
  (testing "an error already of the contract's type passes through untouched"
    (let [e (ex-info "mine" {:type ::parse :x 1})
          c (json/wrap-codec {:read (fn [_] (throw e)) :write str} opts)]
      (is (identical? e (thrown #((:read c) "x"))))))
  (testing "wrapping twice is harmless"
    (let [c (json/wrap-codec (json/wrap-codec {:read (fn [_] (throw (RuntimeException. "b"))) :write str} opts) opts)
          e (thrown #((:read c) "x"))]
      (is (= "p/read-json: b" (ex-message e)))
      (is (= "b" (ex-message (ex-cause e)))))))

(deftest wrap-codec-derives-read-jsonl
  (let [calls (atom 0)
        c     (json/wrap-codec {:read (fn [s] (swap! calls inc) (json/read-json s)) :write json/write-json} opts)
        s     ((:read-jsonl c) "{\"a\":1}\n\n{bad\n")]
    (is (zero? @calls) "lazy")
    (is (= {"a" 1} (first s)))
    (let [e (thrown #(doall s))]
      (is (= {:type ::parse :line 3} (ex-data e)))
      (is (str/starts-with? (ex-message e) "p/read-jsonl: line 3: p/read-json: ")))))

#?(:bb
   (deftest wrap-codec-over-cheshire
     ;; Babashka bundles cheshire; JVM Clojure has no alternative codec on
     ;; this repo's classpath, so this runs on bb only.
     (require 'cheshire.core)
     (let [parse (resolve 'cheshire.core/parse-string)
           gen   (resolve 'cheshire.core/generate-string)
           c     (json/wrap-codec {:read #(parse %) :write #(gen %)} opts)]
       (is (= {"a" [1 "x"] "b" nil} ((:read c) ((:write c) {"a" [1 "x"] "b" nil}))))
       (is (= [{"n" 1} {"n" 2}] (vec ((:read-jsonl c) "{\"n\":1}\n{\"n\":2}\n"))))
       (let [e (thrown #((:read c) "{bad"))]
         (is (= ::parse (:type (ex-data e))))
         (is (some? (ex-cause e)))))))

;; ---------------------------------------------------------------------------
;; The rest of the JSON table in docs/qa/core.md
;; ---------------------------------------------------------------------------

(deftest write-json-refuses-every-other-type
  (doseq [[what v] {"a nil key" {nil 1} "a character" \a "a date" (java.util.Date. 0)
                    "a java.util map" (java.util.HashMap. {"a" 1}) "a java.util list" (java.util.ArrayList. [1])}
          form [v [v] {"a" v}]]
    (is (= ::json/encode-error (:type (ex-data (thrown #(json/write-json form))))) what)))

(deftest numbers-keep-their-value
  (testing "integers of any size, both ways"
    (doseq [text ["9223372036854775807" "-9223372036854775808" "9223372036854775808" "-9223372036854775809"
                  "123456789012345678901234567890"]]
      (is (integer? (json/read-json text)))
      (is (= text (json/write-json (json/read-json text))))))
  (testing "whatever is written is a JSON number with that value"
    (doseq [v [1.10M 1E+400M 1E-400M 1N 1e21 1e-7 0.1 Double/MIN_VALUE Double/MAX_VALUE (short 3) (byte 1) (BigInteger. "12")]]
      (let [text (json/write-json v)]
        (is (re-matches #"-?(0|[1-9][0-9]*)([.][0-9]+)?([eE][-+]?[0-9]+)?" text))
        (is (zero? (compare (bigdec text) (bigdec v))) (pr-str v))))
    (is (= "-0.0" (str (json/read-json (json/write-json -0.0)))))))

(deftest an-integer-has-at-most-4300-digits ; R120
  (let [digits #(str/join (repeat % "7"))
        zeros  #(str/join (repeat % "0"))]
    (testing "as many are read"
      (is (= (digits 4300) (str (json/read-json (digits 4300)))))
      (is (= [(str "-" (digits 4300))] (map str (json/read-json (str "[-" (digits 4300) "]"))))))
    (testing "one more is not"
      (doseq [n    [(digits 4301) (str "-" (digits 4301)) (digits 5000)]
              form [n (str "[1," n "]") (str "{\"a\":" n "}")]]
        (let [e (thrown #(json/read-json form))]
          (is (= {:type ::json/parse-error} (ex-data e)))
          (is (< (count (str (some-> e ex-message))) 200) "the number is not in the message")
          (is (not (str/includes? (str (some-> e ex-message)) "777"))))))
    (testing "a long one is refused at once"
      (doseq [n [(digits 1000000) (str "-" (digits 1000000))]]
        (is (= ::json/parse-error (deref (future (:type (ex-data (thrown #(json/read-json n))))) 5000 :too-slow)))))
    (testing "a fraction or an exponent takes the limit away: a double is read in linear time"
      (doseq [[n want] {(str "0." (digits 4300))                                0.7777777777777778
                        (str "0." (digits 1000000))                             0.7777777777777778
                        (str "-" (digits 1000000) "e-999999")                   -7.777777777777778
                        (str (digits 1000000) ".5E-999999")                     7.777777777777778
                        (str "0." (zeros 1000000) "1e1000001")                  1.0
                        (str "1e" (zeros 1000000) "1")                          10.0
                        (str "1.5e-" (digits 1000000))                          0.0
                        (str "0e" (digits 1000000))                             0.0}]
        (is (= [want] (deref (future (json/read-json (str "[" n "]"))) 5000 :too-slow)) (subs n 0 9))))
    (testing "one a double cannot hold is out of range at any length"
      (doseq [n [(str (digits 1000000) ".5") (str "1e" (digits 1000000))]]
        (let [e (deref (future (thrown #(json/read-json n))) 5000 :too-slow)]
          (is (= {:type ::json/parse-error} (ex-data e)))
          (is (str/ends-with? (str (some-> e ex-message)) "number out of range at position 0")))))
    (testing "a written one has no limit"
      (is (= (str "1" (zeros 5000)) (json/write-json (.pow (biginteger 10) 5000)))))))

(deftest no-part-of-a-document-is-a-document
  (let [doc "{\"a\":[1,-2.5e3,true,false,null,\"x\\n\\u00e9\"],\"b\":{\"c\":{}},\"d\":[]}"]
    (is (= ["a" "b" "d"] (sort (keys (json/read-json doc)))))
    (doseq [text (concat (map #(subs doc 0 %) (range (count doc))) [" \n" nil])]
      (is (= ::json/parse-error (:type (ex-data (thrown #(json/read-json text))))) (pr-str text)))))

(deftest five-megabytes-take-seconds-at-most
  (doseq [[what v] {"plain" (str/join (repeat 5000000 "A")) "escaped" (str/join (repeat 500000 "abcdefgh\n\""))}]
    (is (true? (deref (future (= v (json/read-json (json/write-json v)))) 30000 :too-slow)) what)))

(deftest a-json-line-ends-at-lf-only-and-a-cut-one-throws
  (let [text (str "a" (char 0x2028) "b" (char 0x85))]
    (is (= [text 2] (json/read-jsonl (str "\"" text "\"\n2")))))
  (let [s (json/read-jsonl "1\n{\"a\":")]
    (is (= 1 (first s)))
    (is (= [::json/parse-error 2] ((juxt :type :line) (ex-data (thrown #(doall s)))))))
  (testing "the Reader stays open: a closed StringReader would throw"
    (let [r (java.io.StringReader. "1\n2")]
      (is (= [1 2] (json/read-jsonl r)))
      (is (= -1 (.read r))))))
