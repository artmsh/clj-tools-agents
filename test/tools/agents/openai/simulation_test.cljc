(ns tools.agents.openai.simulation-test
  "Random runs of the stateful parts of the OpenAI area against small models
   of what the documents promise: both stream accumulators, the retry loop,
   the two polls, await-root-turn, webhooks, batch files. No sockets, no
   sleeping. A failure prints the seed and the shrunk case.

     SIM_SEED=5000 SIM_COUNT=20000 bb test-openai   other or more runs"
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [tools.agents.openai :as oai]
            [tools.agents.openai.agents :as agents]
            [tools.agents.openai.batches :as batches]
            [tools.agents.openai.files :as files]
            [tools.agents.openai.webhooks :as wh]
            [tools.agents.token :as token])
  (:import (java.util Random)))

;; ---------------------------------------------------------------------------
;; Harness. A simulation is gen, which makes a case {:steps [...] ...} from
;; *random*, and run, which returns {:label k} or {:fail [signature & details]}.
;; ---------------------------------------------------------------------------

(def ^:private ^:dynamic *random* nil)

(defn- rnd [n] (.nextInt ^Random *random* (int n)))
(defn- pick [coll] (nth coll (rnd (count coll))))
(defn- chance [percent] (< (rnd 100) percent))
(defn- many [lo hi f] (vec (repeatedly (+ lo (rnd (inc (- hi lo)))) f)))

(defn- setting [variable default]
  (or (some-> (System/getenv variable) parse-long) default))

(defn- run-case [run seed c]
  (binding [*random* (Random. (+ 7 (long seed)))]
    (try (run c) (catch Throwable t {:fail [:simulation-error (str t)]}))))

