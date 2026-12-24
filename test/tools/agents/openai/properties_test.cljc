(ns tools.agents.openai.properties-test
  "Laws of the OpenAI client beside the simulations: embeddings, the parts of a
   chat completion that arrive in chunks, answers of the Decisions API."
  (:require [clojure.test :refer [deftest]]
            [tools.agents.openai :as oai]
            [tools.agents.openai.embeddings :as embeddings]
            [tools.agents.simulation :as sim :refer [pick weighted many one-in? cover!]]
            [tools.agents.typesafe :as ts]))

(defn- err-type [f] (try (f) nil (catch Exception e (:type (ex-data e) e))))

;; ---------------------------------------------------------------------------
;; Embeddings
;; ---------------------------------------------------------------------------

(defn- check-embedding [{:keys [bits spoil]}]
  (let [bytes  (byte-array (for [b bits, shift [0 8 16 24]] (unchecked-byte (bit-shift-right (long b) shift))))
        good   (.encodeToString (java.util.Base64/getEncoder) bytes)
        [text usable?] (case spoil
                         nil       [good true]
                         :short    [(.encodeToString (java.util.Base64/getEncoder) (byte-array (concat bytes [1]))) false]
                         :space    [(str good " ") false]
                         :padding  [(str good "=") false]
                         :alphabet [(str "-_" good) false]
                         :number   [5 false])
        doubles (mapv #(double (Float/intBitsToFloat (unchecked-int %))) bits)
        got    (try (embeddings/decode-embedding-base64 text) (catch Exception e (:type (ex-data e) e)))]
    (cover! [spoil (min 3 (count bits))])
    (cond (not usable?) (when (not= :tools.agents.openai/invalid-response got) {:class :accepted :detail got})
          (not (and (vector? got) (= (count doubles) (count got)) (every? true? (map #(.equals ^Object %1 %2) doubles got)))) {:class :values :detail [doubles got]})))

(deftest an-embedding-is-the-doubles-of-its-floats
  (sim/check! "openai, embeddings" {:gen     (sim/mixed (fn [^java.util.Random r]
                                                          {:bits  (many r 0 6 #(weighted r [[5 (.nextInt r)] [1 (pick r [0 -2147483648 1 0x7f800000 -8388608 0x7fc00000 0x7f7fffff 0x3f800000])]]))
                                                           :spoil (weighted r [[6 nil] [1 :short] [1 :space] [1 :padding] [1 :alphabet] [1 :number]])}))
                                    :check   check-embedding
                                    :smaller (fn [c] (map #(assoc c :bits %) (sim/drop-each (:bits c))))
                                    :n       1000}))

;; ---------------------------------------------------------------------------
;; Chat chunks
;; ---------------------------------------------------------------------------

(defn- cut "s in pieces." [^java.util.Random r s]
  (let [at (sort (many r 0 3 #(.nextInt r (inc (count s)))))]
    (mapv (fn [[a b]] (subs s a b)) (partition 2 1 (concat [0] at [(count s)])))))

(defn- choice-case "A finished choice, and the deltas it came in." [r i]
  (let [content  (when-not (one-in? r 4) (sim/text r 5))
        refusal  (when (one-in? r 3) (sim/text r 3))
        tokens   (fn [k] (when (one-in? r 2) (many r 1 4 #(hash-map "token" (str k (sim/text r 1)) "logprob" -0.5))))
        lp       {"content" (tokens "c") "refusal" (tokens "r")}
        calls    (many r 0 2 #(hash-map "id" (str "call" (sim/text r 1)) "type" "function" "function" {"name" "f" "arguments" (sim/text r 4)}))
        finish   (pick r ["stop" "length" "tool_calls"])
        lp-parts (concat (map #(hash-map "content" [%]) (get lp "content")) (map #(hash-map "refusal" [%]) (get lp "refusal")))
        deltas   (concat (map #(hash-map "delta" {"content" %}) (when content (cut r content)))
                         (map #(hash-map "delta" {"refusal" %}) (when refusal (cut r refusal)))
                         (mapcat (fn [n call]
                                   (let [[start & more] (cut r (get-in call ["function" "arguments"]))]
                                     (cons {"delta" {"tool_calls" [(-> call (assoc "index" n) (assoc-in ["function" "arguments"] start))]}}
                                           (map #(hash-map "delta" {"tool_calls" [{"index" n "function" {"arguments" %}}]}) more))))
                                 (range) calls)
                         (map #(hash-map "delta" {} "logprobs" %) lp-parts))]
    {:want   (cond-> {"index" i "finish_reason" finish
                      "message" (cond-> {"role" "assistant"} content (assoc "content" content) refusal (assoc "refusal" refusal)
                                        (seq calls) (assoc "tool_calls" (vec (map-indexed #(assoc %2 "index" %1) calls))))}
               (seq lp-parts) (assoc "logprobs" lp))
     :deltas (vec (concat [{"index" i "delta" {"role" "assistant"} "finish_reason" nil}]
                          (map #(merge {"index" i "finish_reason" nil} %) deltas)
                          [{"index" i "delta" {} "finish_reason" finish}]))}))

(defn- chat-case [^java.util.Random r]
  (let [choices (mapv #(choice-case r %) (range (inc (.nextInt r 3))))
        chunk   (fn [cs] {"id" "c1" "object" "chat.completion.chunk" "model" "m" "created" 1 "choices" cs})
        mixed   (loop [left (into {} (map-indexed (fn [i c] [i (:deltas c)])) choices) acc []]
                  (if-let [ks (seq (keys (filter (comp seq val) left)))]
                    (let [i (pick r (vec ks))] (recur (update left i #(subvec % 1)) (conj acc (chunk [(first (left i))]))))
                    acc))]
    {:want   {"id" "c1" "object" "chat.completion" "model" "m" "created" 1 "system_fingerprint" nil
              "usage" {"total_tokens" 9} "choices" (mapv :want choices)}
     :chunks (conj mixed (assoc (chunk []) "usage" {"total_tokens" 9}))}))

(defn- check-chat [{:keys [want chunks]}]
  (let [got (oai/accumulate-chat-completion-stream chunks)]
    (cover! [(count (get want "choices")) (min 8 (quot (count chunks) 4))])
    (when (not= want got) {:class :completion :detail [want got]})))

(deftest a-completion-is-the-same-however-it-was-cut
  (sim/check! "openai, chat chunks" {:gen (sim/mixed chat-case) :check check-chat :n 300}))

;; ---------------------------------------------------------------------------
;; Damaged Responses events
;; ---------------------------------------------------------------------------

(def ^:private events
  (let [item {"id" "i" "type" "message" "content" [{"type" "output_text" "text" "z"}]}]
    [{"type" "response.created" "response" {"id" "r" "output" []}}
     {"type" "response.output_item.added" "output_index" 0 "item" item}
     {"type" "response.content_part.added" "output_index" 0 "content_index" 0 "part" {"type" "output_text" "text" ""}}
     {"type" "response.output_text.delta" "output_index" 0 "content_index" 0 "delta" "a"}
     {"type" "response.output_text.done" "output_index" 0 "content_index" 0 "text" "ab"}
     {"type" "response.refusal.delta" "output_index" 0 "content_index" 1 "delta" "n"}
     {"type" "response.output_item.added" "output_index" 1 "item" {"type" "function_call" "arguments" ""}}
     {"type" "response.function_call_arguments.delta" "output_index" 1 "delta" "{}"}
     {"type" "response.output_item.done" "output_index" 0 "item" item}]))

(deftest damaged-events-are-read-or-refused
  (sim/check! "openai, damaged events"
              {:gen     (sim/mixed (fn [r] (into [] (comp (remove (fn [_] (one-in? r 4))) (map #(if (one-in? r 4) (sim/damage r %) %))
                                                          ;; A part that is no object, and what comes after it.
                                                          (map #(if (and (map? (get % "item")) (one-in? r 4)) (assoc-in % ["item" "content"] [(sim/json r 1)]) %)))
                                                 events)))
               :check   (fn [es]
                          (let [t (err-type #(oai/accumulate-response-stream es))]
                            (cover! t)
                            (when-not (or (nil? t) (and (keyword? t) (= "tools.agents.openai" (namespace t)))) {:class (class t) :detail (str t)})))
               :smaller sim/smaller
               :n       700}))

;; ---------------------------------------------------------------------------
;; Damaged chat chunks (R107)
;; ---------------------------------------------------------------------------

(def ^:private chunks
  (let [chunk (fn [choice] {"object" "chat.completion.chunk" "choices" [(merge {"index" 0} choice)]})]
    [(chunk {"delta" {"role" "assistant" "content" "a"} "logprobs" {"content" [{"token" "a"}]}})
     (chunk {"delta" {"content" "b" "tool_calls" [{"index" 0 "id" "c" "function" {"arguments" "{"}}]} "logprobs" {"content" [{"token" "b"}]}})
     (chunk {"delta" {"tool_calls" [{"index" 0 "function" {"arguments" "}"}}] "n" 1}})
     (chunk {"delta" {"n" 1} "finish_reason" "stop"})]))

(deftest damaged-chat-chunks-are-read-or-refused
  (sim/check! "openai, damaged chat chunks"
              {:gen     (sim/mixed (fn [r] (into (subvec chunks 0 2) (many r 1 3 #(sim/damage r (nth chunks (if (one-in? r 2) 1 3)))))))
               :check   (fn [cs]
                          (let [t (err-type #(oai/accumulate-chat-completion-stream cs))]
                            (cover! t)
                            (when-not (contains? #{nil :tools.agents.openai/invalid-response} t) {:class (if (keyword? t) t (class t)) :detail (str t)})))
               :smaller sim/smaller
               :n       2000}))

;; ---------------------------------------------------------------------------
;; Decisions
;; ---------------------------------------------------------------------------

(defn- answers-case "The same answers for both wires: [name type value->probability choice]." [r]
  (into {} (many r 0 4 #(let [type    (pick r ["choice" "score"])
                              options (if (= "choice" type) (distinct (many r 1 3 (fn [] (sim/text r 2)))) (range (inc (.nextInt ^java.util.Random r 4))))]
                          [(sim/text r 2) {:type type :options (mapv (fn [o] [o (.nextDouble ^java.util.Random r)]) options)}]))))

(defn- check-answers [answers]
  (let [openai   {"answers" (mapv (fn [[n {:keys [type options]}]]
                                    (cond-> {"name" n "type" type "probabilities" (mapv (fn [[o p]] {"value" o "probability" p}) options)}
                                      (= "choice" type) (assoc "choice" (ffirst options)))) answers)}
        typesafe {"answers" (update-vals answers (fn [{:keys [type options]}]
                                                   (cond-> {"type" type "probabilities" (into {} (map (fn [[o p]] [(str o) p])) options)}
                                                     (= "choice" type) (assoc "choice" (ffirst options)))))}]
    (cover! (count answers))
    (some (fn [n]
            (cond (not= (oai/choice openai n) (ts/choice typesafe n)) {:class :choice :detail n}
                  (not= (oai/probabilities openai n) (ts/probabilities typesafe n)) {:class :probabilities :detail n}
                  (and (answers n) (not= (count (:options (answers n))) (count (oai/probabilities openai n)))) {:class :lost :detail n}
                  (and (= "choice" (:type (answers n))) (not= (ffirst (:options (answers n))) (oai/choice openai n))) {:class :wrong :detail n}))
          (conj (keys answers) "absent"))))

(deftest an-answer-reads-the-same-from-both-providers
  (sim/check! "openai and typesafe, answers" {:gen (sim/mixed answers-case) :check check-answers :smaller sim/smaller :n 500}))
