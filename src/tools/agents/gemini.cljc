(ns tools.agents.gemini
  "A pure-Clojure client for the Gemini Developer API
   (https://generativelanguage.googleapis.com), ergonomically modeled on the
   official google-genai Python client (`genai.Client(api_key=...)`
   constructor, `client.models.generate_content(model=..., contents=...,
   config=...)` resource method, typed error hierarchy).

   Sibling of tools.agents.anthropic and tools.agents.openai — same
   architecture, same two runtimes, same leaf-I/O and JSON-codec design.
   See docs/gemini.md 'Parity with python-genai' for the SDK parity table,
   and docs/divergences.md for the deliberate divergences from the sibling
   clients.

   Runs unmodified on JVM Clojure and Babashka. The 'client object' here is a
   `GeminiClient` record built by `client`; it retains Clojure's map-style
   keyword lookup and immutable update semantics on both runtimes.

   PORTABILITY: all network I/O goes through `tools.agents.http/request!`,
   the shared HTTP request function tools.agents.anthropic and
   tools.agents.openai use too, which needs no reader conditional.
   Everything else — URL/header building, the hand-rolled JSON codec,
   error typing, credential resolution, the retry policy, output-text
   extraction — is plain, portable clojure.core exercised identically by both
   test runners. `getenv` (env-var access) and `sleep!` (retry backoff) touch
   the process too, but need no reader conditional — they are testability
   seams, not runtime-specific leaves.

   AUTH: unlike anthropic-sdk-python's api_key/auth_token split and
   openai-python's single Bearer token, the Gemini Developer API authenticates
   every request with an `x-goog-api-key` header carrying a bare API key — no
   `Bearer ` prefix (confirmed from python-genai's `_api_client.py`: `self.
   _http_options.headers['x-goog-api-key'] = self.api_key`). Credential
   precedence: explicit :api-key -> GOOGLE_API_KEY env var -> GEMINI_API_KEY
   env var -> throw (same precedence and same two env vars as python-genai's
   `get_env_api_key`, which logs a warning and prefers GOOGLE_API_KEY when
   both are set — this library just picks GOOGLE_API_KEY silently, since the
   two runtimes share no common logging facility). A :credential-source
   (tools.agents.token/TokenSource, e.g. an OAuth access-token cache) is sent
   as `Authorization: Bearer <token>` instead, fetched per attempt.

   URL SHAPE: unlike anthropic/openai, the model is part of the URL path, not
   the request body — `client.models.generate_content(model=\"gemini-2.5-
   flash\", ...)` becomes `POST {base-url}/{api-version}/models/{model}:
   generateContent`. `generate-content`/`count-tokens` below take `model` as
   an explicit argument for exactly this reason; `request` never carries a
   \"model\" key. A `model` already prefixed with \"models/\" or
   \"tunedModels/\" keeps its prefix; a bare model id gets \"models/\"
   prepended, matching the SDK's own path-building. What follows the prefix is
   percent-encoded, but for a `/`, which stays; an empty name or segment, and a
   name with \"..\", \"?\" or \"&\", throws :tools.agents.gemini/invalid-request
   before any I/O.

   RETRIES: on by default (:max-retries, default 4 — python-genai's
   `_RETRY_ATTEMPTS = 5` including the initial call, so 4 retries) on
   408/429/500/502/503/504 and connection failures, exponential backoff
   ported from python-genai's tenacity `wait_exponential_jitter(initial=1.0,
   max=60.0, exp_base=2, jitter=1)`: `delay = min(max, initial * exp_base^n +
   random.uniform(0, jitter))` where n is retries-already-taken. Unlike
   tools.agents.openai's port of openai-python's retry policy, this is NOT
   confirmed to honor a server-sent `Retry-After`/`X-Should-Retry` header —
   python-genai's retry predicate is a bare status-code set with no header
   inspection found in `_api_client.py`, so none is implemented here either.
   `retryable-status?`/`retry-delay-ms` are pure, with the RNG injected;
   there is no `should-retry?`, since no header input exists to decide on.

   JSON: there is no JSON library available on both runtimes without
   adding a dependency, so `write-json`/`read-json` below wrap the small
   hand-written codec shared in tools.agents.json. Map keys are strings or
   keywords passed through VERBATIM (no kebab<->snake conversion — camelCase
   request/response keys like \"generationConfig\"/\"maxOutputTokens\" are
   typed exactly as the REST API expects). See docs/gemini.md 'JSON: a small
   hand-rolled codec, not a dependency'.

   STREAMING: `generate-content-stream` is python-genai's
   `client.models.generate_content_stream`. The streaming variant is a
   SEPARATE endpoint (`:streamGenerateContent?alt=sse`), not a `:stream true`
   request flag the way anthropic/openai model it, so there is no flag to
   reject on `generate-content`. It returns a single-use reducible (see
   tools.agents.stream) of decoded GenerateContentResponse chunks; retries
   cover only the opening request. `accumulate-chunk`/`accumulate-stream`
   join the chunks into one response that `output-text` reads. Gemini sends
   NO terminal event: EOF is the normal end (`tools.agents.stream/outcome`
   is `:eof` for a complete stream AND for a cut-off one), so completeness
   is read from the data, via `stream-complete?` (a finishReason on every
   candidate, or a promptFeedback.blockReason). See docs/gemini.md
   'Streaming'."
  (:require [clojure.string :as str]
            [tools.agents.http :as http]
            [tools.agents.json :as json]
            [tools.agents.retry :as retry]
            [tools.agents.stream :as stream]
            [tools.agents.token :as token]
            [tools.agents.validate :as validate]))

;; python-genai's HttpOptions defaults (Gemini Developer API, not Vertex):
;; base_url = 'https://generativelanguage.googleapis.com/', api_version =
;; 'v1beta'. Kept as two separate values (not baked into one string) so
;; `messages-url` below can join them the same way tools.agents.anthropic
;; joins base-url + path, rather than string-concatenating a third segment.
(def default-base-url "https://generativelanguage.googleapis.com")
(def default-api-version "v1beta")

;; python-genai's _RETRY_ATTEMPTS = 5 (the initial call plus 4 retries) — see
;; the ns docstring's RETRIES section. Unlike tools.agents.anthropic/
;; tools.agents.openai, which each store max-retries as "retries after the
;; first attempt" too, this is deliberately the same convention (a count of
;; RETRIES, not attempts), so default-max-retries = 4 here, not 5.
(def default-max-retries 4)

(defrecord GeminiClient [api-key base-url api-version max-retries])

;; ---------------------------------------------------------------------------
;; JSON codec — tools.agents.json, bound to this namespace's error contract.
;; ---------------------------------------------------------------------------

(def ^:private json-opts
  {:prefix      "tools.agents.gemini"
   :encode-type :tools.agents.gemini/json-encode-error
   :parse-type  :tools.agents.gemini/json-parse-error})

(def ^:private json-codec (json/codec json-opts))

(defn client-codec
  "The JSON codec `client` uses for its wire traffic: the built-in one, or
   the client's injected :json bound to this namespace's error contract
   (tools.agents.json/wrap-codec). A map {:read :write :read-jsonl :key->str}."
  [client]
  (if-let [j (:json client)]
    (json/wrap-codec j json-opts)
    json-codec))

(defn write-json
  "Encode a Clojure value as a JSON string (tools.agents.json/write-json). Map
   keys may be strings or keywords, encoded verbatim; every character below
   0x20 is \\u00XX-escaped. Throws ex-info
   {:type :tools.agents.gemini/json-encode-error} on an unsupported value."
  [v]
  ((:write json-codec) v))

(defn read-json
  "Decode a JSON string into a Clojure value (tools.agents.json/read-json):
   objects become maps with STRING keys, arrays become vectors, numbers stay
   numbers. Throws ex-info {:type :tools.agents.gemini/json-parse-error} on
   malformed input — never returns a partial result."
  [s]
  ((:read json-codec) s))

;; ---------------------------------------------------------------------------
;; Process boundary — `getenv` and `sleep!` are testability seams.
;; Network I/O is tools.agents.http/request!, called from send-json! below.
;; ---------------------------------------------------------------------------

(defn- getenv [name]
  (System/getenv name))

(defn- sleep! [millis]
  (let [ms (long millis)]
    (when (pos? ms)
      (Thread/sleep ms)
      nil)))

;; Rebindable retry sleep — same pattern as tools.agents.anthropic's
;; *sleep-fn*: tests bind this to a no-op so the retry-loop tests below run in
;; milliseconds rather than paying the real (>= 1s) backoff delay.
(def ^:dynamic *sleep-fn* sleep!)

;; ---------------------------------------------------------------------------
;; Credentials / client construction
;; ---------------------------------------------------------------------------

(defn- invalid-options! [fn-name option msg]
  (throw (ex-info (str "tools.agents.gemini/" fn-name ": " option " " msg)
                  {:type :tools.agents.gemini/invalid-options :option option})))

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
    (throw (ex-info (str "tools.agents.gemini/" fn-name ": " what " " problem)
                    {:type :tools.agents.gemini/invalid-credentials})))
  s)

(defn resolve-credentials
  "Pure credential-resolution logic, factored out for testability (process env
   vars can't be reliably unset mid-test-run, so tests inject a fake getenv-fn
   instead of touching the real environment).

   Precedence: explicit :api-key -> GOOGLE_API_KEY env var -> GEMINI_API_KEY
   env var -> throw; a blank variable counts as unset. Same order and same two env vars as python-genai's
   `get_env_api_key` (see ns docstring's AUTH section). Returns {:api-key s}.
   A key that cannot be sent as a header (blank, or with a line break,
   another control character or a character above U+007E) throws :tools.agents.gemini/invalid-credentials."
  [{:keys [api-key]} getenv-fn]
  (if (some? api-key)
    {:api-key (check-credential! "client" "the :api-key" api-key)}
    (let [google-key (env getenv-fn "GOOGLE_API_KEY")
          gemini-key (env getenv-fn "GEMINI_API_KEY")]
      (cond
        google-key {:api-key (check-credential! "client" "the key in GOOGLE_API_KEY" google-key)}
        gemini-key {:api-key (check-credential! "client" "the key in GEMINI_API_KEY" gemini-key)}
        :else (throw (ex-info (str "tools.agents.gemini/client: no credentials found — pass :api-key, "
                                    "or set the GOOGLE_API_KEY or GEMINI_API_KEY environment variable")
                               {:type :tools.agents.gemini/missing-credentials}))))))

(defn- resolve-client-credentials
  "The full credential chain `client` uses: an explicit :credential-source,
   else `resolve-credentials`. Returns {:credential-source src} or
   {:api-key s}; further refreshable sources plug in here."
  [opts getenv-fn]
  (if (contains? opts :credential-source)
    (let [src (:credential-source opts)]
      (when-not (token/token-source? src)
        (throw (ex-info (str "tools.agents.gemini/client: :credential-source must satisfy "
                             "tools.agents.token/TokenSource, got: " (type src))
                        {:type :tools.agents.gemini/invalid-credentials})))
      (when (some? (:api-key opts))
        (throw (ex-info "tools.agents.gemini/client: pass either :api-key or :credential-source, not both"
                        {:type :tools.agents.gemini/invalid-credentials})))
      {:credential-source src})
    (resolve-credentials opts getenv-fn)))

(defn client
  "Build a GeminiClient record — the 'client object' analogue of Python's
   genai.Client(api_key=...) constructor. Resolves credentials eagerly (fails
   fast with a catchable ex-info BEFORE any network request).

   opts:
     :api-key      explicit API key -> sent as the `x-goog-api-key` header
                   (falls back to GOOGLE_API_KEY, then GEMINI_API_KEY)
     :credential-source  a tools.agents.token/TokenSource asked for a token
                   before every attempt -> `Authorization: Bearer <token>`
                   (e.g. an OAuth access token). Replaces :api-key and the
                   env vars; passing both throws
                   {:type :tools.agents.gemini/invalid-credentials}. A 401
                   invalidates the token and retries once outside
                   :max-retries.
     :base-url     override API root, default
                   `https://generativelanguage.googleapis.com` (also resolved
                   from GOOGLE_GEMINI_BASE_URL — not an official env var name,
                   this library's own convention, matching how tools.agents.
                   openai resolves OPENAI_BASE_URL; blank counts as unset).
                   Blank, or with user information (user:password@host),
                   throws {:type :tools.agents.gemini/invalid-options}
     :api-version  URL version segment, default \"v1beta\" (python-genai's
                   own default for the Gemini Developer API)
     :max-retries  how many times to retry a failed request, default 4
                   (`default-max-retries`). 0 disables retries, a negative
                   number counts as 0, a fraction is truncated, no number
                   is the default. NaN, an infinity or a number beyond a
                   long throws {:type :tools.agents.gemini/invalid-options},
                   also when `assoc`ed later.
     :timeout-ms   request deadline in ms, default 600000; nil disables it.
                   python-genai has NO default (`HttpOptions.timeout` None
                   -> httpx `timeout=None`); this library uses openai-python's
                   and anthropic-sdk-python's 600 s for all clients. Covers
                   the whole response for `generate-content` and only the
                   wait for the response headers for
                   `generate-content-stream`, whose body is never timed (see
                   tools.agents.http). No `X-Server-Timeout` header is sent.
                   Override per call with `(assoc client :timeout-ms n)`.
     :connect-timeout-ms  connect timeout in ms, default 5000; nil disables
                   it. A timeout is a connection failure: retried, then
                   :tools.agents.gemini/api-connection-error with :timeout?
                   true. Anything but nil or a positive number throws
                   {:type :tools.agents.gemini/invalid-options}.
     :http         request fn replacing tools.agents.http/request! for every
                   exchange, streaming included. Same contract as request!:
                   takes its request map, returns {:status :headers :body}
                   for any status, throws only on transport failure; an :as
                   :stream body should be an InputStream (a String or byte[]
                   is accepted). Anything but a fn throws
                   {:type :tools.agents.gemini/invalid-options}.
     :json         JSON codec {:read (fn [String]) :write (fn [value])} for
                   request bodies, responses, error bodies and stream chunks.
                   :read must yield string-keyed maps. Anything it throws
                   becomes :json-parse-error / :json-encode-error with the
                   original as cause. The public read-json/write-json stay
                   built-in. A non-codec throws
                   {:type :tools.agents.gemini/invalid-options}."
  ([] (client {}))
  ([opts]
   (check-http-and-json! "client" opts)
   (doseq [k [:timeout-ms :connect-timeout-ms]
           :when (and (contains? opts k) (not (http/timeout-option? (get opts k))))]
     (throw (ex-info (str "tools.agents.gemini/client: " k " must be nil or a positive number of milliseconds, got: "
                          (pr-str (get opts k)))
                     {:type :tools.agents.gemini/invalid-options :option k})))
   (let [creds (resolve-client-credentials opts getenv)]
     (map->GeminiClient
      (cond-> (merge {:base-url    (check-base-url! "client" (if (some? (:base-url opts))
                                                               (:base-url opts)
                                                               (or (env getenv "GOOGLE_GEMINI_BASE_URL") default-base-url)))
                      :api-version (or (:api-version opts) default-api-version)
                      :max-retries (resolve-max-retries "client" opts)}
                     (http/timeout-opts opts)
                     creds)
        (:http opts) (assoc :http (:http opts))
        (:json opts) (assoc :json (:json opts)))))))

;; ---------------------------------------------------------------------------
;; Error typing
;; ---------------------------------------------------------------------------

(defn- status->type [status]
  (cond
    (= status 400) :tools.agents.gemini/invalid-argument-error
    (= status 401) :tools.agents.gemini/authentication-error
    (= status 403) :tools.agents.gemini/permission-denied-error
    (= status 404) :tools.agents.gemini/not-found-error
    (= status 429) :tools.agents.gemini/resource-exhausted-error
    (and status (>= status 500)) :tools.agents.gemini/internal-server-error
    :else :tools.agents.gemini/api-status-error))

(defn retryable-status?
  "True for the HTTP statuses python-genai's `_api_client.py` retries: 408,
   429, 500, 502, 503, 504 — a bare status-code set, unlike tools.agents.
   openai's header-driven should-retry? (see ns docstring's RETRIES note).
   Deliberately excludes 409, unlike tools.agents.openai's set."
  [status]
  (boolean (and status (contains? #{408 429 500 502 503 504} status))))

;; ---------------------------------------------------------------------------
;; Retry policy — a port of python-genai's tenacity `wait_exponential_jitter`
;; backoff (see ns docstring's RETRIES section for the exact formula and its
;; source). Pure: the caller supplies the RNG, so every branch is
;; unit-testable without sleeping and without randomness.
;; ---------------------------------------------------------------------------

;; `default-max-retries` is defined at the top of the file — `client` needs it.
(def ^:private retry-initial-delay-ms 1000)  ;; tenacity's initial=1.0s
(def ^:private retry-max-delay-ms 60000)     ;; tenacity's max=60.0s
(def ^:private retry-jitter-ms 1000)         ;; tenacity's jitter=1 (seconds)

(defn retry-delay-ms
  "How long to wait before attempt number (retries-taken + 1), in ms —
   python-genai's tenacity `wait_exponential_jitter(initial=1.0, max=60.0,
   exp_base=2, jitter=1)`: `min(max, initial * 2^n + random.uniform(0,
   jitter))` where n = retries-taken. rand-fn must return a double in [0.0,
   1.0); the 1-arity uses clojure.core/rand."
  ([retries-taken] (retry-delay-ms retries-taken rand))
  ([retries-taken rand-fn]
   (let [;; Doubling stops at the maximum: 2^54 seconds are too many ms for a long.
         exp    (loop [i 0 v retry-initial-delay-ms]
                  (if (or (>= i retries-taken) (>= v retry-max-delay-ms)) v (recur (inc i) (* v 2))))
         jitter (long (* retry-jitter-ms (rand-fn)))]
     (min retry-max-delay-ms (+ exp jitter)))))

(defn- extract-error-message
  "Best-effort extraction of the Gemini API's error message — python-genai's
   APIError accepts BOTH a nested `{\"error\":{\"message\":...}}` shape and a
   flat `{\"message\":...}` shape (confirmed from errors.py: top level is
   checked first, then falls back to `.error.message`). Returns nil (never
   throws) on any parse failure."
  [codec body]
  (when (seq body)
    (try
      (let [parsed ((:read codec) body)]
        (when (map? parsed)
          (let [msg (get parsed "message")]
            (if (string? msg)
              msg
              (let [nested (get parsed "error")]
                (when (map? nested)
                  (let [nested-msg (get nested "message")]
                    (when (string? nested-msg) nested-msg))))))))
      (catch Exception _ nil))))

;; ---------------------------------------------------------------------------
;; Request plumbing
;; ---------------------------------------------------------------------------

(defn- model-path
  "The path of a model name: \"models/\" + a bare id, or the \"models/\" or
   \"tunedModels/\" prefix the name already has, then the id. A `/` in the id
   stays, as in python-genai, for a gateway that routes on provider/model;
   what is between slashes is encoded by tools.agents.http/encode-path-segment,
   so a `#` or `%` in it cannot address anything else. Throws
   :tools.agents.gemini/invalid-request before any I/O for what python-genai's
   t_model refuses (an empty name, \"..\", \"?\" or \"&\" anywhere in it), a value
   that is no String, a prefix alone, and an empty or \".\" segment."
  [fn-name model]
  (let [refuse! (fn [problem]
                  (throw (ex-info (str "tools.agents.gemini/" fn-name ": the model name " problem ", got: " (pr-str model))
                                  {:type :tools.agents.gemini/invalid-request :status nil :body nil})))]
    (when-not (string? model) (refuse! "is not a string"))
    (when (re-find #"\.\.|[?&]" model) (refuse! "contains \"..\", \"?\" or \"&\""))
    (let [prefix (or (some #(when (str/starts-with? model %) %) ["models/" "tunedModels/"]) "models/")
          id     (if (str/starts-with? model prefix) (subs model (count prefix)) model)
          parts  (str/split id #"/" -1)]
      (when-let [problem (some validate/path-id-problem parts)]
        (refuse! (if (next parts) (str "has a segment that " problem) problem)))
      (str prefix (str/join "/" (map http/encode-path-segment parts))))))

(defn- version-url
  "Join client's base-url + api-version + \"/\" + path, e.g.
   .../v1beta/models."
  [{:keys [base-url api-version]} fn-name path]
  (let [base-url (check-base-url! fn-name base-url)
        base     (if (str/ends-with? base-url "/") (subs base-url 0 (dec (count base-url))) base-url)]
    (str base "/" api-version "/" path)))

(defn- endpoint-url
  "Join client's base-url + api-version + \"models/{model}:{method}\", e.g.
   .../v1beta/models/gemini-2.5-flash:generateContent."
  [client fn-name model method]
  (version-url client fn-name (str (model-path fn-name model) ":" method)))

(defn- request-headers
  "Headers for ONE attempt, plus the token they carry (nil for a static key):
   [headers used-token]. A :credential-source fetch failure propagates as-is;
   a token that cannot be sent (nil, blank, with a control character or one above
   U+007E) throws :tools.agents.gemini/invalid-credentials."
  [fn-name client]
  (if-let [src (:credential-source client)]
    (let [tok (check-credential! fn-name "the token of the :credential-source" (token/token! src))]
      [{"authorization" (str "Bearer " tok)
        "content-type"  "application/json"}
       tok])
    (do
      (when-not (:api-key client)
        (throw (ex-info (str "tools.agents.gemini/" fn-name ": client has no :api-key — build it via "
                             "tools.agents.gemini/client")
                        {:type :tools.agents.gemini/missing-credentials})))
      [{"x-goog-api-key" (check-credential! fn-name "the :api-key" (:api-key client))
        "content-type"   "application/json"}
       nil])))

(defn- connection-error
  "The :api-connection-error thrown once no response arrived within the retry
   budget; a timeout adds :timeout? true. e (the transport exception) is the
   cause."
  [fn-name ^Throwable e retries-taken]
  (let [timeout? (http/timeout-exception? e)]
    (ex-info (str "tools.agents.gemini/" fn-name ": " (if timeout? "request timed out" "connection failed") ": " e)
             (cond-> {:type :tools.agents.gemini/api-connection-error :status nil :body nil
                      :retries-taken retries-taken}
               timeout? (assoc :timeout? true))
             e)))

(defn- own-error?
  "True for an already-typed tools.agents.gemini/* ex-info — an SDK-side
   permanent error, which it would be pointless as well as noisy to retry.

   Matches the namespace EXACTLY: moving these keywords under a `.error`
   sub-namespace (as tools.agents.anthropic spells its own) would silently
   make this false for every one of them. See docs/gemini.md's
   error-hierarchy note."
  [e]
  (let [data (ex-data e)]
    (boolean (and data (keyword? (:type data)) (= "tools.agents.gemini" (namespace (:type data)))))))

(defn- http-status-error
  "The typed ex-info for a final non-2xx response."
  [codec fn-name status resp-body retries-taken]
  (let [err-msg (extract-error-message codec resp-body)
        detail  (cond err-msg err-msg (seq resp-body) resp-body :else nil)]
    (ex-info (str "tools.agents.gemini/" fn-name ": HTTP " status (when detail (str " " detail)))
             {:type (status->type status) :status status :body resp-body
              :retries-taken retries-taken})))

(defn- two-xx? [status]
  (boolean (and status (>= status 200) (< status 300))))

;; Outcome classification for tools.agents.retry/with-retries, shared by
;; send-json! and generate-content-stream.

(defn- unauthorized? [{:keys [response]}]
  (= 401 (:status response)))

(defn- invalidate-fn
  "on-unauthorized for a :credential-source client: invalidate the token the
   attempt sent (the second element of `request-headers`' pair). nil for a
   static key, whose 401 is never retried."
  [client]
  (when-let [src (:credential-source client)]
    (fn [{[_ used-token] :prepared}] (token/invalidate! src used-token))))

(defn- retryable-outcome?
  "A transport failure, or a non-2xx retryable-status?."
  [{:keys [error response]}]
  (or (some? error)
      (let [status (:status response)]
        (and (not (two-xx? status)) (retryable-status? status)))))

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
            msg (str "tools.agents.gemini/" fn-name ": " (ex-message e))]
        (cond
          (not= :tools.agents.http/invalid-request type) (throw e)
          option           (invalid-options! fn-name option "cannot be used: nil or a positive number of milliseconds")
          (and (= :url problem) (not (http/absolute-http-url? (:base-url client))))
          (invalid-options! fn-name :base-url "is not an absolute http(s) URL")
          (and (= :url problem) (not (http/absolute-http-url? (version-url client fn-name ""))))
          (invalid-options! fn-name :api-version "cannot be part of a URL")
          :else (throw (ex-info msg (cond-> {:type :tools.agents.gemini/invalid-request}
                                      header (assoc :header header)))))))))

(defn- send-json!
  "Shared transport for every resource method: build headers, encode the
   request map (nil sends no body), send it to url with :method/:query,
   classify the status, decode the body — retrying transport failures and
   retryable statuses per retryable-status?/retry-delay-ms (:max-retries on
   the client, default 4).

   Non-retryable failures, and retryable ones once the budget is spent, throw
   with :retries-taken in ex-data. A malformed body on an otherwise-successful
   2xx is NOT retried. A :credential-source client's first 401 invalidates
   the token it sent and retries once outside the budget; a static key's 401
   is never retried."
  [client fn-name {:keys [method url query body] :or {method :post}}]
  (check-client! fn-name client)
  (let [codec       (client-codec client)
        body-str    (when (some? body) ((:write codec) body))
        max-retries (resolve-max-retries fn-name client)]
    (retry/with-retries
     {:max-retries     max-retries
      ;; Headers are rebuilt on every attempt, so credentials that change
      ;; between attempts (a refreshed token) land on the retry. Built outside
      ;; the try: a token fetch failure is not a connection failure.
      :prepare         (fn [_] (request-headers fn-name client))
      :attempt         (fn [[headers _]]
                         (-> (exchange! client fn-name
                                        (cond-> {:method method :url url :headers headers}
                                          (some? query)    (assoc :query query)
                                          (some? body-str) (assoc :body body-str)))
                             (update :body http/string-body)))
      :rethrow?        own-error?
      :unauthorized?   unauthorized?
      :on-unauthorized (invalidate-fn client)
      ;; No response at all (DNS, connection refused, TLS handshake,
      ;; timeout): retried the same as a retryable status.
      :retryable?      retryable-outcome?
      :delay           (fn [{:keys [retries-taken]}] (retry-delay-ms retries-taken))
      :sleep!          #(*sleep-fn* %)
      :finish          (fn [{:keys [retries-taken error response]}]
                         (if error
                           (throw (connection-error fn-name error retries-taken))
                           (let [status    (:status response)
                                 resp-body (:body response)]
                             (if (two-xx? status)
                               ((:read codec) resp-body)
                               (throw (http-status-error codec fn-name status resp-body retries-taken))))))})))

(defn- post-json!
  "POST request to {model}:{method} through send-json! — generate-content /
   count-tokens."
  [client fn-name model method request]
  (send-json! client fn-name {:method :post :url (endpoint-url client fn-name model method) :body request}))

;; ---------------------------------------------------------------------------
;; Public API — resource methods
;; ---------------------------------------------------------------------------

(defn generate-content
  "POST request (a plain map, passed through to JSON almost verbatim —
   contents, generationConfig, systemInstruction, safetySettings, tools,
   cachedContent, etc. pass straight through untouched, matching python-genai's
   data-transparency contract) to POST {base-url}/{api-version}/models/{model}
   :generateContent. Returns the decoded response map (string keys). The
   analogue of Python's client.models.generate_content(model=model,
   contents=..., config=request).

   Throws ex-info on any failure, message prefixed
   \"tools.agents.gemini/generate-content: \", ex-data
   {:type <keyword — see docs/gemini.md 'Error hierarchy'> :status
   <http-status-or-nil> :body <raw-response-body-or-nil> :retries-taken
   <int>}."
  [client model request]
  (post-json! client "generate-content" model "generateContent" request))

(defn count-tokens
  "POST request (same shape as generate-content's request map — contents,
   etc.) to POST {base-url}/{api-version}/models/{model}:countTokens. Returns
   the decoded response map, e.g. {\"totalTokens\" 12}. The analogue of
   Python's client.models.count_tokens(model=model, contents=...).

   Same retry policy, error hierarchy and ex-data shape as generate-content."
  [client model request]
  (post-json! client "count-tokens" model "countTokens" request))

;; ---------------------------------------------------------------------------
;; Public API — Models (client.models.list/get, python-genai models.py)
;; ---------------------------------------------------------------------------

(defn models-list
  "GET {base-url}/{api-version}/models — one page of base models; the
   analogue of python-genai's client.models.list(config={...}) with
   query_base true (its default). params (optional) become the query string,
   verbatim: \"pageSize\" (default 50, max 1000), \"pageToken\". Returns the
   page map verbatim: {\"models\" [Model ...] \"nextPageToken\" s}; an absent
   or empty \"nextPageToken\" is the last page. See models-list-all.

   Same retry policy, error hierarchy and ex-data shape as generate-content."
  ([client] (models-list client nil))
  ([client params]
   (send-json! client "models-list" {:method :get :url (version-url client "models-list" "models") :query params})))

(defn- wrong-shape! [fn-name msg]
  (throw (ex-info (str "tools.agents.gemini/" fn-name ": " msg)
                  {:type :tools.agents.gemini/json-parse-error})))

(defn- check-page! [page]
  (let [{models "models" token "nextPageToken"} (when (map? page) page)]
    (when-not (and (map? page)
                   (or (nil? models) (and (sequential? models) (every? map? models)))
                   (or (nil? token) (string? token)))
      (wrong-shape! "models-list-all" "the page is not an object with a list of models and a page token"))
    page))

(defn- models-from
  "The models of the page params ask for and of all pages after it. `followed`
   holds the page tokens already sent."
  [client params followed]
  (lazy-seq
   (let [page  (check-page! (models-list client params))
         token (get page "nextPageToken")]
     (concat (get page "models")
             (when (seq token)
               (lazy-seq
                (when (contains? followed token)
                  (wrong-shape! "models-list-all" "the server repeats a page token that was already followed"))
                (models-from client (assoc (dissoc params :pageToken) "pageToken" token) (conj followed token))))))))

(defn models-list-all
  "Lazy seq of every Model across pages, fetching the next page only when
   the seq is realized that far — python-genai's Pager iteration over
   client.models.list(). Each next page re-sends params with \"pageToken\"
   set to the previous page's \"nextPageToken\"; an absent or empty token
   ends the seq, a page without models does not.

   A page that is no such page, and a page token that comes back after it was
   followed (the seq would never end), throw
   :tools.agents.gemini/json-parse-error."
  ([client] (models-list-all client nil))
  ([client params]
   (models-from client params (set (vals (select-keys params ["pageToken" :pageToken]))))))

(defn models-get
  "GET {base-url}/{api-version}/models/{model} (or tunedModels/{id}) — the
   analogue of python-genai's client.models.get(model=...). model is a bare
   id (\"gemini-2.5-flash\", prefixed with \"models/\") or a full
   \"models/...\"/\"tunedModels/...\" name, normalized as generate-content
   does. Returns the Model map. An unknown model throws
   :tools.agents.gemini/not-found-error; one that cannot be part of a path
   :tools.agents.gemini/invalid-request before any I/O."
  [client model]
  (send-json! client "models-get"
              {:method :get :url (version-url client "models-get" (model-path "models-get" model))}))

;; ---------------------------------------------------------------------------
;; Public API — streaming
;; ---------------------------------------------------------------------------

(defn- error-chunk?
  "python-genai `_api_client.request_streamed` raises on a chunk whose JSON
   starts with `{\"error\":`; here: any chunk with a top-level \"error\" map."
  [chunk]
  (and (map? chunk) (map? (get chunk "error"))))

(defn- stream-error
  "The typed ex-info for an in-stream error chunk. Like python-genai's
   `APIError.raise_error(error.code, ...)`, `error.code` stands in for the
   status: it picks the :type and is :status (nil when not an integer).
   :error is the error object, :event the decoded chunk."
  [fn-name chunk body retries-taken]
  (let [err    (get chunk "error")
        code   (get err "code")
        status (when (integer? code) code)
        msg    (get err "message")]
    (ex-info (str "tools.agents.gemini/" fn-name ": stream error"
                  (when status (str " " status)) (when (string? msg) (str " " msg)))
             {:type (status->type status) :status status :body body
              :retries-taken retries-taken :error err :event chunk})))

(defn generate-content-stream
  "POST request (same map as generate-content) to POST {base-url}/
   {api-version}/models/{model}:streamGenerateContent?alt=sse — python-genai's
   client.models.generate_content_stream(model=model, contents=...,
   config=request), whose path is literally
   '{model}:streamGenerateContent?alt=sse'.

   The request is sent NOW, with generate-content's retry policy
   (retryable-status?/retry-delay-ms, :max-retries on the client) applied to
   the opening exchange only; once a 2xx arrives nothing is retried. A final
   non-2xx or connection failure throws from this call with the same
   :type/:status/:body/:retries-taken ex-data as generate-content.

   Returns a SINGLE-USE reducible (tools.agents.stream/open-event-stream) of
   decoded GenerateContentResponse chunk maps:

     (let [s (generate-content-stream client \"gemini-2.5-flash\" req)]
       (run! #(print (output-text %)) s))               ; per-chunk text
     (output-text (accumulate-stream
                    (generate-content-stream client model req))) ; joined

   Reducing closes the connection (EOF, early termination, exception). A
   stream that is never reduced must be released with
   (tools.agents.stream/close! s), which is also the cross-thread cancel;
   `.close`/with-open work on the JVM only. (tools.agents.stream/response s)
   gives the 2xx {:status :headers}.

   While reducing, throws:
     - an error chunk ({\"error\" {\"code\" c \"message\" m}}) — ex-info typed
       from `c` as a status (e.g. 429 -> :resource-exhausted-error), :body
       the raw data string, :error the error object, :event the chunk;
       chunks before it reach the reducer, nothing after it does, and the
       connection is closed;
     - a mid-stream transport failure — :tools.agents.gemini/api-connection-error;
     - an undecodable chunk — :tools.agents.gemini/json-parse-error.
   A frame whose data is blank is skipped.

   There is no terminal event: EOF ends a complete stream and a cut-off one
   alike, and (tools.agents.stream/outcome s) is :eof for both. Check
   `stream-complete?` on the accumulated response."
  [client model request]
  (let [fn-name     "generate-content-stream"
        url         (str (endpoint-url client fn-name model "streamGenerateContent") "?alt=sse")
        _           (check-client! fn-name client)
        codec       (client-codec client)
        body-str    ((:write codec) request)
        max-retries (resolve-max-retries fn-name client)
        ;; retries-taken of the settled opening attempt, read by the error
        ;; paths below once open! has returned.
        retries     (atom 0)
        ;; Headers for the attempt about to run, set by open! before each
        ;; (attempt) and read by send!, so a refreshed token lands on retries.
        headers     (volatile! nil)
        open!       (fn [attempt]
                      (retry/with-retries
                       {:max-retries     max-retries
                        ;; Outside the try: a token fetch failure is not a
                        ;; connection failure.
                        :prepare         (fn [_]
                                           (let [[hs :as pair] (request-headers fn-name client)]
                                             (vreset! headers hs)
                                             pair))
                        :attempt         (fn [_] (attempt))
                        :rethrow?        own-error?
                        :unauthorized?   unauthorized?
                        :on-unauthorized (invalidate-fn client)
                        :retryable?      retryable-outcome?
                        :delay           (fn [{:keys [retries-taken]}] (retry-delay-ms retries-taken))
                        :sleep!          #(*sleep-fn* %)
                        ;; A final non-2xx is returned: open-event-stream
                        ;; hands it to :on-error below.
                        :finish          (fn [{:keys [retries-taken error response]}]
                                           (reset! retries retries-taken)
                                           (if error
                                             (throw (connection-error fn-name error retries-taken))
                                             response))}))]
    (stream/open-event-stream
     {:request       (http/with-timeouts {:method :post :url url :body body-str} client)
      :send!         (fn [req] (exchange! client fn-name (assoc req :headers @headers)))
      :open!         open!
      :on-error      (fn [{:keys [status body]}]
                       (throw (http-status-error codec fn-name status body @retries)))
      ;; A frame with blank data (a keep-alive of a proxy) is no chunk.
      :decode        (fn [data]
                       (let [chunk (if (str/blank? data) ::blank ((:read codec) data))]
                         (if (error-chunk? chunk)
                           (throw (stream-error fn-name chunk data @retries))
                           chunk)))
      :xform         (comp (map :data) (remove #{::blank}))
      :on-read-error (fn [e]
                       (ex-info (str "tools.agents.gemini/" fn-name ": connection failed mid-stream: " e)
                                {:type :tools.agents.gemini/api-connection-error :status nil :body nil
                                 :retries-taken @retries}
                                e))})))

;; ---------------------------------------------------------------------------
;; Stream accumulation — pure
;; ---------------------------------------------------------------------------
;; python-genai has no chunk-joining helper: generate_content_stream yields
;; chunks and Chat.send_message_stream stores each chunk's Content unmerged.
;; The join below ports the deprecated google-generativeai SDK's
;; `generation_types._join_chunks` (google-gemini/deprecated-generative-ai-
;; python @ 7a7cc54), the documented merge behind its streamed
;; `response.resolve()`, adapted to REST JSON; see docs/gemini.md 'Streaming'.

(defn- text-part? [part]
  (and (map? part) (string? (get part "text"))))

(defn- join-parts
  "_join_contents' merge of two ADJACENT parts, or nil when they stay
   separate. Text + text concatenate, but only when both carry the same
   `thought` flag (a divergence: the old SDK predates thinking, and merging
   across that boundary would break output-text's thought exclusion); the
   later part's other keys (e.g. thoughtSignature) win. executableCode joins
   `code` (language from the first), codeExecutionResult joins `output`
   (outcome from the later)."
  [a b]
  (cond
    (and (text-part? a) (text-part? b)
         (= (true? (get a "thought")) (true? (get b "thought"))))
    (assoc (merge a b) "text" (str (get a "text") (get b "text")))

    (and (map? (get a "executableCode")) (map? (get b "executableCode")))
    (update-in a ["executableCode" "code"] str (get-in b ["executableCode" "code"]))

    (and (map? (get a "codeExecutionResult")) (map? (get b "codeExecutionResult")))
    (-> a
        (update-in ["codeExecutionResult" "output"] str (get-in b ["codeExecutionResult" "output"]))
        (assoc-in ["codeExecutionResult" "outcome"] (get-in b ["codeExecutionResult" "outcome"])))))

(defn- append-parts [parts new-parts]
  (reduce (fn [acc part]
            (if-let [joined (when-let [prev (peek acc)] (join-parts prev part))]
              (conj (pop acc) joined)
              (conj acc part)))
          (vec parts)
          new-parts))

(defn- last-non-nil
  "`acc` with every non-nil entry of `m` (except `skip` keys) assoc'ed over it."
  [acc m skip]
  (reduce-kv (fn [a k v] (if (or (nil? v) (contains? skip k)) a (assoc a k v))) acc m))

(defn- join-candidate
  "_join_candidates: content parts appended and joined, role from the first
   chunk that has one; every other field (finishReason, safetyRatings,
   citationMetadata, groundingMetadata, tokenCount, ...) last non-nil."
  [acc cand]
  (let [base    (last-non-nil (or acc {}) cand #{"content"})
        content (get cand "content")]
    (if (map? content)
      (let [old   (get acc "content")
            parts (get content "parts")]
        (assoc base "content"
               (assoc (merge (dissoc content "parts") (dissoc old "parts"))
                      "parts" (append-parts (get old "parts" []) (if (sequential? parts) parts [])))))
      base)))

(defn- candidate-index [cand]
  (let [i (get cand "index")] (if (integer? i) i 0)))

(defn- join-candidate-list
  "_join_candidate_lists: chunks' candidates grouped by \"index\" (default 0),
   returned as a vector sorted by index."
  [cands new-cands]
  (reduce (fn [acc cand]
            (let [idx (candidate-index cand)
                  pos (first (keep-indexed (fn [i c] (when (= idx (candidate-index c)) i)) acc))]
              (if pos
                (update acc pos join-candidate cand)
                (vec (sort-by candidate-index (conj acc (join-candidate nil cand)))))))
          (vec cands)
          (filter map? new-cands)))

(defn accumulate-chunk
  "Reducing fn joining GenerateContentResponse chunks into one response
   (pure; the join is the deprecated google-generativeai SDK's
   `_join_chunks`, see docs/gemini.md 'Streaming'):

     - candidates grouped by \"index\" (default 0) into a VECTOR sorted by
       index; per candidate, content.parts appended with ADJACENT text parts
       concatenated when their `thought` flag matches (so output-text still
       skips thoughts), adjacent executableCode/codeExecutionResult parts
       joined, other parts (functionCall, inlineData, ...) kept as-is;
       content.role from the first chunk; finishReason, safetyRatings,
       citationMetadata, groundingMetadata etc. last non-nil
     - top-level usageMetadata, modelVersion, responseId and any other key:
       last non-nil (usage is cumulative per chunk)
     - promptFeedback: the first one seen

   Arities: [] -> nil, [acc] -> acc, [acc chunk] -> acc, so it works with
   reduce (init nil) and transduce. Throws the same typed ex-info as the
   stream on an error chunk ({\"error\" {...}}), so a fixture reduced
   without the transport still fails loudly, and
   :tools.agents.gemini/json-parse-error on a chunk that is no map."
  ([] nil)
  ([acc] acc)
  ([acc chunk]
   (when-not (map? chunk)
     (wrong-shape! "accumulate-chunk" "the chunk is not a JSON object"))
   (when (error-chunk? chunk)
     (throw (stream-error "accumulate-chunk" chunk nil nil)))
   (let [acc       (or acc {})
         top       (last-non-nil acc chunk #{"candidates" "promptFeedback"})
         top       (if (and (nil? (get acc "promptFeedback")) (some? (get chunk "promptFeedback")))
                     (assoc top "promptFeedback" (get chunk "promptFeedback"))
                     top)
         new-cands (get chunk "candidates")]
     (if (sequential? new-cands)
       (assoc top "candidates" (join-candidate-list (get acc "candidates" []) new-cands))
       top))))

(defn accumulate-stream
  "Reduce `chunks` — a generate-content-stream reducible (consumed and
   closed) or any collection of chunk maps — with accumulate-chunk. Returns
   the joined response map, or nil for no chunks. Never throws on a
   truncated stream; check `stream-complete?`."
  [chunks]
  (transduce identity accumulate-chunk chunks))

(defn stream-complete?
  "True when a (joined) response shows the stream ended on purpose: at least
   one candidate and every candidate has a \"finishReason\", or the prompt was
   blocked (promptFeedback.blockReason, which comes with no candidates).
   Gemini has no terminal SSE event, so a stream cut off at a chunk boundary
   looks like a clean EOF; this is the only signal. The same criterion
   python-genai's Chat.send_message_stream uses to keep a streamed turn out
   of its curated history (finish_reason is None -> invalid)."
  [response]
  (let [cands (get response "candidates")]
    (boolean
     (or (some? (get-in response ["promptFeedback" "blockReason"]))
         (and (sequential? cands) (seq cands)
              (every? #(some? (get % "finishReason")) cands))))))

;; ---------------------------------------------------------------------------
;; Public API — response accessors
;; ---------------------------------------------------------------------------

(defn output-text
  "The concatenated text of response's first candidate — a port of
   google-genai's `GenerateContentResponse.text` property: join every
   \"text\" field across candidates[0].content.parts where \"text\" is a
   string and the part is not a \"thought\" part (thinking-model reasoning
   traces are excluded from the SDK's own .text the same way).

   Returns nil (never throws), matching the Python property returning None,
   when: \"candidates\" is missing/empty/not an array; the first candidate has
   no \"content\"/\"parts\" array; or no part in it carries a string \"text\"
   (a tool-call-only or safety-blocked response, mirroring the same shape
   tools.agents.openai/completion-text handles by returning nil).

   Unlike the SDK, this does not warn on multiple candidates or non-text
   parts — the two runtimes here share no common logging facility, and a
   silent best-effort extraction is the more useful library default."
  [response]
  (let [candidates (get response "candidates")]
    (when (and (vector? candidates) (seq candidates))
      (let [parts (get-in (first candidates) ["content" "parts"])]
        (when (vector? parts)
          (let [texts (keep (fn [part]
                               (when (and (map? part)
                                          (string? (get part "text"))
                                          (not (true? (get part "thought"))))
                                 (get part "text")))
                             parts)]
            (when (seq texts) (str/join "" texts))))))))

;; ---------------------------------------------------------------------------
;; Contents-list helpers
;; ---------------------------------------------------------------------------
;; generate-content's request takes these as its "contents" array. Gemini
;; uses "user"/"model" role names (NOT anthropic's "assistant" or openai's
;; "assistant"/"developer"/"system" — there is no system role in "contents"
;; at all; system prompts go in the separate top-level "systemInstruction").

(defn add-user-message
  "Append a {\"role\" \"user\" \"parts\" [{\"text\" text}]} turn and return
   the updated contents vector (Python's list.append(...) mutation becomes
   conj-and-return)."
  [contents text]
  (conj (vec contents) {"role" "user" "parts" [{"text" text}]}))

(defn add-model-message
  "Append a {\"role\" \"model\" \"parts\" [{\"text\" text}]} turn (e.g. for
   prefill/few-shot) and return the updated contents vector."
  [contents text]
  (conj (vec contents) {"role" "model" "parts" [{"text" text}]}))
