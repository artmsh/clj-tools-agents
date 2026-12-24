(ns tools.agents.mcp.simulation
  "A seeded simulation of the MCP server and client against a model written
   from docs/mcp.md and the 2026-07-28 schema. The model has a strict JSON
   reader of its own and shares no code with the library.

   (run target {:seeds [1 2 3] :steps 200}) returns {:steps n :classes {class
   count} :failures {signature {:count :seed :shrunk}}}: one shrunk example for
   each kind of failure. A target is

     {:generate (fn [random steps]) -> cases
      :check    (fn [case]) -> nil, or a signature of what is wrong
      :classes  (fn [case]) -> what kinds of case it is, for the distribution
      :shrink   (fn [case fails?]) -> a smaller case that still fails}

   simulation-test runs all of them."
  (:require [clojure.string :as str]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.client :as client]
            [tools.agents.mcp.http :as http]
            [tools.agents.mcp.server :as server]
            [tools.agents.mcp.stdio :as stdio]))

;; ---------------------------------------------------------------------------
;; Random choices
;; ---------------------------------------------------------------------------

(defn- below [r n] (.nextInt ^java.util.Random r (int n)))
(defn- pick [r xs] (nth xs (below r (count xs))))
(defn- chance [r p] (< (.nextDouble ^java.util.Random r) p))
(defn- some-of [r p xs] (filterv (fn [_] (chance r p)) xs))
(defn- times [n f] (doall (repeatedly n f)))

;; ---------------------------------------------------------------------------
;; A strict JSON reader (RFC 8259)
;; ---------------------------------------------------------------------------

