(ns tools.agents.mcp.http
  "The Streamable HTTP transport for revision 2026-07-28.

   What this revision changed, and why the code below is so much smaller than
   a 2025-era equivalent would be: the GET endpoint is gone, protocol-level
   sessions and the `Mcp-Session-Id` header are gone, and SSE resumability
   (`Last-Event-ID`, event ids, message redelivery) is gone. What remains is
   a single POST endpoint where each request is answered either by one JSON
   object or by an SSE stream scoped to that one request. There is no
   per-connection state left to keep, which is why `handle-http` is a pure
   function like `tools.agents.mcp.server/handle` underneath it.

   THE SERVER MAPPING IS PURE AND PORTABLE; the HOST is not. `handle-http`
   turns {method, headers, body-string} into {status, headers, body} using
   nothing but clojure.core, so it runs on both runtimes and is tested as
   plain data. Actually binding a socket needs a server, and each runtime
   already ships one: `serve!` below hosts on the JDK's built-in
   `com.sun.net.httpserver` under JVM Clojure and on `org.httpkit.server`,
   which is compiled into the Babashka binary, under bb. Neither is an
   external dependency. To host in a server you already run, call
   `handle-http` from it; that is the whole integration.

   THE CLIENT SIDE runs on both runtimes through `tools.agents.http/request!`,
   the shared request function the provider clients use (or a caller's
   injected `:http` fn), and reads an SSE
   answer incrementally through `tools.agents.stream`, so notifications on a
   request's stream (and on a `subscriptions/listen` stream) arrive live.

   HEADER MIRRORING (SEP-2243) is the fiddly part and it is all here:
   `MCP-Protocol-Version`, `Mcp-Method`, `Mcp-Name` and `Mcp-Param-{Name}`
   mirror body fields so intermediaries can route without parsing the body,
   and the server MUST reject any mismatch with -32020 and HTTP 400. Values
   that cannot be carried as plain ASCII use the `=?base64?...?=` sentinel,
   implemented here from arithmetic rather than `java.util.Base64` so that a
   malformed sentinel fails as this library's own typed `ex-info` — which the
   -32020 path depends on — rather than as an opaque IllegalArgumentException
   from the JDK."
  (:require [clojure.string :as str]
            [tools.agents.mcp :as mcp]
            [tools.agents.http :as http]
            [tools.agents.mcp.server :as server]
            [tools.agents.sse :as sse]
            [tools.agents.stream :as stream]
            [tools.agents.validate :as validate]
            #?@(:bb [[org.httpkit.server :as hk]] :clj [])))

;; ---------------------------------------------------------------------------
;; UTF-8 + Base64, hand-rolled for portability
;; ---------------------------------------------------------------------------

(defn- chars->str
  "Join a seq of characters into a string. `str/join` over stringified
   elements rather than `(apply str cs)`, which spreads one argument per
   character — a Base64'd header value easily runs to thousands."
  [cs]
  (str/join (map str cs)))

(def ^:private b64-alphabet "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/")

(def ^:private b64-index
  (into {} (map-indexed (fn [i c] [c i]) b64-alphabet)))

(defn utf8-bytes
  "UTF-8 code units of a string, as a vector of integers 0-255. Written from
   code points rather than `(.getBytes s \"UTF-8\")` so the encoder and the
   Base64 codec below share one representation — a vector of ints — and both
   halves of the sentinel round-trip through the same code. A surrogate pair
   is recombined into the single code point it encodes."
  [s]
  (loop [cs (seq s) out []]
    (if-not cs
      out
      (let [c (int (first cs))
            [cp rest-cs] (if (and (<= 0xD800 c 0xDBFF) (next cs)
                                  (<= 0xDC00 (int (second cs)) 0xDFFF))
                           [(+ 0x10000 (* 0x400 (- c 0xD800)) (- (int (second cs)) 0xDC00))
                            (nnext cs)]
                           [c (next cs)])]
        (recur rest-cs
               (cond
                 (< cp 0x80) (conj out cp)
                 (< cp 0x800) (conj out (bit-or 0xC0 (bit-shift-right cp 6))
                                    (bit-or 0x80 (bit-and cp 0x3F)))
                 (< cp 0x10000) (conj out (bit-or 0xE0 (bit-shift-right cp 12))
                                      (bit-or 0x80 (bit-and (bit-shift-right cp 6) 0x3F))
                                      (bit-or 0x80 (bit-and cp 0x3F)))
                 :else (conj out (bit-or 0xF0 (bit-shift-right cp 18))
                             (bit-or 0x80 (bit-and (bit-shift-right cp 12) 0x3F))
                             (bit-or 0x80 (bit-and (bit-shift-right cp 6) 0x3F))
                             (bit-or 0x80 (bit-and cp 0x3F)))))))))

(defn bytes->utf8
  "Inverse of `utf8-bytes`. A code point above the BMP comes back as the
   surrogate pair that represents it, so `(bytes->utf8 (utf8-bytes s))` is
   `s`."
  [bs]
  (loop [bs (seq bs) out []]
    (if-not bs
      (chars->str out)
      (let [b (first bs)
            [cp rest-bs]
            (cond
              (< b 0x80) [b (next bs)]
              (= 0xC0 (bit-and b 0xE0)) [(bit-or (bit-shift-left (bit-and b 0x1F) 6)
                                                 (bit-and (second bs) 0x3F))
                                         (nnext bs)]
              (= 0xE0 (bit-and b 0xF0)) [(bit-or (bit-shift-left (bit-and b 0x0F) 12)
                                                 (bit-shift-left (bit-and (nth bs 1) 0x3F) 6)
                                                 (bit-and (nth bs 2) 0x3F))
                                         (nthnext bs 3)]
              :else [(bit-or (bit-shift-left (bit-and b 0x07) 18)
                             (bit-shift-left (bit-and (nth bs 1) 0x3F) 12)
                             (bit-shift-left (bit-and (nth bs 2) 0x3F) 6)
                             (bit-and (nth bs 3) 0x3F))
                     (nthnext bs 4)])]
        (recur rest-bs
               (if (> cp 0xFFFF)
                 ;; Strings are UTF-16, so a code point above the BMP is two
                 ;; chars and `(char cp)` would throw — emit the pair.
                 (let [v (- cp 0x10000)]
                   (conj out (char (+ 0xD800 (bit-shift-right v 10)))
                         (char (+ 0xDC00 (bit-and v 0x3FF)))))
                 (conj out (char cp))))))))

(defn base64-encode
  "Standard Base64 (RFC 4648) of a string's UTF-8 bytes, with padding.

   Sized for header values, not for large blobs: this allocates per output
   character, which is free at the ~100-byte sentinel values it exists for
   and roughly linear-with-a-large-constant beyond that. A megabyte-scale
   `mcp/blob-contents` payload is better encoded by the caller."
  [s]
  (chars->str
   (mapcat (fn [group]
             (let [[a b c] group
                   n (count group)
                   v (bit-or (bit-shift-left a 16)
                             (bit-shift-left (or b 0) 8)
                             (or c 0))]
               (concat [(nth b64-alphabet (bit-and (bit-shift-right v 18) 63))
                        (nth b64-alphabet (bit-and (bit-shift-right v 12) 63))]
                       (if (>= n 2) [(nth b64-alphabet (bit-and (bit-shift-right v 6) 63))] ["="])
                       (if (>= n 3) [(nth b64-alphabet (bit-and v 63))] ["="]))))
           (partition-all 3 (utf8-bytes s)))))

(defn base64-decode
  "Inverse of `base64-encode`. Throws a typed ex-info on a character outside
   the alphabet, so a malformed header value fails loudly rather than
   decoding to garbage that then 'mismatches' the body."
  [s]
  (let [chars (remove #(= \= %) (seq s))]
    (doseq [c chars]
      (when-not (contains? b64-index c)
        (throw (ex-info (str "tools.agents.mcp.http/base64-decode: invalid character " (pr-str c))
                        {:type :tools.agents.mcp.error/invalid-base64}))))
    (bytes->utf8
     (mapcat (fn [group]
               (let [n (count group)
                     v (reduce (fn [acc c] (bit-or (bit-shift-left acc 6) (b64-index c)))
                               0
                               (concat group (repeat (- 4 n) \A)))]
                 (take (dec n) [(bit-and (bit-shift-right v 16) 255)
                                (bit-and (bit-shift-right v 8) 255)
                                (bit-and v 255)])))
             (partition-all 4 chars)))))

;; ---------------------------------------------------------------------------
;; Header value encoding — the `=?base64?...?=` sentinel
;; ---------------------------------------------------------------------------

(def ^:private sentinel-prefix "=?base64?")
(def ^:private sentinel-suffix "?=")

(defn header-safe?
  "True when a value can travel as a plain HTTP field value: visible ASCII,
   space and tab only, no leading/trailing whitespace, and not itself
   looking like the sentinel."
  [v]
  (and (string? v)
       (not (str/starts-with? v " ")) (not (str/ends-with? v " "))
       (not (str/starts-with? v "\t")) (not (str/ends-with? v "\t"))
       (every? (fn [c] (let [n (int c)] (or (<= 0x21 n 0x7E) (= n 0x20) (= n 0x09)))) v)
       (not (and (str/starts-with? v sentinel-prefix) (str/ends-with? v sentinel-suffix)))))

(defn- header-text
  "The text a header carries for a body value."
  [v]
  (if (or (keyword? v) (symbol? v)) (mcp/json-key->str v) (str v)))

(defn encode-header-value
  "Encode a value for `Mcp-Name` / `Mcp-Param-{Name}`. Plain ASCII goes
   as-is; anything else — and any plain value that would be mistaken for the
   sentinel — is Base64'd inside the sentinel markers."
  [v]
  (let [s (header-text v)]
    (if (header-safe? s) s (str sentinel-prefix (base64-encode s) sentinel-suffix))))

(defn decode-header-value
  "Decode a header value, undoing the sentinel if present. Servers MUST do
   this before comparing a header against the body."
  [v]
  (if (and (string? v)
           (str/starts-with? v sentinel-prefix)
           (str/ends-with? v sentinel-suffix)
           (>= (count v) (+ (count sentinel-prefix) (count sentinel-suffix))))
    (base64-decode (subs v (count sentinel-prefix) (- (count v) (count sentinel-suffix))))
    v))

;; ---------------------------------------------------------------------------
;; x-mcp-header
;; ---------------------------------------------------------------------------

(def ^:private tchar-set
  (set "!#$%&'*+-.^_`|~0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"))

(defn- field
  "Member k, a String, of a map that becomes a JSON object: its keys may be
   strings or keywords. nil for anything but a map."
  [m k]
  (when (map? m)
    (if (contains? m k) (get m k) (get m (keyword k)))))

(def ^:private schema-keys
  "Keywords whose value is a schema or an array of schemas."
  ["items" "additionalItems" "prefixItems" "contains" "propertyNames" "additionalProperties"
   "unevaluatedItems" "unevaluatedProperties" "oneOf" "anyOf" "allOf" "not" "if" "then" "else"])

(def ^:private schema-map-keys
  "Keywords whose value is a map of name -> schema."
  ["patternProperties" "$defs" "definitions" "dependentSchemas"])

(defn- subschemas [{:keys [schema path chain?]}]
  (concat
   (for [[pname s] (field schema "properties")]
     {:schema s :path (conj path (mcp/json-key->str pname)) :chain? chain? :property? true})
   (for [k schema-keys
         s (let [v (field schema k)] (if (sequential? v) v [v]))]
     {:schema s :path (conj path k)})
   (for [k schema-map-keys
         [n s] (let [v (field schema k)] (when (map? v) v))]
     {:schema s :path (conj path k (mcp/json-key->str n))})))

(defn- annotations
  "Every x-mcp-header in an input schema, as {:header :path :schema
   :reachable?}. Only a chain of properties from the root reaches a property
   (the specification excludes items, oneOf, $defs, ...). A property that is
   named x-mcp-header, and data under default, const, enum or examples, is no
   annotation. Loops instead of recursing, since a schema may come from a
   server."
  [input-schema]
  (loop [todo (list {:schema input-schema :path [] :chain? true}) found []]
    (if-let [{:keys [schema path chain? property?] :as node} (first todo)]
      (if (map? schema)
        (recur (into (rest todo) (reverse (subschemas node)))
               (cond-> found
                 (or (contains? schema "x-mcp-header") (contains? schema :x-mcp-header))
                 (conj {:header (field schema "x-mcp-header") :path path :schema schema
                        :reachable? (boolean (and chain? property?))})))
        (recur (rest todo) found))
      found)))

(defn- annotation-problem [{:keys [header path schema reachable?]}]
  (let [t (field schema "type")]
    (cond
      (not reachable?)
      (str "x-mcp-header at " (pr-str path) " is not a property that a chain of \"properties\" from the root reaches")

      (not (and (string? header) (seq header)))
      (str "x-mcp-header at " (pr-str path) " must be a non-empty string")

      (not (every? tchar-set header))
      (str "x-mcp-header " (pr-str header) " is not a valid HTTP field-name token")

      (not (contains? #{"string" "integer" "boolean"} t))
      (str "x-mcp-header " (pr-str header) " annotates a property of type "
           (pr-str t) "; only string, integer and boolean are permitted"
           (when (= "number" t) " (number is explicitly excluded)")))))

(defn- repeated-headers [found]
  (->> (keep :header found) (filter string?) (map str/lower-case) frequencies
       (keep (fn [[k n]] (when (> n 1) k)))))

(defn validate-x-mcp-headers
  "Check every `x-mcp-header` annotation in a tool's inputSchema against the
   spec's constraints, returning a vector of human-readable problems (empty
   when valid). An annotation that cannot be reached through `properties`
   alone, one under `items`, `oneOf` or `$defs` for example, is a problem too.

   A CLIENT using Streamable HTTP MUST reject a tool definition that
   violates any of these — 'reject' meaning exclude that one tool from
   `tools/list`, not discard the whole list — and SHOULD log why. Hence a
   vector of reasons rather than a boolean."
  [input-schema]
  (let [found (annotations input-schema)]
    (into (vec (keep annotation-problem found))
          (map (fn [d] (str "x-mcp-header " (pr-str d) " is not case-insensitively unique")))
          (repeated-headers found))))

(defn- usable-annotations
  "The annotations that name a header: an invalid or repeated one is reported
   by `validate-x-mcp-headers` and never becomes a header name."
  [input-schema]
  (let [found (annotations input-schema)
        repeated (set (repeated-headers found))]
    (remove #(or (annotation-problem %) (repeated (str/lower-case (:header %)))) found)))

(defn- argument-at [arguments path]
  (reduce field arguments path))

(defn x-mcp-header-values
  "The `Mcp-Param-{Name}` headers a `tools/call` MUST carry, given the tool's
   inputSchema and the call arguments. A property absent from the arguments,
   or present as null, contributes no header, nor does an invalid annotation
   (see `validate-x-mcp-headers`)."
  [input-schema arguments]
  (into {} (keep (fn [{:keys [header path]}]
                   (when-some [v (argument-at arguments path)]
                     [(str "Mcp-Param-" header) (encode-header-value v)])))
        (usable-annotations input-schema)))

;; ---------------------------------------------------------------------------
;; Standard request headers
;; ---------------------------------------------------------------------------

(defn- lower-keys [headers]
  (into {} (map (fn [[k v]] [(str/lower-case (if (keyword? k) (name k) (str k))) v]) headers)))

(defn mcp-name-source
  "The body field `Mcp-Name` mirrors: `params.name` for tools/call and
   prompts/get, `params.uri` for resources/read. nil for every other method,
   which is exactly the set for which the header is not required."
  [message]
  (case (get message "method")
    ("tools/call" "prompts/get") (get-in message ["params" "name"])
    "resources/read" (get-in message ["params" "uri"])
    nil))

(defn request-headers
  "The headers a conforming client MUST send with a request POST. `tool`, if
   given, is the tool definition whose `x-mcp-header` annotations produce the
   `Mcp-Param-*` headers."
  ([message] (request-headers message nil))
  ([message tool]
   (let [nm (mcp-name-source message)]
     (merge {"Content-Type" "application/json"
             "Accept" "application/json, text/event-stream"
             "MCP-Protocol-Version" (or (get (mcp/params-meta message) mcp/meta-protocol-version)
                                        mcp/latest-protocol-version)
             "Mcp-Method" (get message "method")}
            (when (some? nm) {"Mcp-Name" (encode-header-value nm)})
            (when (and tool (= "tools/call" (get message "method")))
              (x-mcp-header-values (get tool "inputSchema")
                                   (get-in message ["params" "arguments"] {})))))))

(defn validate-headers!
  "Server-side header/body agreement. Raises HeaderMismatch (-32020) on any
   missing required header or any value that disagrees with the body, after
   decoding the sentinel. This exists because a load balancer may route on
   the header while the server executes on the body — letting the two differ
   is the vulnerability, not an inconvenience."
  [headers message]
  (let [h (lower-keys headers)
        pv-header (get h "mcp-protocol-version")
        pv-body (get (mcp/params-meta message) mcp/meta-protocol-version)
        method-header (get h "mcp-method")
        method-body (get message "method")
        name-body (mcp-name-source message)
        name-header (get h "mcp-name")]
    (when-not pv-header
      (mcp/header-mismatch! "Missing required header: MCP-Protocol-Version"))
    (when (not= pv-header pv-body)
      (mcp/header-mismatch! (str "Header mismatch: MCP-Protocol-Version " (pr-str pv-header)
                                 " does not match body value " (pr-str pv-body))))
    (when-not method-header
      (mcp/header-mismatch! "Missing required header: Mcp-Method"))
    (when (not= method-header method-body)
      (mcp/header-mismatch! (str "Header mismatch: Mcp-Method " (pr-str method-header)
                                 " does not match body value " (pr-str method-body))))
    (when (some? name-body)
      (when-not name-header
        (mcp/header-mismatch! "Missing required header: Mcp-Name"))
      (let [decoded (try (decode-header-value name-header)
                         (catch Exception _
                           (mcp/header-mismatch! "Mcp-Name header value contains invalid characters")))]
        (when (not= decoded name-body)
          (mcp/header-mismatch! (str "Header mismatch: Mcp-Name header value " (pr-str decoded)
                                     " does not match body value " (pr-str name-body))))))
    true))

(defn- validate-notification-headers!
  "Header/body agreement for a notification. This revision defines no headers
   for a notification POST, so an absent one is accepted; one that says
   something else than the body is not."
  [headers message]
  (let [h (lower-keys headers)
        method (get h "mcp-method")
        pv (get h "mcp-protocol-version")
        params (get message "params")
        pv-body (when (map? params) (get-in params ["_meta" mcp/meta-protocol-version]))]
    (when (and method (not= method (get message "method")))
      (mcp/header-mismatch! (str "Header mismatch: Mcp-Method " (pr-str method)
                                 " does not match body value " (pr-str (get message "method")))))
    (when (and pv pv-body (not= pv pv-body))
      (mcp/header-mismatch! (str "Header mismatch: MCP-Protocol-Version " (pr-str pv)
                                 " does not match body value " (pr-str pv-body))))))

(defn- agrees?
  "Does the decoded text of a header say what the argument says? Numbers are
   compared as numbers, as the specification asks: 42.0 is 42."
  [text argument]
  (or (= text (header-text argument))
      (and (number? argument)
           (some? (re-matches #"-?\d{1,40}(\.\d{1,40})?([eE][+-]?\d{1,3})?" text))
           (zero? (compare (bigdec text) (bigdec argument))))))

(defn validate-param-headers!
  "Validate the `Mcp-Param-*` headers of a `tools/call` against the tool's
   `x-mcp-header` annotations and the call's own arguments. A conforming
   client sends exactly one header per annotated property that has a
   non-null value, so a missing or disagreeing one is -32020, and so is one
   whose argument is absent. A `Mcp-Param-*` header that no annotation names
   is ignored. `tool` is a definition with an `inputSchema`."
  [headers message tool]
  (let [arguments (get-in message ["params" "arguments"])]
    (when (and tool (= "tools/call" (get message "method"))
               ;; anything else is refused for its shape
               (or (nil? arguments) (map? arguments)))
      (let [h (lower-keys headers)]
        (doseq [{:keys [header path]} (usable-annotations (get tool "inputSchema"))
                :let [hname (str "Mcp-Param-" header)
                      got (get h (str/lower-case hname))
                      argument (argument-at arguments path)]]
          (cond
            (and (nil? argument) (some? got))
            (mcp/header-mismatch! (str "Header mismatch: " hname " is present, but the request body has no value for it"))

            (and (some? argument) (nil? got))
            (mcp/header-mismatch! (str "Missing required header: " hname))

            (some? argument)
            (let [decoded (try (decode-header-value got)
                               (catch Exception _
                                 (mcp/header-mismatch! (str hname " contains invalid characters"))))]
              (when-not (agrees? decoded argument)
                (mcp/header-mismatch! (str "Header mismatch: " hname " " (pr-str decoded)
                                           " does not match the request body"))))))))
    true))

;; ---------------------------------------------------------------------------
;; Server: HTTP request -> HTTP response, purely
;; ---------------------------------------------------------------------------

(defn error-code->status
  "The HTTP status the spec pairs with each JSON-RPC error code. Everything
   the spec does not pin down stays 200: a JSON-RPC error is a successful
   HTTP exchange unless the transport itself says otherwise."
  [code]
  (condp = code
    mcp/parse-error 400
    mcp/invalid-request 400
    mcp/method-not-found 404
    mcp/invalid-params 400
    mcp/header-mismatch 400
    mcp/missing-required-client-capability 400
    mcp/unsupported-protocol-version 400
    mcp/internal-error 500
    200))

(defn sse-event
  "One SSE `message` event carrying `message`. The 2-arity encodes with the
   server's :json codec (see `server/server`); use it for the events a host
   writes to a held subscription stream."
  ([message] (sse-event nil message))
  ([srv message]
   (str "event: message\ndata: " ((:write (mcp/codec-of srv)) message) "\n\n")))

(def ^:private json-headers {"Content-Type" "application/json"})

(def ^:private sse-headers
  ;; X-Accel-Buffering: no tells nginx and friends not to buffer, which would
  ;; otherwise hold progress notifications until the stream ended and defeat
  ;; the point of streaming them.
  {"Content-Type" "text/event-stream"
   "Cache-Control" "no-cache"
   "Connection" "keep-alive"
   "X-Accel-Buffering" "no"})

(defn- error-http [codec id code message data]
  (let [resp (mcp/error-response id code message data)]
    {:status (error-code->status code) :headers json-headers :body ((:write codec) resp)}))

(defn- validate-origins-option! [caller {:keys [allowed-origins]}]
  (when-not (or (nil? allowed-origins) (= :any allowed-origins)
                (set? allowed-origins) (sequential? allowed-origins)
                (fn? allowed-origins) (var? allowed-origins))
    (throw (ex-info (str "tools.agents.mcp.http/" caller ": :allowed-origins must be a set or vector of"
                         " origins, a predicate, or :any, got: " (pr-str allowed-origins))
                    {:type :tools.agents.mcp.error/invalid-options :option :allowed-origins}))))

(defn- origin-allowed? [allowed-origins origin]
  (cond
    (= :any allowed-origins) true
    (nil? allowed-origins) (nil? (validate/loopback-problem origin))
    (or (set? allowed-origins) (sequential? allowed-origins)) (boolean (some #(= origin %) allowed-origins))
    :else (boolean (allowed-origins origin))))

(defn handle-http
  "Map one HTTP request onto the MCP server. Pure — no sockets, no atoms, no
   clock. `req` is {:request-method :headers :body}, `body` a string.

   Returns {:status :headers :body}, plus :subscription when the request was
   a `subscriptions/listen` and the host should now hold the stream open and
   keep writing `sse-event`s to it.

   A body is checked in this order: is it a well-formed request (-32700,
   -32600, -32602), do the headers agree with it (-32020), is its protocol
   version supported (-32022).

   Options:
     :allowed-origins  Servers MUST validate `Origin`, to prevent DNS
                       rebinding; one that is not allowed gets 403 and no
                       handler runs. By default an Origin is allowed when its
                       host is this machine: localhost, 127.0.0.0/8 or ::1.
                       A set or vector of origins, matched exactly, or a
                       predicate replaces that rule; :any turns the check
                       off. A request without an Origin header does not come
                       from a browser and is served.
     :tools-by-name    map of name -> tool definition, whose `x-mcp-header`
                       annotations decide which `Mcp-Param-*` headers a call
                       must carry. Optional: a tool it does not name is
                       checked against the server's own definition."
  ([srv req] (handle-http srv req nil))
  ([srv {:keys [request-method headers body]} {:keys [allowed-origins tools-by-name] :as opts}]
   (validate-origins-option! "handle-http" opts)
   (let [h (lower-keys headers)
         origin (get h "origin")
         codec (mcp/codec-of srv)
         write (:write codec)]
     (cond
       (and (some? origin) (not (origin-allowed? allowed-origins origin)))
       {:status 403 :headers json-headers
        :body (write (mcp/error-response nil mcp/invalid-request
                                         (str "Forbidden origin: " origin)))}

       (not= :post (some-> request-method name str/lower-case keyword))
       {:status 405 :headers (assoc json-headers "Allow" "POST")
        :body (write (mcp/error-response nil mcp/invalid-request
                                         "The MCP endpoint accepts POST only"))}

       :else
       (let [[message bad] (try [((:read codec) body) nil] (catch Throwable t [nil t]))
             id (when (map? message) (get message "id"))
             error (when-not bad (server/message-error message))]
         (try
           (cond
             bad
             (error-http codec nil mcp/parse-error (str "Parse error: " (mcp/throwable-text bad)) nil)

             error
             {:status (error-code->status (get-in error ["error" "code"]))
              :headers json-headers
              :body (write error)}

             ;; A notification the server accepts gets 202 and no body.
             (mcp/notification? message)
             (do (validate-notification-headers! headers message)
                 {:status 202 :headers {} :body ""})

             :else
             (do
               (validate-headers! headers message)
               (let [tool-name (get-in message ["params" "name"])]
                 (validate-param-headers! headers message
                                          (or (get tools-by-name tool-name)
                                              (some-> (get (:tools-by-name srv) tool-name) server/tool->wire))))
               (let [{:keys [response notifications subscription]} (server/handle srv message)]
                 (cond
                   subscription
                   {:status 200 :headers sse-headers
                    :body (str/join (map #(sse-event srv %) notifications))
                    :subscription subscription}

                   (seq notifications)
                   ;; Request-scoped notifications precede the final
                   ;; response on that request's own stream, and the
                   ;; response terminates it.
                   {:status 200 :headers sse-headers
                    :body (str (str/join (map #(sse-event srv %) notifications)) (sse-event srv response))}

                   :else
                   {:status (if (mcp/error-response? response)
                              (error-code->status (get-in response ["error" "code"]))
                              200)
                    :headers json-headers
                    :body (write response)}))))
           (catch Throwable e
             (let [d (ex-data e)]
               (if (= :tools.agents.mcp.error/protocol (:type d))
                 (error-http codec id (:code d) (or (:message d) (ex-message e)) (:data d))
                 ;; `handle` answers whatever a handler throws, so this is
                 ;; a result JSON cannot hold. The message is not shown: it
                 ;; may quote the value. The built-in codec writes it, as
                 ;; the server's own may be what failed.
                 {:status 500 :headers json-headers
                  :body (mcp/write-json
                         (mcp/error-response id mcp/internal-error
                                             "Internal error: the result cannot be encoded as JSON"))})))))))))

;; ---------------------------------------------------------------------------
;; Client: what a caller gets for what the server, or the network, did
;; ---------------------------------------------------------------------------

(defn- transport-error
  ([problem data] (transport-error problem data nil))
  ([problem data cause]
   (ex-info (str "tools.agents.mcp.http: " problem)
            (merge {:type :tools.agents.mcp.error/transport} data)
            cause)))

(defn- invalid-option! [option problem]
  (throw (ex-info (str "tools.agents.mcp.http/connect!: " problem)
                  {:type :tools.agents.mcp.error/invalid-options :option option})))

(defn- url-problem
  "What is wrong with the endpoint, without a part of it: nil when it is an
   absolute http(s) URL with a host and no user information."
  [url]
  (or (validate/userinfo-problem url)
      (let [^java.net.URI uri
            (when (string? url)
              (try (java.net.URI. url) (catch java.net.URISyntaxException _ nil)))]
        (when-not (and uri
                       (contains? #{"http" "https"} (some-> (.getScheme uri) str/lower-case))
                       (.getHost uri))
          "is not an absolute http(s) URL with a host"))))

(defn- computed-header?
  "Is n, in any letter case, one of the headers `request-headers` makes?"
  [n]
  (let [n (str/lower-case n)]
    (or (contains? #{"mcp-method" "mcp-name" "mcp-protocol-version" "content-type" "accept"} n)
        (str/starts-with? n "mcp-param-"))))

(defn- validate-headers-option!
  "Refuses a header that cannot be sent, or that this transport computes,
   before one is. Its value may be a credential, and a name that is none may
   be a misplaced one: neither is shown."
  [headers]
  (when-not (or (nil? headers) (map? headers))
    (invalid-option! :headers ":headers must be a map"))
  (doseq [[k v] headers
          :let [n (if (or (keyword? k) (symbol? k)) (name k) (str k))]]
    (when-not (and (seq n) (every? tchar-set n))
      (invalid-option! :headers "a header name in :headers is not a valid HTTP field name"))
    (doseq [v (if (sequential? v) v [v])
            :when (some? v)]
      (when-let [problem (validate/header-value-problem (str v))]
        (invalid-option! :headers (str "the header " n " " problem))))
    (when (computed-header? n)
      (invalid-option! :headers (str "the header " n " follows from the message and cannot be given")))))

(defn- one-header-per-name
  "A caller's :headers with lower-case names, so that no header goes out
   twice for being written in two ways."
  [headers]
  (into {} (map (fn [[k v]] [(str/lower-case (if (or (keyword? k) (symbol? k)) (name k) (str k))) v])) headers))

(defn- typed-failure
  "What a caller gets for what a POST threw."
  [msg e]
  (let [{:keys [type problem option]} (ex-data e)]
    (cond
      (http/interruption e) (http/interruption e)

      ;; its message says what is wrong, and never the value
      (= :tools.agents.http/invalid-request type)
      (ex-info (str "tools.agents.mcp.http: the request cannot be sent: " (ex-message e))
               {:type :tools.agents.mcp.error/invalid-options
                :option (or option (when (= :url problem) :url) :headers)})

      (= "tools.agents.mcp.error" (some-> type namespace)) e

      (http/timeout-exception? e)
      (transport-error (str "request timed out: " (ex-message e)) {:timeout? true :request msg} e)

      (instance? Exception e)
      (transport-error (str "the request failed: " (mcp/throwable-text e)) {:request msg} e)

      :else e)))

(defn- answer?
  "Is m a JSON-RPC answer, whatever its id?"
  [m]
  (and (map? m) (not (contains? m "method")) (or (contains? m "result") (contains? m "error"))))

(defn- checked-answer
  "m, when it is the answer to msg. An error without an id is one too: the
   server could not read the id, and this exchange has no other request."
  [msg m]
  (if (and (answer? m)
           (or (= (get msg "id") (get m "id"))
               (and (nil? (get m "id")) (contains? m "error"))))
    m
    (throw (ex-info "tools.agents.mcp.http: the server sent something else than the answer to this request"
                    {:type :tools.agents.mcp.error/protocol-violation :request msg :response m}))))

(defn- message-on-stream
  "Dispatches one message of an SSE answer: (reduced answer), or nil for one
   that went to on-notification."
  [msg m on-notification]
  (if (and (map? m) (not (answer? m)))
    (do (on-notification m) nil)
    (reduced (checked-answer msg m))))

;; ---------------------------------------------------------------------------
;; Client: an exchange that can be ended from another thread
;;
;; An exchange is an atom that is also its own lock:
;;   :id          the id of its request
;;   :cancelled?  its :send! is to return nil
;;   :outcome     a promise of [:value v], [:error e] or [:cancelled] for the
;;                POST up to the point where a body is read whole or a stream
;;                begins
;;   :thread      the thread of its own on which that runs. Only an
;;                interruption ends it, and the caller's thread is not the one
;;                to interrupt: a second interruption, which came from somebody
;;                else, could not be told from ours
;;   :stream      the SSE body that is being read, which close! ends
;; ---------------------------------------------------------------------------

(defn- new-exchange [id] (atom {:id id :outcome (promise)}))

(defn- cancel-exchange! [exchange]
  (locking exchange
    (let [{:keys [thread stream outcome]} (swap! exchange assoc :cancelled? true)]
      (deliver outcome [:cancelled])
      (when thread (.interrupt ^Thread thread))
      (when stream (stream/close! stream)))))

(defn- discard!
  "Closes the body of a response that nobody will read."
  [{:keys [body]}]
  (when (instance? java.io.InputStream body)
    (try (.close ^java.io.InputStream body) (catch java.io.IOException _ nil))))

(defn- interruptible
  "What came first: [:value (f)], [:error e] that f threw, or [:cancelled]. f
   runs on a thread of its own with the bindings of this one. An interruption
   of the caller ends f and is thrown."
  [exchange f]
  (let [f (bound-fn* f)
        {:keys [outcome]} @exchange
        thread (Thread. (fn []
                          (let [result (try [:value (f)] (catch Throwable t [:error t]))]
                            ;; too late when it was cancelled or its caller is gone
                            (when-not (deliver outcome result)
                              (discard! (second result))))))]
    (.setDaemon thread true)
    (locking exchange
      (when-not (:cancelled? @exchange)
        (swap! exchange assoc :thread thread)
        (.start thread)))
    (try
      @outcome
      (catch InterruptedException e
        (cancel-exchange! exchange)
        ;; f may have been quicker, and nobody takes what it made
        (let [[how value] (mcp/uninterrupted #(deref outcome))] (when (= :value how) (discard! value)))
        (throw e)))))

(defn- content-type [resp]
  (let [c (get (:headers resp) "content-type")]
    (str/lower-case (str (if (sequential? c) (first c) c)))))

(defn- event-stream? [resp] (str/includes? (content-type resp) "text/event-stream"))

(defn- two-xx? [resp] (<= 200 (:status resp) 299))

(defn- send-again-once
  "send-http, which tries once more when the connection failed before there
   was a response. For a cancellation: it goes out just when the connection of
   the cancelled request is being closed, and the JDK's client may pick that
   one for it. Sending it twice does no harm."
  [send-http]
  (fn [request]
    (try (send-http request)
         (catch java.io.IOException e
           (if (or (http/timeout-exception? e) (http/interruption e))
             (throw e)
             (send-http request))))))

(defn- post!
  "One exchange up to the point where a body is read whole, or an SSE answer
   to a request begins (then :body is the open stream)."
  [send-http request notification?]
  (let [resp (send-http request)]
    (cond
      (not (and (two-xx? resp) (event-stream? resp)))
      (assoc resp :body (http/error-body resp (:timeout-ms request)))

      ;; whatever a server streams for a notification, nobody waits for it
      notification?
      (do (.close (http/stream-body (:body resp))) (assoc resp :body ""))

      :else (update resp :body http/stream-body))))

(defn- read-sse-response!
  "Consume one request's SSE stream incrementally. Every message is decoded
   and dispatched as it arrives: the response to `msg` ends the stream
   (`reduced`, which closes the body); anything that is no answer goes to
   `on-notification`. Returns the response, or nil when the stream was
   cancelled. Throws ::error/transport when the body ends, or breaks,
   before the response arrives."
  [msg resp {:keys [read-message on-notification exchange]}]
  (let [s (stream/open-event-stream
           {:request {:method :post}
            ;; The response is already open (its headers chose this path);
            ;; hand it over instead of sending a second request.
            :send! (fn [_] resp)
            :on-read-error (fn [e]
                             (transport-error (str "SSE stream broke before responding: " (ex-message e))
                                              {:request msg} e))})]
    (locking exchange
      (swap! exchange assoc :stream s)
      (when (:cancelled? @exchange) (stream/close! s)))
    (try
      (let [result (reduce (fn [_ {:keys [data]}]
                             (when-not (str/blank? data)
                               (message-on-stream msg (read-message data) on-notification)))
                           nil s)]
        (case (stream/outcome s)
          :reduced result
          :cancelled nil
          (throw (transport-error "server closed the SSE stream before responding"
                                  {:request msg :status (:status resp) :headers (:headers resp)}))))
      (finally
        (stream/close! s)))))

(defn- read-whole-answer
  "The answer in a response whose body is a String."
  [msg {:keys [status body] :as resp} {:keys [read-message on-notification]}]
  (let [request? (mcp/request? msg)
        unusable (fn [problem]
                   (transport-error (str problem ", HTTP " status) {:status status :request msg :response resp}))
        ;; what a proxy or a login page answers is no JSON-RPC, and its status
        ;; says more than a parse error would
        read-error (fn [text] (let [m (try (read-message text) (catch Exception _ nil))]
                                (when (or (answer? m) (and (map? m) (contains? m "method"))) m)))]
    (cond
      (and (two-xx? resp) (not request?)) nil
      (str/blank? body) (throw (unusable "empty response body"))

      ;; A non-2xx SSE answer (handle-http never sends one; other servers may)
      (event-stream? resp)
      (let [answer (reduce (fn [_ {:keys [data]}]
                             (when-let [m (read-error data)]
                               (message-on-stream msg m on-notification)))
                           nil (sse/parse-string body))]
        (or answer (throw (unusable "SSE body without a response"))))

      (two-xx? resp) (checked-answer msg (read-message body))

      :else
      (let [m (read-error body)]
        (cond
          (not (answer? m)) (throw (unusable "the server refused the request"))
          request? (checked-answer msg m)
          :else m)))))

;; ---------------------------------------------------------------------------
;; Client: tools with x-mcp-header annotations
;; ---------------------------------------------------------------------------

(defn- definition-problems [tool]
  (validate-x-mcp-headers (get tool "inputSchema")))

(defn- learn-tools!
  "A tools/list answer without the tools whose annotations are invalid: the
   specification has a client of this transport leave them out. `tools` keeps
   {name -> {:tool definition :problems [...]}} of every annotated tool the
   server listed, for the calls that follow."
  [answer tools on-rejected-tool]
  (let [listed (get-in answer ["result" "tools"])]
    (if-not (sequential? listed)
      answer
      (let [checked (mapv (fn [t] {:tool t :name (get t "name") :problems (definition-problems t)}) listed)]
        (swap! tools (fn [known]
                       (reduce (fn [m {:keys [name tool problems]}]
                                 (if (or (seq problems) (seq (annotations (get tool "inputSchema"))))
                                   (assoc m name {:tool tool :problems problems})
                                   (dissoc m name)))
                               known checked)))
        (doseq [t checked :when (seq (:problems t))] (on-rejected-tool t))
        (assoc-in answer ["result" "tools"] (into [] (comp (remove (comp seq :problems)) (map :tool)) checked))))))

(defn- tool-for-call!
  "The definition that decides the `Mcp-Param-*` headers of msg, or nil. An
   invalid one is refused before anything is sent."
  [msg tools-by-name tools]
  (when (= "tools/call" (get msg "method"))
    (let [tool-name (get-in msg ["params" "name"])
          {:keys [tool problems]} (if-let [t (get tools-by-name tool-name)]
                                    {:tool t :problems (definition-problems t)}
                                    (get @tools tool-name))]
      (when (seq problems)
        (throw (ex-info (str "tools.agents.mcp.http: the tool " (pr-str tool-name)
                             " cannot be called over HTTP, its definition is invalid: " (str/join "; " problems))
                        {:type :tools.agents.mcp.error/invalid-options :tool tool-name :problems problems})))
      tool)))

(defn connect!
  "A Streamable HTTP client transport. Returns

     {:url url  :send! f  :close! f}

   `:send!` goes straight into `tools.agents.mcp.client/client`. It mirrors
   the required headers off the body, POSTs, and returns the JSON-RPC
   response, whether the server answered with one JSON object or with an
   SSE stream — from the caller's point of view the two are the same value.
   It may be called from several threads at once.

   `url` is an absolute http(s) URL without user information; send a
   credential in `:headers` (name -> value). Both are checked here:
   ::error/invalid-options names the option, never its value. The headers that
   follow from the message (`Content-Type`, `Accept`, `MCP-Protocol-Version`,
   `Mcp-Method`, `Mcp-Name`, `Mcp-Param-*`) cannot be given. Names are compared
   in any letter case; a vector is one header per element, nil none.

   AN SSE ANSWER IS READ LIVE (tools.agents.stream): each notification is
   handed to `:on-notification` the moment its event arrives, not when the
   stream ends. The response closes the stream, which is also how a
   `subscriptions/listen` ends gracefully: the server's closure response
   (`server/close-subscription`) carries the listen request's id.

   CANCELLATION. A cancelled `:send!` returns nil, at any moment of the
   exchange: before the response headers, in a JSON body or in a stream.
     - `:send!` of `notifications/cancelled` ends the exchange of the
       request it names, then POSTs the notification, so `client/cancel!`
       ends a listen on HTTP as it does on stdio;
     - `:close!` ends every exchange of this transport, for good: a `:send!`
       after it throws ::error/transport.
   A POST runs on a thread of its own, with the caller's bindings. To cancel
   it, that thread is interrupted; an injected `:http` has to let that
   through, or its connection stays open until it returns. A cancellation that
   is lost because its connection failed is posted once more.

   TOOLS WITH `x-mcp-header` ANNOTATIONS. The transport remembers the annotated
   tools of every `tools/list` it carries and sends the `Mcp-Param-*` headers
   they demand; `:tools-by-name` (name -> tool definition) comes before what it
   remembers, for a caller that has the definitions already. A tool whose
   annotations are invalid (`validate-x-mcp-headers`) is left out of the
   answer, as the specification asks, and `:on-rejected-tool` is called with
   {:name :problems :tool}, for a log; a call of it is
   ::error/invalid-options and nothing is sent.

   ANSWERS AND ERRORS. A JSON-RPC answer is returned whatever its status: a
   4xx/5xx with a JSON-RPC error is that error response, for
   `client/result-of` to type. Any 2xx answers a notification, with nil.
     ::error/transport           no usable answer: the POST failed (the
                                 exception is the cause), a timeout
                                 (:timeout? true), a non-2xx status without a
                                 JSON-RPC body (:status), an empty body, a
                                 stream that ends or breaks too early
     ::error/json-parse          a 2xx body that is not JSON
     ::error/protocol-violation  a message that is no answer to this request
     ::error/invalid-options     a request that cannot be built
   An interrupted `:send!` throws InterruptedException, with the thread's flag
   cleared. A cancellation never hides an interruption by somebody else.

   TIMEOUTS: `:timeout-ms` (default 600000) and `:connect-timeout-ms`
   (default 5000), the provider clients' SDK defaults; nil disables either.
   `:timeout-ms` bounds the wait for the response headers, and the body too
   when it is JSON. An SSE stream is never timed: a `subscriptions/listen`
   lives as long as the server keeps it open, provided the server sends its
   headers within `:timeout-ms`. (This revision has no GET stream.) Anything
   but nil or a positive number throws ::error/invalid-options.

   `:http` replaces tools.agents.http/request! for every POST: a request fn
   with request!'s contract, called with `:as :stream` (a String or byte[]
   body is accepted in place of an InputStream). Anything but a fn throws
   ::error/invalid-options.

   `:json` is the codec {:read (fn [s]) :write (fn [v])} for request bodies
   and responses, JSON or SSE; default the built-in codec. A non-codec throws
   ::error/invalid-options."
  ([url] (connect! url nil))
  ([url {:keys [headers on-notification on-rejected-tool tools-by-name http]
         :or {on-notification (fn [_]) on-rejected-tool (fn [_])}
         :as opts}]
   (when-let [problem (url-problem url)]
     (invalid-option! :url (str "the URL " problem)))
   (validate-headers-option! headers)
   (when (and (contains? opts :http) (not (http/request-fn? http)))
     (invalid-option! :http (str ":http must be a request fn with tools.agents.http/request!'s contract, got: "
                                 (pr-str (type http)))))
   (mcp/validate-json-option! "tools.agents.mcp.http/connect!" opts)
   (doseq [k [:timeout-ms :connect-timeout-ms]
           :when (and (contains? opts k) (not (http/timeout-option? (get opts k))))]
     (invalid-option! k (str k " must be nil or a positive number of milliseconds, got: " (pr-str (get opts k)))))
   (let [send-http (or http http/request!)
         codec (mcp/codec-of opts)
         timeouts (http/timeout-opts opts)
         tools (atom {})
         headers (one-header-per-name headers)
         exchanges (atom {:closed? false :in-flight #{}})
         cancel-where (fn [pred] (run! cancel-exchange! (filter #(pred (:id @%)) (:in-flight @exchanges))))
         begin! (fn [msg]
                  (let [exchange (new-exchange (get msg "id"))
                        {:keys [closed?]} (swap! exchanges #(if (:closed? %) % (update % :in-flight conj exchange)))]
                    (when closed? (throw (transport-error "the transport is closed" {:request msg})))
                    exchange))
         exchange! (fn [msg req-headers exchange]
                     (let [request (merge timeouts {:method :post :url url :headers req-headers
                                                    :body ((:write codec) msg) :as :stream})
                           send-http (if (= "notifications/cancelled" (get msg "method")) (send-again-once send-http) send-http)
                           [how resp] (interruptible exchange #(post! send-http request (not (mcp/request? msg))))
                           body (when (= :value how) (:body resp))
                           reading {:read-message (:read codec) :on-notification on-notification :exchange exchange}]
                       (cond
                         (= :cancelled how) nil
                         (= :error how) (throw (typed-failure msg resp))
                         (string? body) (read-whole-answer msg resp reading)
                         :else (read-sse-response! msg resp reading))))]
     {:url url
      :close! (fn []
                (swap! exchanges assoc :closed? true)
                (cancel-where (constantly true)))
      :send!
      (fn [msg]
        (when (= "notifications/cancelled" (get msg "method"))
          ;; First, so that the client stops waiting at once.
          (let [target (get-in msg ["params" "requestId"])]
            (cancel-where #(and (some? %) (= target %)))))
        (let [tool (tool-for-call! msg tools-by-name tools)
              exchange (begin! msg)]
          (try
            (let [answer (exchange! msg (merge (request-headers msg tool) headers) exchange)]
              (if (= "tools/list" (get msg "method"))
                (learn-tools! answer tools on-rejected-tool)
                answer))
            (catch InterruptedException e
              ;; the JDK sets the flag as well when it ends a read
              (Thread/interrupted)
              (throw e))
            (finally (swap! exchanges update :in-flight disj exchange)))))})))

;; ---------------------------------------------------------------------------
;; Host adapter — com.sun.net.httpserver on the JVM, httpkit under bb
;; ---------------------------------------------------------------------------

(defn- host-request
  "Run one request through `handle-http`, with the last-resort 500 for a
   handler (or an injected codec) that threw. The 500 body uses the built-in
   codec, since the server's own codec may be the thing that failed."
  [srv method headers body opts]
  (try
    (handle-http srv {:request-method (str/lower-case method) :headers headers :body body} opts)
    (catch Throwable e
      {:status 500 :headers {"Content-Type" "application/json"}
       :body (mcp/write-json (mcp/error-response nil mcp/internal-error (mcp/throwable-text e)))})))

(def default-max-body-bytes
  "Default `:max-body-bytes` of `serve!`: 4 MiB. Not more, because httpkit
   reserves the announced length of a body, up to twice this, before a byte of
   it has arrived."
  4194304)

(defn- validate-max-body-bytes! [n]
  (when-not (and (pos-int? n) (<= n Integer/MAX_VALUE))
    (throw (ex-info (str "tools.agents.mcp.http/serve!: :max-body-bytes must be a positive integer up to "
                         Integer/MAX_VALUE ", got: " (pr-str n))
                    {:type :tools.agents.mcp.error/invalid-options :option :max-body-bytes}))))

(defn- double-limit
  "How much of a body is taken from the wire at most. A client reads the 413
   only once its own body is gone, so what is over the limit is read and
   thrown away, but not for ever."
  [max-body-bytes]
  (int (min (* 2 max-body-bytes) (- Integer/MAX_VALUE 8))))

(defn- too-large-response [max-body-bytes]
  {:status 413 :headers json-headers
   :body (mcp/write-json (mcp/error-response nil mcp/invalid-request
                                             (str "The request body is larger than " max-body-bytes " bytes")))})

(defn- body-text
  "The body as a String, or nil when it is longer than the limit."
  [^java.io.InputStream in max-body-bytes]
  (if in
    (let [all (double-limit max-body-bytes)
          bs (.readNBytes in (int (min (inc max-body-bytes) all)))]
      (if (<= (alength bs) max-body-bytes)
        (String. bs "UTF-8")
        (let [buffer (byte-array 8192)]
          (loop [left (- all (alength bs))]
            (when (pos? left)
              (let [n (.read in buffer 0 (int (min left 8192)))]
                (when (pos? n) (recur (- left n))))))
          nil)))
    ""))

(defn- cheap-threads?
  "Does a virtual thread that waits cost next to nothing here? Before JDK 24
   one that waits inside synchronized code, as the JDK's HTTP server does when
   it reads, holds on to its carrier, of which there is one per processor."
  []
  (<= 24 (or (some-> (System/getProperty "java.specification.version") parse-long) 0)))

(defn- handler-executor
  "One virtual thread per request, so that no number of slow handlers or
   clients keeps the others waiting. Where such threads are not cheap (or do
   not exist, hence the reflection): 200 platform threads at most."
  ^java.util.concurrent.ExecutorService []
  (if (cheap-threads?)
    (.invoke (.getMethod java.util.concurrent.Executors "newVirtualThreadPerTaskExecutor" (make-array Class 0))
             nil (object-array 0))
    (doto (java.util.concurrent.ThreadPoolExecutor.
           200 200 60 java.util.concurrent.TimeUnit/SECONDS
           (java.util.concurrent.LinkedBlockingQueue.)
           (reify java.util.concurrent.ThreadFactory
             (newThread [_ r] (doto (Thread. ^Runnable r) (.setDaemon true)))))
      (.allowCoreThreadTimeOut true))))

(def ^:private not-found-response
  {:status 404 :headers {"Content-Type" "text/plain"} :body "Not Found"})

(defn serve!
  "Bind an HTTP endpoint and host `handle-http` on it. Zero external
   dependencies on either runtime: JVM Clojure uses the JDK's built-in
   com.sun.net.httpserver, Babashka the org.httpkit.server compiled into
   the bb binary.

   Binds 127.0.0.1 by default: the spec SHOULDs localhost-only for a local
   server, because binding 0.0.0.0 exposes it to the network. `:port` 0 (the
   default) asks the OS for a free port. Returns {:port <bound port>
   :server <the runtime's server object> :stop! (fn [])}.

   HANDLERS RUN IN PARALLEL, each request on a virtual thread of its own (on
   a JDK before 24: at most 200 platform threads, so that 200 slow clients or
   handlers keep others waiting), so state they share has to be an atom or the
   like. `:stop!` interrupts the ones that still run, returns once the port is
   released, and may be called again. An interruption of its thread does not
   cut it short; the thread's flag is set when it returns.

   `:max-body-bytes` (default 4 MiB) limits a request body; a longer one is
   answered with 413 and a JSON-RPC error, and no handler runs. More than
   twice the limit is not read: Babashka's httpkit answers it with a 413 in
   plain text, the JDK's server closes the connection after its answer. On
   Babashka each connection that announces a body takes the memory for all of
   it at once, up to twice the limit (8 MiB by default), and a heap that is
   full ends the server: put one that strangers can reach behind a proxy. It
   also refuses more than about 8 kB of headers, with a plain-text 431.

   `:path` defaults to \"/mcp\". It is compared exactly, as the client sent it
   and without the query: \"/mcp/x\" and \"/mcp/\" get 404 like any other path.
   A `subscriptions/listen` answer is sent as one buffered SSE body
   on both runtimes, so the stream ends with the acknowledgment rather than
   staying open. Options are otherwise `handle-http`'s."
  ([srv] (serve! srv nil))
  ([srv {:keys [port host path allowed-origins tools-by-name max-body-bytes]
         :or {port 0 host "127.0.0.1" path "/mcp" max-body-bytes default-max-body-bytes}
         :as options}]
   (validate-origins-option! "serve!" options)
   (validate-max-body-bytes! max-body-bytes)
   (let [opts {:allowed-origins allowed-origins :tools-by-name tools-by-name}
         respond (fn [method headers body]
                   (if-let [text (body-text body max-body-bytes)]
                     (host-request srv method headers text opts)
                     (too-large-response max-body-bytes)))
         executor (handler-executor)]
     ;; each branch has a let of its own, which clj-kondo would like merged into the outer one
     #?(:bb
        #_{:clj-kondo/ignore [:redundant-let]}
        (let [server (hk/run-server
                      (fn [req]
                        (if (not= path (:uri req))
                          not-found-response
                          (let [{:keys [status headers body]}
                                (respond (name (:request-method req)) (:headers req) (:body req))]
                            {:status status
                             :headers (into {} (map (fn [[k v]] [(str k) (str v)])) headers)
                             :body (or body "")})))
                      {:ip host :port port :legacy-return-value? false
                       :worker-pool executor :max-body (double-limit max-body-bytes)})
              stop (delay (mcp/uninterrupted #(try @(hk/server-stop! server) nil (finally (.shutdownNow executor)))))]
          {:port (hk/server-port server)
           :server server
           :stop! (fn [] @stop)})
        :clj
        #_{:clj-kondo/ignore [:redundant-let]}
        (let [server (com.sun.net.httpserver.HttpServer/create
                      (java.net.InetSocketAddress. ^String host (int port)) 0)
              stop (delay (mcp/uninterrupted #(try (.stop server 0) nil (finally (.shutdownNow executor)))))]
          (.createContext
           server ^String path
           (reify com.sun.net.httpserver.HttpHandler
             (handle [_ exchange]
               ;; Closing the exchange, also when the client is gone or :stop!
               ;; interrupts, releases its connection.
               (with-open [exchange exchange]
                 (let [;; a header sent twice agrees with no single value
                       hs (into {} (map (fn [[k v]] [k (str/join "," v)]))
                                (.getRequestHeaders exchange))
                       {:keys [status headers body]}
                       ;; the context also takes what lies below the path, and
                       ;; on JDK 21 whatever begins with it
                       (if (= path (.getRawPath (.getRequestURI exchange)))
                         (respond (.getRequestMethod exchange) hs (.getRequestBody exchange))
                         not-found-response)
                       ^String text (or body "")
                       out (.getBytes text "UTF-8")]
                   (doseq [[k v] headers] (.set (.getResponseHeaders exchange) (str k) (str v)))
                   (.sendResponseHeaders exchange (int status) (long (alength out)))
                   (with-open [os (.getResponseBody exchange)] (.write os out)))))))
          (.setExecutor server executor)
          (.start server)
          {:port (.getPort (.getAddress server))
           :server server
           :stop! (fn [] @stop)})))))
