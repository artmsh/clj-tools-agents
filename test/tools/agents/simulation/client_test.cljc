(ns tools.agents.simulation.client-test
  "Laws that hold for every client: how long a retry waits, which timeouts are
   taken, that no credential gets into an exception, and that an accessor
   documented as never throwing never does. The transport is an injected fn, or a
   server on this machine."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.anthropic :as a]
            [tools.agents.gemini :as g]
            [tools.agents.http :as http]
            [tools.agents.openai :as oai]
            [tools.agents.simulation :as sim :refer [pick weighted many one-in? cover!]]
            [tools.agents.test-support :refer [start-server!]]
            [tools.agents.token :as token]
            [tools.agents.typesafe :as ts]))

(defn- thrown [f] (try (f) nil (catch Exception e e)))

;; ---------------------------------------------------------------------------
;; Backoff
;; ---------------------------------------------------------------------------

(def ^:private delays
  "Client -> [first-ms cap-ms delay], where (delay n rand) is in ms."
  {:openai    [500 8000 (fn [n x] (oai/retry-delay-ms n {} 0 (constantly x)))]
   :typesafe  [500 8000 (fn [n x] (ts/retry-delay-ms n (constantly x)))]
   :gemini    [1000 60000 (fn [n x] (g/retry-delay-ms n (constantly x)))]
   ;; Its random number is its own.
   :anthropic [500 8000 (fn [n _] (* 1000 (#'a/backoff-seconds n nil)))]})

(defn- check-delay [{:keys [client n x]}]
  (let [[first-ms cap delay] (delays client)
        base  (min cap (* first-ms (bigint (.pow (biginteger 2) (int (min n 100))))))
        [low high] (if (= :gemini client) [base (min cap (+ base 1000))] [(dec (* 3/4 base)) base])
        ms    (delay n x)]
    (cover! [client (= base cap)])
    (cond (not (<= low ms high)) {:class :bounds :detail [low ms high]}
          (and (not= :anthropic client) (< n Long/MAX_VALUE) (> ms (delay (inc n) x)))
          {:class :shorter-later :detail [ms (delay (inc n) x)]})))

(deftest a-backoff-stays-in-its-bounds-at-any-count
  (sim/check! "clients, backoff" {:gen (fn [^java.util.Random r]
                                         {:client (pick r (vec (keys delays)))
                                          :n      (weighted r [[8 (.nextInt r 12)] [3 (.nextInt r 2000)] [1 Long/MAX_VALUE]])
                                          :x      (weighted r [[4 (.nextDouble r)] [1 0.0] [1 (Math/nextDown 1.0)]])})
                                  :check check-delay :n 700}))

;; ---------------------------------------------------------------------------
;; Retry-After
;; ---------------------------------------------------------------------------

(def ^:private rfc-1123 java.time.format.DateTimeFormatter/RFC_1123_DATE_TIME)

(defn- number-text [^java.util.Random r]
  (let [digits #(apply str (many r %1 %2 (fn [] (.nextInt r 10))))]
    (str (pick r ["" "" "" "+" "-"])
         (case (int (.nextInt r 3)) 0 (digits 1 4) 1 (str (digits 1 3) "." (digits 0 4)) 2 (str "." (digits 1 4)))
         (weighted r [[5 ""] [2 (str (pick r ["e" "E"]) (pick r ["" "+" "-"]) (.nextInt r 5))] [1 "e400"] [1 "e-400"]]))))

(def ^:private base-s "What now is near to, in seconds." 1800000000)

(defn- wait-case
  "A header value: [:number text], [:date text epoch-ms] or [:other text]."
  [^java.util.Random r]
  (case (weighted r [[5 :number] [3 :date] [2 :other]])
    :number [:number (number-text r)]
    :date   (let [t (.atOffset (java.time.Instant/ofEpochSecond (if (one-in? r 4) (.nextInt r) (+ base-s (- (.nextInt r 400) 150)))) (java.time.ZoneOffset/ofHoursMinutes (- (.nextInt r 24) 11) 0))]
              [:date (.format ^java.time.format.DateTimeFormatter rfc-1123 t) (.toEpochMilli (.toInstant t))])
    :other  [:other (pick r ["" " " "soon" "1,5" "1_000" "--1" "." "e5" "1e" "1.2.3" "12:00" "Wed, 21 Oct 2015" "Wed, 21 Foo 2015 07:28:00 GMT"
                             "Wed, 21 Oct 2015 07:28:00 XYZ" "Oct" "Oct 21 07:28:00 2015" "Wed, 21 Oct 99999999999999999999 07:28:00 GMT"
                             (str (char 0x663)) "#=(+ 1 2)"])]))

(defn- openai-wait "What the header means in ms, by BigDecimal and java.time; :veto over two minutes." [[kind text at] factor now]
  (case kind
    :number (let [ms (* factor (bigdec text))] (if (> ms 120000) :veto ms))
    :date   (when (not= 1 factor) (let [ms (- at now)] (if (> ms 120000) :veto ms)))
    :other  nil))

(defn- check-openai-wait [{:keys [seconds millis now]}]
  (let [want (or (when millis (openai-wait millis 1 now)) (when seconds (openai-wait seconds 1000 now)))
        got  (oai/parse-retry-after-ms (cond-> {} seconds (assoc "retry-after" (second seconds)) millis (assoc "retry-after-ms" (second millis))) now)]
    (cover! [(first millis) (first seconds) (cond (nil? want) :none (= :veto want) :veto (neg? want) :past :else :wait)])
    (when-not (cond (nil? want)    (nil? got)
                    (= :veto want) (and got (> got 120000))
                    ;; A wait before now may be cut off, it is no wait.
                    (neg? want)    (and got (<= got 0))
                    :else          (and (integer? got) (<= (abs (- want got)) 1)))
      {:class :wait :detail [want got]})))

(deftest openai-retry-after-agrees-with-the-jdk
  (sim/check! "openai, retry-after" {:gen (fn [^java.util.Random r]
                                            {:seconds (when-not (one-in? r 5) (wait-case r))
                                             :millis  (when (one-in? r 3) (wait-case r))
                                             :now     (+ (* 1000 base-s) (.nextInt r 2000))})
                                     :check check-openai-wait :n 1000}))

(defn- check-anthropic-wait [[kind text]]
  (let [want (when (= :number kind) (let [s (bigdec text)] (when-not (neg? s) (min 60M s))))
        got  (#'a/parse-retry-after {"retry-after" text})]
    (cover! [kind (some? want)])
    (when-not (if want (and got (< (abs (- (double want) got)) 1e-9)) (or (nil? got) (zero? got)))
      {:class :wait :detail [want got]})))

(deftest anthropic-retry-after-is-a-decimal-number-of-seconds
  (sim/check! "anthropic, retry-after" {:gen wait-case :check check-anthropic-wait :n 500}))

;; ---------------------------------------------------------------------------
;; The clients
;; ---------------------------------------------------------------------------

(def ^:private clients
  "Client -> [make call credential-options]"
  {:anthropic [a/client  #(a/messages-create % {"model" "m"})     [:api-key :auth-token :credential-source]]
   :openai    [oai/client #(oai/responses-create % {"model" "m"}) [:api-key :credential-source]]
   :gemini    [g/client  #(g/generate-content % "m" {})           [:api-key :credential-source]]
   :typesafe  [ts/client #(ts/decide % {"model" "m"})             [:api-key]]})

(defn- typed? [e] (some-> (:type (ex-data e)) namespace (str/starts-with? "tools.agents.")))

(defn- check-timeout [{:keys [client option value]}]
  (let [[make call] (clients client)
        valid?   (or (nil? value) (and (number? value) (not (and (float? value) (or (Double/isNaN value) (Double/isInfinite value))))
                                       (pos? value)))
        ;; A finite one above 1e15 is cut to it (R123).
        given    (if (and valid? value (< 1000000000000000 value)) 1000000000000000 value)
        seen     (atom nil)
        error    (thrown #(call (make {:api-key "k" :base-url "http://127.0.0.1:1" option value
                                       :http (fn [req] (reset! seen req) {:status 200 :headers {} :body "{}"})})))
        ;; Of http/client's two options only this one is its own.
        jdk      (when (= :connect-timeout-ms option) (thrown #(http/client {option value})))]
    (cover! [valid? option])
    (cond (not= valid? (http/timeout-option? value)) {:class :rule :detail value}
          valid?        (cond error (merge {:class :refused} {:detail (str error)})
                              jdk   {:class :jdk-refused :detail (str jdk)}
                              (not= given (get @seen option ::none)) {:class :lost :detail (get @seen option)})
          (nil? error)  {:class :taken}
          @seen         {:class :sent}
          (not= ["invalid-options" option] [(name (:type (ex-data error))) (:option (ex-data error))]) {:class :type :detail (str error)}
          (and (= :connect-timeout-ms option) (not (typed? jdk))) {:class :jdk-taken :detail (str jdk)})))

(deftest one-rule-for-timeouts-in-every-client
  (sim/check! "clients, timeouts" {:gen (fn [r] {:client (pick r (vec (keys clients))) :option (pick r [:timeout-ms :connect-timeout-ms])
                                                 :value  (pick r [nil 0 -1 1 250 0.5 -0.0 1e15 1e16 ##NaN ##Inf ##-Inf 1N 5M 1/2 -1/2 0M Long/MAX_VALUE
                                                                  1000000000000000 1000000000000001 1000000000000000000000N "5" :a true [] {}])})
                                   :check check-timeout :n 200}))

(deftest a-timeout-above-the-limit-works-on-the-built-in-transport ; R123
  (let [status (atom 200)
        {:keys [port stop!]} (start-server! 0 "/" (fn [_] {:status @status :headers {"content-type" "application/json"} :body "{}"}))]
    (try
      (doseq [[client [make call]] clients
              ms                   [Long/MAX_VALUE 1e18]
              assoc?               [false true]]
        (testing (pr-str client ms (if assoc? 'assoc 'option))
          (let [opts {:api-key "k" :base-url (str "http://127.0.0.1:" port) :max-retries 0}
                big  {:timeout-ms ms :connect-timeout-ms ms}
                c    (if assoc? (merge (make opts) big) (make (merge opts big)))]
            (reset! status 200)
            (is (= {} (call c)))
            (reset! status 500)
            (is (= 500 (:status (ex-data (thrown #(call c))))))
            (when-let [stream ({:anthropic a/messages-stream :openai oai/responses-stream :gemini #(g/generate-content-stream %1 "m" %2)} client)]
              (is (= 500 (:status (ex-data (thrown #(stream c {"model" "m"}))))) "the error of a stream has a deadline")))))
      (finally (stop!)))))

;; Credentials ---------------------------------------------------------------

(defn- source [t] (reify token/TokenSource (-token [_] t) (-invalidate [_ _] false)))

(def ^:private failures
  {:unauthorized {:status 401 :headers {"request-id" "r"} :body "{\"error\":{\"message\":\"no\"}}"}
   :broken       {:status 500 :headers {} :body "<html>"}
   :no-json      {:status 200 :headers {} :body "{"}
   :refused      (java.net.ConnectException. "refused")
   :timeout      (java.net.http.HttpTimeoutException. "late")})

(defn- secret-case [r]
  (let [client (pick r (vec (keys clients)))]
    {:client  client
     :place   (pick r (conj (nth (clients client) 2) :base-url))
     :between (str (pick r ["" "\n" "\r\nx: " "\t" (char 0) (char 127) (char 0x80) (char 0xe9) (char 0xff) (char 0x100) (char 0x4e2d) (str (char 0xd83c) (char 0xdf89))]))
     :failure (pick r (vec (keys failures)))}))

(defn- check-secret [{:keys [client place between failure]}]
  (let [[make call] (clients client)
        secret (str "SECRETa" between "SECRETb")
        calls  (atom 0)
        answer (failures failure)
        opts   (merge {:api-key "k" :base-url "https://x.example" :max-retries 0
                       :http (fn [_] (swap! calls inc) (if (map? answer) answer (throw answer)))}
                      (case place
                        :base-url          {:base-url (str "https://user:" secret "@x.example")}
                        :credential-source {:api-key nil :credential-source (source secret)}
                        :auth-token        {:api-key nil :auth-token secret}
                        {place secret}))
        error  (thrown #(call (make (into {} (remove (comp nil? val)) opts))))
        shown  (str error (some-> error Throwable->map pr-str))
        unusable? (or (not= "" between) (= :base-url place))]
    (cover! [client place (if unusable? :unusable failure)])
    (cond (not (typed? error))             {:class :untyped :detail (str error)}
          (str/includes? shown "SECRET")   {:class :shown :detail shown}
          (and unusable? (pos? @calls))    {:class :sent :detail (str error)}
          (and (not unusable?) (zero? @calls)) {:class :not-sent :detail (str error)})))

(deftest no-exception-shows-a-credential
  (sim/check! "clients, credentials" {:gen secret-case :check check-secret :n 160}))

;; ---------------------------------------------------------------------------
;; Accessors
;; ---------------------------------------------------------------------------

(def ^:private accessors
  "Name -> [accessor a-valid-response valid-result?]"
  (let [calls?  #(and (vector? %) (every? map? %))
        text?   #(or (nil? %) (string? %))
        map-or-nil? #(or (nil? %) (map? %))
        openai  {"answers" [{"name" "q" "type" "choice" "choice" "a" "probabilities" [{"value" "a" "probability" 0.5}]}]}
        typesafe {"answers" {"q" {"type" "choice" "choice" "a" "probabilities" {"a" 0.5}}}}]
    {"gemini/output-text"         [g/output-text {"candidates" [{"content" {"parts" [{"text" "a"} {"thought" true "text" "b"}]}}]} text?]
     "gemini/stream-complete?"    [g/stream-complete? {"candidates" [{"finishReason" "STOP"}]} boolean?]
     "anthropic/tool-calls"       [a/tool-calls {"content" [{"type" "tool_use" "id" "i" "name" "n" "input" {}}]} calls?]
     "openai/tool-calls"          [oai/tool-calls {"choices" [{"message" {"tool_calls" [{"id" "i" "type" "function" "function" {"name" "n" "arguments" "{}"}}]}}]} calls?]
     "openai/response-tool-calls" [oai/response-tool-calls {"output" [{"type" "function_call" "call_id" "i" "name" "n" "arguments" "{"}]} calls?]
     "openai/answer"              [#(oai/answer % "q") openai map-or-nil?]
     "openai/answer by position"  [#(oai/answer % 0) openai map-or-nil?]
     "openai/choice"              [#(oai/choice % :q) openai #(or (nil? %) (string? %) (boolean? %))]
     "openai/probabilities"       [#(oai/probabilities % "q") openai map-or-nil?]
     "typesafe/answer"            [#(ts/answer % "q") typesafe map-or-nil?]
     "typesafe/choice"            [#(ts/choice % :q) typesafe text?]
     "typesafe/probabilities"     [#(ts/probabilities % "q") typesafe map-or-nil?]}))

(deftest an-accessor-reads-any-json-without-throwing
  (sim/check! "clients, accessors" {:gen     (fn [r] (let [k (pick r (vec (keys accessors)))]
                                                       {:accessor k :response (nth (iterate #(sim/damage r %) (second (accessors k))) (inc (.nextInt ^java.util.Random r 2)))}))
                                    :check   (fn [{:keys [accessor response]}]
                                               (let [[f _ valid?] (accessors accessor) got (f response)]
                                                 (cover! [accessor (boolean (if (coll? got) (seq got) got))])
                                                 (when-not (valid? got) {:class [:shape accessor] :detail got})))
                                    :smaller (fn [c] (map #(assoc c :response %) (sim/smaller (:response c))))
                                    :n       1000}))