(ns tools.agents.typesafe
  "A pure-Clojure client for TypeSafe's System One API
   (https://docs.typesafe.ai/api): typed questions about a `state`, answered
   with a probability per option instead of text. `decide` is
   `POST /v1/systemone`, `models-list` is `GET /v1/models`.

   There is no vendor SDK to follow, so the shape is the per-provider one of
   tools.agents.gemini: a `TypeSafeClient` record built by `client`, a typed
   ex-info error hierarchy, the shared retry loop, both runtimes. See
   docs/typesafe.md for the endpoint table and accessors, and
   docs/divergences.md for where it differs from the other clients.

   PORTABILITY: all network I/O goes through `tools.agents.http/request!`
   (or the client's injected :http). Everything else is plain clojure.core,
   run identically by both test runners; `getenv` and `*sleep-fn*` are
   testability seams, not runtime-specific leaves.

   AUTH: `Authorization: Bearer <key>`. Precedence: explicit :api-key ->
   TYPESAFE_API_KEY -> throw. The same wire shape is served by Experiential
   Labs (`https://api.experientiallabs.ai`, key EXPERIENTIAL_API_KEY) and by
   switch.yard's `experiential` pool (header `x-switchyard-provider:
   experiential`); point the client there with :base-url, :api-key and
   :headers. EXPERIENTIAL_API_KEY is deliberately NOT a fallback: it would
   send that key to api.typesafe.ai whenever :base-url was forgotten.

   RETRIES: 429, 529 and transport failures (no response at all), up to
   :max-retries (default 2) retries, backoff `0.5s * 2^n` capped at 8 s with
   `1 - 0.25 * rand` jitter, integer ms. No server retry header is
   documented, so none is honored.

   ERRORS: ex-info with ex-data {:type :status :body :headers
   :retries-taken}; a FastAPI 422 adds :detail, the decoded
   `[{\"loc\" .. \"msg\" .. \"type\" ..}]` vector.

   ACCESSORS: `answer`, `choice` and `probabilities` take a response and a
   question name (string or keyword) and never throw. They read TypeSafe's
   object-keyed `answers`; a provider returning answers as an array of
   {type,name,...} (OpenAI Decisions) can offer the same three names over
   its own shape."
  (:require [clojure.string :as str]
            [tools.agents.http :as http]
            [tools.agents.json :as json]
            [tools.agents.retry :as retry]
            [tools.agents.validate :as validate]))

(def default-base-url "https://api.typesafe.ai")

(def experiential-base-url
  "Experiential Labs' System One endpoint: same wire shape, key from
   EXPERIENTIAL_API_KEY (pass it as :api-key)."
  "https://api.experientiallabs.ai")

(def default-max-retries 2)

(defrecord TypeSafeClient [api-key base-url headers max-retries])

;; ---------------------------------------------------------------------------
;; JSON codec — tools.agents.json, bound to this namespace's error contract.
;; ---------------------------------------------------------------------------

(def ^:private json-opts
  {:prefix      "tools.agents.typesafe"
   :encode-type :tools.agents.typesafe/json-encode-error
   :parse-type  :tools.agents.typesafe/json-parse-error})

(def ^:private json-codec (json/codec json-opts))

(defn client-codec
  "The JSON codec `client` uses for its wire traffic: the built-in one, or
   the client's injected :json bound to this namespace's error contract."
  [client]
  (if-let [j (:json client)]
    (json/wrap-codec j json-opts)
    json-codec))

(defn write-json
  "Encode a Clojure value as a JSON string (tools.agents.json/write-json).
   Throws ex-info {:type :tools.agents.typesafe/json-encode-error}."
  [v]
  ((:write json-codec) v))

(defn read-json
  "Decode a JSON string (string-keyed maps, vectors). Throws ex-info
   {:type :tools.agents.typesafe/json-parse-error} on malformed input."
  [s]
  ((:read json-codec) s))

;; ---------------------------------------------------------------------------
;; Process boundary — testability seams.
;; ---------------------------------------------------------------------------

(defn- getenv [name]
  (System/getenv name))

(defn- sleep! [millis]
  (let [ms (long millis)]
    (when (pos? ms)
      (Thread/sleep ms)
      nil)))

;; Rebindable retry sleep; tests bind it to a no-op.
(def ^:dynamic *sleep-fn* sleep!)

;; ---------------------------------------------------------------------------
;; Credentials / client construction
;; ---------------------------------------------------------------------------

(defn- invalid-options! [fn-name option msg]
  (throw (ex-info (str "tools.agents.typesafe/" fn-name ": " option " " msg)
                  {:type :tools.agents.typesafe/invalid-options :option option})))

(defn- check-base-url!
  "url when a credential may go to it, else throws `invalid-options` without
   showing it: with user information in it, it holds a credential itself."
  [fn-name url]
  (when-let [problem (if (or (not (string? url)) (str/blank? url))
                       "must be a URL, not blank"
                       (validate/userinfo-problem url))]
    (invalid-options! fn-name :base-url problem))
  url)

(defn- check-http-and-json!
  "Throws `invalid-options` for an :http in opts that is no fn and a :json that
   is no codec."
  [fn-name opts]
  (when (and (contains? opts :json) (not (json/codec-map? (:json opts))))
    (invalid-options! fn-name :json (str "must be a map {:read (fn [s]) :write (fn [v])}, got: " (pr-str (:json opts)))))
  (when (and (contains? opts :http) (not (http/request-fn? (:http opts))))
    (invalid-options! fn-name :http (str "must be a request fn with tools.agents.http/request!'s contract, got: "
                                         (pr-str (type (:http opts)))))))

(defn- check-client!
  "The checks of :http and :json again before a request, since `assoc` on a
   client is documented. nil there is the built-in one."
  [fn-name client]
  (check-http-and-json! fn-name (into {} (remove (comp nil? val)) (select-keys client [:http :json]))))

(defn- resolve-max-retries [fn-name {:keys [max-retries]}]
  (or (retry/max-retries max-retries default-max-retries)
      (invalid-options! fn-name :max-retries "must be a finite number that fits a long")))

(defn- env
  "The variable's value, or nil when it is unset or blank."
  [getenv-fn name]
  (let [v (getenv-fn name)]
    (when-not (str/blank? v) v)))

(defn- check-credential!
  "s when it can be sent as a credential, else throws `invalid-credentials`,
   which says what is wrong with it and never shows it."
  [fn-name what s]
  (when-let [problem (validate/credential-problem s)]
    (throw (ex-info (str "tools.agents.typesafe/" fn-name ": " what " " problem)
                    {:type :tools.agents.typesafe/invalid-credentials})))
  s)

(defn resolve-credentials
  "Explicit :api-key -> TYPESAFE_API_KEY (via getenv-fn) -> throw
   {:type :tools.agents.typesafe/missing-credentials}; a blank variable counts
   as unset. Returns {:api-key s}.
   A key that cannot be sent as a header (blank, or with a line break,
   another control character or a character above U+007E) throws
   :tools.agents.typesafe/invalid-credentials."
  [{:keys [api-key]} getenv-fn]
  (if (some? api-key)
    {:api-key (check-credential! "client" "the :api-key" api-key)}
    (let [k (env getenv-fn "TYPESAFE_API_KEY")]
      (if k
        {:api-key (check-credential! "client" "the key in TYPESAFE_API_KEY" k)}
        (throw (ex-info (str "tools.agents.typesafe/client: no credentials found — pass :api-key, "
                             "or set the TYPESAFE_API_KEY environment variable")
                        {:type :tools.agents.typesafe/missing-credentials}))))))

(defn- lower-case-headers [m]
  (into {} (map (fn [[k v]] [(str/lower-case (name k)) (str v)])) m))

(defn client
  "Build a TypeSafeClient. Resolves the key eagerly: no key throws a
   catchable ex-info BEFORE any network request.

   opts:
     :api-key      Bearer key (falls back to TYPESAFE_API_KEY)
     :base-url     API root, host only, default `https://api.typesafe.ai`
                   (also TYPESAFE_BASE_URL). `experiential-base-url` for
                   Experiential Labs, or a switch.yard URL. Not with user
                   information (user:password@host)
     :headers      extra headers sent on every request, e.g.
                   {\"x-switchyard-provider\" \"experiential\"}; names are
                   lower-cased, values stringified
     :max-retries  retries after the first attempt, default 2; negatives
                   clamp to 0, a fraction is truncated, a non-number falls
                   back to the default
     :timeout-ms / :connect-timeout-ms
                   as every client here (600000 / 5000; nil disables)
     :http         request fn with tools.agents.http/request!'s contract
     :json         codec {:read :write}

   A non-fn :http, non-codec :json, bad timeout, blank :base-url or one with
   user information, and a :max-retries that is NaN, infinite or beyond a long
   throw {:type :tools.agents.typesafe/invalid-options :option k}. A blank
   environment variable counts as unset."
  ([] (client {}))
  ([opts]
   (check-http-and-json! "client" opts)
   (doseq [k [:timeout-ms :connect-timeout-ms]
           :when (and (contains? opts k) (not (http/timeout-option? (get opts k))))]
     (throw (ex-info (str "tools.agents.typesafe/client: " k " must be nil or a positive number of milliseconds, got: "
                          (pr-str (get opts k)))
                     {:type :tools.agents.typesafe/invalid-options :option k})))
   (let [creds (resolve-credentials opts getenv)]
     (map->TypeSafeClient
      (cond-> (merge {:base-url    (check-base-url! "client" (if (some? (:base-url opts))
                                                               (:base-url opts)
                                                               (or (env getenv "TYPESAFE_BASE_URL") default-base-url)))
                      :headers     (lower-case-headers (:headers opts))
                      :max-retries (resolve-max-retries "client" opts)}
                     (http/timeout-opts opts)
                     creds)
        (:http opts) (assoc :http (:http opts))
        (:json opts) (assoc :json (:json opts)))))))

;; ---------------------------------------------------------------------------
;; Error typing and retry policy
;; ---------------------------------------------------------------------------

(defn- status->type [status]
  (cond
    (= status 400) :tools.agents.typesafe/bad-request-error
    (= status 401) :tools.agents.typesafe/authentication-error
    (= status 403) :tools.agents.typesafe/permission-denied-error
    (= status 404) :tools.agents.typesafe/not-found-error
    (= status 422) :tools.agents.typesafe/unprocessable-entity-error
    (= status 429) :tools.agents.typesafe/rate-limit-error
    (= status 529) :tools.agents.typesafe/overloaded-error
    (and status (>= status 500)) :tools.agents.typesafe/internal-server-error
    :else :tools.agents.typesafe/api-status-error))

(defn retryable-status?
  "True for 429 (rate limit) and 529 (overloaded)."
  [status]
  (boolean (#{429 529} status)))

(def ^:private retry-initial-delay-ms 500)
(def ^:private retry-max-delay-ms 8000)

(defn retry-delay-ms
  "Backoff before attempt (retries-taken + 1), in ms: `min(8000, 500 *
   2^n)` scaled by `1 - 0.25 * rand`. rand-fn returns a double in [0, 1)."
  ([retries-taken] (retry-delay-ms retries-taken rand))
  ([retries-taken rand-fn]
   (let [base (min retry-max-delay-ms
                   (loop [i 0 v retry-initial-delay-ms]
                     (if (or (>= i retries-taken) (>= v retry-max-delay-ms)) v (recur (inc i) (* v 2)))))]
     (quot (* base (- 1000 (long (* 250 (rand-fn))))) 1000))))

(defn- parse-body
  "The decoded error body, or nil when it is empty or not JSON."
  [codec body]
  (when (seq body)
    (try ((:read codec) body) (catch Exception _ nil))))

(defn- error-detail
  "FastAPI's `detail`: a [{loc msg type}] vector on a 422, usually a string
   otherwise. A gateway in front of the API (Vercel AI Gateway's /typesafe
   route) answers with an OpenAI-style {\"error\" {\"message\" ...}} instead,
   read as the message. Returns [message detail-vector-or-nil]."
  [parsed]
  (let [d (when (map? parsed) (get parsed "detail"))
        e (when (map? parsed) (get parsed "error"))]
    (cond
      (string? d)     [d nil]
      (and (map? e) (string? (get e "message")))
                      [(get e "message") nil]
      (sequential? d) [(str/join "; " (keep (fn [e]
                                              (when (map? e)
                                                (let [loc (get e "loc") msg (get e "msg")]
                                                  (str (when (sequential? loc) (str (str/join "." loc) ": ")) msg))))
                                            d))
                       (vec d)]
      :else           [nil nil])))

(defn- http-status-error [codec label status body headers retries-taken]
  (let [[msg detail] (error-detail (parse-body codec body))
        shown        (cond (seq msg) msg (seq body) body :else nil)]
    (ex-info (str label ": HTTP " status (when shown (str " " shown)))
             (cond-> {:type (status->type status) :status status :body body :headers headers
                      :retries-taken retries-taken}
               detail (assoc :detail detail)))))

(defn- connection-error [label ^Throwable e retries-taken]
  (let [timeout? (http/timeout-exception? e)]
    (ex-info (str label ": " (if timeout? "request timed out" "connection failed") ": " e)
             (cond-> {:type :tools.agents.typesafe/api-connection-error :status nil :body nil :headers nil
                      :retries-taken retries-taken}
               timeout? (assoc :timeout? true))
             e)))

(defn- own-error? [e]
  (let [t (:type (ex-data e))]
    (and (keyword? t) (= "tools.agents.typesafe" (namespace t)))))

(defn- two-xx? [status]
  (boolean (and status (>= status 200) (< status 300))))

;; ---------------------------------------------------------------------------
;; Transport
;; ---------------------------------------------------------------------------

(defn- endpoint-url [base-url path]
  (str (if (str/ends-with? base-url "/") (subs base-url 0 (dec (count base-url))) base-url) path))

(defn- invalid-path! [fn-name problem]
  (throw (ex-info (str "tools.agents.typesafe/" fn-name ": the :path " problem)
                  {:type :tools.agents.typesafe/invalid-request})))

(defn- exchange!
  "One exchange through the client's :http fn (default
   tools.agents.http/request!), with the client's timeouts. A request that
   tools.agents.http cannot build is no connection failure, and sending it
   again cannot help: it becomes an error of this namespace, which the retry
   loop does not retry. No value is shown."
  [client fn-name req]
  (try
    ((or (:http client) http/request!) (http/with-timeouts req client))
    (catch clojure.lang.ExceptionInfo e
      (let [{:keys [type problem header option]} (ex-data e)
            msg (str "tools.agents.typesafe/" fn-name ": " (ex-message e))]
        (cond
          (not= :tools.agents.http/invalid-request type) (throw e)
          option           (invalid-options! fn-name option "cannot be used: nil or a positive number of milliseconds")
          (and (= :url problem) (not (http/absolute-http-url? (:base-url client))))
          (invalid-options! fn-name :base-url "is not an absolute http(s) URL")
          (= :url problem) (invalid-path! fn-name "does not give a URL that can be requested")
          (= "authorization" header)
          (throw (ex-info msg {:type :tools.agents.typesafe/invalid-credentials :header header}))
          :else (throw (ex-info msg (cond-> {:type :tools.agents.typesafe/invalid-request}
                                      header (assoc :header header)))))))))

(defn request!
  "One logical request: encode :body once, then attempt through the client's
   :http (default tools.agents.http/request!), retrying 429/529 and transport
   failures (`retryable-status?`, `retry-delay-ms`, :max-retries). Returns
   the decoded 2xx body (nil when empty).

   fn-name labels error messages (\"decide\" -> \"tools.agents.typesafe/decide: \").

   req:
     :method   :get | :post | ... (default :post)
     :path     appended to :base-url, e.g. \"/v1/systemone\"; one that does
               not begin with \"/\" is :invalid-request
     :body     JSON value; content-type application/json is sent only with one
     :headers  extra headers, merged over the client's :headers

   Throws ex-info {:type (status->type) :status :body :headers
   :retries-taken} on a final non-2xx (a 422 adds :detail),
   :tools.agents.typesafe/api-connection-error when no response arrived,
   :tools.agents.typesafe/json-parse-error on a malformed 2xx body (not
   retried), :tools.agents.typesafe/missing-credentials for a client map
   without :api-key. What cannot be sent throws before any I/O and is never
   retried: :invalid-credentials for the key, :invalid-options for the
   :base-url, a timeout or :max-retries, :invalid-request with the name in
   :header for another header, or without one for :path."
  ([client req] (request! client "request!" req))
  ([client fn-name {:keys [method path body headers] :or {method :post}}]
   (let [label    (str "tools.agents.typesafe/" fn-name)
         _        (when-not (:api-key client)
                    (throw (ex-info (str label ": client has no :api-key — build it via tools.agents.typesafe/client")
                                    {:type :tools.agents.typesafe/missing-credentials})))
         _        (check-credential! fn-name "the :api-key" (:api-key client))
         _        (some->> (validate/path-problem path) (invalid-path! fn-name))
         _        (check-client! fn-name client)
         codec    (client-codec client)
         body-str (when (some? body) ((:write codec) body))
         hdrs     (merge (cond-> {"authorization" (str "Bearer " (:api-key client))
                                  "accept"        "application/json"}
                           body-str (assoc "content-type" "application/json"))
                         (:headers client)
                         (lower-case-headers headers))
         url      (endpoint-url (check-base-url! fn-name (:base-url client)) path)]
     (retry/with-retries
      {:max-retries (resolve-max-retries fn-name client)
       :attempt     (fn [_]
                      (-> (exchange! client fn-name (cond-> {:method method :url url :headers hdrs}
                                                      body-str (assoc :body body-str)))
                          (update :body http/string-body)))
       :rethrow?    own-error?
       :retryable?  (fn [{:keys [error response]}]
                      (or (some? error) (retryable-status? (:status response))))
       :delay       (fn [{:keys [retries-taken]}] (retry-delay-ms retries-taken))
       :sleep!      #(*sleep-fn* %)
       :finish      (fn [{:keys [retries-taken error response]}]
                      (if error
                        (throw (connection-error label error retries-taken))
                        (let [{:keys [status headers] resp-body :body} response]
                          (if (two-xx? status)
                            (when (seq resp-body) ((:read codec) resp-body))
                            (throw (http-status-error codec label status resp-body headers retries-taken))))))}))))

;; ---------------------------------------------------------------------------
;; Public API — endpoints
;; ---------------------------------------------------------------------------

(defn- danger-zone-headers [{:keys [images? long-context? headers]}]
  (cond-> (or headers {})
    images?       (assoc "typesafe-danger-zone-images" "true")
    long-context? (assoc "typesafe-danger-zone-long-context" "true")))

(defn decide
  "POST request to {base-url}/v1/systemone and return the decoded response
   {\"model\" .. \"answers\" {<name> {\"type\" ..}} \"usage\" {..}}.

   request is passed through to JSON verbatim: \"model\" (required),
   \"state\" (string, map or vector), \"questions\" (a map keyed by question
   name; types noul, choice, score, box) and optional \"assets\" (images as
   data_base64; multipart is not supported).

   opts:
     :images?        true -> `TypeSafe-Danger-Zone-Images: true` (assets, box)
     :long-context?  true -> `TypeSafe-Danger-Zone-Long-Context: true`
     :headers        extra headers for this call

   Errors as `request!`."
  ([client request] (decide client request nil))
  ([client request opts]
   (request! client "decide" {:method :post :path "/v1/systemone" :body request
                              :headers (danger-zone-headers opts)})))

(defn models-list
  "GET {base-url}/v1/models. Returns the decoded body unchanged (its shape is
   not documented). Errors as `request!`."
  [client]
  (request! client "models-list" {:method :get :path "/v1/models"}))

;; ---------------------------------------------------------------------------
;; Public API — response accessors
;; ---------------------------------------------------------------------------
;; Shared names across decision providers: (answer r q), (choice r q),
;; (probabilities r q). Each returns nil, never throws, on a missing
;; question or a value of the wrong shape.

(defn answer
  "The answer map for question `question` (string or keyword, matched by
   its JSON key) in a `decide` response, e.g. {\"type\" \"noul\" \"noul\"
   0.93}; nil when absent, and for a `question` that is neither (answers
   are keyed by name, so there is no positional lookup as in openai's)."
  [response question]
  (let [answers (when (map? response) (get response "answers"))
        k       (when (or (string? question) (keyword? question) (symbol? question))
                  (json/json-key->str question))
        a       (when (and k (map? answers)) (get answers k))]
    (when (map? a) a)))

(defn choice
  "The top option name of a `choice` answer; nil for any other type or when
   absent."
  [response question]
  (let [a (answer response question)
        c (get a "choice")]
    (when (and (= "choice" (get a "type")) (string? c)) c)))

(defn probabilities
  "The `probabilities` map of a `choice` (option name -> p) or `score`
   (level -> p) answer, keys verbatim as the wire sends them (score levels
   are the strings \"0\", \"1\", ...). nil for noul and box answers, which
   carry none (noul's own value is the probability of true), and when
   absent."
  [response question]
  (let [a (answer response question)
        p (get a "probabilities")]
    (when (and (contains? #{"choice" "score"} (get a "type")) (map? p)) p)))
