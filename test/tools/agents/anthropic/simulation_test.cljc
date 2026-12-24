(ns tools.agents.anthropic.simulation-test
  "Random sequences against small models of what the documents promise: an
   accumulated message, a session that is reconnected to, the credential
   chain, and a token that is refreshed while files, server and clock change.
   The models are written from docs/anthropic.md and docs/anthropic-agents.md,
   not from the code.

   A case is data and comes from its seed alone. Every run uses the same
   seeds; SIM_SEED sets the first one and SIM_COUNT the number of cases per
   model. A failure prints its seed and the case with every operation left
   out that the failure does not need:

     SIM_SEED=42 SIM_COUNT=5000 bb test-anthropic"
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.agents :as ma]
            [tools.agents.anthropic.credentials :as creds]
            [tools.agents.anthropic.support :refer [err-type everything json-reply temp-dir]]
            [tools.agents.token :as token])
  (:import [java.io File]
           [java.nio.file Files LinkOption]
           [java.nio.file.attribute PosixFilePermissions]))

;; ---------------------------------------------------------------------------
;; Cases, seeds, shrinking
;; ---------------------------------------------------------------------------

(defn- env-long [k default] (or (some-> (System/getenv k) parse-long) default))

(def ^:private ^:dynamic ^java.util.Random *random* nil)

(defn- rint [n] (.nextInt *random* (int n)))
(defn- pct [n] (< (rint 100) n))
(defn- pick [xs] (nth xs (rint (count xs))))
(defn- times "n results of f, evaluated now." [n f] (vec (repeatedly n f)))

(defn- weighted
  "One of the keys of kvs, a flat vector of key and weight."
  [kvs]
  (loop [x (rint (reduce + (take-nth 2 (rest kvs)))), [k w & more] kvs]
    (if (< x w) k (recur (- x w) more))))

(defn- outcome "{:value v} or {:error e}." [f]
  (try {:value (f)} (catch Exception e {:error e})))

(defn- checked
  "The problem check finds in the case, or nil; what check throws is one too."
  [check c]
  (try (check c)
       (catch Exception e {:kind [:check-threw (str e)]})))

(defn- without [v i] (into (subvec v 0 i) (subvec v (inc i))))

(defn- shrunk
  "c with every operation left out that the same kind of problem does not need."
  [check c]
  (let [kind (:kind (checked check c))]
    (loop [c c, i (dec (count (:ops c)))]
      (if (neg? i)
        c
        (let [smaller (update c :ops without i)]
          (recur (if (= kind (:kind (checked check smaller))) smaller c) (dec i)))))))

(defn- simulate
  "Check cases of (generate), each from its own seed, up to the first problem."
  [generate check cases]
  (let [first-seed (env-long "SIM_SEED" 2153)]
    (doseq [seed (range first-seed (+ first-seed (env-long "SIM_COUNT" cases)))
            :let [c (binding [*random* (java.util.Random. (* 1000003 (inc seed)))] (generate))
                  problem (checked check c)]
            :while (or (nil? problem)
                       (let [small (shrunk check c)]
                         (is (nil? problem) (str "seed " seed "\nshrunk case " (pr-str small)
                                                 "\nits problem " (pr-str (checked check small))))
                         false))]
      nil)
    (is true "every case ran")))

;; ---------------------------------------------------------------------------
;; 1. A streamed message
;; ---------------------------------------------------------------------------

(defn- delta [i m] {"type" "content_block_delta" "index" i "delta" m})

(defn- new-block [i kind]
  {"type" "content_block_start" "index" i
   "content_block" (case kind
                     "text"     {"type" "text" "text" (pick ["" "s"])}
                     "thinking" {"type" "thinking" "thinking" "" "signature" ""}
                     "newkind"  {"type" "newkind" "v" i}
                     {"type" kind "id" (str "t" i) "name" "n" "input" {}})})

(defn- block-events [i kind]
  (conj (case kind
          "text"     (times (rint 4) #(delta i (if (pct 25)
                                                 {"type" "citations_delta" "citation" {"c" (rint 9)}}
                                                 {"type" "text_delta" "text" (pick ["a" "b\"" "" (str (char 233))])})))
          "thinking" (conj (times (rint 3) #(delta i {"type" "thinking_delta" "thinking" (pick ["x" "y"])}))
                           (delta i {"type" "signature_delta" "signature" "sig"}))
          "newkind"  [(delta i {"type" "newdelta" "z" 1})]
          (let [json (pick ["" "{}" "{\"a\":[1,2]}" "{\"q\":\"x\\n\\\"y\"}" "{\"bad\":"])
                cut  (rint (inc (count json)))]
            [(delta i {"type" "input_json_delta" "partial_json" (subs json 0 cut)})
             (delta i {"type" "input_json_delta" "partial_json" (subs json cut)})]))
        {"type" "content_block_stop" "index" i}))