(defn- shrink
  "Drop steps of a failing case as long as it fails the same way."
  [run seed c signature]
  (loop [c c, i 0]
    (if (>= i (count (:steps c)))
      c
      (let [smaller (update c :steps #(into (subvec % 0 i) (subvec % (inc i))))]
        (if (= signature (first (:fail (run-case run seed smaller))))
          (recur smaller i)
          (recur c (inc i)))))))

(defn- simulate
  "Run seeds until one fails; `labels` are the ends the default runs have to
   reach, so that a generator that no longer gets there is noticed."
  [what default-count labels gen run]
  (let [first-seed (setting "SIM_SEED" 1)
        n          (setting "SIM_COUNT" default-count)]
    (loop [seed first-seed, reached #{}]
      (if (= seed (+ first-seed n))
        (is (or (< n default-count) (every? reached labels))
            (str what " never reached " (pr-str (remove reached labels))))
        (let [c      (binding [*random* (Random. seed)] (gen))
              result (run-case run seed c)]
          (if-let [[signature] (:fail result)]
            (let [small (shrink run seed c signature)]
              (is (nil? (:fail (run-case run seed small)))
                  (str what " fails: SIM_SEED=" seed " SIM_COUNT=1, shrunk case " (pr-str small))))
            (recur (inc seed) (conj reached (:label result)))))))))

(defn- error-type [short-name] (keyword "tools.agents.openai" (name short-name)))

(defn- attempt [f]
  (try {:value (f)}
       (catch Throwable t {:type (or (:type (ex-data t)) (class t)) :data (ex-data t) :message (ex-message t)})))

(defn- client [http & {:as opts}]
  (oai/client (merge {:api-key "k" :base-url "http://x.test/v1" :http http :max-retries 0} opts)))

(defn- json-answer [v] {:status 200 :headers {} :body (oai/write-json v)})

;; ---------------------------------------------------------------------------
;; Responses stream: items by output_index, parts by content_index, deltas
;; append, *.done replaces, orphans are ignored
;; ---------------------------------------------------------------------------

(defn- part-type [item part] (if (= 3 (mod (+ item part) 4)) "refusal" "output_text"))
(defn- text-key [type] (if (= "refusal" type) "refusal" "text"))
(defn- text-of [part] (get part (text-key (get part "type"))))

(defn- response-item
  "Item 2 is a function call, the others are messages."
  [i text]
  (if (= 2 i)
    {"type" "function_call" "call_id" "c" "name" "f" "arguments" text}
    {"type" "message" "role" "assistant"
     "content" (if (= "" text) [] [(let [t (part-type i 0)] {"type" t (text-key t) text})])}))

(defn- gen-response-event []
  (let [i     (rnd 4)
        c     (rnd 3)
        type  (part-type i c)
        event (if (= "refusal" type) "response.refusal" "response.output_text")
        text  (pick ["a" "b" "" "cd" "{\"x\":" "1}"])
        at    {"output_index" i}
        e     (condp > (rnd 100)
                30 (assoc at "type" "response.output_item.added" "item" (when-not (chance 5) (response-item i text)))
                36 (assoc at "type" "response.output_item.done" "item" (response-item i text))
                42 (assoc at "type" "response.content_part.added" "content_index" c "part" {"type" type (text-key type) ""})
                72 (assoc at "type" (str event ".delta") "content_index" c "delta" text)
                78 (assoc at "type" (str event ".done") "content_index" c (text-key type) text)
                90 (assoc at "type" "response.function_call_arguments.delta" "delta" text)
                93 (assoc at "type" "response.function_call_arguments.done" "arguments" text)
                96 (pick [{"type" "response.created" "response" {"id" "r" "output" []}} {"type" "x.unknown" "output_index" 0}])
                99 {"type"     (pick ["response.completed" "response.failed" "response.incomplete"])
                    "response" (merge {"id" "R"} (pick [{"output" [(response-item 0 "FINAL")]} {"output" nil} {}]))}
                (pick [{"type" "error" "message" "m"} {"type" "z" "error" {"message" "m"}}]))]
    (if-let [ks (seq (filter #(contains? e %) ["output_index" "content_index"]))]
      (if (chance 3) (assoc e (pick ks) (pick [nil nil "1" 1.5 -1])) e)
      e)))

(defn- model-response
  "{:items {i item}, :done {i item}, :end response, :error? true}; an item is
   {:parts {c [type text]}} or {:arguments s}."
  [state e]
  (let [{t "type" i "output_index" c "content_index" item "item"} e
        read-item (fn [x]
                    (if (= "message" (get x "type"))
                      {:parts (into {} (map-indexed (fn [n p] [n [(get p "type") (text-of p)]]) (get x "content")))}
                      {:arguments (get x "arguments")}))
        on-part   (fn [type f]
                    (if (and c (get-in state [:items i :parts]))
                      (update-in state [:items i :parts c] (fn [[_ s]] [type (f s)]))
                      state))
        on-call   (fn [f] (if (get-in state [:items i :arguments]) (update-in state [:items i :arguments] f) state))]
    (cond
      (or (= "error" t) (get e "error")) (assoc state :error? true)
      (:end state) state
      :else
      (case t
        ("response.completed" "response.failed" "response.incomplete") (assoc state :end (get e "response"))
        "response.output_item.added" (if (and i item) (assoc-in state [:items i] (read-item item)) state)
        "response.output_item.done"  (if i (-> state (assoc-in [:items i] (read-item item)) (assoc-in [:done i] (read-item item))) state)
        "response.content_part.added" (on-part (get-in e ["part" "type"]) (constantly ""))
        "response.output_text.delta" (on-part "output_text" #(str % (get e "delta")))
        "response.refusal.delta"     (on-part "refusal" #(str % (get e "delta")))
        "response.output_text.done"  (on-part "output_text" (constantly (get e "text")))
        "response.refusal.done"      (on-part "refusal" (constantly (get e "refusal")))
        "response.function_call_arguments.delta" (on-call #(str % (get e "delta")))
        "response.function_call_arguments.done"  (on-call (constantly (get e "arguments")))
        state))))

(defn- model-output [items]
  (for [[_ {:keys [parts arguments]}] (sort-by key items)]
    (if parts (map val (sort-by key parts)) arguments)))

(defn- read-output [output]
  (for [item output]
    (if (= "message" (get item "type"))
      (map (juxt #(get % "type") text-of) (get item "content"))
      (get item "arguments"))))

(defn- unusable-index? [e]
  (some #(let [i (get e %)] (not (or (nil? i) (and (integer? i) (not (neg? i)))))) ["output_index" "content_index"]))

(defn- run-response [{:keys [steps]}]
  (loop [[e & more :as left] steps, acc nil, state {}]
    (if (empty? left)
      {:label (if (:end state) :terminal :cut)}
      (let [state' (if (unusable-index? e) state (model-response state e))
            {:keys [value type]} (attempt #(oai/accumulate-response-event acc e))
            output (get value "output")
            end    (:end state')]
        (cond
          (:error? state') (if (= (error-type :stream-error) type) {:label :error-event} {:fail [:error-event-missed e]})
          (and (unusable-index? e) (= (error-type :invalid-response) type)) {:label :bad-index}
          type {:fail [:throws type e]}
          (not= (some? end) (oai/stream-complete? value)) {:fail [:complete e]}
          (and end (get end "output")) (if (= end value) (recur more value state') {:fail [:terminal-response value]})
          (and end (nil? (:done state'))) (recur more value state')
          (not= (model-output (if end (:done state') (:items state'))) (read-output output))
          {:fail [:output e {:got output :want (model-output (if end (:done state') (:items state')))}]}
          :else (recur more value state'))))))

(deftest responses-accumulator
  (simulate "accumulate-response-event" 300 [:terminal :cut :error-event :bad-index]
            #(hash-map :steps (many 1 25 gen-response-event)) run-response))

;; ---------------------------------------------------------------------------
;; Chat stream: choices and tool calls by index, result in index order
;; ---------------------------------------------------------------------------

(defn- interleave-lanes [lanes]
  (loop [lanes (filterv seq lanes), out []]
    (if (empty? lanes)
      out
      (let [k (rnd (count lanes))]
        (recur (filterv seq (update lanes k rest)) (conj out (first (nth lanes k))))))))

(defn- gen-chat []
  (let [choices (range (inc (rnd 3)))
        texts   (for [c choices] (cons [:text c ""] (many 0 5 #(vector :text c (pick ["a" "b" "xyz" nil])))))
        tools   (for [c choices, :let [index (pick [identity inc #(* 2 %)])], i (map index (range (rnd 4)))]
                  (cons [:tool c i "" (str "id" c i)] (many 0 4 #(vector :tool c i (pick ["{\"a\"" ":1}" "x" ""])))))
        ends    (for [c choices :when (chance 60)] [[:finish c (pick ["stop" "tool_calls"])]])
        noise   [(many 0 3 #(vector (pick [:foreign :no-choices :null-choices])))]
        steps   (interleave-lanes (concat texts tools ends noise))
        steps   (if (chance 30) (subvec steps 0 (rnd (inc (count steps)))) steps)]
    {:steps (if (chance 5) (conj steps [:error]) steps)}))

(defn- chat-chunk [[kind choice a b id]]
  (let [chunk (fn [& choices] {"id" "i" "object" "chat.completion.chunk" "choices" (vec choices)})]
    (case kind
      :text         (chunk {"index" choice "delta" {"content" a}})
      :tool         (chunk {"index" choice "delta" {"tool_calls" [(cond-> {"index" a "function" {"arguments" b}}
                                                                   id (-> (assoc "id" id) (assoc-in ["function" "name"] "f")))]}})
      :finish       (chunk {"index" choice "delta" {} "finish_reason" a})
      :foreign      {"object" "azure.thing" "choices" [{"index" 0 "delta" {"content" "NO"}}]}
      :no-choices   (chunk)
      :null-choices (assoc (chunk) "choices" nil)
      :error        {"error" {"message" "m"}})))

(defn- model-chat [state [kind choice a b id]]
  (case kind
    :text   (update-in state [choice :text] str a)
    :tool   (update-in state [choice :tools a] (fn [[id' s]] [(or id id') (str s b)]))
    :finish (assoc-in state [choice :finish] a)
    state))

(defn- run-chat [{:keys [steps]}]
  (loop [[step & more :as left] steps, acc nil, state {}]
    (if (empty? left)
      {:label (if (some #(not= (sort (keys %)) (range (count %))) (keep :tools (vals state))) :gap-in-tools :dense)}
      (let [state' (model-chat state step)
            {:keys [value type]} (attempt #(oai/accumulate-chat-completion-chunk acc (chat-chunk step)))
            want   (for [[c {:keys [text tools finish]}] (sort-by key state')]
                     [c (str text) finish (map val (sort-by key tools))])
            got    (for [c (get value "choices")]
                     [(get c "index") (str (get-in c ["message" "content"])) (get c "finish_reason")
                      (map (juxt :id :arguments) (oai/tool-calls {"choices" [c]}))])]
        (cond
          (= :error (first step)) (if (= (error-type :stream-error) type) {:label :error-chunk} {:fail [:error-chunk-missed]})
          type           {:fail [:throws type step]}
          (not= want got) {:fail [:choices step {:want want :got got}]}
          :else          (recur more value state'))))))

(deftest chat-accumulator
  (simulate "accumulate-chat-completion-chunk" 300 [:dense :gap-in-tools :error-chunk] gen-chat run-chat))

;; ---------------------------------------------------------------------------
;; Retry loop: which answer is asked for again, after what wait
;; ---------------------------------------------------------------------------

(def ^:private now-ms 1800000000000)

(defn- http-date [seconds-ahead]
  (.format (-> (java.time.format.DateTimeFormatter/ofPattern "EEE, dd MMM yyyy HH:mm:ss 'GMT'" java.util.Locale/US)
               (.withZone (java.time.ZoneId/of "UTC")))
           (java.time.Instant/ofEpochMilli (+ now-ms (* 1000 seconds-ahead)))))

(defn- gen-wait-header
  "[value ms]: ms is what it says, nil when it says nothing usable."
  [unit]
  (let [n (rnd 200)]
    (pick [[(str n) (* unit n)] [(str n ".5") (* unit (+ n 0.5))] [(str "-" n) (- (* unit n))] ["0" 0]
           [(str (quot 120000 unit)) 120000] [(str (inc (quot 120000 unit))) (* unit (inc (quot 120000 unit)))]
           ["1e30" 1e33] ["99999999999999999999999" 1e26]
           ["" nil] ["x" nil] ["5, 10" nil] ["5s" nil] ["5d" nil] ["0x1p3" nil] ["NaN" nil] ["Infinity" nil]])))

(defn- gen-date-header []
  (if (chance 80)
    (let [s (pick [-100 0 1 60 119 120 121 3600 86400000])] [(http-date s) (* 1000 s)])
    [(pick ["Fri, 31 Dec 999999999 23:59:59 GMT" "Fri, 31 Foo 2027 23:59:59 GMT" "Friday, 31-Dec-27 23:59:59 GMT"]) nil]))

(defn- gen-answer []
  (let [[ms-text ms] (when (chance 40) (gen-wait-header 1))
        [s-text s]   (when (chance 50) (if (chance 40) (gen-date-header) (gen-wait-header 1000)))
        should       (when (chance 30) (pick ["true" "false" "TRUE" ""]))
        spell        (pick [identity str/upper-case])]
    {:status  (if (chance 12) :no-answer (pick [200 200 400 401 401 403 404 408 409 422 429 500 503 529]))
     :headers (cond-> {}
                ms-text (assoc (spell "retry-after-ms") ms-text)
                s-text  (assoc (spell "retry-after") s-text)
                should  (assoc (spell "x-should-retry") should))
     :should  should
     :wait    (if (some? ms) ms s)}))

(defn- retry? [{:keys [status should wait]}]
  (cond (= :no-answer status)           true
        (and wait (> wait 120000))      false
        (contains? #{"true" "false"} should) (= "true" should)
        :else                           (or (contains? #{408 409 429} status) (>= status 500))))

(defn- wait-ok?
  "Is ms the wait for retry number n after this answer?"
  [{:keys [status wait]} n ms]
  (if (and wait (not= :no-answer status) (< 0 wait))
    (<= (dec wait) ms (inc wait))
    (let [full (min 8000 (* 500 (bit-shift-left 1 n)))]
      (<= (long (* 0.74 full)) ms full))))

(defn- model-requests
  "{:requests n :retried [answers] :tokens n :end status}"
  [answers max-retries source?]
  (loop [[{:keys [status] :as a} & more] answers, requests 1, retried [], refreshed? false, tokens 1]
    (cond
      (= 200 status) {:requests requests :retried retried :tokens tokens :end 200}
      (and (= 401 status) source? (not refreshed?)) (recur more (inc requests) retried true (inc tokens))
      (and (retry? a) (< (count retried) max-retries))
      (recur more (inc requests) (conj retried a) refreshed? (if (and source? (= 401 status)) (inc tokens) tokens))
      :else {:requests requests :retried retried :tokens tokens :end status})))

(defn- run-retry [{:keys [steps max-retries source?]}]
  (let [answers  (concat steps (repeat {:status 200 :headers {}}))
        requests (atom 0)
        tokens   (atom 0)
        sleeps   (atom [])
        http     (fn [_]
                   (let [{:keys [status headers]} (nth answers (dec (swap! requests inc)))]
                     (if (= :no-answer status)
                       (throw (java.io.IOException. "down"))
                       {:status status :headers headers :body "{\"ok\":1}"})))
        source   (token/token-cache {:fetch! (fn [] {:token (str "t" (swap! tokens inc)) :expires-at nil})})
        c        (oai/client (merge {:base-url "http://x.test/v1" :http http :max-retries max-retries}
                                    (if source? {:credential-source source} {:api-key "k"})))
        want     (model-requests answers max-retries source?)
        {:keys [value type data]} (with-redefs-fn {#'oai/sleep! #(swap! sleeps conj %) #'oai/now-ms (constantly now-ms)}
                                    (fn [] (attempt #(oai/request! c {:path "/x"}))))]
    (cond
      (not= (:requests want) @requests) {:fail [:requests {:want want :got @requests :type type}]}
      (and source? (not= (:tokens want) @tokens)) {:fail [:tokens {:want want :got @tokens}]}
      (not= (count (:retried want)) (count @sleeps)) {:fail [:sleeps {:want want :got @sleeps}]}
      (not-every? true? (map wait-ok? (:retried want) (range) @sleeps)) {:fail [:waits {:want want :got @sleeps}]}
      (= 200 (:end want)) (if (= {"ok" 1} value) {:label :success} {:fail [:success-lost type]})
      (not= (count @sleeps) (:retries-taken data)) {:fail [:retries-taken data]}
      (= :no-answer (:end want)) (if (= (error-type :api-connection-error) type) {:label :no-answer} {:fail [:type type]})
      (not= (:end want) (:status data)) {:fail [:status {:want want :got data}]}
      :else {:label :status-error})))

(deftest retry-loop
  (simulate "request!" 400 [:success :no-answer :status-error]
            #(hash-map :max-retries (rnd 4) :source? (chance 40) :steps (many 1 7 gen-answer)) run-retry))

;; ---------------------------------------------------------------------------
;; Polls, on a clock moved by the answers and the sleeps
;; ---------------------------------------------------------------------------

(defn- slow-http
  "An :http whose request number n takes latencies[n] ms, or ends in a timeout
   when that is more than its :timeout-ms; then (answer request now)."
  [clock latencies answer]
  (let [n (atom -1)]
    (fn [{:keys [timeout-ms] :as request}]
      (let [latency (nth latencies (mod (swap! n inc) (count latencies)))]
        (when (> @n 20000) (throw (Error. "the poll does not end")))
        (if (and timeout-ms (> latency timeout-ms))
          (do (swap! clock + timeout-ms) (throw (java.net.http.HttpTimeoutException. "slow")))
          (json-answer (answer request (swap! clock + latency))))))))

(defn- gen-turn-poll
  "The steps are the turns of a session; the poll starts at 5000."
  []
  (let [turns (->> (many 1 9 #(hash-map :at (* 250 (rnd 60)) :sub? (chance 45) :takes (pick [0 100 900 3000 20000])
                                        :end (pick ["completed" "completed" "completed" "failed" "cancelled" "waiting" "odd"])))
                   (map-indexed (fn [i turn] (assoc turn :id (str "t" i))))
                   (sort-by (juxt :at :id)) vec)
        ended (filterv #(and (not (:sub? %)) (<= (+ (:at %) (:takes %)) 5000)) turns)]
    {:steps     turns
     :after     (when (and (seq ended) (chance 60)) (:id (pick ended)))
     :page      (pick [1 2 3 5 20])
     :interval  (pick [20 100 500 5000])
     :timeout   (pick [0 100 1000 5000 15000 60000])
     :latencies (many 1 4 #(pick [0 0 10 120 2000]))}))

(defn- turn-status [{:keys [at takes end]} now]
  (cond (< now (+ at (quot takes 3))) "queued"
        (< now (+ at takes))          "in_progress"
        :else                         end))

(def ^:private settled {"completed" nil "waiting" nil "failed" (error-type :turn-failed) "cancelled" (error-type :turn-cancelled)})

(defn- run-turn-poll [{:keys [steps after page interval timeout latencies]}]
  (if (and after (not-any? #(= after (:id %)) steps))
    {:label :skipped}                   ; shrinking dropped the :after turn
    (let [clock  (atom 5000)
          truth  (atom [])              ; [id status] of the newest root turn at each request
          newest (fn [now] (let [turn (last (filter #(and (not (:sub? %)) (<= (:at %) now)) steps))]
                             (when (and turn (not= after (:id turn))) [(:id turn) (turn-status turn now)])))
          answer (fn [{:keys [url]} now]
                   (let [turns  (reverse (filter #(<= (:at %) now) steps))
                         cursor (second (re-find #"[?&]after=([^&]*)" url))
                         left   (if cursor (rest (drop-while #(not= cursor (:id %)) turns)) turns)
                         shown  (take page left)]
                     (swap! truth conj (newest now))
                     {"has_more" (> (count left) page) "last_id" (:id (last shown))
                      "data" (for [{:keys [id sub? at] :as turn} shown]
                               {"id" id "subagent_id" (when sub? "sub") "created_at" (quot at 1000) "status" (turn-status turn now)})}))
          {:keys [value type data]} (attempt #(agents/poll-root-turn (client (slow-http clock latencies answer)) "s"
                                                                     {:after after :interval-ms interval :timeout-ms timeout
                                                                      :now-fn (fn [] @clock) :sleep-fn (fn [ms] (swap! clock + ms))}))
          elapsed (- @clock 5000)
          sweep   (inc (quot (count steps) page))         ; requests one look at the turns can take
          turn    (or value (:turn data))
          found   [(get turn "id") (get turn "status")]
          final?  (fn [[_ status]] (contains? settled status))]
      (cond
        (= (error-type :poll-timeout) type)
        (cond (and (pos? timeout) (not= timeout elapsed)) {:fail [:timeout-at {:elapsed elapsed}]}
              (and (final? (last @truth)) (> (count @truth) (* 2 sweep))
                   (apply = (take-last (inc (* 2 sweep)) @truth))) {:fail [:settled-turn-missed (last @truth)]}
              :else {:label :timeout})
        (not (final? found)) {:fail [:unsettled {:type type :turn turn}]}
        (not= type (settled (second found))) {:fail [:type type found]}
        ;; a turn that starts between two pages of one look is seen by the next
        (not (contains? (set (map first (take-last (inc sweep) @truth))) (first found)))
        {:fail [:not-the-newest {:got found :truth (last @truth)}]}
        (not= (second found) (turn-status (first (filter #(= (first found) (:id %)) steps)) @clock)) {:fail [:status found]}
        (and (pos? timeout) (> elapsed timeout)) {:fail [:late {:elapsed elapsed}]}
        :else {:label (keyword (second found))}))))

(deftest turn-poll
  (simulate "poll-root-turn" 300 [:completed :waiting :failed :cancelled :timeout] gen-turn-poll run-turn-poll))

(defn- gen-file-poll []
  {:steps     (vec (sort-by :at (many 0 4 #(hash-map :at (pick [0 1 500 1000 4999 5000 9000 30000])
                                                     :status (pick ["uploaded" "odd" nil "processed" "processed" "error" "deleted"])))))
   :interval  (pick [1 100 1000 7000])
   :max-wait  (pick [0 1 500 1000 5000 20000])
   :latencies (many 1 3 #(pick [0 0 10 700 9000]))})

(defn- run-file-poll [{:keys [steps interval max-wait latencies]}]
  (let [clock  (atom 0)
        last-status (atom nil)
        answer (fn [_ now] {"status" (reset! last-status (:status (last (filter #(<= (:at %) now) steps)) "uploaded"))})
        {:keys [value type]} (attempt #(files/files-wait-for-processing (client (slow-http clock latencies answer)) "f"
                                                                        {:poll-interval-ms interval :max-wait-ms max-wait
                                                                         :now-fn (fn [] @clock) :sleep-fn (fn [ms] (swap! clock + ms))}))
        final? (contains? #{"processed" "error" "deleted"} @last-status)]
    (cond
      type  (cond (not= (error-type :wait-timeout) type) {:fail [:type type]}
                  final? {:fail [:finished-file-missed @last-status]}
                  (and (pos? max-wait) (not= max-wait @clock)) {:fail [:timeout-at @clock]}
                  :else {:label :timeout})
      (not (and final? (= @last-status (get value "status")))) {:fail [:status value]}
      (and (pos? max-wait) (> @clock max-wait)) {:fail [:late @clock]}
      :else {:label :returned})))

(deftest file-poll
  (simulate "files-wait-for-processing" 300 [:returned :timeout] gen-file-poll run-file-poll))

;; ---------------------------------------------------------------------------
;; await-root-turn: only the root turn, a failed session or an error ends it
;; ---------------------------------------------------------------------------

(defn- turn-event [status subagent]
  {"type" (str "agent.session.turn." status) "turn" {"id" "t" "subagent_id" subagent "status" status}})

(def ^:private session-events
  "Event by name; the ones in session-ends end the wait."
  {:idle          {"type" "agent.session.idle"}
   :unknown       {"type" "agent.session.new"}
   :null-error    {"type" "n" "error" nil}
   :progress      (turn-event "in_progress" nil)
   :sub-completed (turn-event "completed" "sub")
   :sub-failed    (turn-event "failed" "sub")
   :completed     (turn-event "completed" nil)
   :failed        (turn-event "failed" nil)
   :cancelled     (turn-event "cancelled" nil)
   :session       {"type" "agent.session.failed" "session" {"error" "e"}}
   :environment   {"type" "agent.session.environment.failed" "environment" {"error" {"code" "x"}}}
   :error         {"type" "error" "error" {"message" "boom"}}})

(def ^:private session-ends
  {:completed nil :failed :turn-failed :cancelled :turn-cancelled :session :session-failed
   :environment :session-failed :error :stream-error})

(defn- run-await [{:keys [steps stream? cut]}]
  (let [frames (mapv #(str "data: " (oai/write-json (session-events %)) "\n\n") steps)
        text   (apply str frames)
        text   (if cut (subs text 0 (quot (* cut (count text)) 1000)) text)
        whole  (if stream?
                 (count (take-while #(<= % (count text)) (rest (reductions + 0 (map count frames)))))
                 (count steps))
        shown  (take whole steps)
        [before [end]] (split-with #(not (contains? session-ends %)) shown)
        ;; a stream throws its error event before :on-event can see it
        seen   (+ (count before) (if (or (nil? end) (and stream? (= :error end))) 0 1))
        calls  (atom 0)
        events (if stream?
                 (agents/sessions-events-stream (client (constantly {:status 200 :headers {} :body text})) "s")
                 (mapv session-events steps))
        {:keys [value type data]} (attempt #(agents/await-root-turn events {:on-event (fn [_] (swap! calls inc))}))
        want   (if end (session-ends end) :stream-truncated)]
    (cond
      (not= type (some-> want error-type)) {:fail [:type {:want want :got type}]}
      (not= seen @calls) {:fail [:on-event {:want seen :got @calls}]}
      (and (= :completed end) (not= (session-events :completed) value)) {:fail [:event value]}
      (and (nil? end) (not= (when stream? :eof) (:outcome data))) {:fail [:outcome data]}
      :else {:label (or end :truncated)})))

(deftest await-turn
  (simulate "await-root-turn" 300 (conj (keys session-ends) :truncated)
            #(hash-map :stream? (chance 60) :cut (when (chance 40) (rnd 1000))
                       :steps (many 0 14 (fn [] (pick (if (chance 75)
                                                        [:idle :unknown :null-error :progress :sub-completed :sub-failed]
                                                        (vec (keys session-ends)))))))
            run-await))

;; ---------------------------------------------------------------------------
;; Webhooks, against an HMAC of their own
;; ---------------------------------------------------------------------------

(defn- utf8 ^bytes [^String s] (.getBytes s "UTF-8"))
(defn- base64 [^bytes bs] (.encodeToString (java.util.Base64/getEncoder) bs))
(defn- some-bytes ^bytes [xs] (byte-array (map unchecked-byte xs)))

(defn- hmac [^bytes key ^String head ^bytes body]
  (let [mac (javax.crypto.Mac/getInstance "HmacSHA256")]
    (.init mac (javax.crypto.spec.SecretKeySpec. key "HmacSHA256"))
    (.update mac (utf8 head))
    (base64 (.doFinal mac body))))

(defn- gen-webhook []
  (let [tolerance (pick [nil 300 0 10])
        window    (or tolerance 300)]
    {:secret    (pick [:raw :raw :base64 :base64 :blank :no-key :no-base64])
     :key       (many 1 40 #(+ 33 (rnd 90)))
     :tolerance tolerance
     ;; seconds from now, or a text that is no timestamp
     :timestamp (pick [0 0 0 (- window) window (- (inc window)) (inc window)
                       "abc" "" "1.5" "-1" "-9223372036854775808" "99999999999999999999999"])
     :body      (many 0 30 #(rnd 256))
     :drop      (when (chance 6) (pick ["webhook-id" "webhook-timestamp" "webhook-signature"]))
     :tamper    (when (chance 25) (pick [:body :id :timestamp]))
     :steps     (many 0 5 #(pick [:good :good :junk :other-version :other-key :no-key :non-ascii]))}))

(defn- run-webhook [{:keys [secret key tolerance timestamp body tamper steps] dropped :drop}]
  (let [now    1800000000
        key    (some-bytes key)
        body   (some-bytes body)
        stamp  (if (number? timestamp) (str (+ now timestamp)) timestamp)
        head   (str "id1." stamp ".")
        good   (hmac key head body)
        sign   #(case %
                  :good          (str "v1," good)
                  :junk          "v1,***"
                  :other-version (str "v2," good)
                  :other-key     (str "v1," (hmac (utf8 "zz") head body))
                  :no-key        (str "v1," (hmac (byte-array 64) head body))
                  :non-ascii     (str "v1," (char 233)))
        given  (case secret
                 :raw       (String. key "UTF-8")
                 :base64    (str "whsec_" (base64 key))
                 :blank     " "
                 :no-key    "whsec_"
                 :no-base64 (str "whsec_*" (base64 key)))
        headers (dissoc {"webhook-id"        (if (= :id tamper) "id2" "id1")
                         "webhook-timestamp" (if (= :timestamp tamper) (str stamp "0") stamp)
                         "webhook-signature" (str/join " " (map sign steps))}
                        dropped)
        faults (cond-> #{}
                 (contains? #{:no-key :no-base64} secret) (conj :invalid-webhook-secret)
                 dropped (conj :missing-webhook-header)
                 (or tamper (not (number? timestamp)) (> (abs timestamp) (or tolerance 300)) (not-any? #{:good} steps))
                 (conj :invalid-webhook-signature-error))
        faults (if (= :blank secret) #{:missing-webhook-secret} faults)
        {:keys [type data message]}
        (attempt #(with-redefs-fn {#'oai/getenv (constantly nil)}
                    (fn [] (wh/verify-signature (if (= :body tamper) (some-bytes (conj (vec body) 1)) body) headers
                                                (cond-> {:secret given :now-s now} tolerance (assoc :tolerance tolerance))))))]
    (cond
      (and (nil? type) (seq faults)) {:fail [:accepted faults]}
      (and type (not (contains? (set (map error-type faults)) type))) {:fail [:type type faults]}
      (and type (> (count given) 12) (str/includes? (str message data) given)) {:fail [:secret-shown]}
      :else {:label (if type (keyword (name type)) :accepted)})))

(deftest webhook-signatures
  (simulate "verify-signature" 400
            [:accepted :invalid-webhook-signature-error :invalid-webhook-secret :missing-webhook-secret :missing-webhook-header]
            gen-webhook run-webhook))

;; ---------------------------------------------------------------------------
;; Batches: input lines, and results in any order
;; ---------------------------------------------------------------------------

(defn- gen-text []
  (apply str (many 0 6 #(pick ["a" "\"" "\\" "\n" "\r" "\t" "/" "{" (char 0x2028) (char 0x85) (char 233) (char 1)
                               (str (char 0xd83d) (char 0xde00))]))))

(defn- gen-json [depth]
  (case (int (rnd (if (pos? depth) 7 5)))
    0     nil
    1     (chance 50)
    2     (- (rnd 2000) 1000)
    (3 4) (gen-text)
    5     (many 0 3 #(gen-json (dec depth)))
    6     (into {} (many 0 3 #(vector (gen-text) (gen-json (dec depth)))))))

(defn- gen-batch []
  {:keywords? (chance 40)
   :url       (when (chance 70) "/v1/responses")
   :line-end  (pick ["\n" "\r\n" "\n\n"])
   :last-end? (chance 60)
   :fault     (when (chance 25) (pick [:cut-line :no-id :repeated-id :no-object]))
   :steps     (vec (map-indexed (fn [i _]
                                  (if (chance 4)
                                    (pick [nil false 42 "s" {"body" 1} {"custom_id" ""} {"custom_id" 5}])
                                    (cond-> {"custom_id" (if (chance 3) "r0" (str "r" i)) "body" {"v" (gen-json 2)}}
                                      (chance 20) (assoc "method" "PUT" "url" "/own"))))
                                (range (rnd 9))))})

(defn- run-batch [{:keys [keywords? url line-end last-end? fault steps]}]
  (let [ids   (map #(when (map? %) (get % "custom_id")) steps)
        good? (and (every? #(and (string? %) (seq %)) ids) (or (empty? ids) (apply distinct? ids)))
        input (map #(if (and keywords? (map? %)) (update-keys % keyword) %) steps)
        {:keys [value type]} (attempt #(batches/batch-input-jsonl url input))]
    (cond
      (not good?) (if (= (error-type :invalid-request) type) {:label :refused} {:fail [:bad-input-accepted type]})
      type        {:fail [:input-refused type]}
      (not= (map #(merge (when url {"method" "POST" "url" url}) %) steps)
            (map oai/read-json (remove empty? (str/split value #"\n")))) {:fail [:input-lines value]}
      :else
      (let [results (shuffle (map #(array-map "custom_id" (get % "custom_id") "response" (get % "body")) steps))
            fault   (when (seq steps) fault)
            lines   (mapv oai/write-json results)
            lines   (case fault
                      :cut-line    (conj (pop lines) (subs (peek lines) 0 (dec (count (peek lines)))))
                      :no-id       (conj lines "{\"id\":1}")
                      :repeated-id (conj lines (first lines))
                      :no-object   (conj lines "[1]")
                      lines)
            text    (str (str/join line-end lines) (when last-end? line-end))
            http    (constantly {:status 200 :headers {} :body (utf8 text)})
            {:keys [value type]} (attempt #(batches/batches-results (client http) {"output_file_id" "o"}))]
        (cond
          (not= type (case fault nil nil :cut-line (error-type :json-parse-error) (error-type :invalid-response)))
          {:fail [:results-fault fault type]}
          (and (nil? fault) (not= (into {} (map (juxt #(get % "custom_id") identity)) results) value)) {:fail [:results value]}
          :else {:label (or fault :read)})))))

(deftest batch-files
  (simulate "batches" 250 [:refused :read :cut-line :no-id :repeated-id :no-object] gen-batch run-batch))