(def ^:private number-pattern #"-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")
(def ^:private escapes {\" \" \\ \\ \/ \/ \b \backspace \f \formfeed \n \newline \r \return \t \tab})
(def ^:private max-depth
  "Nesting the model follows; the library reads 1,000 levels."
  900)

(defn- bad [] (throw (ex-info "not JSON" {:kind :bad})))

(defn- parse-number [text]
  (when-not (re-matches number-pattern text) (bad))
  (if (re-find #"[.eE]" text)
    (let [d (Double/parseDouble text)] (if (Double/isInfinite d) (bad) d))
    (bigint text)))

(defn read-strict
  "[:ok value], [:duplicate-key], [:deep] or [:bad]."
  [^String s]
  (let [n (count s)
        at (volatile! 0)
        twice (volatile! false)
        look (fn [] (if (< @at n) (.charAt s @at) (bad)))
        take! (fn [] (let [c (look)] (vswap! at inc) c))
        space! (fn [] (while (and (< @at n) (contains? #{\space \tab \newline \return} (.charAt s @at))) (vswap! at inc)))
        word! (fn [w v] (if (str/starts-with? (subs s @at) w) (do (vswap! at + (count w)) v) (bad)))
        hex! (fn [] (let [h (subs s @at (min n (+ @at 4)))]
                      (when-not (re-matches #"[0-9a-fA-F]{4}" h) (bad))
                      (vswap! at + 4)
                      (char (Integer/parseInt h 16))))
        string! (fn []
                  (take!)
                  (loop [acc []]
                    (let [c (take!)]
                      (cond
                        (= c \") (str/join acc)
                        (< (int c) 32) (bad)
                        (= c \\) (let [e (take!)]
                                   (recur (conj acc (if (= e (char 117)) (hex!) (or (get escapes e) (bad))))))
                        :else (recur (conj acc c))))))
        number! (fn []
                  (let [end (loop [i @at] (if (and (< i n) (str/index-of "0123456789+-.eE" (str (.charAt s i)))) (recur (inc i)) i))
                        text (subs s @at end)]
                    (vreset! at end)
                    (parse-number text)))
        ;; the members between an opening and a closing character
        members! (fn [close add! empty-coll]
                   (take!)
                   (space!)
                   (if (= close (look))
                     (do (take!) empty-coll)
                     (loop [acc empty-coll]
                       (let [acc (add! acc)
                             c (do (space!) (take!))]
                         (cond (= c \,) (recur acc) (= c close) acc :else (bad))))))
        value! (fn value! [depth]
                 (when (> depth max-depth) (throw (ex-info "deep" {:kind :deep})))
                 (space!)
                 (case (look)
                   \" (string!)
                   \t (word! "true" true)
                   \f (word! "false" false)
                   \n (word! "null" nil)
                   \[ (members! \] (fn [acc] (conj acc (value! (inc depth)))) [])
                   \{ (members! \} (fn [acc]
                                     (space!)
                                     (when-not (= \" (look)) (bad))
                                     (let [k (string!)]
                                       (space!)
                                       (when-not (= \: (take!)) (bad))
                                       (when (contains? acc k) (vreset! twice true))
                                       (assoc acc k (value! (inc depth)))))
                                {})
                   (number!)))]
    (try
      (let [v (value! 0)]
        (space!)
        (cond (< @at n) [:bad] @twice [:duplicate-key] :else [:ok v]))
      (catch clojure.lang.ExceptionInfo e [(:kind (ex-data e))]))))

;; ---------------------------------------------------------------------------
;; The server under test
;; ---------------------------------------------------------------------------

(def ^:private headers-schema
  "echo mirrors these arguments in headers."
  {"type" "object"
   "properties" {"m" {"type" "string"}
                 "region" {"type" "string" "x-mcp-header" "Region"}
                 "count" {"type" "integer" "x-mcp-header" "Count"}
                 "dry" {"type" "boolean" "x-mcp-header" "Dry"}
                 "where" {"type" "object" "properties" {"zone" {"type" "string" "x-mcp-header" "Zone"}}}}})

(def ^:private mirrored
  {"Mcp-Param-Region" ["region"] "Mcp-Param-Count" ["count"] "Mcp-Param-Dry" ["dry"] "Mcp-Param-Zone" ["where" "zone"]})

(def srv
  (server/server
   {:name "simulated" :logging? true
    :tools [{:name "echo" :input-schema headers-schema :handler (fn [_ args] (str (get args "m")))}
            {:name "assert" :handler (fn [_ _] (assert false "nope"))}
            {:name "throw" :handler (fn [_ _] (throw (ex-info "boom" {})))}
            {:name "date" :handler (fn [_ _] {"content" [] "structuredContent" {"d" (java.util.Date. 0)}})}
            {:name "infinite" :handler (fn [_ _] {"content" [] "structuredContent" {"d" ##Inf}})}
            {:name "print" :handler (fn [_ _] (println "debug!") "ok")}
            {:name "notify" :handler (fn [ctx _] ((:progress! ctx) 1) ((:log! ctx) "error" "x\ny") "ok")}]}))

(def ^:private tools #{"echo" "assert" "throw" "date" "infinite" "print" "notify"})
(def ^:private version "2026-07-28")
(def ^:private version-key "io.modelcontextprotocol/protocolVersion")
(def ^:private capabilities-key "io.modelcontextprotocol/clientCapabilities")
(def ^:private level-key "io.modelcontextprotocol/logLevel")
(def ^:private levels #{"debug" "info" "notice" "warning" "error" "critical" "alert" "emergency"})

;; ---------------------------------------------------------------------------
;; Messages and lines
;; ---------------------------------------------------------------------------

(defn- random-arguments [r]
  (cond-> {"m" (pick r ["hi" "é" "a\nb"])}
    (chance r 0.5) (assoc "region" (pick r ["eu" "us" "é" " x " "" nil]))
    (chance r 0.3) (assoc "count" (pick r [0 42 -7 42.0 nil]))
    (chance r 0.3) (assoc "dry" (pick r [true false nil]))
    (chance r 0.3) (assoc "where" (pick r [{"zone" "a"} {"zone" "=?base64?"} {} nil]))))

(defn- random-params [r method]
  (case method
    "tools/call" (cond-> {"name" (pick r ["echo" "echo" "echo" "assert" "throw" "date" "infinite" "print" "notify" "zzz"])}
                   (chance r 0.8) (assoc "arguments" (random-arguments r)))
    "initialize" {"protocolVersion" (pick r ["2025-11-25" "2025-06-18" "1900-01-01" "2026-07-28"]) "capabilities" {}}
    "tools/list" (if (chance r 0.3) {"cursor" (pick r ["o1" "zz" "" 5 nil])} {})
    "resources/read" {"uri" "x://none"}
    "prompts/get" {"name" "none"}
    "notifications/cancelled" {"requestId" 4}
    {}))

(defn- random-meta [r]
  (cond-> {version-key version capabilities-key {}}
    (chance r 0.2) (assoc "progressToken" (pick r ["p" 0 7]))
    (chance r 0.2) (assoc level-key (pick r ["debug" "error" "loud"]))
    (chance r 0.05) (assoc version-key "2025-06-18")))

(defn- random-message
  "A message, two in five of them with one member missing or replaced."
  [r]
  (let [method (pick r ["tools/call" "tools/call" "tools/call" "tools/call" "tools/list" "server/discover" "ping" "initialize" "nope"
                        "notifications/cancelled" "notifications/initialized" "resources/read" "prompts/get" "prompts/list"])
        params (random-params r method)
        message (cond-> {"jsonrpc" "2.0" "method" method
                         "params" (if (and (= method "initialize") (chance r 0.8)) params (assoc params "_meta" (random-meta r)))}
                  (or (not (str/starts-with? method "notif")) (chance r 0.1)) (assoc "id" (pick r [1 2 "a" "b" 0])))
        path (pick r [["id"] ["jsonrpc"] ["method"] ["params"] ["params" "_meta"] ["params" "_meta" version-key]
                      ["params" "_meta" capabilities-key] ["params" "name"] ["params" "arguments"]])
        parent (butlast path)]
    (cond
      (chance r 0.6) message
      (and parent (not (map? (get-in message parent)))) message
      (chance r 0.4) (if parent (update-in message parent dissoc (last path)) (dissoc message (first path)))
      :else (assoc-in message path (pick r [nil true 0 -1 1.5 "" "x" [] [1] {} {"a" 1}])))))

(def ^:private splinters
  ["\"" "{" "}" "[" "]" "," ":" "\\" (str "\\" (char 117) "12") (str "\\" (char 117) "d83d") "-" "1e999" "0" "nul" "null" "NaN" " " "x"
   "\t" (str (char 1)) (str (char 0xFEFF)) "é"])

(defn- damage
  "One small change of a text."
  [r s]
  (let [n (count s) i (below r (inc n)) before (subs s 0 i)]
    (case (int (below r 6))
      0 before
      1 (str before (subs s (min n (+ i 1 (below r 4)))))
      2 (str before (pick r splinters) (subs s i))
      3 (str s (pick r [" x" "}" "1" " "]))
      4 (str before (pick r splinters) (subs s (min n (inc i))))
      5 (str (subs s 0 (min n (+ i (below r 12)))) (subs s i)))))

(defn- random-line [r]
  (let [text (cond
               (chance r 0.12) (pick r ["5" "\"x\"" "true" "null" "[]" "{}" "1.5" "[1,2]" "-" "tru" "[[[]]]"])
               (chance r 0.01) (let [d (pick r [500 3000 20000])] (str (str/join (repeat d "[")) (str/join (repeat d "]"))))
               (chance r 0.05) (str "[" (mcp/write-json (random-message r)) "]")
               :else (mcp/write-json (random-message r)))
        damaged (nth (iterate #(damage r %) text) (if (chance r 0.3) (inc (below r 3)) 0))
        line (str/replace damaged #"[\r\n]" "")]
    (if (str/blank? line) "0" line)))

;; ---------------------------------------------------------------------------
;; What a message deserves
;; ---------------------------------------------------------------------------

;; An expectation is {:class k} and what is allowed: :codes of an error, or a
;; :result (:is-error, :version); :id is the id to be returned. :silent means no
;; answer, :any that the documents leave it open.

(defn- expect-error [class id & codes] {:class class :id id :codes (set codes)})
(defn- expect-result [class id] {:class class :id id :result true})

(defn- expect-call [id {:strs [name]}]
  (cond
    (not (contains? tools name)) (assoc (expect-error :unknown-tool id -32602) :target? true)
    (#{"assert" "throw"} name) (assoc (expect-result (keyword name) id) :is-error true)
    (#{"date" "infinite"} name) (expect-error (keyword name) id -32603)
    :else (expect-result (keyword name) id)))

(defn- expect-request
  "For a message whose envelope, params and _meta have the right shape."
  [id method {:strs [_meta cursor arguments] :as params}]
  (let [level (get _meta level-key)]
    (cond
      (and (some? level) (not (levels level))) (assoc (expect-error :bad-level id -32602) :shape? true)
      ;; arguments belong to the method: they are looked at after the headers
      ;; that name it, and before the Mcp-Param headers
      (and (#{"tools/call" "prompts/get"} method) (contains? params "arguments") (not (map? arguments)))
      ;; with another version too it is open which of the two is named
      (cond-> (expect-error :bad-arguments id -32602)
        (not= version (get _meta version-key)) (update :codes conj -32022))
      (not= version (get _meta version-key)) (expect-error :other-version id -32022)
      (= method "tools/call") (expect-call id params)
      (#{"resources/read" "prompts/get"} method) (assoc (expect-error :unknown-target id -32602) :target? true)
      (and (= method "tools/list") (some? cursor)) (expect-error :bad-cursor id -32602)
      (#{"tools/list" "prompts/list" "server/discover"} method) (expect-result :list id)
      :else (expect-error :unknown-method id -32601))))

(defn- fill-meta
  "What the older handshake adds to _meta."
  [params]
  (update params "_meta" (fn [m] (cond-> (or m {})
                                   (not (string? (get m version-key))) (assoc version-key version)
                                   (not (map? (get m capabilities-key))) (assoc capabilities-key {})))))

(defn- expect-message [legacy? {:strs [id method jsonrpc] :as message}]
  (let [or-empty (fn [v] (if (nil? v) {} v)) ;; null counts as absent
        params (or-empty (get message "params"))
        shape (fn [class code] (assoc (expect-error class id code) :shape? true))
        sent-meta (when (map? params) (or-empty (get params "_meta")))]
    (cond
      (not= "2.0" jsonrpc) (shape :bad-jsonrpc -32600)
      (not (string? method)) (shape :bad-method -32600)
      (not (map? params)) (shape :bad-params -32602)
      (not (map? sent-meta)) (shape :bad-meta -32602)
      (and legacy? (= method "initialize"))
      (assoc (expect-result :initialize id) :version (or (#{"2025-11-25" "2025-06-18"} (get params "protocolVersion")) "2025-11-25"))
      (and legacy? (= method "ping")) (expect-result :ping id)
      :else
      (let [params (if legacy? (fill-meta params) params)
            {v version-key c capabilities-key} (get params "_meta")]
        (if (and (string? v) (map? c)) (expect-request id method params) (shape :incomplete-meta -32602))))))

(defn expect-text
  "What a line or a body deserves."
  [legacy? text]
  (let [[kind message] (read-strict text)
        id (when (map? message) (get message "id"))]
    (cond
      (= kind :bad) {:class :not-json :codes #{-32700} :shape? true}
      (= kind :deep) {:class :deep :codes #{-32700 -32600} :shape? true}
      (= kind :duplicate-key) {:class :duplicate-key :any true}
      (not (map? message)) {:class (if (vector? message) :array :scalar) :codes #{-32600} :shape? true}
      (and (not (contains? message "id")) (string? (get message "method")))
      {:class :notification :silent true :method (get message "method")}
      (not (or (string? id) (number? id))) {:class :no-usable-id :codes #{-32600} :shape? true}
      :else (cond-> (expect-message legacy? message)
              ;; the schema has integer ids only; others are answered or refused
              (and (number? id) (not= id (bigint id))) (assoc :any true)))))

;; ---------------------------------------------------------------------------
;; Judging answers
;; ---------------------------------------------------------------------------

(defn- same-id? [a b] (if (and (number? a) (number? b)) (== a b) (= a b)))

(defn- judge-response [{:keys [codes result id is-error] :as e} {:strs [error] :as response}]
  (let [code (get error "code") outcome (get response "result")]
    (cond
      (not= "2.0" (get response "jsonrpc")) "no jsonrpc"
      (= (contains? response "error") (contains? response "result")) "not exactly one of result and error"
      (:any e) nil
      (and error (not (contains? codes code))) (str "code " code)
      (and (not error) (not result)) "answered as a success"
      (and (contains? e :id) (not (same-id? id (get response "id" ::none)))) "wrong id"
      (and (not (contains? e :id)) (contains? response "id")) "an id though none could be read"
      (and is-error (not (true? (get outcome "isError")))) "a failure without isError"
      (and (:version e) (not= (:version e) (get outcome "protocolVersion"))) "wrong protocolVersion")))

(defn- judge-output
  "What is wrong with the texts written for one message, or nil."
  [e texts]
  (let [read-back (map read-strict texts)
        messages (map second read-back)
        responses (remove #(contains? % "method") messages)]
    (cond
      (not (every? (fn [[kind v]] (and (= :ok kind) (map? v))) read-back)) "output is not one JSON object per message"
      (some #(re-find #"[\r\n]" %) texts) "a line end inside a message"
      (:silent e) (when (seq texts) "an answer to a notification")
      ;; which of two equal keys counts is open, and so whether there is an id
      (and (= :duplicate-key (:class e)) (empty? texts)) nil
      (not= 1 (count responses)) (str (count responses) " responses")
      (contains? (last messages) "method") "a notification after the response"
      :else (judge-response e (last messages)))))

;; ---------------------------------------------------------------------------
;; Shrinking and running
;; ---------------------------------------------------------------------------

(defn- shrink-vector
  "Leaves out parts of xs, halves first, as long as (fails? rest)."
  [xs fails? budget]
  (let [left (atom budget)]
    (loop [xs (vec xs) size (max 1 (quot (count xs) 2))]
      (let [smaller (loop [i 0 xs xs]
                      (if (or (>= i (count xs)) (neg? (swap! left dec)))
                        xs
                        (let [candidate (into (subvec xs 0 i) (subvec xs (min (count xs) (+ i size))))]
                          (if (and (seq candidate) (fails? candidate)) (recur i candidate) (recur (+ i size) xs)))))]
        (if (or (neg? @left) (and (= 1 size) (= (count smaller) (count xs))))
          smaller
          (recur smaller (max 1 (min (quot size 2) (max 1 (quot (count smaller) 2))))))))))

(defn- shrink-text [s fails?]
  (str/join (shrink-vector s #(fails? (str/join %)) (if (> (count s) 2000) 40 1500))))

(defn- class-name [t] (last (str/split (.getName (class t)) #"\.")))

(defn run [{:keys [generate check classes shrink]} {:keys [seeds steps]}]
  (let [counted (atom {}) failures (atom {}) n (atom 0)]
    (doseq [seed seeds
            c (generate (java.util.Random. (long seed)) steps)]
      (swap! n + (if (vector? c) (count c) 1))
      (doseq [k (classes c)] (swap! counted update k (fnil inc 0)))
      (when-let [signature (check c)]
        (if (contains? @failures signature)
          (swap! failures update-in [signature :count] inc)
          (swap! failures assoc signature {:count 1 :seed seed :shrunk (shrink c #(= signature (check %)))}))))
    {:steps @n :classes @counted :failures @failures}))

;; ---------------------------------------------------------------------------
;; Lines on stdio
;; ---------------------------------------------------------------------------

(defn- answer-line [legacy? line]
  (let [written (atom [])
        thrown (atom nil)
        conn (stdio/connection srv {:write-fn #(swap! written conj %)})
        printed (with-out-str
                  (try ((if legacy? stdio/handle-line-legacy! stdio/handle-line!) conn line)
                       (catch Throwable t (reset! thrown (class-name t)))))]
    [@written @thrown printed]))

(defn lines-target [mode]
  (let [legacy? (= :legacy mode)]
    {:generate (fn [r n] (times n #(random-line r)))
     :classes (fn [line] [(:class (expect-text legacy? line))])
     :shrink shrink-text
     :check (fn [line]
              (let [e (expect-text legacy? line)
                    [texts thrown printed] (answer-line legacy? line)
                    problem (cond thrown (str "the server dies of " thrown)
                                  (seq printed) "a print reaches stdout"
                                  :else (judge-output e texts))]
                (when problem [mode (:class e) problem])))}))

;; ---------------------------------------------------------------------------
;; Bodies and headers over HTTP
;; ---------------------------------------------------------------------------

(defn- encode [v]
  (let [s (str v)]
    (if (re-matches #"[!-~]+" (if (str/starts-with? s "=?") "" s))
      s
      (str "=?base64?" (.encodeToString (java.util.Base64/getEncoder) (.getBytes ^String s "UTF-8")) "?="))))

(defn- named-target [{:strs [method params]}]
  (when (map? params)
    (case method ("tools/call" "prompts/get") (get params "name") "resources/read" (get params "uri") nil)))

(defn- argument [message path] (let [args (get-in message ["params" "arguments"])] (when (map? args) (get-in args path))))

(defn- agreeing-headers [message]
  (let [text #(if (and (string? %1) (seq %1)) %1 %2)
        target (named-target message)]
    (into (cond-> {"MCP-Protocol-Version" (text (when (map? (get message "params")) (get-in message ["params" "_meta" version-key])) version)
                   "Mcp-Method" (text (get message "method") "nope")}
            (string? target) (assoc "Mcp-Name" (encode target)))
          (keep (fn [[header path]] (when-some [v (argument message path)] [header (encode v)])))
          mirrored)))

(defn- random-call
  "A sound call of echo, for the headers that mirror its arguments."
  [r]
  {"jsonrpc" "2.0" "id" 1 "method" "tools/call"
   "params" {"name" "echo" "arguments" (random-arguments r) "_meta" {version-key version capabilities-key {}}}})

(defn- random-exchange
  "A POST of a message; the headers of one in three do not agree with it."
  [r message]
  (let [text (mcp/write-json message)
        headers (agreeing-headers message)
        any-header (pick r (vec (sort (keys headers))))]
    {:body (cond (chance r 0.2) (damage r text) (chance r 0.05) (random-line r) :else text)
     :headers (cond-> (cond
                        (chance r 0.65) headers
                        (chance r 0.3) (dissoc headers any-header)
                        (chance r 0.4) (assoc headers any-header (pick r ["evil" "=?base64?!!?=" "tools/list" "42" "true"]))
                        :else (assoc headers (pick r (vec (sort (keys mirrored)))) (pick r ["evil" "42" "42.0" "=?base64?w6k=?="])))
                (chance r 0.1) (assoc "Origin" (pick r ["https://evil.example" "null" "http://localhost:5173" "http://127.0.0.1:9"])))}))

(defn- param-header-agrees? [v header]
  (cond
    (nil? v) (nil? header)
    (nil? header) false
    (number? v) (boolean (and (re-matches number-pattern header) (== v (parse-number header))))
    :else (= header (encode v))))

(defn- expect-exchange [{:keys [body headers]}]
  (let [e (expect-text false body)
        origin (get headers "Origin")
        mismatch (fn [class] (expect-error class (:id e) -32020))]
    (cond
      (and origin (not (re-matches #"http://(localhost|127\.0\.0\.1)(:[0-9]+)?" origin))) {:class :foreign-origin :status 403}
      (or (:any e) (:shape? e)) e
      ;; the body of a notification is judged as a request's is, but not here
      (:silent e) {:class :notification
                   :statuses (if (contains? #{nil (:method e)} (get headers "Mcp-Method")) #{202 400} #{400})}
      :else
      (let [message (second (read-strict body))
            target (named-target message)
            header (get headers "Mcp-Name")]
        (cond
          (not= (get headers "MCP-Protocol-Version") (get-in message ["params" "_meta" version-key])) (mismatch :version-header)
          (not= (get headers "Mcp-Method") (get message "method")) (mismatch :method-header)
          ;; a target that is no text has no header to agree with
          (and (some? target) (not (string? target))) (update e :codes conj -32020)
          (and (string? target) (not= header (encode target))) (cond-> (mismatch :name-header) (:target? e) (update :codes into (:codes e)))
          ;; null is no object, but also an argument that no header may name
          (= :bad-arguments (:class e)) (cond-> e (nil? (get-in message ["params" "arguments"])) (update :codes conj -32020))
          (and (= "echo" target) (= "tools/call" (get message "method"))
               (not-every? (fn [[h path]] (param-header-agrees? (argument message path) (get headers h))) mirrored))
          (mismatch :param-header)
          :else e)))))

(def ^:private status-of {-32700 400 -32600 400 -32601 404 -32602 400 -32020 400 -32022 400 -32603 500})

(defn- judge-exchange [e {:keys [status headers body threw]}]
  (let [texts (if (str/includes? (str (or (get headers "Content-Type") (get headers "content-type"))) "event-stream")
                (keep #(second (re-find #"(?m)^data: (.*)$" %)) (str/split body #"\n\n"))
                [(str body)])]
    (cond
      threw (str "no answer: " threw)
      (:status e) (when (not= status (:status e)) (str "HTTP " status))
      (:statuses e) (when-not (contains? (:statuses e) status) (str "HTTP " status))
      (and (:any e) (= 202 status)) nil
      :else (or (judge-output e texts)
                (let [code (get-in (second (read-strict (last texts))) ["error" "code"])]
                  (when (not= status (if code (get status-of code) 200)) (str "HTTP " status " for " (or code "a result"))))))))

(defn in-process
  "handle-http's answer to an exchange."
  [{:keys [headers body]}]
  (try (http/handle-http srv {:request-method :post :headers headers :body body})
       (catch Throwable t {:threw (class-name t)})))

(defn http-target
  "message is random-message or random-call. answer makes the response
   {:status :headers :body} of an exchange, or {:threw ..}."
  [message answer]
  {:generate (fn [r n] (times n #(random-exchange r (message r))))
   :classes (fn [x] [(:class (expect-exchange x))])
   :check (fn [x] (let [e (expect-exchange x)]
                    (when-let [problem (judge-exchange e (answer x))] [:http (:class e) problem])))
   :shrink (fn [x fails?]
             (let [x (reduce (fn [x h] (let [without (update x :headers dissoc h)] (if (fails? without) without x))) x (keys (:headers x)))]
               (assoc x :body (shrink-text (:body x) #(fails? (assoc x :body %))))))})

;; ---------------------------------------------------------------------------
;; Listen streams: open, change, cancel, end
;; ---------------------------------------------------------------------------

(def ^:private uris ["u://1" "u://2" "u://3"])
(def ^:private changes
  {:tools ["toolsListChanged" "notifications/tools/list_changed"]
   :prompts ["promptsListChanged" "notifications/prompts/list_changed"]
   :resources ["resourcesListChanged" "notifications/resources/list_changed"]})

(defn- random-operation [r]
  (let [id (pick r [1 2 3 "1" "s"])]
    (case (int (below r 10))
      (0 1 2) [:listen id (cond-> {}
                            (chance r 0.5) (assoc "toolsListChanged" (chance r 0.9))
                            (chance r 0.5) (assoc "promptsListChanged" true)
                            (chance r 0.5) (assoc "resourcesListChanged" true)
                            (chance r 0.5) (assoc "resourceSubscriptions" (some-of r 0.6 uris)))]
      (3 4 5 6) [:notify (pick r [:tools :prompts :resources :updated :updated :progress]) (pick r uris)]
      7 [:cancel (pick r [id id 99 nil])]
      8 (if (chance r 0.5)
          [:listen-badly id (pick r ["x" [1] 5 {"resourceSubscriptions" 5} {"resourceSubscriptions" "abc"} {"toolsListChanged" "yes"}])]
          [:call])
      9 (if (chance r 0.3) [:end] [:call]))))

(defn- agreed [offered wanted]
  (cond-> (into {} (for [[k [field _]] changes :when (and (offered k) (true? (get wanted field)))] [field true]))
    (and (offered :subscribe) (contains? wanted "resourceSubscriptions")) (assoc "resourceSubscriptions" (get wanted "resourceSubscriptions"))))

(defn- wants? [kind uri filter]
  (case kind :updated (some #{uri} (get filter "resourceSubscriptions")) :progress false (get filter (first (changes kind)))))

(defn- plain-ids [ids] (sort-by pr-str (map #(if (number? %) (long %) %) ids)))

(defn- step
  "[streams that are open now, problem] after one operation that returned
   value and wrote messages."
  [open offered [op a b] value messages]
  (let [codes (map #(get-in % ["error" "code"]) messages)
        streams (plain-ids (map #(get-in % ["params" "_meta" "io.modelcontextprotocol/subscriptionId"]) messages))]
    (case op
      :listen (if (contains? open a)
                [open (when (not= [-32600] codes) "an id in use is accepted")]
                (let [filter (agreed offered b)]
                  [(assoc open a filter)
                   (when-not (and (= ["notifications/subscriptions/acknowledged"] (map #(get % "method") messages))
                                  (= filter (get-in (first messages) ["params" "notifications"]))
                                  (= [a] streams))
                     "wrong acknowledgment")]))
      :listen-badly [open (when-not (and (= 1 (count codes)) (#{-32600 -32602} (first codes))) "a bad filter is accepted")]
      :cancel [(dissoc open a) (when (seq messages) "an answer to a cancellation")]
      :notify (let [receivers (plain-ids (for [[id filter] open :when (wants? a b filter)] id))]
                [open (cond (not= (count receivers) value) "wrong count from notify!" (not= receivers streams) "wrong receivers")])
      :call [open (when-not (and (= ["c"] (map #(get % "id") messages)) (contains? (first messages) "result")) "a call is disturbed")]
      :end [{} (when (not= (plain-ids (keys open)) (plain-ids (map #(get % "id") messages))) "wrong closing responses")])))

(defn- operate! [conn handle-line! [op a b]]
  (let [send! (fn [message] (handle-line! conn (mcp/write-json message)))
        request (fn [id method params]
                  {"jsonrpc" "2.0" "id" id "method" method "params" (assoc params "_meta" {version-key version capabilities-key {}})})]
    (case op
      (:listen :listen-badly) (send! (request a "subscriptions/listen" {"notifications" b}))
      :cancel (send! {"jsonrpc" "2.0" "method" "notifications/cancelled" "params" (if (nil? a) {} {"requestId" a})})
      :notify (stdio/notify! conn (case a
                                    :updated (mcp/resource-updated-notification b)
                                    :progress (mcp/progress-notification "p" 1 nil)
                                    {"jsonrpc" "2.0" "method" (second (changes a))}))
      :call (send! (request "c" "tools/call" {"name" "t"}))
      :end (stdio/close-subscriptions! conn))))

(defn- check-streams [legacy? [[_ offered] & operations]]
  (let [srv (server/server {:name "streams" :tools [{:name "t" :handler (fn [_ _] "ok")}]
                            :tools-list-changed? (contains? offered :tools) :prompts-list-changed? (contains? offered :prompts)
                            :resources-list-changed? (contains? offered :resources) :resources-subscribe? (contains? offered :subscribe)})
        written (atom [])
        conn (stdio/connection srv {:write-fn #(swap! written conj %)})
        handle-line! (if legacy? stdio/handle-line-legacy! stdio/handle-line!)]
    (loop [[operation & more] operations open {}]
      (when operation
        (reset! written [])
        (let [value (try (operate! conn handle-line! operation) (catch Throwable t {:threw (class-name t)}))
              read-back (mapv read-strict @written)
              [open problem] (step open offered operation value (map second read-back))
              problem (cond (:threw (when (map? value) value)) (str "it throws " (:threw value))
                            (not-every? #(= :ok (first %)) read-back) "output is not JSON"
                            :else problem)]
          (if problem [:streams (first operation) problem] (recur more open)))))))

(defn streams-target [mode]
  (let [legacy? (= :legacy mode)]
    {:generate (fn [r n]
                 (times (quot (+ n 19) 20)
                        (fn [] (into [[:offer (set (some-of r 0.8 [:tools :prompts :resources :subscribe]))]] (times 20 #(random-operation r))))))
     :classes #(map first (rest %))
     :check #(check-streams legacy? %)
     ;; the first element says what the server offers and stays
     :shrink (fn [[offer & operations] fails?] (into [offer] (shrink-vector operations #(fails? (into [offer] %)) 1500)))}))

;; ---------------------------------------------------------------------------
;; Walking lists: ours while it changes, a stranger's with any cursors
;; ---------------------------------------------------------------------------

(defn- random-list [r]
  (if (chance r 0.5)
    {:kind :ours :size (inc (below r 4)) :items (vec (range (below r 12)))
     :edits (vec (times (below r 5) #(pick r [:none :append :drop-last :drop-first :clear])))}
    {:kind :theirs :next (into {} (for [i (range 6)] [i (when-not (chance r 0.25) (below r 6))]))}))

(defn- walk
  "[:items [..]] or [:threw type] of list-all-tools! over send!."
  [send!]
  (let [calls (atom 0)
        c (client/client {:name "c" :send! (fn [m] (when (> (swap! calls inc) 200) (throw (ex-info "it never ends" {:type :endless}))) (send! m))})]
    (try [:items (client/list-all-tools! c)]
         (catch Throwable t [:threw (or (:type (ex-data t)) (class-name t))]))))

(defn- check-ours [{:keys [size items edits]}]
  (let [now (atom items) ever (atom (set items)) fresh (atom 1000) left (atom edits)
        [how result] (walk (fn [m]
                             (let [srv (server/server {:name "s" :page-size size
                                                       :tools (mapv (fn [i] {:name (str i) :handler (fn [_ _] "")}) @now)})
                                   answer (:response (server/handle srv m))]
                               (case (or (first @left) :none)
                                 :none nil
                                 :append (let [i (swap! fresh inc)] (swap! ever conj i) (swap! now conj i))
                                 :drop-last (swap! now #(vec (butlast %)))
                                 :drop-first (swap! now #(vec (rest %)))
                                 :clear (reset! now []))
                               (swap! left rest)
                               answer)))
        got (when (= :items how) (mapv #(parse-long (get % "name")) result))
        edited (disj (set edits) :none)]
    (cond
      (= :threw how) (str "it throws " result)
      (not-every? @ever got) "an item that never was"
      (not= (count got) (count (set got))) "an item twice"
      (and (empty? edited) (not= items got)) "not the list"
      (and (= #{:append} edited) (not= items (filterv #(< % 1000) got))) "an item is lost")))

(defn- check-theirs [{next-of :next}]
  (let [[ends? path] (loop [at 0 seen []]
                       (cond (nil? at) [true seen] (some #{at} seen) [false seen] :else (recur (get next-of at) (conj seen at))))
        result (walk (fn [m]
                       (let [at (if-let [c (get-in m ["params" "cursor"])] (parse-long c) 0)]
                         {"jsonrpc" "2.0" "id" (get m "id")
                          "result" (cond-> {"tools" [at]} (get next-of at) (assoc "nextCursor" (str (get next-of at))))})))]
    (when (not= result (if ends? [:items path] [:threw :tools.agents.mcp.error/protocol-violation]))
      (if ends? "not the list" (str "a cycle gives " (first result))))))

(def lists-target
  {:generate (fn [r n] (times n #(random-list r)))
   :classes (fn [c] [(:kind c)])
   :check (fn [c] (when-let [problem (if (= :ours (:kind c)) (check-ours c) (check-theirs c))] [:lists (:kind c) problem]))
   :shrink (fn [c fails?]
             (if (= :ours (:kind c))
               (reduce (fn [c k] (assoc c k (shrink-vector (get c k) #(fails? (assoc c k %)) 200))) c [:edits :items])
               c))})

;; ---------------------------------------------------------------------------
;; Answers of a hostile server to the HTTP client
;; ---------------------------------------------------------------------------

(defn- random-answer [r]
  (let [id (pick r [1 1 1 1 2 "1" nil])
        message (merge (pick r [{"result" {"tools" []}} {"result" {"tools" []}} {"error" {"code" -32601 "message" "no"}} {} {"result" [1]}
                                {"result" {"resultType" (pick r ["complete" "weird" 5]) "tools" []}}])
                       {"jsonrpc" "2.0" "id" id})
        text (mcp/write-json (if (chance r 0.2) (pick r [[] 5 nil "x"]) message))
        text (if (chance r 0.3) (str/replace (damage r text) #"[\r\n]" "") text)
        stream? (chance r 0.3)]
    {:status (pick r [200 200 200 201 400 404 500 502])
     :stream? stream?
     :body (if stream?
             (str (when (chance r 0.4) "data: {\"jsonrpc\":\"2.0\",\"method\":\"n\"}\n\n") "data: " text "\n\n")
             text)}))

(defn- classify-answer
  "What an answer is to a tools/list with id 1: only :result may be returned."
  [{:keys [stream? body]}]
  (let [text (if stream? (last (keep #(second (re-find #"(?s)^data: ?(.*)$" %)) (str/split body #"\n\n"))) body)
        [kind message] (read-strict (str text))
        {:strs [id result error]} (when (map? message) message)]
    (cond
      (= :duplicate-key kind) :open
      (not= :ok kind) :not-json
      (not (map? message)) :not-an-object
      (not (same-id? 1 id)) :other-id
      (some? error) :error
      (not (map? result)) :no-result
      (not= "complete" (get result "resultType" "complete")) :unknown-result-type
      (not (vector? (get result "tools"))) :open
      :else :result)))

(defn- check-answer [{:keys [status stream? body] :as answer}]
  (let [class (classify-answer answer)
        t (http/connect! "http://x.invalid/mcp"
                         {:http (fn [_] {:status status :body body
                                         :headers {"content-type" (if stream? "text/event-stream" "application/json")}})})
        [how what] (try [:returned (client/list-tools! (client/client {:name "c" :send! (:send! t)}))]
                        (catch Throwable e [:threw (or (:type (ex-data e)) (class-name e))]))
        problem (cond
                  (= :open class) nil
                  (= :result class) (when (= :threw how) (str "a result throws " what))
                  (= :returned how) "returned as a result"
                  (not (and (keyword? what) (= "tools.agents.mcp.error" (namespace what)))) (str "throws an untyped " what))]
    (when problem [:answers class problem])))

(def answers-target
  {:generate (fn [r n] (times n #(random-answer r)))
   :classes (fn [a] [(classify-answer a)])
   :check check-answer
   :shrink (fn [a fails?] (assoc a :body (shrink-text (:body a) #(fails? (assoc a :body %)))))})

;; ---------------------------------------------------------------------------
;; Threads that wait side by side in the stdio client
;; ---------------------------------------------------------------------------

;; Threads 0 to n-1 each wait for the answer to one request. This thread then
;; has the server, a `cat`, say the operations in their order, which is thus
;; known, whatever the threads do:
;;   [:note how]   a notification; how is what its handler does
;;   [:answer i]   the answer to request i
;;   [:cancel i]   request i is cancelled

(def ^:private stuck-ms 20000)

(defn- random-wait [r]
  (let [n (+ 2 (below r 4))
        ends (map (fn [i] [(if (chance r 0.15) :cancel :answer) i]) (range n))
        notes (times (+ 12 (below r 14)) (fn [] [:note (pick r [:ok :ok :slow :throw :ask])]))
        ops (java.util.ArrayList. ^java.util.Collection (concat ends notes))]
    (java.util.Collections/shuffle ops ^java.util.Random r)
    (into [[:threads n]] ops)))

(defn- complete
  "ops, with an answer at the end for each request that has none."
  [n ops]
  (into (vec ops) (map (fn [i] [:answer i]) (remove (set (map second (filter (comp #{:answer :cancel} first) ops))) (range n)))))

(defn- wrong-with-log
  "The handlers ran one at a time, in order, and all of them."
  [log notes]
  (when (not= log (vec (mapcat (fn [i] [[:start i] [:end i]]) (range notes))))
    (if (= (sort log) (sort (mapcat (fn [i] [[:start i] [:end i]]) (range notes))))
      "handlers overlap or are out of order"
      "a notification is lost or handled twice")))

(defn- check-waiting [[[_ n] & given]]
  (let [ops (complete n given)
        hows (mapv second (filter (comp #{:note} first) ops))
        before (into {} (keep-indexed (fn [at [what i]] (when (= :answer what) [i (count (filter (comp #{:note} first) (take at ops)))])) ops))
        cancelled (set (map second (filter (comp #{:cancel} first) ops)))
        log (atom [])
        ended (fn [] (count (filter (comp #{:end} first) @log)))
        ready (java.util.concurrent.CountDownLatch. n)
        transport (promise)
        note (fn [i] (mcp/notification "notifications/x" {"i" i}))
        answer (fn [id] (mcp/result-response id {}))
        ask (fn [id says]
              (try (let [r ((:send! @transport) (assoc (mcp/request id "x/y") "says" says))]
                     (if (nil? r) [:nil] [:id (get r "id")]))
                   (catch Throwable e (if-let [i (::note (ex-data e))] [:threw i] [:error (or (:type (ex-data e)) (class-name e))]))))
        nested (atom [])
        handle (fn [i]
                 (case (nth hows i)
                   :ok nil
                   :slow (Thread/sleep 2)
                   :throw (throw (ex-info "mine" {::note i}))
                   :ask (swap! nested conj [(str "n" i) (ask (str "n" i) [(answer (str "n" i))])])))
        t (stdio/connect! ["cat"]
                          {:on-notification (fn [m]
                                              (let [i (get-in m ["params" "i"])]
                                                (if (= "ready" i)
                                                  (.countDown ready)
                                                  (do (swap! log conj [:start i])
                                                      (try (handle i) (finally (swap! log conj [:end i])))))))
                           :json {:read mcp/read-json
                                  :write (fn [m] (str/join "\n" (map mcp/write-json (get m "says"))))}})
        say (fn [m says] ((:send! t) (assoc m "says" says)))
        in-thread (fn [f]
                    (let [p (promise)]
                      (doto (Thread. (fn [] (deliver p (f)))) (.setDaemon true) (.start))
                      p))]
    (deliver transport t)
    (try
      (let [waiting (mapv (fn [i] (in-thread (fn [] [(ask i [(note "ready")]) (ended)]))) (range n))
            ready? (.await ready stuck-ms java.util.concurrent.TimeUnit/MILLISECONDS)
            _ (when ready?
                (reduce (fn [i [what x]]
                          (case what
                            :note (do (say (mcp/notification "say") [(note i)]) (inc i))
                            :answer (do (say (mcp/notification "say") [(answer x)]) i)
                            :cancel (do (say (mcp/cancelled-notification x) []) i)))
                        0 ops))
            results (mapv #(deref % stuck-ms :stuck) waiting)
            ;; what is left is handled by requests of one more thread
            rest-of-it (deref (in-thread (fn [] (loop [j 0 acc []]
                                                  (let [r (ask (str "last" j) [(answer (str "last" j))])]
                                                    (if (= :threw (first r)) (recur (inc j) (conj acc r)) (conj acc r))))))
                              stuck-ms :stuck)
            thrown (when-not (= :stuck rest-of-it) (sort (map second (filter (comp #{:threw} first) (concat (map first (remove #{:stuck} results)) rest-of-it)))))
            problem (cond
                      (not ready?) "the threads do not get to wait"
                      (or (= :stuck rest-of-it) (some #{:stuck} results)) "a request is stuck"
                      (some (fn [[i [[how x] _]]] (not (or (= [:id i] [how x]) (= :threw how) (and (= :nil how) (cancelled i)))))
                            (map-indexed vector results)) "a request got something else than its answer"
                      (some (fn [[i [[how _] handled]]] (and (= :id how) (< handled (get before i 0))))
                            (map-indexed vector results)) "an answer overtook a handler"
                      (some (fn [[id r]] (not= [:id id] r)) @nested) "a request of a handler got something else than its answer"
                      (not= thrown (keep-indexed (fn [i how] (when (= :throw how) i)) hows)) "a handler's exception is lost or thrown twice"
                      :else (wrong-with-log @log (count hows)))]
        (when problem [:waiting problem]))
      (finally
        (.destroyForcibly ^Process (:process t))
        ((:close! t))))))

(def waiting-target
  {:generate (fn [r n] (times (quot (+ n 14) 15) #(random-wait r)))
   :classes (fn [[_ & ops]] (map (fn [[what how]] (if (= :note what) how what)) ops))
   :check check-waiting
   ;; the first element says how many threads there are and stays
   :shrink (fn [[threads & ops] fails?] (into [threads] (shrink-vector ops #(fails? (into [threads] %)) 60)))})

(def targets
  "[target steps] by name, steps being its share of a short run."
  {:stdio          [(lines-target :plain) 300]
   :stdio-legacy   [(lines-target :legacy) 300]
   :http           [(http-target random-message in-process) 300]
   :http-headers   [(http-target random-call in-process) 200]
   :streams        [(streams-target :plain) 400]
   :streams-legacy [(streams-target :legacy) 200]
   :lists          [lists-target 100]
   :answers        [answers-target 200]
   :waiting        [waiting-target 150]})