(defn- interleaved "The queues merged at random, each in its own order." [queues]
  (loop [out [], queues queues]
    (let [open (filterv #(seq (queues %)) (range (count queues)))]
      (if (empty? open)
        out
        (let [q (pick open)] (recur (conj out (first (queues q))) (update queues q (comp vec rest))))))))

(defn- message-delta []
  (cond-> {"type" "message_delta"
           "delta" (cond-> {}
                     (pct 80) (assoc "stop_reason" (pick ["end_turn" "tool_use"]))
                     (pct 30) (assoc "stop_sequence" (pick [nil "X"]))
                     (pct 20) (assoc "container" (pick [nil {"id" "c"}])))}
    (pct 85) (assoc "usage" (cond-> {}
                              (pct 85) (assoc "output_tokens" (pick [nil 0 7 50]))
                              (pct 30) (assoc "input_tokens" (pick [nil 0 7]))
                              (pct 20) (assoc "server_tool_use" (pick [nil {"web" 1}]))))))

(def ^:private odd-events
  [nil 5 {} {"type" nil} {"type" "ping"} {"type" "content_block_start" "index" 0} {"type" "content_block_delta" "index" 0}
   {"type" "content_block_delta" "index" 0 "delta" 5} (delta 0 {"type" "text_delta"})
   (delta 0 {"type" "input_json_delta" "partial_json" 5}) {"type" "message_start"} {"type" "message_start" "message" {"content" 5}}
   {"type" "message_start" "message" {"usage" 5}} {"type" "message_start" "message" {"id" "m2"}} {"type" "message_delta"}
   {"type" "message_delta" "delta" 5} {"type" "message_delta" "usage" [1]}])

(defn- generate-message []
  (let [kinds  (times (rint 4) #(pick ["text" "thinking" "tool_use" "server_tool_use" "newkind"]))
        starts (vec (map-indexed new-block kinds))
        rest-  (vec (map-indexed block-events kinds))
        blocks (if (pct 40) (into starts (interleaved rest-)) (vec (mapcat cons starts rest-)))
        events (-> [{"type" "message_start"
                     "message" {"id" "m" "role" "assistant" "content" [] "stop_reason" nil "stop_sequence" nil
                                "usage" {"input_tokens" 5 "output_tokens" 1}}}]
                   (into blocks)
                   (into (times (weighted [0 1 1 6 2 2]) message-delta))
                   (conj {"type" "message_stop"}))
        v      (vec (mapcat #(if (pct 10) [(pick [{"type" "ping"} {"type" "future"} (delta 0 {"type" "text_delta" "text" "W"})]) %] [%])
                            events))
        i      (rint (count v))]
    {:ops (case (weighted [:none 35 :cut 20 :drop 10 :repeat 10 :swap 10 :index 8 :error 5 :odd 12])
            :none v
            :cut (subvec v 0 i)
            :drop (without v i)
            :repeat (into (conj (subvec v 0 (inc i)) (v i)) (subvec v (inc i)))
            :swap (let [j (rint (count v))] (assoc v i (v j) j (v i)))
            :index (if (contains? (v i) "index") (assoc-in v [i "index"] (pick [-1 7 1.5 nil "0"])) v)
            :error (assoc v i {"type" "error" "error" {"type" "overloaded_error" "message" "o"}})
            :odd (assoc v i (pick odd-events)))}))

(defn- list-or-absent? [x] (or (nil? x) (sequential? x)))
(defn- map-or-absent? [x] (or (nil? x) (map? x)))

(defn- message-model
  "The table of docs/anthropic.md, Accumulating, and accumulate_event of the
   SDK where it is silent: {:error type} or {:message :complete}. Tool input is collected per block and parsed at its stop."
  [events]
  (let [fail    (fn [k] (reduced {:error (keyword "tools.agents.anthropic.error" k)}))
        invalid #(fail "invalid-response")
        step
        (fn [{:keys [message inputs complete] :as state} ev]
          (let [ev    (if (map? ev) ev {})
                type  (get ev "type")
                i     (get ev "index")
                block (when (and message (integer? i) (<= 0 i)) (get-in message ["content" i]))
                d     (get ev "delta")
                then  #(assoc-in state (into [:message "content" i] %1) %2)]
            (cond
              complete state
              (= type "error") (fail "overloaded")

              (and (= type "message_start") (nil? message)) ; a second one is ignored, as in the SDK
              (let [m (get ev "message")]
                (if (and (map? m) (list-or-absent? (get m "content")) (map-or-absent? (get m "usage")))
                  {:message (assoc m "content" (vec (get m "content"))) :inputs {} :complete false}
                  (invalid)))

              (not (contains? #{"content_block_start" "content_block_delta" "content_block_stop" "message_delta" "message_stop"} type))
              state

              (nil? message) (invalid)

              (= type "content_block_start")
              (if (and (integer? i) (= i (count (get message "content"))) (map? (get ev "content_block")))
                (update-in state [:message "content"] conj (get ev "content_block"))
                (invalid))

              (= type "message_stop") (assoc state :complete true)

              (= type "message_delta")
              (let [u (get ev "usage")]
                (if (and (map-or-absent? d) (map-or-absent? u))
                  (assoc state :message
                         (cond-> (merge message (select-keys d ["stop_reason" "stop_sequence" "stop_details"]))
                           (some? (get d "container")) (assoc "container" (get d "container"))
                           (some some? (vals u)) (update "usage" merge (into {} (filter (comp some? val) u)))))
                  (invalid)))

              (nil? block) (invalid)

              (= type "content_block_delta")
              (let [d (if (map? d) d {})]
                (condp = [(get d "type") (get block "type")]
                  ["text_delta" "text"]             (then ["text"] (str (get block "text") (get d "text")))
                  ["citations_delta" "text"]        (then ["citations"] (conj (get block "citations" []) (get d "citation")))
                  ["thinking_delta" "thinking"]     (then ["thinking"] (str (get block "thinking") (get d "thinking")))
                  ["signature_delta" "thinking"]    (then ["signature"] (get d "signature"))
                  ["input_json_delta" "tool_use"]   (update-in state [:inputs i] str (get d "partial_json"))
                  ["input_json_delta" "server_tool_use"] (update-in state [:inputs i] str (get d "partial_json"))
                  state))

              :else ; content_block_stop
              (let [json (get inputs i)
                    {:keys [value error]} (when (seq json) (outcome #(a/read-json json)))]
                (cond
                  (empty? json) state
                  error         (fail "json-parse")
                  :else         (update (then ["input"] value) :inputs dissoc i))))))
        {:keys [error message complete]} (reduce step {:message nil :inputs {} :complete false} events)]
    (if error {:error error} {:message message :complete complete})))

(defn- sse [events]
  (str/join (map #(str "event: " (get % "type") "\ndata: " (a/write-json %) "\n\n") events)))

(defn- check-message [{:keys [ops]}]
  (let [summary (fn [{:keys [value error]}]
                  (if error {:error (err-type error)} {:message value :complete (a/stream-complete? value)}))
        want    (message-model ops)
        got     (summary (outcome #(a/accumulate-stream ops)))]
    (cond
      (not= want got) {:kind [:accumulate (:error want) (:error got)] :want want :got got}
      (every? #(string? (get % "type")) ops)
      (let [client   (a/client {:api-key "k" :http (constantly {:status 200 :headers {} :body (sse ops)})})
            streamed (summary (outcome #(a/accumulate-stream (a/messages-stream client {}))))]
        (when (not= want streamed) {:kind [:over-the-wire (:error want) (:error streamed)] :want want :got streamed})))))

(deftest accumulated-message-simulation (simulate generate-message check-message 600))

;; ---------------------------------------------------------------------------
;; 2. A session: await-idle, resume-stream, await-resumed
;; ---------------------------------------------------------------------------

(def ^:private ended #{"session.status_terminated" "session.deleted"})
(def ^:private settled (conj ended "session.status_idle"))
(def ^:private status-types (conj settled "session.status_running" "session.status_rescheduled"))
(def ^:private starting #{"user.message" "user.custom_tool_result" "user.tool_confirmation"})

(defn- session-turn [event]
  (vec (concat
        [(event "user.message" {}) (event "session.status_running" {})]
        (mapcat (fn [_]
                  (case (weighted [:message 6 :tool 3 :error 3 :reschedule 2 :thread 2 :no-id 1 :interrupt 1])
                    :message    [(event "agent.message" {})]
                    :tool       [(event "agent.custom_tool_use" {})]
                    :error      (let [e (event "session.error" {})]
                                  [(assoc e "error" {"type" "x" "message" (str "message of " (get e "id"))
                                                     "retry_status" {"type" (weighted ["retrying" 6 "exhausted" 3 "terminal" 1])}})])
                    :reschedule [(event "session.status_rescheduled" {}) (event "session.status_running" {})]
                    :thread     [(event "session.thread_status_idle" {"stop_reason" {"type" "end_turn"}})]
                    :no-id      [(dissoc (event "span.x" {}) "id")]
                    :interrupt  [(event "user.interrupt" {})]))
                (range (rint 6)))
        (case (weighted [:idle 80 :terminated 5 :deleted 3 :none 12])
          :idle       (let [reason (weighted ["end_turn" 8 "requires_action" 5 "retries_exhausted" 3 "refusal" 1 "budget_reached" 1 "new" 1])]
                        (cond-> [(event "session.status_idle" {"stop_reason" {"type" reason}})]
                          (and (= reason "requires_action") (pct 70))
                          (conj (event (pick ["user.custom_tool_result" "user.tool_confirmation"]) {}))
                          (pct 15) (conj (event "user.interrupt" {}))))
          :terminated [(event "session.status_terminated" {})]
          :deleted    [(event "session.deleted" {})]
          :none       nil))))

(defn- generate-session []
  (let [n     (atom 0)
        event (fn [type more] (merge {"type" type "id" (str "e" (swap! n inc))} more))
        log   (vec (mapcat (fn [_] (session-turn event)) (range (inc (rint 4)))))
        end   (first (keep-indexed (fn [i e] (when (ended (get e "type")) i)) log))
        log   (if end (subvec log 0 (inc end)) log)
        open  (rint (inc (count log)))]
    ;; The stream opens at event :open; the history is listed at :listed.
    {:ops log :open open :listed (+ open (rint (inc (- (count log) open)))) :page (inc (rint 5))
     :repeats (rint 40) :previews (pct 30) :swap (when (pct 15) (rint 1000)) :cut (when (pct 25) (rint 100)) :seed (rint 1000000)}))

(defn- sent-events
  "What the stream delivers of events: previews, repeats, two swapped."
  [events {:keys [repeats previews swap seed]}]
  (binding [*random* (java.util.Random. seed)]
    (let [v (vec (mapcat (fn [e]
                           (let [id (get e "id")]
                             (concat (when (and previews (= "agent.message" (get e "type")))
                                       [{"type" "event_start" "id" id} {"type" "event_delta" "id" id}])
                                     [e]
                                     (when (and id (pct repeats)) [e]))))
                         events))]
      (if (and swap (> (count v) 1))
        (let [i (mod swap (dec (count v)))] (assoc v i (v (inc i)) (inc i) (v i)))
        v))))

(defn- idle-model
  "The table of docs/anthropic-agents.md: [result id-of-the-event message-of-the-error]."
  [events]
  (loop [[e & more :as left] events, error nil]
    (if (empty? left)
      [:stream-truncated nil nil]
      (let [type (get e "type"), id (get e "id"), message (get-in e ["error" "message"])]
        (cond
          (= type "session.error") (if (= "terminal" (get-in e ["error" "retry_status" "type"]))
                                     [:session-error id message]
                                     (recur more message))
          (ended type) [:session-terminated id error]
          (= type "session.status_idle") (case (get-in e ["stop_reason" "type"])
                                           "retries_exhausted" [:turn-failed id error]
                                           "budget_reached"    [:budget-reached id nil]
                                           "refusal"           [:turn-refused id nil]
                                           [:returned id nil])
          :else (recur more error))))))

(defn- idle-result [{:keys [value error]}]
  (if error
    (let [d (ex-data error)] [(some-> (:type d) name keyword) (get-in d [:event "id"]) (get-in d [:error "message"])])
    [:returned (get value "id") nil]))

(defn- last-position [pred v] (last (keep-indexed (fn [i e] (when (pred (get e "type")) i)) v)))

(defn- resumed-model
  "What await-resumed must do with this history and the events delivered live."
  [history live]
  (let [end     (last-position settled history)
        after   (subvec history (if end (inc end) 0))
        running (or (nil? end) (some #(status-types (get % "type")) after)
                    (and (= "session.status_idle" (get-in history [end "type"])) (some #(starting (get % "type")) after)))]
    (if running
      (idle-model (concat after live))
      (let [previous (last-position settled (subvec history 0 end))]
        (idle-model (subvec history (if previous (inc previous) 0) (inc end)))))))

(defn- check-session [{:keys [ops open listed page cut swap] :as c}]
  (let [open    (min open (count ops))
        history (subvec ops 0 (max open (min listed (count ops))))
        body    (sse (sent-events (subvec ops open) c))
        body    (if cut (subs body 0 (quot (* cut (count body)) 100)) body)
        asked   (atom [])
        http    (fn [{:keys [url query]}]
                  (swap! asked conj (if (str/includes? url "/stream") :stream :list))
                  (if (str/includes? url "/stream")
                    {:status 200 :headers {} :body body}
                    (let [i (or (some-> (get query "page") parse-long) 0), j (min (count history) (+ i page))]
                      (json-reply {"data" (subvec history i j) "next_page" (when (< j (count history)) (str j))}))))
        client  (a/client {:api-key "k" :http http})
        resumed (ma/resume-stream client "s")
        live    (vec (remove #(#{"event_start" "event_delta"} (get % "type")) (into [] (:stream resumed))))
        ids     (keep #(get % "id") live)
        old     (set (keep #(get % "id") history))
        new-ids (remove old (keep #(get % "id") (subvec ops open)))
        waited  (idle-result (outcome #(ma/await-idle ops)))
        woken   (idle-result (outcome #(ma/await-resumed (ma/resume-stream client "s"))))]
    (cond
      (not= [:stream :list] (take 2 @asked))        {:kind :stream-not-opened-first}
      (not= history (:history resumed))             {:kind :history}
      (and (seq ids) (not (apply distinct? ids)))   {:kind :delivered-twice :ids ids}
      (some old ids)                                {:kind :already-in-the-history :ids ids}
      (and (not swap) (not= ids (take (count ids) new-ids))) {:kind :order :ids ids :want new-ids}
      (and (not cut) (not= (set ids) (set new-ids))) {:kind :missing :ids ids :want new-ids}
      (not= (idle-model ops) waited)                {:kind [:await-idle (first (idle-model ops)) (first waited)] :want (idle-model ops) :got waited}
      (not= (resumed-model history live) woken)     (let [want (resumed-model history live)]
                                                      {:kind [:await-resumed (first want) (first woken)] :want want :got woken}))))

(deftest resumed-session-simulation (simulate generate-session check-session 400))

;; ---------------------------------------------------------------------------
;; Files of the next two
;; ---------------------------------------------------------------------------

(defn- file ^File [& parts] (File. ^String (str/join "/" parts)))
(defn- chmod! [f mode] (Files/setPosixFilePermissions (.toPath (file f)) (PosixFilePermissions/fromString mode)))
(defn- mode-of [f] (PosixFilePermissions/toString (Files/getPosixFilePermissions (.toPath (file f)) (make-array LinkOption 0))))

(defn- put! [dir sub profile content]
  (let [f (file dir sub (str profile ".json"))]
    (.mkdirs (.getParentFile f))
    (spit f (if (string? content) content (a/write-json content)))
    (chmod! f "rw-------")))

(defn- delete-all! [f]
  (run! delete-all! (.listFiles (file f)))
  (.delete (file f)))

;; ---------------------------------------------------------------------------
;; 3. The credential chain
;; ---------------------------------------------------------------------------

(def ^:private environment
  {"ANTHROPIC_API_KEY"             [nil nil nil nil nil "" "  " "EK"]
   "ANTHROPIC_AUTH_TOKEN"          [nil nil nil nil nil "" "  " "ET"]
   "ANTHROPIC_PROFILE"             [nil nil nil nil nil nil nil "" "  " "work" "work" "gone" "../x"]
   "ANTHROPIC_CONFIG_DIR"          [nil nil nil nil "" "  " :dir]
   "ANTHROPIC_FEDERATION_RULE_ID"  [nil "" "r" "r" "r"]
   "ANTHROPIC_ORGANIZATION_ID"     [nil "" "o" "o" "o"]
   "ANTHROPIC_IDENTITY_TOKEN"      [nil "" "  " "J" "J"]
   "ANTHROPIC_IDENTITY_TOKEN_FILE" [nil nil "" :jwt]
   "ANTHROPIC_BASE_URL"            [nil nil nil nil "" "  " "https://env.example" "https://env.example/" "http://clear.example"]
   "ANTHROPIC_WORKSPACE_ID"        [nil nil "" "wenv"]})

(def ^:private profiles
  (let [oauth {"authentication" {"type" "user_oauth"}}]
    [nil nil "{" "[]" {} oauth {"authentication" {"type" "weird"}}
     (assoc oauth "base_url" "https://profile.example" "workspace_id" "wp") (assoc oauth "base_url" "http://clear.example")
     {"authentication" {"type" "user_oauth" "client_id" "c"}}
     {"organization_id" "po" "authentication" {"type" "oidc_federation" "federation_rule_id" "pr"
                                               "identity_token" {"source" "file" "path" :jwt}}}]))

(def ^:private option-sets
  [[] 70 [:api-key] 5 [:auth-token] 4 [:api-key :auth-token] 4 [:profile] 8 [:profile :api-key] 3 [:source] 3
   [:source :profile] 2 [:source :auth-token] 1])

(defn- generate-chain []
  {:ops (vec (concat (for [[k values] environment :let [v (pick values)] :when v] [:env k v])
                     (for [o (weighted option-sets)] [:option o])
                     (when (pct 20) [[:base-url (pick ["https://option.example" "http://clear.example"])]])
                     (for [where [:home :dir] nm ["default" "work"] :let [p (pick profiles)] :when p] [:profile where nm p])
                     (for [where [:home :dir] :when (pct 12)] [:active where (pick ["work" " work\n" "  " "gone" "../x"])])))})

(defn- chain-model
  "The table of docs/anthropic.md, Credential resolution: [:error type],
   [:first-request type] or [:key|:bearer value base-url workspace]."
  [ops]
  (let [of        (fn [k] (filter #(= k (first %)) ops))
        env       (into {} (for [[_ k v] (of :env) :when (not (and (string? v) (str/blank? v)))] [k v]))
        option?   (set (map second (of :option)))
        given     (or (second (first (of :base-url))) (env "ANTHROPIC_BASE_URL"))
        clear?    #(boolean (some-> % (str/starts-with? "http:")))
        url       (fn [config] (str/replace (or given (get config "base_url") "https://api.anthropic.com") #"/$" ""))
        where     (if (env "ANTHROPIC_CONFIG_DIR") :dir :home)
        active    (some (fn [[_ w s]] (when (and (= w where) (not (str/blank? s))) (str/trim s))) (of :active))
        config-of (fn [nm] (some (fn [[_ w n p]] (when (= [w n] [where nm]) p)) (of :profile)))
        profile   (fn [nm]
                    (let [p (config-of nm), auth (when (map? p) (get p "authentication")), owner (str (name where) "-" nm)]
                      ;; The refresh goes to the profile's base_url, which the
                      ;; environment fills in when the file has none.
                      (if (or (not (map? auth)) (clear? given) (clear? (or (get p "base_url") (env "ANTHROPIC_BASE_URL"))))
                        [:error "profile"]
                        (case (get auth "type")
                          "user_oauth" [:bearer (str (if (get auth "client_id") "REFRESHED-RT-" "DISK-") owner) (url p)
                                        (or (get p "workspace_id") (env "ANTHROPIC_WORKSPACE_ID"))]
                          "oidc_federation" [:bearer "WIF-FILEJWT-pr" (url p) nil]
                          [:first-request "profile"]))))
        conflict? (fn [o others] (and (option? o) (some option? others)))]
    (cond
      (or (conflict? :source [:profile :api-key :auth-token]) (conflict? :profile [:api-key :auth-token])) [:error "invalid-credentials"]
      (option? :source)     [:bearer "SOURCE" (url nil) nil]
      (option? :profile)    (profile "work")
      (option? :api-key)    [:key "OK" (url nil) nil]
      (option? :auth-token) [:bearer "OT" (url nil) nil]
      (env "ANTHROPIC_API_KEY")    [:key "EK" (url nil) nil]
      (env "ANTHROPIC_AUTH_TOKEN") [:bearer "ET" (url nil) nil]
      (or (env "ANTHROPIC_PROFILE") (env "ANTHROPIC_CONFIG_DIR") active) (profile (or (env "ANTHROPIC_PROFILE") active "default"))

      (and (env "ANTHROPIC_FEDERATION_RULE_ID") (env "ANTHROPIC_ORGANIZATION_ID")
           (or (env "ANTHROPIC_IDENTITY_TOKEN_FILE") (env "ANTHROPIC_IDENTITY_TOKEN")))
      (if (clear? given)
        [:error "invalid-credentials"]
        [:bearer (str "WIF-" (if (env "ANTHROPIC_IDENTITY_TOKEN_FILE") "FILEJWT" "J") "-r") (url nil) nil])

      (nil? (config-of "default")) [:error "missing-credentials"]
      (clear? given)               [:error "profile"]
      :else (let [r (profile "default")] (if (= :error (first r)) [:error "missing-credentials"] r)))))

(defn- chain-result
  "What the client built from ops does with its first request, in root."
  [ops root]
  (let [dirs {:home (str root "/home/.config/anthropic") :dir (str root "/config")}
        jwt  (str root "/jwt")
        real #(case % :dir (:dir dirs) :jwt jwt %)
        path ["authentication" "identity_token" "path"]
        sent (atom nil)
        http (fn [{:keys [url body] :as req}]
               (if (str/ends-with? url "/oauth/token")
                 (let [b (a/read-json body)]
                   (json-reply {"expires_in" 600
                                "access_token" (if-let [r (get b "refresh_token")]
                                                 (str "REFRESHED-" r)
                                                 (str "WIF-" (get b "assertion") "-" (get b "federation_rule_id")))}))
                 (do (reset! sent req) (json-reply {}))))
        opts (reduce (fn [opts [op x]]
                       (case op
                         :base-url (assoc opts :base-url x)
                         :option   (case x
                                     :api-key    (assoc opts :api-key "OK")
                                     :auth-token (assoc opts :auth-token "OT")
                                     :profile    (assoc opts :profile "work")
                                     :source     (assoc opts :credential-source
                                                        (token/token-cache {:fetch! (constantly {:token "SOURCE" :expires-at nil})})))
                         opts))
                     {:http http :max-retries 0} ops)
        env  (into {} (for [[op k v] ops :when (= :env op)] [k (real v)]))]
    (run! #(.mkdirs (file %)) (vals dirs))
    (spit jwt "FILEJWT\n")
    (doseq [[op where x p] ops]
      (case op
        :active  (spit (file (dirs where) "active_config") x)
        :profile (do (put! (dirs where) "configs" x (if (and (map? p) (get-in p path)) (update-in p path real) p))
                     (when-not (get-in (if (map? p) p {}) path)
                       (put! (dirs where) "credentials" x {"access_token" (str "DISK-" (name where) "-" x) "expires_at" 1
                                                           "refresh_token" (str "RT-" (name where) "-" x)})))
        nil))
    (with-redefs [a/getenv env, a/user-home (constantly (str root "/home"))]
      (let [{client :value e :error} (outcome #(a/client opts))]
        (if e
          [:error (some-> (err-type e) name)]
          (if-let [e (:error (outcome #(a/messages-create client {})))]
            [:first-request (some-> (err-type e) name)]
            (let [{:keys [url] {k "x-api-key" bearer "authorization" ws "anthropic-workspace-id"} :headers} @sent]
              [(if k :key :bearer) (or k (str/replace bearer "Bearer " "")) (str/replace url "/v1/messages" "") ws])))))))

(defn- check-chain [{:keys [ops]}]
  (let [root (temp-dir)]
    (try
      (let [want (chain-model ops), got (chain-result ops root)]
        (when (not= want got) {:kind [:chain (take 2 want) (take 2 got)] :want want :got got}))
      (finally (delete-all! root)))))

(deftest credential-chain-simulation (simulate generate-chain check-chain 250))

;; ---------------------------------------------------------------------------
;; 4. Tokens that expire: file, server and clock change between the calls
;; ---------------------------------------------------------------------------

(defn- generate-refresh []
  {:kind (pick [:user-oauth :user-oauth :oidc])
   :ops  (times (+ 3 (rint 22))
                #(let [op (weighted [:token 30 :advance 22 :back 5 :invalidate 10 :server 18 :login 5 :lock 5 :unlock 5 :callers 8 :restart 4 :interrupted 10])]
                   (case op
                     :advance [op (pick [1 30 100 299 400 700 5000])]
                     :back    [op (pick [1 100 1000 100000])]
                     :server  [op (weighted [:ok 8 :keep 3 500 2 429 1 401 2 400 1 :cut 1 :no-lifetime 1 :down 1])]
                     :callers [op (+ 2 (rint 5))]
                     :interrupted [op (rint 4) (pick [:before-the-answer :after-the-answer])]
                     [op])))})

(defn- token-endpoint
  "[http state]: a token endpoint that rotates refresh tokens and, for
   user-oauth, knows only the last one. state is {:n issued so far, :valid the
   refresh token, :answer how it answers, :posts, :secrets seen so far}."
  [kind]
  (let [state (atom {:n 0 :valid "RT0x" :answer :ok :posts 0 :secrets #{"RT0x" "AT0x" "JWTx"}})]
    [(fn [{:keys [body]}]
       (let [{sent "refresh_token" jwt "assertion"} (a/read-json body)
             {:keys [answer valid]} (swap! state update :posts inc)
             denied (fn [status why] (json-reply status {"error" "invalid_grant" "error_description" why}))]
         (cond
           (= answer :down)    (throw (java.net.ConnectException. "down"))
           (integer? answer)   (denied answer (str "no " (or sent jwt)))
           (and (= kind :user-oauth) (not= sent valid)) (denied 400 (str "stale " sent))
           :else
           (let [rotates (and (= kind :user-oauth) (not= answer :keep))
                 {:keys [n]} (swap! state (fn [{:keys [n] :as s}]
                                            (let [n (inc n), rt (str "RT" n "x")]
                                              (-> (cond-> (assoc s :n n) rotates (assoc :valid rt))
                                                  (update :secrets conj (str "AT" n "x") rt)))))]
             (if (= answer :cut)
               (json-reply (str "{\"access_token\":\"AT" n "x\",\"refresh_tok"))
               (json-reply (cond-> {"access_token" (str "AT" n "x")}
                             (not= answer :no-lifetime) (assoc "expires_in" 600)
                             rotates (assoc "refresh_token" (str "RT" n "x")))))))))
     state]))

(defn- seconds [ms] (quot ms 1000))

(defn- expected-fetch
  "What the next token! must do in world w: {:result, :posts, :world}. w has
   :kind, :now, :disk {:token :expires (s) :refresh}, :cache {:token :at
   :expires (ms)} or nil, :force, :locked."
  [{:keys [kind now disk cache force locked] :as w} {:keys [answer n valid]}]
  (let [oauth?  (= kind :user-oauth)
        fails   (fn [type posts] {:result [:error type] :posts posts :world w})
        serve   (fn [w token expires posts] {:result [:ok token] :posts posts
                                             :world (assoc w :last token :cache {:token token :at now :expires expires})})
        window  (fn [{:keys [at expires]}] (- expires (min 120000 (quot (max 0 (- expires at)) 2))))]
    (cond
      ;; A clock behind the time of the fetch makes the token stale (R29).
      (and cache (<= (:at cache) now) (< now (window cache)))
      {:result [:ok (:token cache)] :posts 0 :world w}

      (and (not force) (< now (- (* 1000 (:expires disk)) (if oauth? 0 30000))))
      (serve w (:token disk) (* 1000 (:expires disk)) 0)

      (= answer 401) (fails "token-exchange" (if oauth? 1 2))
      (or (integer? answer) (#{:down :cut} answer) (and oauth? (not= valid (:refresh disk))) (and (not oauth?) (= answer :no-lifetime)))
      (fails "token-exchange" 1)
      (and locked oauth?) (fails "profile" 1) ; the new tokens could not be stored

      :else
      (let [token   (str "AT" (inc n) "x")
            expires (+ (seconds now) (if (= answer :no-lifetime) 3600 600))]
        (serve (cond-> (assoc w :force false)
                 (not locked) (assoc :disk {:token token :expires expires
                                            :refresh (if (and oauth? (not= answer :keep)) (str "RT" (inc n) "x") (:refresh disk))}))
               token (if oauth? (* 1000 expires) (+ now 600000)) 1)))))

(defn- put-credentials! [dir kind {:keys [token expires refresh]}]
  (put! dir "credentials" "p" (cond-> {"version" "1.0" "type" "oauth_token" "access_token" token "expires_at" expires "unknown" "kept"}
                                (= kind :user-oauth) (assoc "refresh_token" refresh))))

(defn- file-problem
  "What is wrong with the credentials file, or its directory, for this world."
  [dir {:keys [kind disk]}]
  (let [f (file dir "credentials" "p.json")
        {:strs [access_token expires_at refresh_token unknown]} (:value (outcome #(a/read-json (slurp f))))]
    (cond
      (not= "rw-------" (mode-of f)) :mode
      (not= ["p.json"] (vec (.list (file dir "credentials")))) :left-over
      (not= "kept" unknown) :unknown-field-lost
      (not= [(:token disk) (:expires disk)] [access_token expires_at]) :tokens
      (and (= kind :user-oauth) (not= (:refresh disk) refresh_token)) :refresh-token)))

(defn- check-refresh [{:keys [kind ops]}]
  (let [dir    (temp-dir)
        lock!  #(chmod! (file dir "credentials") (if % "r-x------" "rwx------"))
        [answer server] (token-endpoint kind)
        gate   (atom nil) ; while it is set, the server takes a request and does not answer
        http   (fn [req]
                 (when-let [{:keys [arrived release]} @gate] (deliver arrived true) @release)
                 (answer req))
        clock  (atom 1766500000000)
        source #(:credential-source (creds/profile-source {:profile "p" :config-dir dir :getenv {} :http-fn http
                                                           :now-ms (fn [] @clock)}))
        call   (fn [src] (let [{:keys [value error]} (outcome #(token/token! src))]
                           {:result (if error [:error (some-> (err-type error) name)] [:ok value])
                            :leak   (when error (let [text (everything error)] (some #(when (str/includes? text %) %) (:secrets @server))))}))
        ask    (fn [{:keys [src] :as w} callers]
                 (let [{:keys [result posts world]} (expected-fetch (assoc w :now @clock) @server)
                       before  (:posts @server)
                       answers (if (= 1 callers) [(call src)] (mapv deref (mapv (fn [_] (future (call src))) (range callers))))
                       posted  (- (:posts @server) before)
                       kinds   [kind (:answer @server) (first result)]
                       ;; A caller that comes after a failure asks again, and
                       ;; may fail for another reason: the refresh token is used up.
                       again?  (and (> callers 1) (= :error (first result)))]
                   (cond
                     (some :leak answers) {:problem {:kind [:leak kinds] :leaked (some :leak answers)}}
                     (not (and (some #(= result (:result %)) answers)
                               (every? #(if again? (= :error (first (:result %))) (= result (:result %))) answers)))
                     {:problem {:kind [:result kinds] :want result :got answers}}
                     (if again? (< posted posts) (not= posted posts))
                     {:problem {:kind [:posts kinds] :want posts :got posted}}
                     :else world)))
        ;; One caller is interrupted while the server has not answered yet;
        ;; the others come before or after the answer. What it began is done
        ;; to its end, once, and theirs (R81).
        interrupted
        (fn [{:keys [src] :as w} others when-]
          (let [{:keys [result posts world]} (expected-fetch (assoc w :now @clock) @server)
                before  (:posts @server)
                g       (reset! gate {:arrived (promise) :release (promise)})
                stopped (promise)
                thread  (doto (Thread. ^Runnable (fn [] (deliver stopped (outcome #(token/token! src))))) (.setDaemon true) (.start))
                _       (deref (:arrived g) 20000 nil)
                ask-all (fn [n] (mapv (fn [_] (future (call src))) (range n)))
                early   (when (= when- :before-the-answer) (ask-all others))
                _       (.interrupt thread)
                error   (:error (deref stopped 20000 nil))
                _       (do (reset! gate nil) (deliver (:release g) true))
                answers (mapv deref (into (vec early) (ask-all (if early 1 (inc others)))))
                posted  (- (:posts @server) before)
                failed? (= :error (first result))
                kinds   [(:answer @server) (first result)]]
            (cond
              (not (instance? InterruptedException error)) {:problem {:kind [:not-interrupted kinds] :got error}}
              (some :leak answers) {:problem {:kind [:leak kinds] :leaked (some :leak answers)}}
              (not (every? #(if failed? (= :error (first (:result %))) (= result (:result %))) answers))
              {:problem {:kind [:interrupted kinds] :want result :got answers}}
              (if failed? (< posted posts) (not= posted posts)) {:problem {:kind [:interrupted-posts kinds] :want posts :got posted}}
              :else world)))
        step   (fn [{:keys [src cache last] :as w} [op x when-]]
                 (case op
                   :advance    (do (swap! clock + (* 1000 x)) w)
                   :back       (do (swap! clock - (* 1000 x)) w)
                   :server     (do (swap! server assoc :answer x) w)
                   :lock       (do (lock! true) (assoc w :locked true))
                   :unlock     (do (lock! false) (assoc w :locked false))
                   :restart    (assoc w :src (source) :cache nil :force false :last nil)
                   :invalidate (do (token/invalidate! src (:token cache))
                                   (cond-> (assoc w :cache nil)
                                     (or (nil? cache) (= (:token cache) last)) (assoc :force true)))
                   :login      (if (:locked w)
                                 w
                                 (let [{:keys [n]} (swap! server (fn [{:keys [n] :as s}]
                                                                   (let [rt (str "RT" (inc n) "x")]
                                                                     (-> (assoc s :n (inc n) :valid rt)
                                                                         (update :secrets conj rt (str "AT" (inc n) "x"))))))
                                       disk {:token (str "AT" n "x") :expires (+ (seconds @clock) 600) :refresh (str "RT" n "x")}]
                                   (put-credentials! dir kind disk)
                                   (assoc w :disk disk)))
                   :token      (ask w 1)
                   :callers    (ask w x)
                   :interrupted (if (and (= kind :user-oauth) (pos? (:posts (expected-fetch (assoc w :now @clock) @server))))
                                  (interrupted w x when-)
                                  (ask w 1))))]
    (try
      (spit (file dir "jwt") "JWTx")
      (put! dir "configs" "p"
            (if (= kind :user-oauth)
              {"authentication" {"type" "user_oauth" "client_id" "c"}}
              {"organization_id" "o" "authentication" {"type" "oidc_federation" "federation_rule_id" "r"
                                                       "identity_token" {"source" "file" "path" (str (file dir "jwt"))}}}))
      (let [disk {:token "AT0x" :expires (+ (seconds @clock) 300) :refresh "RT0x"}]
        (put-credentials! dir kind disk)
        (:problem (reduce (fn [w op]
                            (let [w       (step w op)
                                  problem (or (:problem w)
                                              (when-let [p (file-problem dir w)] {:kind [:file p] :model (:disk w)}))]
                              (if problem (reduced {:problem (assoc problem :at op)}) w)))
                          {:kind kind :disk disk :cache nil :force false :locked false :last nil :src (source)}
                          ops)))
      (finally (lock! false) (delete-all! dir)))))

(deftest token-refresh-simulation (simulate generate-refresh check-refresh 200))
