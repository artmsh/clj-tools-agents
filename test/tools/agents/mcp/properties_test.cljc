(ns tools.agents.mcp.properties-test
  "Laws of the MCP client and server beside tools.agents.mcp.simulation, which
   has one fixed server: header values and annotations of any schema, URI
   templates against a matcher that tries every split, the same answer over
   every transport, input rounds, capabilities, and the order of a stream."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.client :as client]
            [tools.agents.mcp.http :as http]
            [tools.agents.mcp.server :as server]
            [tools.agents.mcp.stdio :as stdio]
            [tools.agents.simulation :as sim :refer [pick weighted many one-in? cover!]]
            [tools.agents.sse :as sse]
            [tools.agents.validate :as validate]))

(defn- err-type [e] (or (:type (ex-data e)) (class e)))
(defn- typed? [t] (and (keyword? t) (= "tools.agents.mcp.error" (namespace t))))

;; ---------------------------------------------------------------------------
;; Header values
;; ---------------------------------------------------------------------------

(defn- header-case [r]
  (weighted r [[4 (sim/text r 4)] [2 (str (pick r ["=?base64?" "=?BASE64?" ""]) (sim/text r 1) (pick r ["?=" "" "?"]))] [1 (pick r ["" " " "a " "\ta" "a\tb" "~"])]]))

