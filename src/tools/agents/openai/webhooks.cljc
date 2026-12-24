(ns tools.agents.openai.webhooks
  "OpenAI webhook signature verification — port of openai-python's
   `client.webhooks.verify_signature` / `client.webhooks.unwrap`
   (`resources/webhooks/webhooks.py`, `lib/_webhooks.py`), which implement the
   Standard Webhooks scheme (https://www.standardwebhooks.com).

   Pure: no HTTP; a client is optional (only its :webhook-secret is read).
   Only the clock (overridable via :now-s) and the OPENAI_WEBHOOK_SECRET env
   var touch the process.

   PAYLOAD MUST BE THE RAW REQUEST BODY (String or byte[]), exactly as
   received. Re-serialized JSON (parsed then written back) changes bytes and
   will not verify.

   Scheme: HMAC-SHA256 over the UTF-8 bytes of \"{webhook-id}.{webhook-timestamp}.{body}\"
   (timestamp header text used verbatim), base64 (standard, padded), compared
   in constant time against each space-separated part of `webhook-signature`
   (`v1,<b64>` or bare `<b64>`; any match accepts). A `whsec_`-prefixed secret
   is base64-decoded; any other secret is used as its raw UTF-8 bytes.

   DIVERGENCE: a secret without key bytes never verifies anything. The SDK
   accepts \"\" and a bare `whsec_` (and decodes leniently), but an empty HMAC
   key is known to everybody, so anybody could sign. Here a blank one counts as not
   given and a `whsec_` remainder must be strict, non-empty base64.

   Errors (ex-info, :type in ex-data):
     :tools.agents.openai/missing-webhook-secret           no :secret, no client secret, no env var, or each of them blank (SDK ValueError)
     :tools.agents.openai/missing-webhook-header           header absent, :header in ex-data (SDK ValueError)
     :tools.agents.openai/invalid-options                  :secret or the client's :webhook-secret is not a String, :option in ex-data
     :tools.agents.openai/invalid-webhook-secret           `whsec_` remainder is empty or not strict base64 (SDK binascii.Error)
     :tools.agents.openai/invalid-webhook-signature-error  bad timestamp format, too old, too new,
                                                           or no signature matches (SDK InvalidWebhookSignatureError)"
  (:require [clojure.string :as str]
            [tools.agents.openai :as oai]))

(def default-tolerance-s
  "Replay window in seconds, both directions — the SDK's `tolerance=300`."
  300)

(def ^:private label "tools.agents.openai.webhooks/verify-signature")

(defn- fail! [type msg & [data]]
  (throw (ex-info (str label ": " msg) (merge {:type type} data))))

(defn resolve-webhook-secret
  "Explicit :secret > (:webhook-secret (:client opts)) >
   OPENAI_WEBHOOK_SECRET > throw :tools.agents.openai/missing-webhook-secret.
   A blank String at any step counts as not given; one that is not a String
   throws :tools.agents.openai/invalid-options. :client is an optional
   tools.agents.openai/client record (the SDK's client-level
   `webhook_secret`). getenv-fn is injected for tests."
  [opts getenv-fn]
  (or (oai/checked-secret label :secret (:secret opts))
      (oai/checked-secret label :webhook-secret (:webhook-secret (:client opts)))
      (oai/checked-secret label "OPENAI_WEBHOOK_SECRET" (getenv-fn "OPENAI_WEBHOOK_SECRET"))
      (fail! :tools.agents.openai/missing-webhook-secret
             (str "The webhook secret must either be set using the env var, "
                  "OPENAI_WEBHOOK_SECRET, or passed as :secret"))))

(defn- required-header [headers k]
  (let [v (oai/header-value headers k)]
    (if (string? v)
      v
      (fail! :tools.agents.openai/missing-webhook-header (str "Could not find " k " header") {:header k}))))

(defn- parse-timestamp
  "Python int(): surrounding whitespace, optional sign, digits with single
   underscores between groups. Anything else → nil, and so is a text of more
   than 64 characters: it is read before the signature is checked, and the
   regular expression needs stack for every group."
  [s]
  (when-let [[_ t] (when (<= (count s) 64) (re-matches #"\s*([+-]?\d+(?:_\d+)*)\s*" s))]
    (parse-long (str/replace (str/replace t "_" "") #"^\+" ""))))

(defn- secret-key-bytes
  "The HMAC key of secret, never empty (see the ns docstring)."
  ^bytes [^String secret]
  (when-not (string? secret)
    (fail! :tools.agents.openai/invalid-webhook-secret "webhook secret is not a string"))
  (let [raw (if (str/starts-with? secret "whsec_")
              (or (oai/decode-base64 (subs secret 6))
                  (fail! :tools.agents.openai/invalid-webhook-secret
                         "webhook secret after whsec_ is not valid base64"))
              (.getBytes secret "UTF-8"))]
    (when (zero? (alength ^bytes raw))
      (fail! :tools.agents.openai/invalid-webhook-secret "webhook secret has no key bytes"))
    raw))

(defn- payload-bytes ^bytes [payload]
  (if (string? payload) (.getBytes ^String payload "UTF-8") payload))

(defn compute-signature
  "Base64 HMAC-SHA256 of \"{webhook-id}.{timestamp}.{payload}\" under secret
   (same secret decoding as `verify-signature`). The unprefixed value that
   follows `v1,` in a `webhook-signature` header."
  [payload webhook-id timestamp secret]
  (let [mac    (javax.crypto.Mac/getInstance "HmacSHA256")
        _      (.init mac (javax.crypto.spec.SecretKeySpec. (secret-key-bytes secret) "HmacSHA256"))
        prefix (.getBytes (str webhook-id "." timestamp ".") "UTF-8")]
    (.update mac prefix)
    (.encodeToString (java.util.Base64/getEncoder) (.doFinal mac (payload-bytes payload)))))

(defn verify-signature
  "Validate that payload was sent by OpenAI — the analogue of
   `client.webhooks.verify_signature(payload, headers, secret=, tolerance=)`.
   Returns nil or throws (see ns docstring for error types).

   headers: map, keys matched case-insensitively (strings or keywords).
   opts:
     :secret     webhook secret (a blank one counts as not given); falls back to :client's :webhook-secret,
                 then OPENAI_WEBHOOK_SECRET
     :client     optional tools.agents.openai/client record
     :tolerance  seconds, default 300, applied to both too-old and too-new
     :now-s      current epoch seconds (default: system clock) — for tests"
  ([payload headers] (verify-signature payload headers {}))
  ([payload headers opts]
   (let [secret    (resolve-webhook-secret opts #(System/getenv %))
         sig-hdr   (required-header headers "webhook-signature")
         ts-hdr    (required-header headers "webhook-timestamp")
         id-hdr    (required-header headers "webhook-id")
         ts        (or (parse-timestamp ts-hdr)
                       (fail! :tools.agents.openai/invalid-webhook-signature-error
                              "Invalid webhook timestamp format"))
         now       (long (or (:now-s opts) (quot (System/currentTimeMillis) 1000)))
         tolerance (long (or (:tolerance opts) default-tolerance-s))]
     ;; ts is not authenticated yet and may be any long: -' and +' promote.
     (when (> (-' now ts) tolerance)
       (fail! :tools.agents.openai/invalid-webhook-signature-error "Webhook timestamp is too old"))
     (when (> ts (+' now tolerance))
       (fail! :tools.agents.openai/invalid-webhook-signature-error "Webhook timestamp is too new"))
     (let [expected (.getBytes ^String (compute-signature payload id-hdr ts-hdr secret) "UTF-8")
           sigs     (->> (str/split sig-hdr #"\s+")
                         (remove str/blank?)
                         (map #(if (str/starts-with? % "v1,") (subs % 3) %)))]
       (when-not (some #(java.security.MessageDigest/isEqual expected (.getBytes ^String % "UTF-8")) sigs)
         (fail! :tools.agents.openai/invalid-webhook-signature-error
                "The given webhook signature does not match the expected signature"))
       nil))))

(defn unwrap
  "Verify then parse — the analogue of `client.webhooks.unwrap(payload,
   headers, secret=)`. Same opts and errors as `verify-signature`; returns the
   event decoded by `tools.agents.openai/read-json` (string keys), or by
   :client's injected :json codec when opts carry one."
  ([payload headers] (unwrap payload headers {}))
  ([payload headers opts]
   (verify-signature payload headers opts)
   ((:read (oai/client-codec (:client opts) "tools.agents.openai.webhooks/unwrap"))
    (if (string? payload) payload (String. ^bytes payload "UTF-8")))))