(defn- check-header [text]
  (let [header  (http/encode-header-value text)
        [_ b64] (re-matches #"=\?base64\?(.*)\?=" header)]
    (cover! (if b64 :base64 :plain))
    (cond (not= text (http/decode-header-value header))      {:class :value :detail header}
          (not (http/header-safe? (or b64 header)))          {:class :unsafe :detail header}
          ;; A header is trimmed on its way, and a tab is refused by some.
          (not= header (str/trim header))                    {:class :trimmed :detail header}
          (validate/header-value-problem (str/replace header "\t" "")) {:class :unsendable :detail header}
          (and b64 (not= b64 (.encodeToString (java.util.Base64/getEncoder) (.getBytes ^String text "UTF-8")))) {:class :base64 :detail header}
          (and (nil? b64) (not= text header))                {:class :plain :detail header})))

(deftest a-value-goes-through-a-header-and-back
  (sim/check! "mcp, header values" {:gen header-case :check check-header :smaller sim/smaller :n 1000}))

(defn- strict-text
  "The text whose UTF-8 bytes s is the Base64 of, or nil. The JDK's decoder
   puts a replacement character for bytes that are no UTF-8."
  [^String s]
  (when-let [bytes (try (.decode (java.util.Base64/getDecoder) s) (catch IllegalArgumentException _ nil))]
    (let [text (String. ^bytes bytes "UTF-8")]
      (when (= (seq bytes) (seq (.getBytes text "UTF-8"))) text))))

(deftest a-header-value-that-is-no-base64-of-utf-8-is-refused
  (sim/check! "mcp, damaged base64"
              {:gen     (fn [r]
                          (let [bytes (byte-array (map unchecked-byte (many r 0 4 #(pick r [0x61 0x2f 0xc0 0xaf 0xc3 0xa9 0xe2 0x82 0xac 0xed 0xa0 0x80 0xf0 0x9f 0xff]))))
                                s     (.encodeToString (java.util.Base64/getEncoder) bytes)
                                at    (.nextInt ^java.util.Random r (inc (count s)))]
                            (str (subs s 0 at) (pick r ["" "" "" "=" "A" "*"]) (subs s at))))
               :check   (fn [s]
                          (let [want (strict-text s)
                                got  (try (http/base64-decode s) (catch Throwable e (err-type e)))]
                            (cover! (if want :text :refused))
                            (when-not (= (or want :tools.agents.mcp.error/invalid-base64) got)
                              {:class (if want :refused (if (string? got) :accepted :untyped)) :detail [want got]})))
               :smaller sim/smaller
               :n       500}))

(deftest a-header-that-another-reader-takes-for-something-else-is-refused
  (let [srv  (server/server {:name "s" :tools [{:name "t" :input-schema {"type" "object" "properties" {"f" {"type" "string" "x-mcp-header" "F"}}} :handler (fn [_ _] "ran")}]})
        post (fn [value header]
               (let [m (mcp/request 1 "tools/call" {"name" "t" "arguments" {"f" value} "_meta" (mcp/request-meta {})})]
                 (:status (http/handle-http srv {:request-method :post :headers (assoc (http/request-headers m) "Mcp-Param-F" header) :body (mcp/write-json m)}))))]
    (is (= 200 (post "/" "=?base64?Lw==?=")))
    (is (= 200 (post "/" "=?base64?Lw?=")) "without its padding")
    (is (= 400 (post "/" "=?base64?wK8=?=")) "an overlong form of /")
    (is (= 400 (post "abc" "=?base64?YW=Jj?=")) "padding in the middle")
    (is (= 400 (post "x" "=?base64?/w==?=")) "no UTF-8")))

;; ---------------------------------------------------------------------------
;; Annotations: what the client mirrors is what the server checks
;; ---------------------------------------------------------------------------

(def ^:private names ["a" "b" "a-b" "a_b" "é" "properties" "x y"])

(defn- schema-case
  "An object schema whose annotations are H0, H1, ... in no order of names."
  [r]
  (let [n (atom -1)
        object (fn object [depth]
                 {"type" "object"
                  "properties" (into {} (many r 1 4 #(vector (pick r names)
                                                             (weighted r [[4 {"type" (pick r ["string" "integer" "boolean"]) "x-mcp-header" (str "H" (swap! n inc))}]
                                                                          [2 {"type" (pick r ["string" "number"])}]
                                                                          [(if (pos? depth) 2 0) (when (pos? depth) (object (dec depth)))]]))))})]
    (object 2)))

(defn- arguments-case "Arguments for schema, some of them absent, null or of another type." [r schema]
  (into {} (keep (fn [[k s]]
                   (when-not (one-in? r 4)
                     [(if (and (one-in? r 4) (re-matches #"\w+" k)) (keyword k) k)
                      (if (= "object" (get s "type"))
                        (if (one-in? r 6) (pick r [nil "x" 5 []]) (arguments-case r s))
                        (pick r ["a" "" " a " "é" "=?base64?YQ==?=" "42" 42 -7 0 42.0 1.5 1e21 1e-7 1.50M 123456789012345678901234567890N true false nil :key]))])))
        (get schema "properties")))

(defn- check-mirrored [{:keys [schema arguments tamper]}]
  (let [srv     (server/server {:name "s" :tools [{:name "t" :input-schema schema :handler (fn [ctx _] (mcp/write-json (get-in ctx [:params "arguments"] {})))}]})
        sent    (atom nil)
        change  (atom nil)
        ;; What travels is text, so the server sees decoded JSON.
        post    (fn [req]
                  (let [headers (:headers req)
                        ours    (sort (filter #(str/starts-with? (str/lower-case %) "mcp-param-") (keys headers)))]
                    (reset! sent (count ours))
                    (http/handle-http srv {:request-method :post :body (:body req)
                                           :headers (if (and @change (seq ours))
                                                      (let [k (nth ours (mod (second @change) (count ours)))]
                                                        (if (= :drop (first @change)) (dissoc headers k) (update headers k #(str % "x"))))
                                                      headers)})))
        c       (client/client {:name "c" :send! (:send! (http/connect! "http://127.0.0.1:1/mcp" {:http (fn [req] (update (post req) :headers update-keys str/lower-case))}))})
        call    (fn [] (try (mcp/read-json (get-in (client/call-tool! c "t" arguments) ["content" 0 "text"])) (catch Exception e (err-type e))))
        listed  (client/list-all-tools! c)
        answer  (call)
        headers @sent]
    (cover! [:headers (min 4 headers)])
    (cond (not= 1 (count listed))                                         {:class :rejected :detail listed}
          (not= (mcp/read-json (mcp/write-json arguments)) answer)        {:class :refused :detail answer}
          (pos? headers) (do (reset! change tamper)
                             (let [t (call)]
                               (when (not= :tools.agents.mcp.error/header-mismatch t) {:class [:tampered (first tamper)] :detail t}))))))

(deftest the-server-agrees-with-what-the-client-mirrors
  (sim/check! "mcp, mirrored arguments"
              {:gen     (fn [r] (let [schema (schema-case r)] {:schema schema :arguments (arguments-case r schema) :tamper [(pick r [:drop :change]) (.nextInt ^java.util.Random r 8)]}))
               :check   check-mirrored
               :smaller (fn [c] (map #(assoc c :arguments %) (sim/smaller (:arguments c))))
               :n       100}))

;; ---------------------------------------------------------------------------
;; URI templates
;; ---------------------------------------------------------------------------

(defn- splits
  "Every way to read s as segs, a variable being one path segment that is no
   dot segment; the shortest first variable first, and so on."
  [segs s]
  (if-let [[[kind v] & more] (seq segs)]
    (if (= :lit kind)
      (when (str/starts-with? s v) (splits more (subs s (count v))))
      (for [n (range 1 (inc (count s)))
            :let [value (subs s 0 n)]
            :while (not (str/includes? value "/"))
            :when (not (#{"." ".."} (str/replace value #"%2[eE]" ".")))
            others (splits more (subs s n))]
        (assoc others v value)))
    (when (= "" s) [{}])))

(def ^:private literals ["/" "-" "." "--" ".txt" "/y/" "x"])

(defn- template-case [r]
  (let [n     (.nextInt ^java.util.Random r 4)
        lits  (vec (repeatedly (inc n) #(pick r literals)))
        value #(apply str (many r 0 4 (fn [] (pick r ["a" "b" "x" "-" "." "." "%2e" "/" "é"]))))
        segs  (into [[:lit (str "x://" (pick r ["" "docs/"]))]] (mapcat (fn [i] (cond-> [[:var (str "v" i)]] (or (< (inc i) n) (one-in? r 2)) (conj [:lit (lits i)])))) (range n))]
    {:segs segs
     :uri  (str (apply str (map (fn [[kind v]] (if (= :lit kind) v (value))) segs)) (when (one-in? r 8) (pick r ["/" "x"])))}))

(defn- check-template [{:keys [segs uri]}]
  (let [template (apply str (map (fn [[kind v]] (if (= :lit kind) v (str "{" v "}"))) segs))
        all      (splits segs uri)
        got      (server/match-uri-template template uri)]
    (cover! [(count (filter #(= :var (first %)) segs)) (min 2 (count (take 2 all)))])
    (cond (not= segs (server/parse-uri-template template)) {:class :parsed :detail template}
          (and got (not (some #{got} all)))                {:class :no-split :detail [template got]}
          (and (nil? got) (seq all))                       {:class :missed :detail [template (first all)]}
          (not= (first all) got)                           {:class :another :detail [template (first all) got]})))

(deftest a-template-matches-when-a-split-exists-and-takes-the-first
  (sim/check! "mcp, uri templates" {:gen template-case :check check-template :n 1500
                                    :smaller (fn [c] (map #(assoc c :uri %) (sim/smaller (:uri c))))}))

;; ---------------------------------------------------------------------------
;; One message, every transport
;; ---------------------------------------------------------------------------

(def ^:private levels ["debug" "info" "notice" "warning" "error" "critical" "alert" "emergency"])

(defn- emitting-server [logging?]
  (server/server {:name "s" :logging? logging?
                  :tools [{:name "emit"
                           :handler (fn [ctx {:strs [steps result]}]
                                      (doseq [[kind x] steps]
                                        (if (= "log" kind) ((:log! ctx) x {"t" "a\nb"}) ((:progress! ctx) x {:total 9})))
                                      (if (= "throw" result) (throw (ex-info "why" {:secret "SECRET"})) (str result)))}]}))

(defn- emit-case [r]
  {:logging? (not (one-in? r 4))
   :token    (pick r [nil "p" 0 7])
   :level    (pick r (into [nil] levels))
   :steps    (many r 0 5 #(if (one-in? r 2) ["log" (pick r (conj levels "loud"))] ["progress" (.nextInt ^java.util.Random r 9)]))
   :result   (weighted r [[4 (sim/text r 2)] [1 "throw"]])
   :id       (pick r [1 "a" 0 "é\n"])})

(defn- check-transports [{:keys [logging? token level steps result id]}]
  (let [srv     (emitting-server logging?)
        message (mcp/read-json (mcp/write-json (mcp/request id "tools/call" {"name" "emit" "arguments" {"steps" steps "result" result}
                                                                             "_meta" (mcp/request-meta {:progress-token token :log-level level})})))
        rank    (zipmap levels (range))
        want    (keep (fn [[kind x]]
                        (if (= "log" kind)
                          (when (and logging? level (rank x) (>= (rank x) (rank level))) ["notifications/message" x])
                          (when token ["notifications/progress" x]))) steps)
        brief   (fn [n] [(get n "method") (get-in n ["params" (if (= "notifications/message" (get n "method")) "level" "progress")])])
        live    (atom [])
        pure    (server/handle srv message {:emit! #(swap! live conj %)})
        lines   (atom [])
        _       (stdio/handle-line! (stdio/connection srv {:write-fn #(swap! lines conj %)}) (mcp/write-json message))
        reply   (http/handle-http srv {:request-method :post :headers (http/request-headers message) :body (mcp/write-json message)})
        posted  (if (str/includes? (get-in reply [:headers "Content-Type"]) "event-stream")
                  (map (comp mcp/read-json :data) (sse/parse-string (:body reply)))
                  [(mcp/read-json (:body reply))])
        all     (conj (vec (:notifications pure)) (:response pure))]
    (cover! [(count want) (= "throw" result)])
    (cond (not= want (map brief (:notifications pure)))      {:class :notifications :detail [want (:notifications pure)]}
          (not= @live (:notifications pure))                 {:class :live :detail @live}
          (not= all (map mcp/read-json @lines))              {:class :stdio :detail [all @lines]}
          (some #(re-find #"[\r\n]" %) @lines)               {:class :framing :detail @lines}
          (not= all posted)                                  {:class :http :detail [all posted]}
          (not= id (get-in pure [:response "id"]))           {:class :id :detail (:response pure)}
          (not= (= "throw" result) (true? (get-in pure [:response "result" "isError"]))) {:class :error :detail (:response pure)}
          (str/includes? (:body reply) "SECRET")             {:class :shown :detail (:body reply)})))

(deftest every-transport-gives-the-messages-of-handle
  (sim/check! "mcp, transports" {:gen emit-case :check check-transports :n 120
                                 :smaller (fn [c] (map #(assoc c :steps %) (sim/drop-each (:steps c))))}))

;; ---------------------------------------------------------------------------
;; Input rounds
;; ---------------------------------------------------------------------------

(defn- rounds-case [r]
  {:rounds (many r 0 5 #(hash-map :state (pick r [nil "s" "" {"a" [1 nil]} 0 false]) :asks (many r 0 3 (fn [] (sim/text r 1)))))
   :max    (.nextInt ^java.util.Random r 5)
   :id     (pick r [nil nil "mine" 2])
   :call   (pick r [:tool :resource :prompt])})

(defn- check-rounds [{:keys [rounds max id call]}]
  (let [;; A round has to ask for something, or give a state.
        rounds (mapv (fn [{:keys [asks state] :as round}] (if (and (empty? asks) (nil? state)) (assoc round :asks ["k"]) round)) rounds)
        sent   (atom [])
        c      (client/client {:name "c" :capabilities {"elicitation" {}} :max-rounds max
                               :input-handlers {"elicitation/create" (fn [req] {"action" "accept" "content" (get-in req ["params" "message"])})}
                               :send! (fn [req]
                                        (let [n (count @sent) {:keys [asks state]} (get rounds n)]
                                          (swap! sent conj req)
                                          (mcp/result-response (get req "id")
                                                               (if (< n (count rounds))
                                                                 (cond-> {"resultType" "input_required"}
                                                                   (seq asks)    (assoc "inputRequests" (into {} (map (fn [k] [k {"method" "elicitation/create" "params" {"message" [n k]}}])) asks))
                                                                   (some? state) (assoc "requestState" state))
                                                                 {"done" n}))))})
        opts   (when id {:id id})
        result (try (case call
                      :tool (client/call-tool! c "t" {"x" 1} opts) :resource (client/read-resource! c "x://a" opts) :prompt (client/get-prompt! c "t" {"x" 1} opts))
                    (catch Exception e (err-type e)))
        plain  (case call :resource {"uri" "x://a"} {"name" "t" "arguments" {"x" 1}})
        ends?  (<= (count rounds) max)
        want   (take (if ends? (inc (count rounds)) (inc max))
                     (cons plain (map-indexed (fn [n {:keys [asks state]}]
                                                (cond-> plain
                                                  (seq asks)    (assoc "inputResponses" (into {} (map (fn [k] [k {"action" "accept" "content" [n k]}])) asks))
                                                  (some? state) (assoc "requestState" state)))
                                              rounds)))
        ids    (map #(get % "id") @sent)]
    (cover! [(count rounds) ends?])
    (cond (not= want (map #(dissoc (get % "params") "_meta") @sent)) {:class :params :detail [want @sent]}
          (not (apply distinct? ids))                                {:class :ids :detail ids}
          (and id (not= id (first ids)))                             {:class :first-id :detail ids}
          (not (every? #(= {"elicitation" {}} (mcp/client-capabilities %)) @sent)) {:class :meta :detail @sent}
          (not= (if ends? (count rounds) :tools.agents.mcp.error/mrtr-exhausted) (if ends? (get result "done") result)) {:class :result :detail result})))

(deftest input-rounds-echo-what-the-server-gave
  (sim/check! "mcp, input rounds" {:gen rounds-case :check check-rounds :n 500
                                   :smaller (fn [c] (map #(assoc c :rounds %) (sim/drop-each (:rounds c))))}))

;; ---------------------------------------------------------------------------
;; Capabilities, and what an older client leaves out
;; ---------------------------------------------------------------------------

(defn- capabilities-case [r depth]
  (into {} (many r 0 3 #(vector (pick r ["elicitation" "sampling" "url" "form"]) (if (pos? depth) (capabilities-case r (dec depth)) {})))))

(defn- paths "Every path into m, longer ones and those to an empty map." [m]
  (mapcat (fn [[k v]] (cons [k] (map #(into [k] %) (paths v)))) m))

(defn- merged [a b] (if (and (map? a) (map? b)) (merge-with merged a b) (if (map? a) a b)))

(defn- check-capabilities [{:keys [has needs]}]
  (let [missing (mcp/missing-capabilities has needs)
        lacks   (remove (set (paths has)) (paths needs))]
    (cover! (min 3 (count lacks)))
    (cond (not= (some? missing) (boolean (seq lacks)))                    {:class :decision :detail [missing lacks]}
          (not-every? (set (paths needs)) (paths missing))                {:class :invented :detail missing}
          (some? (mcp/missing-capabilities (merged has missing) needs))   {:class :incomplete :detail missing})))

(deftest what-is-missing-is-what-would-have-to-be-added
  (sim/check! "mcp, capabilities" {:gen (fn [r] {:has (capabilities-case r 2) :needs (capabilities-case r 2)}) :check check-capabilities :smaller sim/smaller-parts :n 700}))

(def ^:private a-meta {mcp/meta-protocol-version mcp/latest-protocol-version mcp/meta-client-caps {"elicitation" {}} "progressToken" "p"})

(defn- check-stamp [message]
  (let [stamped (stdio/legacy-stamp-meta message)
        given   (get-in message ["params" "_meta"] {})
        now     (get-in stamped ["params" "_meta"])]
    (cover! (count given))
    (cond (not= stamped (stdio/legacy-stamp-meta stamped))            {:class :twice :detail stamped}
          (not= (merge {"params" {}} (update message "params" #(or (dissoc % "_meta") {}))) (update stamped "params" dissoc "_meta")) {:class :changed :detail stamped}
          (not= (dissoc given mcp/meta-protocol-version mcp/meta-client-caps) (dissoc now mcp/meta-protocol-version mcp/meta-client-caps)) {:class :lost :detail now}
          (and (string? (get given mcp/meta-protocol-version)) (not= (get given mcp/meta-protocol-version) (get now mcp/meta-protocol-version))) {:class :version :detail now}
          (try (server/validate-request-meta! stamped) nil (catch Exception e e)) {:class :refused :detail now})))

(deftest a-stamped-request-is-complete-and-keeps-what-it-had
  (sim/check! "mcp, older requests"
              {:gen     (fn [r] (cond-> {"id" 1 "method" "tools/call"}
                                  (not (one-in? r 6)) (assoc "params" (cond-> {"name" "t" "arguments" (sim/json r 1)}
                                                                        (not (one-in? r 6)) (assoc "_meta" (into {} (map (fn [[k v]] [k (if (and (one-in? r 2) (not= "progressToken" k)) (sim/json r 1) v)]))
                                                                                                                  (sim/shuffled r (many r 0 3 #(pick r (vec a-meta))))))))))
               :check   check-stamp
               :smaller sim/smaller
               :n       400}))

;; ---------------------------------------------------------------------------
;; What a server answers, and how it streams
;; ---------------------------------------------------------------------------

(def ^:private a-response
  {"jsonrpc" "2.0" "id" 1 "result" {"resultType" "complete" "tools" [{"name" "t"}] "nextCursor" "c"} "error" {"code" -32022 "message" "m" "data" {"supported" ["v"]}}})

(defn- check-answer [response]
  (let [c     #(client/client {:name "c" :send! (fn [_] response)})
        probe (try (:era (client/probe! (c))) (catch Exception e e))
        list  (try (client/list-tools! (c)) (catch Exception e (err-type e)))]
    (cover! [probe (keyword? list)])
    (cond (not (contains? #{:modern :legacy} probe)) {:class :probe :detail (str probe)}
          (not (or (typed? list) (and (map? list) (string? (get list "resultType"))))) {:class :result :detail list})))

(deftest whatever-a-server-answers-is-a-result-or-typed
  (sim/check! "mcp, any answer" {:gen     (fn [r] (nth (iterate #(sim/damage r %) (dissoc a-response (pick r ["error" "error" "result"]))) (.nextInt ^java.util.Random r 3)))
                                 :check   check-answer
                                 :smaller sim/smaller
                                 :n       700}))

(defn- stream-case [r]
  {:events (many r 0 6 #(weighted r [[4 [:message (sim/text r 2)]] [1 [:blank ""]] [1 [:comment "ping"]]]))
   :eol    (pick r ["\n" "\r\n"])
   :cut    (inc (.nextInt ^java.util.Random r 9))
   :after  (pick r ["" "data: {" "data: nonsense\n\n"])})

(defn- check-stream [{:keys [events eol cut after]}]
  (let [event  (fn [m] (str "event: message" eol "data: " (mcp/write-json m) eol eol))
        noted  (fn [text] (mcp/notification "notifications/message" {"level" "info" "data" text}))
        answer (mcp/result-response 1 {"text" "é"})
        body   (str (apply str (map (fn [[kind x]] (case kind :message (event (noted x)) :blank (str "data: " eol eol) :comment (str ": " x eol eol))) events))
                    (event answer) after)
        stream (java.io.SequenceInputStream. (java.util.Collections/enumeration (mapv #(java.io.ByteArrayInputStream. (byte-array %)) (partition-all cut (.getBytes ^String body "UTF-8")))))
        seen   (atom [])
        t      (http/connect! "http://127.0.0.1:1/mcp" {:on-notification #(swap! seen conj %)
                                                        :http (fn [_] {:status 200 :headers {"content-type" "text/event-stream"} :body stream})})
        got    (try ((:send! t) (mcp/request 1 "x/y")) (catch Exception e (str e)))
        want   (keep (fn [[kind x]] (when (= :message kind) (noted x))) events)]
    (cover! [(count want) (some? (some #(= :blank (first %)) events))])
    (cond (not= answer got) {:class :answer :detail got}
          (not= want @seen) {:class :notifications :detail @seen})))

(deftest a-stream-is-read-the-same-however-it-is-cut
  (sim/check! "mcp, event streams" {:gen stream-case :check check-stream :n 120
                                    :smaller (fn [c] (map #(assoc c :events %) (sim/drop-each (:events c))))}))

(defn- quoted "s as one word of sh." [s] (str "'" (str/replace s "'" "'\\''") "'"))

(deftest a-child-is-heard-in-order-and-before-its-answer
  (sim/check! "mcp, stdio order"
              {:gen     (fn [r] (many r 1 3 #(hash-map :before (.nextInt ^java.util.Random r 5) :junk? (one-in? r 3))))
               :check   (fn [requests]
                          (let [lines  (fn [i {:keys [before junk?]}]
                                         (concat (when junk? ["Listening on it's port"])
                                                 (map #(mcp/write-json (mcp/notification "n" {"at" [i %]})) (range before))
                                                 [(mcp/write-json (mcp/result-response i {"i" i}))]))
                                script (str/join "\n" (map-indexed (fn [i q] (str "read l\n" (str/join "\n" (map #(str "printf '%s\\n' " (quoted %)) (lines i q))))) requests))
                                seen   (atom [])
                                t      (stdio/connect! ["sh" "-c" (str script "\nread l")] {:on-notification #(do (Thread/sleep 1) (swap! seen conj (get-in % ["params" "at"])))})]
                            (try
                              (some (fn [[i {:keys [before]}]]
                                      (reset! seen [])
                                      (let [answer ((:send! t) (mcp/request i "x/y"))]
                                        (cond (not= i (get-in answer ["result" "i"])) {:class :answer :detail answer}
                                              (not= (map #(vector i %) (range before)) @seen) {:class :order :detail @seen})))
                                    (map-indexed vector requests))
                              (finally ((:close! t))))))
               :smaller sim/drop-each
               :n       10}))

;; Two threads ask at once: whatever thread handles a message, they are handled
;; one at a time, and an answer waits for those before it.
(deftest an-answer-waits-for-the-handlers-of-what-came-before-it
  (sim/check! "mcp, stdio, two threads"
              {:gen     (fn [r] (sim/shuffled r (concat [:answer-0 :answer-1] (map #(vector :note %) (range (inc (.nextInt ^java.util.Random r 4)))))))
               :check   (fn [lines]
                          (let [text    (fn [l] (case l :answer-0 (mcp/write-json (mcp/result-response 0 {})) :answer-1 (mcp/write-json (mcp/result-response 1 {}))
                                                  (mcp/write-json (mcp/notification "n" {"at" (second l)}))))
                                notes   (filter vector? lines)
                                running (atom 0) together (atom false) began (atom []) ended (atom [])
                                t       (stdio/connect! ["sh" "-c" (str "read a\nread b\nprintf '%s\\n' " (str/join " " (map #(str "'" (text %) "'") lines)) "\nread c")]
                                                        {:on-notification (fn [n]
                                                                            (when (> (swap! running inc) 1) (reset! together true))
                                                                            (swap! began conj (get-in n ["params" "at"]))
                                                                            (Thread/sleep 15)
                                                                            (swap! ended conj (get-in n ["params" "at"]))
                                                                            (swap! running dec))})]
                            (try
                              (let [asks (mapv (fn [i] (future ((:send! t) (mcp/request i "x/y")) (set @ended))) [0 1])
                                    done (mapv #(deref % 10000 :late) asks)
                                    due  (fn [i] (set (map second (filter vector? (take-while #(not= % (keyword (str "answer-" i))) lines)))))]
                                (cover! (mapv (comp count due) [0 1]))
                                (cond (some #{:late} done) {:class :late}
                                      @together            {:class :together :detail @began}
                                      (not= @began (take (count @began) (map second notes))) {:class :order :detail @began}
                                      :else (some (fn [i] (when-not (every? (done i) (due i)) {:class :early :detail {:answer i :due (due i) :ended (done i)}})) [0 1])))
                              (finally ((:close! t))))))
               :n       12}))

;; ---------------------------------------------------------------------------
;; A caller's headers
;; ---------------------------------------------------------------------------

(def ^:private computed ["Mcp-Method" "Mcp-Name" "Mcp-Param-Region" "MCP-Protocol-Version" "Content-Type" "Accept"])

(deftest a-header-the-protocol-computes-cannot-be-replaced
  (sim/check! "mcp, client headers"
              {:gen     (fn [r]
                          (let [own   ["Authorization" "X-A" "User-Agent"]
                                names (pick r [own (into own computed)])]
                            (many r 1 3 #(vector (pick r names) (pick r [:as-is :lower :upper]) (pick r ["v" ["v" "w"]])))))
               :check   (fn [given]
                          (let [headers (into {} (map (fn [[k spell v]] [(case spell :as-is k :lower (str/lower-case k) :upper (str/upper-case k)) v])) given)
                                bad     (filter (fn [k] (some #(= (str/lower-case %) (str/lower-case k)) computed)) (keys headers))
                                sent    (atom nil)
                                error   (try (let [t (http/connect! "http://127.0.0.1:1/mcp" {:headers headers :http (fn [req] (reset! sent (:headers req))
                                                                                                                       {:status 200 :headers {"content-type" "application/json"} :body (mcp/write-json (mcp/result-response 1 {}))})})]
                                               ((:send! t) (mcp/request 1 "x/y"))
                                               nil)
                                             (catch Exception e e))
                                names   (map (comp str/lower-case name) (keys @sent))]
                            (cover! (if (seq bad) :computed :own))
                            (cond (and (seq bad) (nil? error)) {:class :replaced :detail (vec bad)}
                                  (seq bad) (when-not (and (= :tools.agents.mcp.error/invalid-options (:type (ex-data error)))
                                                           (some #(str/includes? (str/lower-case (ex-message error)) (str/lower-case %)) bad)) {:class :unnamed :detail (str error)})
                                  error                        {:class :refused :detail (str error)}
                                  (not (apply distinct? names)) {:class :twice :detail names})))
               :smaller sim/drop-each
               :n       200}))
