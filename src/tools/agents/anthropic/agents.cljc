(ns tools.agents.anthropic.agents
  "A pure-Clojure client for Claude Managed Agents (beta), Anthropic's hosted
   agent harness: agents, environments, vaults, credentials, sessions and the
   session event stream, named after anthropic-sdk-python's `client.beta.{agents,
   environments,vaults,sessions}` tree. See
   https://platform.claude.com/docs/en/managed-agents/overview.

   SIBLING OF tools.agents.anthropic, NOT A PEER LIBRARY: this namespace takes
   the `AnthropicClient` record `tools.agents.anthropic/client` builds
   (:api-key / :auth-token / :credential-source, :base-url, :max-retries,
   :betas, timeouts all apply unchanged) and sends every request through
   that namespace's public transport, `tools.agents.anthropic/request!`
   (retry loop, per-attempt auth headers, error typing as
   :tools.agents.anthropic.error/*). The one addition is the beta flag every
   Managed Agents endpoint requires, `managed-agents-2026-04-01`, which is
   added to the client's own :betas, so it is comma-joined with the caller's
   flags and with the OAuth path's `oauth-2025-04-20`, never in place of them.

   WIRE FORMAT: from Anthropic's raw `.md` documentation pages, fetched
   directly on 2026-10-20 (list in docs/anthropic-agents.md):
     https://platform.claude.com/docs/en/managed-agents/{overview,quickstart,
     agent-setup,environments,sessions,session-operations,
     events-and-streaming,tools,reference}.md
   and the API reference pages
     https://platform.claude.com/docs/en/api/beta/{agents,environments,
     sessions}/<method>.md, .../sessions/events/{send,list,stream}.md,
     .../agents/versions/list.md. Vault credential endpoints were checked
   against the SDK and .../vaults/credentials/<method>.md on 2026-10-26.
   Every path below appears there as literal endpoint text (\"**POST**
   `/v1/agents`\") or in a curl example. See docs/anthropic-agents.md for
   live checks of agents, environments and sessions. Vault credentials
   have been verified against the local mock server only.

   SCOPE:
     - Agents: create, retrieve, update, list, list versions, archive.
       (No delete: the reference has no agents delete page.)
     - Environments: create, retrieve, update, list, delete, archive.
     - Vaults: create, retrieve, update, list, delete, archive.
     - Vault credentials: create, retrieve, update, list, delete, archive,
       MCP OAuth validation (anthropic-sdk-python beta/vaults/credentials.py,
       checked against the API reference on 2026-10-26).
     - Sessions: create, retrieve, update, list, archive, delete.
     - Session events: send, list (history), stream (SSE).
     - Helpers over events send: `send-message`, `interrupt`,
       `send-custom-tool-result`, `confirm-tool`.
     - Over the stream: `await-idle` (the next `session.status_idle`, with
       each stop_reason surfaced as documented there) and `resume-stream`
       (the docs' reconnect: new stream, history, tail minus seen ids),
       settled with `await-resumed`. `stream-until-end-turn` prints live
       output using the cookbook pattern, then `wait-for-idle-status`
       polls to absorb the SSE/retrieve status race.

   STREAMING: `sessions-events-stream` opens through request! with
   `:as :stream` and returns a single-use reducible (tools.agents.stream),
   as tools.agents.openai.agents/sessions-events-stream does. The SSE frame
   layout is not shown on any page (the reference shows only the decoded
   event JSON); see that function. \"idle\" means waiting for input, not
   success: `await-idle` throws for the stop reasons that end the work.

   PAGING: every list endpoint here returns {\"data\" [...] \"next_page\"
   cursor-or-null}; pass the cursor back as the \"page\" query parameter.
   Agent, vault and session list functions expose
   {:data [...] :next-page cursor-or-nil}; list-all accepts either envelope.
   `tools.agents.anthropic/list-all` does NOT apply (it follows
   has_more/last_id, which these endpoints never return); use this
   namespace's `list-all` and the `*-list-all` functions.

   Runs unmodified on JVM Clojure and Babashka."
  (:require [clojure.string :as str]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.nested :as nested]
            [tools.agents.stream :as stream]))

(def beta
  "The `anthropic-beta` flag every Managed Agents endpoint requires."
  "managed-agents-2026-04-01")

;; ---------------------------------------------------------------------------
;; Request plumbing
;; ---------------------------------------------------------------------------

(defn- caller [fn-name] (str "tools.agents.anthropic.agents/" fn-name))

(defn- with-beta
  "client with `beta` appended to its :betas (once), so request!'s header
   join sends it next to the caller's flags and the OAuth flag."
  [client]
  (update client :betas (fn [bs] (vec (distinct (conj (vec bs) beta))))))

(defn- id-segment
  "A caller-supplied id as one URL path segment; an unusable id throws, see
   tools.agents.anthropic/path-segment."
  [fn-name what id]
  (a/path-segment (caller fn-name) what id))

(defn- send-request!
  "tools.agents.anthropic/request! with the Managed Agents beta flag and
   error messages labelled \"tools.agents.anthropic.agents/<fn-name>: \".
   opts are request!'s (:method :path :query :body :as ...). Every endpoint
   here answers with a JSON object."
  [client fn-name opts]
  (a/request! (with-beta client) (caller fn-name) (assoc opts :object? true)))

(defn list-all
  "Lazy seq of every item across the pages `(list-page-fn params)` returns,
   fetching the next page only when the seq is realized that far. Follows
   \"next_page\" (sent back as \"page\"); a null cursor or an empty page ends
   the seq, a cursor already followed throws
   :tools.agents.anthropic.error/invalid-response. Accepts wire-keyed or
   keywordized page envelopes. Other params (\"limit\", filters) carry over
   to every page."
  [list-page-fn params]
  (let [caller-name (caller "list-all")]
    (a/page-seq caller-name
                (fn [{:keys [params]}]
                  (let [page (list-page-fn params)
                        data (a/page-items caller-name (get page "data" (:data page)))
                        cur  (get page "next_page" (:next-page page))]
                    {:items data
                     :next  (when (and (seq data) (string? cur) (seq cur))
                              {:cursor cur :params (assoc (dissoc (or params {}) :page) "page" cur)})}))
                {:params params :cursor (get params "page" (:page params))})))

;; ---------------------------------------------------------------------------
;; Vaults and credentials — client.beta.vaults{,.credentials}
;; Source: anthropic-sdk-python @ 202db72c87d7c6eaa72129c67ce67fd343a3a20c,
;; resources/beta/vaults/{vaults,credentials}.py (2026-10-26), and
;; api/beta/vaults/credentials/{create,retrieve,update,list,delete,archive,mcp_oauth_validate}.
;; ---------------------------------------------------------------------------

(defn- vault-path [fn-name vault-id]
  (str "/v1/vaults/" (id-segment fn-name "vault" vault-id)))

(defn- vault-credentials-path
  ([fn-name vault-id]
   (str (vault-path fn-name vault-id) "/credentials"))
  ([fn-name vault-id credential-id]
   (str (vault-credentials-path fn-name vault-id) "/"
        (id-segment fn-name "credential" credential-id))))

(defn- resource-field-key [k]
  (cond
    (keyword? k) (str/replace (name k) "-" "_")
    (symbol? k) (name k)
    :else k))

(defn- wire-keyed
  "m as a map with wire keys. Throws :invalid-argument, before any request,
   for a namespaced keyword and for two spellings of one field in m: one of
   the values would get lost."
  [m]
  (let [refuse! (fn [k problem]
                  (throw (ex-info (str "tools.agents.anthropic.agents: field " (pr-str k) " " problem)
                                  {:type :tools.agents.anthropic.error/invalid-argument :status nil :body nil})))]
    (reduce (fn [acc [k v]]
              (let [wire-key (resource-field-key k)]
                (when (and (or (keyword? k) (symbol? k)) (namespace k))
                  (refuse! k "has a namespace"))
                (when (contains? acc wire-key)
                  (refuse! wire-key "is given twice, in different spellings"))
                (assoc acc wire-key v)))
            {} m)))

(def ^:private opaque-fields
  "User metadata and JSON Schema are opaque payloads, including their property
   names and keyword keys."
  #{"metadata" "input_schema" "output_schema" :metadata :input-schema :output-schema})

(defn- convert-fields
  "value with (convert m) in place of every map m in it, at any depth, but not
   below an opaque field."
  [convert value]
  (nested/walk (fn [[field v]]
                 (cond
                   (contains? opaque-fields field) [nil (constantly v)]
                   (map? v)        (let [m (convert v)]
                                     [(seq m) #(with-meta (zipmap (keys m) %) (meta m))])
                   (sequential? v) [(map #(vector nil %) v) identity]
                   :else           [nil (constantly v)]))
               [nil value]))

(defn- resource-body [value] (convert-fields wire-keyed value))

(defn- response-field
  "The keyword for wire key k; k itself when the keyword would not turn back
   into it in a request."
  [k]
  (if (and (string? k) (seq k) (not (re-find #"[-/]" k)))
    (keyword (str/replace k "_" "-"))
    k))

(defn- resource-response [value]
  (convert-fields #(with-meta (into {} (map (fn [[k v]] [(response-field k) v])) %) (meta %)) value))

(defn- merge-query [& maps]
  ;; Keyword and string spellings address the same wire parameter. Normalize
  ;; before merging so an extra query override cannot send two page cursors.
  (apply merge (map wire-keyed maps)))

(defn- send-resource-request! [client fn-name request opts]
  (let [response (send-request! client fn-name
                               (merge (select-keys opts [:as :timeout-ms :connect-timeout-ms])
                                      (cond-> request
                                        (contains? request :body) (update :body resource-body))
                                      {:query (merge-query (:query request) (:query opts))
                                       :headers (merge (when-some [ws (:workspace-id opts)]
                                                         {"anthropic-workspace-id" ws})
                                                       (:headers opts))}))]
    (if (#{:response :stream} (:as opts)) response (resource-response response))))

(defn vaults-create
  "POST /v1/vaults. request: required display_name (1–255 chars), optional
   metadata. Returns a vault (id vlt_..., type vault, timestamps, metadata).
   Vault and credential body/query fields accept kebab-case keywords (e.g.
   :display-name -> display_name); string keys and metadata stay literal.
   JSON response fields use kebab-case keywords, including nested auth and
   list page envelopes. Metadata keys remain literal; request-id still works.
   All vault and credential calls accept final opts: :workspace-id (header),
   :headers (extra lower-case headers), :query (extra query parameters),
   :timeout-ms, :connect-timeout-ms, :as (:json, :response or :stream, as in
   anthropic/request!). Extra headers/query override generated ones.
   List-all helpers always decode JSON and advance their own page cursor."
  ([client request] (vaults-create client request nil))
  ([client request opts]
   (send-resource-request! client "vaults-create" {:method :post :path "/v1/vaults" :body request} opts)))

(defn vaults-retrieve
  "GET /v1/vaults/{vault_id}. Returns the vault."
  ([client vault-id] (vaults-retrieve client vault-id nil))
  ([client vault-id opts]
   (send-resource-request! client "vaults-retrieve"
                        {:method :get :path (vault-path "vaults-retrieve" vault-id)} opts)))

(defn vaults-update
  "POST /v1/vaults/{vault_id}. request: optional display_name and metadata.
   Metadata patches upsert strings, delete nil keys and preserve omitted
   keys. Returns the updated vault."
  ([client vault-id request] (vaults-update client vault-id request nil))
  ([client vault-id request opts]
   (send-resource-request! client "vaults-update"
                        {:method :post :path (vault-path "vaults-update" vault-id) :body request} opts)))

(defn vaults-list
  "GET /v1/vaults — one page, {:data [...] :next-page cursor-or-nil}.
   params: include_archived (default false), limit (default 20, max 100),
   page (a previous next_page). Wire keys are snake_case."
  ([client] (vaults-list client nil))
  ([client params] (vaults-list client params nil))
  ([client params opts]
   (send-resource-request! client "vaults-list" {:method :get :path "/v1/vaults" :query params} opts)))

(defn vaults-list-all
  "Lazy seq of every vault; follows next_page, retaining filters and opts.
   Stops at an absent/null cursor or an empty page."
  ([client] (vaults-list-all client nil))
  ([client params] (vaults-list-all client params nil))
  ([client params opts]
   (list-all #(vaults-list client % (dissoc opts :as :query))
                   (merge-query params (:query opts)))))

(defn vaults-delete
  "DELETE /v1/vaults/{vault_id}. Returns {:id ... :type vault_deleted}."
  ([client vault-id] (vaults-delete client vault-id nil))
  ([client vault-id opts]
   (send-resource-request! client "vaults-delete"
                        {:method :delete :path (vault-path "vaults-delete" vault-id)} opts)))

(defn vaults-archive
  "POST /v1/vaults/{vault_id}/archive, no body. Returns the vault."
  ([client vault-id] (vaults-archive client vault-id nil))
  ([client vault-id opts]
   (send-resource-request! client "vaults-archive"
                        {:method :post :path (str (vault-path "vaults-archive" vault-id) "/archive")} opts)))

(defn vaults-credentials-create
  "POST /v1/vaults/{vault_id}/credentials — `client.beta.vaults.credentials.create`.
   Required \"auth\" has type \"mcp_oauth\",
   \"static_bearer\" or \"environment_variable\"; optional \"display_name\"
   and \"metadata\". Returns the credential; secret fields are never returned
   by the API. Optional opts: {:workspace-id \"wrkspc_...\"}, sent as the
   anthropic-workspace-id header (overrides the client's profile workspace).
   The same opts apply to every vaults-credentials-* function. Kebab-case
   keyword fields are accepted as in vaults-create, including inside auth."
  ([client vault-id request] (vaults-credentials-create client vault-id request nil))
  ([client vault-id request opts]
   (send-resource-request! client "vaults-credentials-create"
                        {:method :post :path (vault-credentials-path "vaults-credentials-create" vault-id)
                         :body request} opts)))

(defn vaults-credentials-retrieve
  "GET /v1/vaults/{vault_id}/credentials/{credential_id}. Returns the
   credential with keyword keys, without its secret fields. Optional opts: :workspace-id."
  ([client vault-id credential-id] (vaults-credentials-retrieve client vault-id credential-id nil))
  ([client vault-id credential-id opts]
   (send-resource-request! client "vaults-credentials-retrieve"
                        {:method :get :path (vault-credentials-path "vaults-credentials-retrieve" vault-id credential-id)}
                        opts)))

(defn vaults-credentials-update
  "POST /v1/vaults/{vault_id}/credentials/{credential_id}. request may
   contain \"auth\" (its type cannot change), \"display_name\", \"metadata\".
   Omitted fields are preserved; metadata patches per key (nil deletes a
   key). Returns the credential. Optional opts: :workspace-id."
  ([client vault-id credential-id request] (vaults-credentials-update client vault-id credential-id request nil))
  ([client vault-id credential-id request opts]
   (send-resource-request! client "vaults-credentials-update"
                        {:method :post :path (vault-credentials-path "vaults-credentials-update" vault-id credential-id)
                         :body request} opts)))

(defn vaults-credentials-list
  "GET /v1/vaults/{vault_id}/credentials — one page. params (optional):
   \"include_archived\", \"limit\" (default 20, max 100), \"page\" (a previous
   \"next_page\"). Returns {:data [...] :next-page cursor-or-nil}.
   Optional opts: :workspace-id."
  ([client vault-id] (vaults-credentials-list client vault-id nil))
  ([client vault-id params] (vaults-credentials-list client vault-id params nil))
  ([client vault-id params opts]
   (send-resource-request! client "vaults-credentials-list"
                        {:method :get :path (vault-credentials-path "vaults-credentials-list" vault-id)
                         :query params} opts)))

(defn vaults-credentials-list-all
  "Lazy seq of every credential in a vault (see `list-all`). params and
   opts (:workspace-id) carry over to every page."
  ([client vault-id] (vaults-credentials-list-all client vault-id nil))
  ([client vault-id params] (vaults-credentials-list-all client vault-id params nil))
  ([client vault-id params opts]
   (list-all #(vaults-credentials-list client vault-id % (dissoc opts :as :query))
                   (merge-query params (:query opts)))))

(defn vaults-credentials-delete
  "DELETE /v1/vaults/{vault_id}/credentials/{credential_id}. Returns
   {:id \"vcrd_...\" :type \"vault_credential_deleted\"}.
   Optional opts: :workspace-id."
  ([client vault-id credential-id] (vaults-credentials-delete client vault-id credential-id nil))
  ([client vault-id credential-id opts]
   (send-resource-request! client "vaults-credentials-delete"
                        {:method :delete :path (vault-credentials-path "vaults-credentials-delete" vault-id credential-id)}
                        opts)))

(defn vaults-credentials-archive
  "POST /v1/vaults/{vault_id}/credentials/{credential_id}/archive.
   Returns the archived credential. Optional opts: :workspace-id."
  ([client vault-id credential-id] (vaults-credentials-archive client vault-id credential-id nil))
  ([client vault-id credential-id opts]
   (send-resource-request! client "vaults-credentials-archive"
                        {:method :post :path (str (vault-credentials-path "vaults-credentials-archive" vault-id credential-id)
                                                 "/archive")} opts)))

(defn vaults-credentials-mcp-oauth-validate
  "POST /v1/vaults/{vault_id}/credentials/{credential_id}/mcp_oauth_validate.
   Live-probes an MCP OAuth credential against its configured MCP server.
   Returns the validation map (type vault_credential_validation, status,
   credential_id, vault_id, has_refresh_token, mcp_probe, refresh,
   validated_at). Optional opts: :workspace-id."
  ([client vault-id credential-id] (vaults-credentials-mcp-oauth-validate client vault-id credential-id nil))
  ([client vault-id credential-id opts]
   (send-resource-request! client "vaults-credentials-mcp-oauth-validate"
                        {:method :post :path (str (vault-credentials-path "vaults-credentials-mcp-oauth-validate" vault-id credential-id)
                                                 "/mcp_oauth_validate")} opts)))

;; ---------------------------------------------------------------------------
;; Agents
;; Source: agent-setup.md; api/beta/agents/{create,retrieve,update,list,archive}.md,
;; api/beta/agents/versions/list.md.
;; ---------------------------------------------------------------------------

(defn agents-create
  "POST /v1/agents — `client.beta.agents.create(**params)`. `request`
   accepts wire field names or kebab-case keyword fields: \"name\" and
   \"model\" (a model id string,
   or {\"id\" ... \"effort\" ... \"speed\" ... \"inference_geo\" ...}) are
   required; \"system\", \"description\", \"tools\" (e.g.
   {\"type\" \"agent_toolset_20260401\"}, {\"type\" \"custom\" \"name\" ...
   \"input_schema\" ...}, {\"type\" \"mcp_toolset\" ...}), \"mcp_servers\",
   \"skills\", \"multiagent\", \"metadata\" are optional.

   Returns the agent: the configuration with \"id\", \"type\" \"agent\",
   \"version\" (starts at 1), \"created_at\", \"updated_at\", \"archived_at\"
   and server defaults filled in. Agent responses use kebab-case keyword
   fields. Metadata and tool input/output schemas retain literal keys."
  [client request]
  (send-resource-request! client "agents-create" {:method :post :path "/v1/agents" :body request} nil))

(defn agents-retrieve
  "GET /v1/agents/{agent_id} — `client.beta.agents.retrieve(agent_id)`.
   params (optional): {\"version\" n} for a specific version."
  ([client agent-id] (agents-retrieve client agent-id nil))
  ([client agent-id params]
   (send-resource-request! client "agents-retrieve"
                  {:method :get :path (str "/v1/agents/" (id-segment "agents-retrieve" "agent" agent-id))
                   :query params} nil)))

(defn agents-update
  "POST /v1/agents/{agent_id} — `client.beta.agents.update(agent_id, **params)`.
   Per agent-setup's update semantics: omitted fields are kept; scalars
   (\"model\", \"system\", \"name\", \"description\") and arrays (\"tools\",
   \"mcp_servers\", \"skills\") are replaced; \"metadata\" merges per key
   (a nil value deletes the key). \"version\" is optional optimistic
   concurrency: a mismatch is HTTP 409, which request!'s policy (the SDK's)
   retries like any 409 before throwing :tools.agents.anthropic.error/api-status
   with :status 409. A change creates a new version;
   a no-op returns the current one. Archived agents reject updates."
  [client agent-id request]
  (send-resource-request! client "agents-update"
                 {:method :post :path (str "/v1/agents/" (id-segment "agents-update" "agent" agent-id))
                  :body request} nil))

(defn agents-list
  "GET /v1/agents — one page, `client.beta.agents.list(**params)`. params
   (optional): \"limit\", \"page\" (a previous \"next_page\"),
   \"include_archived\", \"created_at[gte]\", \"created_at[lte]\". Returns
   {:data [agent ...] :next-page cursor-or-nil}."
  ([client] (agents-list client nil))
  ([client params]
   (send-resource-request! client "agents-list" {:method :get :path "/v1/agents" :query params} nil)))

(defn agents-list-all
  "Lazy seq of every agent across pages (see `list-all`)."
  ([client] (agents-list-all client nil))
  ([client params] (list-all #(agents-list client %) params)))

(defn agents-versions-list
  "GET /v1/agents/{agent_id}/versions — one page of the agent's version
   history, `client.beta.agents.versions.list(agent_id)`. params: \"limit\",
   \"page\". Returns {:data [agent ...] :next-page ...}."
  ([client agent-id] (agents-versions-list client agent-id nil))
  ([client agent-id params]
   (send-resource-request! client "agents-versions-list"
                  {:method :get
                   :path   (str "/v1/agents/" (id-segment "agents-versions-list" "agent" agent-id) "/versions")
                   :query  params} nil)))

(defn agents-versions-list-all
  "Lazy seq of every version of the agent across pages (see `list-all`)."
  ([client agent-id] (agents-versions-list-all client agent-id nil))
  ([client agent-id params] (list-all #(agents-versions-list client agent-id %) params)))

(defn agents-archive
  "POST /v1/agents/{agent_id}/archive — `client.beta.agents.archive(agent_id)`.
   Makes the agent read-only; cannot be undone. Running sessions continue,
   new sessions cannot reference it. Returns the agent with \"archived_at\"
   set."
  [client agent-id]
  (send-resource-request! client "agents-archive"
                 {:method :post :path (str "/v1/agents/" (id-segment "agents-archive" "agent" agent-id) "/archive")} nil))

;; ---------------------------------------------------------------------------
;; Environments
;; Source: environments.md; api/beta/environments/{create,retrieve,update,list,delete,archive}.md.
;; ---------------------------------------------------------------------------

(defn environments-create
  "POST /v1/environments — `client.beta.environments.create(**params)`.
   `request` is passed through verbatim, e.g.
     {\"name\" \"py\" \"config\" {\"type\" \"cloud\" \"networking\" {\"type\" \"unrestricted\"}}}
   Returns the environment (\"id\" is what `sessions-create` takes as
   \"environment_id\")."
  [client request]
  (send-request! client "environments-create" {:method :post :path "/v1/environments" :body request}))

(defn environments-retrieve
  "GET /v1/environments/{environment_id}."
  [client environment-id]
  (send-request! client "environments-retrieve"
                 {:method :get
                  :path   (str "/v1/environments/" (id-segment "environments-retrieve" "environment" environment-id))}))

(defn environments-update
  "POST /v1/environments/{environment_id} — fields in `request` replace the
   stored ones (see the reference's update page). Returns the environment."
  [client environment-id request]
  (send-request! client "environments-update"
                 {:method :post
                  :path   (str "/v1/environments/" (id-segment "environments-update" "environment" environment-id))
                  :body   request}))

(defn environments-list
  "GET /v1/environments — one page. params: \"limit\", \"page\",
   \"include_archived\". Returns {\"data\" [...] \"next_page\" ...}."
  ([client] (environments-list client nil))
  ([client params]
   (send-request! client "environments-list" {:method :get :path "/v1/environments" :query params})))

(defn environments-list-all
  "Lazy seq of every environment across pages (see `list-all`)."
  ([client] (environments-list-all client nil))
  ([client params] (list-all #(environments-list client %) params)))

(defn environments-delete
  "DELETE /v1/environments/{environment_id}. Returns
   {\"type\" \"environment_deleted\" \"id\" ...}."
  [client environment-id]
  (send-request! client "environments-delete"
                 {:method :delete
                  :path   (str "/v1/environments/" (id-segment "environments-delete" "environment" environment-id))}))

(defn environments-archive
  "POST /v1/environments/{environment_id}/archive. Returns the environment
   with \"archived_at\" set."
  [client environment-id]
  (send-request! client "environments-archive"
                 {:method :post
                  :path   (str "/v1/environments/" (id-segment "environments-archive" "environment" environment-id)
                               "/archive")}))

;; ---------------------------------------------------------------------------
;; Sessions
;; Source: sessions.md, session-operations.md;
;; api/beta/sessions/{create,retrieve,update,list,archive,delete}.md.
;; ---------------------------------------------------------------------------

(defn- session-path [fn-name session-id]
  (str "/v1/sessions/" (id-segment fn-name "session" session-id)))

(defn sessions-create
  "POST /v1/sessions — `client.beta.sessions.create(**params)`. `request`
   accepts wire field names or kebab-case keyword fields (e.g.
   :environment-id and :vault-ids):

     \"agent\"           required: an agent id string (latest version),
                        {\"type\" \"agent\" \"id\" ... \"version\" n} (pinned), or
                        {\"type\" \"agent_with_overrides\" \"id\" ... \"model\" ...
                        \"system\" ... \"tools\" ...} (per-session overrides)
     \"environment_id\"  required
     \"initial_events\"  optional, up to 50 `user.message` /
                        `user.define_outcome` events; a non-empty list starts
                        the session \"running\" in the same call
     \"budget\"          optional {\"type\" \"limit\" \"max_list_cost\"
                        {\"amount\" \"125\" \"currency\" \"USD\"}} (cents, as a
                        string); only at creation
     \"vault_ids\"       optional, MCP credentials

   Without \"initial_events\" the session starts \"idle\" and does nothing
   until an event is sent. Open `sessions-events-stream` BEFORE sending work:
   a stream delivers only events emitted after it opens.

   Session resource responses use kebab-case keyword fields, including nested
   agent configuration. Metadata and tool input/output schemas keep literal
   keys. Session event methods retain their wire-keyed maps."
  [client request]
  (send-resource-request! client "sessions-create" {:method :post :path "/v1/sessions" :body request} nil))

(defn sessions-retrieve
  "GET /v1/sessions/{session_id}. The session's \"status\" is \"idle\",
   \"running\", \"rescheduling\" or \"terminated\". \"idle\" says the agent
   is waiting, not that the work succeeded: why it stopped is on the latest
   `session.status_idle` event (`sessions-events-list`, `await-idle`)."
  [client session-id]
  (send-resource-request! client "sessions-retrieve" {:method :get :path (session-path "sessions-retrieve" session-id)} nil))

(defn sessions-update
  "POST /v1/sessions/{session_id} — e.g. {\"agent\" {\"tools\" [...]
   \"mcp_servers\" [...]}} (full replacement; the session must be idle), or
   {\"budget\" {...}} / {\"budget\" nil} (replace or remove the cap, which
   resumes work paused at `budget_reached`). Returns the session."
  [client session-id request]
  (send-resource-request! client "sessions-update"
                 {:method :post :path (session-path "sessions-update" session-id) :body request} nil))

(defn sessions-list
  "GET /v1/sessions — one page, newest first by default. params:
   \"agent_id\", \"agent_version\", \"statuses\" (vector, sent as
   statuses[]), \"include_archived\", \"order\", \"limit\", \"page\",
   \"created_at[gt|gte|lt|lte]\", \"deployment_id\", \"memory_store_id\".
   Accepts kebab-case keyword query fields too. Returns
   {:data [...] :next-page ...}."
  ([client] (sessions-list client nil))
  ([client params]
   (send-resource-request! client "sessions-list" {:method :get :path "/v1/sessions" :query params} nil)))

(defn sessions-list-all
  "Lazy seq of every session across pages (see `list-all`)."
  ([client] (sessions-list-all client nil))
  ([client params] (list-all #(sessions-list client %) params)))

(defn sessions-archive
  "POST /v1/sessions/{session_id}/archive — keeps the history, refuses new
   events. A running session cannot be archived: `interrupt` it and wait for
   idle first. Returns the session."
  [client session-id]
  (send-resource-request! client "sessions-archive"
                 {:method :post :path (str (session-path "sessions-archive" session-id) "/archive")} nil))

(defn sessions-delete
  "DELETE /v1/sessions/{session_id} — removes the record, its events and its
   sandbox. A running session cannot be deleted: `interrupt` it and wait for
   idle first. Returns {:type \"session_deleted\" :id ...}."
  [client session-id]
  (send-resource-request! client "sessions-delete" {:method :delete :path (session-path "sessions-delete" session-id)} nil))

;; ---------------------------------------------------------------------------
;; Session events: send and list
;; Source: events-and-streaming.md; api/beta/sessions/events/{send,list}.md.
;; The guide's curl examples add ?beta=true to the events endpoints (the
;; reference's do not); this sends it, as the guide does.
;; ---------------------------------------------------------------------------

(defn- events-path [fn-name session-id]
  (str (session-path fn-name session-id) "/events"))

(defn sessions-events-send
  "POST /v1/sessions/{session_id}/events — `client.beta.sessions.events.send`.
   `request` is {\"events\" [...]}: `user.message`, `user.interrupt`,
   `user.custom_tool_result`, `user.tool_confirmation`, `user.define_outcome`,
   `system.message`. The helpers below build the common shapes. Returns as
   soon as the events are queued: {\"data\" [event ...]}, each event with its
   server \"id\" and a \"processed_at\" that is nil while it waits behind
   earlier ones."
  [client session-id request]
  (send-request! client "sessions-events-send"
                 {:method :post :path (events-path "sessions-events-send" session-id)
                  :query {"beta" "true"} :body request}))

(defn sessions-events-list
  "GET /v1/sessions/{session_id}/events — one page of the session's
   persisted event history, oldest first by default. params: \"types\" (a
   vector, sent as types[]=...), \"order\", \"limit\", \"page\",
   \"created_at[gt|gte|lt|lte]\". Returns {\"data\" [event ...] \"next_page\" ...}."
  ([client session-id] (sessions-events-list client session-id nil))
  ([client session-id params]
   (send-request! client "sessions-events-list"
                  {:method :get :path (events-path "sessions-events-list" session-id)
                   :query (assoc (or params {}) "beta" "true")})))

(defn sessions-events-list-all
  "Lazy seq of the session's whole event history across pages (see
   `list-all`)."
  ([client session-id] (sessions-events-list-all client session-id nil))
  ([client session-id params] (list-all #(sessions-events-list client session-id %) params)))

(defn- text-content [content]
  (if (string? content) [{"type" "text" "text" content}] content))

(defn send-message
  "Send `text` (a string, or a vector of content blocks) as a `user.message`
   event. On an idle session it starts a turn; on a running one it is
   queued. Open the stream before sending if you will `await-idle`."
  [client session-id text]
  (sessions-events-send client session-id
                        {"events" [{"type" "user.message" "content" (text-content text)}]}))

(defn interrupt
  "Send a `user.interrupt` event, optionally followed by a redirecting
   `user.message` `text` in the same request (the guide's pattern). The call
   returns once queued; the interrupt applies later (\"can take longer to
   apply while tool calls are running\"), then the turn ends with a
   `session.status_idle` whose stop_reason is `end_turn`, the same as a turn
   that finished on its own. The session and its history are kept."
  ([client session-id] (interrupt client session-id nil))
  ([client session-id text]
   (sessions-events-send client session-id
                         {"events" (cond-> [{"type" "user.interrupt"}]
                                     (some? text) (conj {"type" "user.message" "content" (text-content text)}))})))

(defn send-custom-tool-result
  "Answer an `agent.custom_tool_use` event with a `user.custom_tool_result`.
   opts:
     :custom-tool-use-id  the custom tool use event's \"id\" (also listed in
                          a requires_action idle's stop_reason.event_ids)
     :content             a string (sent as one text block) or a vector of
                          content blocks; optional
     :is-error            true when the tool failed; optional
   May be sent as soon as the tool use event arrives; a second result for
   the same call is accepted and ignored."
  [client session-id {:keys [custom-tool-use-id content is-error]}]
  (sessions-events-send client session-id
                        {"events" [(cond-> {"type" "user.custom_tool_result"
                                            "custom_tool_use_id" custom-tool-use-id}
                                     (some? content)  (assoc "content" (text-content content))
                                     (some? is-error) (assoc "is_error" (boolean is-error)))]}))

(defn confirm-tool
  "Answer a tool call waiting on a permission policy (an `agent.tool_use` or
   `agent.mcp_tool_use` event) with a `user.tool_confirmation`. opts:
     :tool-use-id   the tool use event's \"id\"
     :result        \"allow\" (default) or \"deny\" (keywords accepted)
     :deny-message  optional explanation, only with \"deny\""
  [client session-id {:keys [tool-use-id result deny-message] :or {result "allow"}}]
  (sessions-events-send client session-id
                        {"events" [(cond-> {"type" "user.tool_confirmation"
                                            "tool_use_id" tool-use-id
                                            "result" (name result)}
                                     (some? deny-message) (assoc "deny_message" deny-message))]}))

;; ---------------------------------------------------------------------------
;; Session event stream
;; Source: events-and-streaming.md (curl -N ".../events/stream?beta=true"
;; -H "accept: text/event-stream"; "Reconnect without missing events");
;; api/beta/sessions/events/stream.md (event union, event_deltas param);
;; reference.md#event-types.
;; The SSE frame layout is not shown on any page: the reference shows only
;; the decoded event JSON. This reads each frame's data as one event and
;; dispatches on its "type"; an `event:` line is kept as metadata, a blank
;; data line (keep-alive) is dropped, and an `error` frame or a data "type"
;; "error" (the Messages API's in-stream error shape, ASSUMED here, not
;; documented for this endpoint) throws as messages-stream does.
;; ---------------------------------------------------------------------------

(defn- decode-event
  "One SSE frame -> the decoded event map, nil for a keep-alive, or a throw
   for an error frame."
  [codec label {:keys [event data id]}]
  (when-not (str/blank? data)
    (let [ev (if (= "error" event)
               (try ((:read codec) data) (catch Exception _ nil))
               ((:read codec) data))
          ev (if (and (map? ev) (not (contains? ev "type")) (string? event) (not= "message" event))
                 (assoc ev "type" event)
                 ev)]
      (when (or (= "error" event) (and (map? ev) (= "error" (get ev "type"))))
        (throw (a/stream-error label ev data nil)))
      (if (map? ev)
        (with-meta ev {:tools.agents.sse/event event :tools.agents.sse/id id})
        ev))))

(defn sessions-events-stream
  "GET /v1/sessions/{session_id}/events/stream?beta=true — the session's live
   events, `client.beta.sessions.events.stream(session_id)`. Sends
   `accept: text/event-stream`. params (optional) are extra query
   parameters, e.g. {\"event_deltas\" [\"agent.message\"]} to also receive
   the stream-only `event_start`/`event_delta` previews.

   A stream delivers only events emitted AFTER it opens: open it before
   sending work (`send-message`), and use `resume-stream` to reconnect.

   The request is sent NOW through tools.agents.anthropic/request! (retries
   before the first byte; a final non-2xx throws the usual
   :tools.agents.anthropic.error/* ex-info). Returns a SINGLE-USE reducible
   (tools.agents.stream) of decoded events, string keys, dispatch on
   \"type\" (`user.*`, `agent.*`, `session.*`, `span.*`, `workflow_run.*`,
   `system.message`; unknown types pass through), with the SSE frame's
   name and id as metadata :tools.agents.sse/event / :tools.agents.sse/id.

   The reduce closes the connection on completion, early termination and
   exceptions; a stream never reduced must be released with
   `tools.agents.stream/close!`, also the cross-thread cancel. A second
   reduce throws :tools.agents.stream/consumed. A mid-stream connection
   failure throws :tools.agents.anthropic.error/api-connection; it is never
   retried. An `error` frame throws typed from its error.type (see
   tools.agents.anthropic/stream-error). A body that just ends reduces like
   a complete one: `(tools.agents.stream/outcome s)` is :eof, and
   `await-idle` turns that into :tools.agents.anthropic/stream-truncated.

     (let [s (sessions-events-stream client sid)]        ; subscribe first,
       (send-message client sid \"Summarize the repo\")  ; then send work
       (await-idle s {:on-event #(when (= \"agent.message\" (get % \"type\")) (prn %))}))"
  ([client session-id] (sessions-events-stream client session-id nil))
  ([client session-id params]
   (let [fn-name "sessions-events-stream"
         label   (caller fn-name)
         codec   (a/client-codec client label)]
     (stream/open-event-stream
      {:request       {:method  :get
                       :path    (str (events-path fn-name session-id) "/stream")
                       :query   (assoc (or params {}) "beta" "true")
                       :headers {"accept" "text/event-stream"}}
       :send!         (fn [r] (send-request! client fn-name r))
       :on-read-error (fn [e]
                        (ex-info (str label ": connection failed mid-stream: " e)
                                 {:type :tools.agents.anthropic.error/api-connection :status nil :body nil}
                                 e))
       :xform         (comp (map #(decode-event codec label %)) (remove nil?))}))))

;; ---------------------------------------------------------------------------
;; await-idle
;; ---------------------------------------------------------------------------

(def ^:private default-stop-reasons #{"end_turn" "requires_action"})

(defn stop-reason
  "The \"type\" of a `session.status_idle` event's stop_reason, or nil."
  [event]
  (get-in event ["stop_reason" "type"]))

(defn blocking-event-ids
  "The ids a `requires_action` idle event is blocked on
   (stop_reason.event_ids), [] for any other event. Answer each with
   `send-custom-tool-result` (an `agent.custom_tool_use`) or `confirm-tool`
   (an `agent.tool_use` / `agent.mcp_tool_use`)."
  [event]
  (vec (when (= "requires_action" (stop-reason event))
         (get-in event ["stop_reason" "event_ids"]))))

(defn- idle-failure
  "The ex-info `await-idle` throws for `event`, given the error object of
   the last session.error seen (or nil); nil when the event does not fail
   the wait."
  [event last-error]
  (let [t     (get event "type")
        label (caller "await-idle")
        fail  (fn [kw msg extra]
                (ex-info (str label ": " msg)
                         (merge {:type kw :status nil :body nil :event event} extra)))
        err   (get event "error")]
    (cond
      (not (map? event)) nil

      (and (= "session.error" t) (= "terminal" (get-in err ["retry_status" "type"])))
      (fail :tools.agents.anthropic/session-error
            (str t (some->> (get err "type") nested/text (str " ")) (some->> (get err "message") nested/text (str ": ")))
            {:error err})

      (contains? #{"session.status_terminated" "session.deleted"} t)
      (fail :tools.agents.anthropic/session-terminated
            (str t (some->> (get last-error "message") nested/text (str " after: ")))
            {:error last-error})

      (= "session.status_idle" t)
      (case (stop-reason event)
        "retries_exhausted"
        (fail :tools.agents.anthropic/turn-failed
              (str "the turn ended retries_exhausted" (some->> (get last-error "message") nested/text (str ": ")))
              {:stop-reason "retries_exhausted" :error last-error})

        "budget_reached"
        (fail :tools.agents.anthropic/budget-reached
              "the session reached its budget; raise or remove it with sessions-update to resume"
              {:stop-reason "budget_reached"})

        "refusal"
        (fail :tools.agents.anthropic/turn-refused
              (str "the turn ended with a refusal"
                   (some->> (get-in event ["stop_details" "category"]) nested/text (str " ")))
              {:stop-reason "refusal" :stop-details (get event "stop_details")})

        nil))))

(defn- await-idle-after
  "`await-idle`, when error, the error object of a session.error or nil, was
   the last one of this turn before events."
  [error events {:keys [on-event stop-reasons] :or {stop-reasons default-stop-reasons}}]
  (let [last-error (volatile! error)
        result     (reduce (fn [_ event]
                             (when on-event (on-event event))
                             (when-let [e (idle-failure event @last-error)] (throw e))
                             (when (and (map? event) (= "session.error" (get event "type")))
                               (vreset! last-error (get event "error")))
                             (when (and (map? event) (= "session.status_idle" (get event "type"))
                                        (let [sr (stop-reason event)]
                                          (or (contains? stop-reasons sr)
                                              (not (contains? default-stop-reasons sr)))))
                               (reduced event)))
                           nil events)]
    (or result
        (let [outcome (when (satisfies? stream/EventStream events) (stream/outcome events))]
          (throw (ex-info (str (caller "await-idle") ": events ended before the session went idle (outcome "
                               (pr-str outcome) "); reconnect with resume-stream")
                          {:type :tools.agents.anthropic/stream-truncated :status nil :body nil
                           :outcome outcome}))))))

(defn await-idle
  "Reduce `events` (a `sessions-events-stream` / `resume-stream` reducible,
   or any collection of decoded events) to the session's next
   `session.status_idle` and return that event. Stops reading there, which
   closes a stream. `session.thread_status_idle` (one thread of a
   multiagent session) never ends the wait.

   Idle is not success. Each stop_reason:

     end_turn          returned. The turn finished, or an `interrupt` ended
                       it: the docs give both the same stop_reason; a
                       `user.interrupt` event precedes an interrupted one.
     requires_action   returned. `blocking-event-ids` lists the tool calls
                       to answer (`send-custom-tool-result`,
                       `confirm-tool`). This call has closed its stream,
                       so open the next one BEFORE answering (the session
                       resumes on the last answer and may finish before a
                       later stream connects), then await on it; or answer
                       and reconnect with `resume-stream`. Answering only
                       some re-emits an idle with the rest.
     retries_exhausted throws :tools.agents.anthropic/turn-failed
                       (:error = the last `session.error`'s error, or nil)
     budget_reached    throws :tools.agents.anthropic/budget-reached; no
                       event resumes it, only `sessions-update` of \"budget\"
     refusal           throws :tools.agents.anthropic/turn-refused
                       (:stop-details = the event's stop_details)
     anything else     returned as is (a stop reason added later)

   and, before any idle:

     session.error with retry_status \"terminal\"
                       throws :tools.agents.anthropic/session-error (:error)
     session.status_terminated, session.deleted
                       throws :tools.agents.anthropic/session-terminated
                       (:error = the last session.error's error, or nil)
     end of events     throws :tools.agents.anthropic/stream-truncated
                       (:outcome = the stream's outcome — :eof, :cancelled —
                       or nil for a collection)

   Every throw carries :status nil :body nil and, except stream-truncated,
   :event; the idle throws add :stop-reason. A `session.error` whose
   retry_status is \"retrying\" (the server retries) or \"exhausted\" (an
   idle with retries_exhausted follows) does not end the wait. HTTP and
   stream errors from the stream itself propagate unchanged.

   opts:
     :on-event      (fn [event]) called for every event first, including
                    the one that ends or fails the wait. A custom tool
                    result may be sent from here as soon as its
                    `agent.custom_tool_use` arrives.
     :stop-reasons  the stop reasons that return, default #{\"end_turn\"
                    \"requires_action\"}. #{\"end_turn\"} keeps waiting past
                    requires_action, for a caller that answers every call
                    from :on-event (with a workflow run open, calls arrive
                    while the session stays running, so they must be
                    answered there).

   Subscribe before sending work: an idle emitted before the stream opened
   is never seen, and the wait ends as stream-truncated only when the server
   closes. Reconnecting to a session that is already idle: the idle is in
   the history, see `resume-stream` and `await-resumed`."
  ([events] (await-idle events nil))
  ([events opts] (await-idle-after nil events opts)))

;; ---------------------------------------------------------------------------
;; Cookbook printing helper
;; Source: claude-cookbooks @ bfe50e59dbb4f5546a0af9ca36ebb77e637c9ce1,
;; managed_agents/utilities.py (2026-10-27).
;; ---------------------------------------------------------------------------

;; Seams for tests, which run on a clock of their own.
(defn- nano-time [] (System/nanoTime))
(defn- pause! [ms] (Thread/sleep (long ms)))

(defn- retrieve-within
  "(sessions-retrieve client session-id), or nil when it has not answered
   within (left) ms: each attempt's timeout is cut to what is left. A retry
   whose pause would go past the end is not made, and the error it was for is
   thrown. When nothing is left from the start, one attempt is made with the
   client's own timeout."
  [client session-id left]
  (let [send!    (a/client-http client (caller "wait-for-idle-status"))
        sleep-fn a/*sleep-fn*
        limited? (pos? (left))
        cut?     (volatile! false) ; the limit, not the client, set the last attempt's timeout
        cut      (fn [timeout-ms]
                   (let [ms (max 1 (left))]
                     (if (vreset! cut? (and limited? (or (nil? timeout-ms) (<= ms timeout-ms)))) ms timeout-ms)))]
    (try
      (binding [a/*sleep-fn* (fn [seconds]
                               (when (>= (* 1000 seconds) (left)) (throw a/*retried-error*))
                               (sleep-fn seconds))]
        (sessions-retrieve (assoc client :http #(send! (update % :timeout-ms cut))) session-id))
      (catch clojure.lang.ExceptionInfo e
        (when-not (and @cut? (:timeout? (ex-data e)))
          (throw e))))))

(defn wait-for-idle-status
  "Poll sessions-retrieve every 250 ms until its status is idle, then return
   nil. max-wait-ms defaults to 5000; expiration also returns nil, as in the
   cookbook's wait_for_idle_status. The limit is measured on a monotonic
   clock and bounds the whole call: a poll's own timeout and its retries are
   cut to what is left (a token exchange keeps its own timeout). At least one
   poll is made; with a limit of 0 it is the only one and keeps the client's
   own timeout. HTTP errors propagate whatever the limit, also one whose retry
   the limit leaves no time for.

   The end_turn SSE event can precede the retrieve status becoming idle;
   this absorbs that race before an immediate sessions-archive."
  ([client session-id] (wait-for-idle-status client session-id 5000))
  ([client session-id max-wait-ms]
   (let [start (nano-time)
         left  #(- max-wait-ms (quot (- (nano-time) start) 1000000))]
     (loop []
       (when-not (= "idle" (:status (retrieve-within client session-id left)))
         (when (pos? (left)) (pause! (min 250 (left))))
         (when (pos? (left)) (recur)))))))

(defn stream-until-end-turn
  "Port of claude-cookbooks managed_agents/utilities.py's
   stream_until_end_turn(client, session_id). Opens the session stream,
   prints agent.message text blocks to *out* without adding newlines and
   agent.tool_use names as a newline followed by [name] and a newline.
   Flushes output as it arrives. Stops at session.status_idle/end_turn,
   closes the stream, then calls wait-for-idle-status before returning nil.

   session.status_terminated closes the stream and returns nil immediately,
   without polling. As in the cookbook, EOF also proceeds to the idle poll;
   other idle reasons (including requires_action) and session.error events
   do not end the loop. HTTP/SSE errors and output errors propagate, closing
   the stream. Use await-idle for typed turn failures or custom-tool handling.

   The stream sees only events emitted after it opens; invoke this while
   the session is running, as in the cookbook notebooks."
  [client session-id]
  (let [result (reduce
                (fn [_ event]
                  (case (get event "type")
                    "agent.message"
                    (do (doseq [block (get event "content")
                                :when (= "text" (get block "type"))]
                          (print (nested/text (get block "text"))))
                        (flush))
                    "agent.tool_use"
                    (do (println (str "\n[" (nested/text (get event "name")) "]")) (flush))
                    "session.status_idle"
                    (when (= "end_turn" (stop-reason event)) (reduced :end-turn))
                    "session.status_terminated" (reduced :terminated)
                    nil))
                nil (sessions-events-stream client session-id))]
    (when-not (= :terminated result)
      (wait-for-idle-status client session-id))))

;; ---------------------------------------------------------------------------
;; Reconnect: resume-stream
;; ---------------------------------------------------------------------------

(defn- status-event?
  "A session-level status change: `session.status_*` or `session.deleted`
   (thread-level `session.thread_status_*` excluded)."
  [ev]
  (and (map? ev)
       (let [t (nested/text (get ev "type"))]
         (or (str/starts-with? t "session.status_") (= t "session.deleted")))))

(defn current-idle
  "The last session status event in `events` (e.g. `resume-stream`'s
   :history) when it is a `session.status_idle`, else nil: the session is
   paused there and no new idle comes until something is sent. On a
   requires_action idle, `blocking-event-ids` are the calls still to answer
   (the docs: the latest idle's event_ids). A later `session.status_running`
   or `session.status_rescheduled` means work is in progress: nil. The idle
   is returned whatever its stop_reason; `await-resumed` applies
   `await-idle`'s table to it."
  [events]
  (let [last-st (last (filter status-event? events))]
    (when (= "session.status_idle" (get last-st "type")) last-st)))

;; Stream-only previews carry the id of the UPCOMING persisted event; they
;; must neither be dropped as seen nor mark that id as seen.
(def ^:private preview-types #{"event_start" "event_delta"})

(defn- dedupe-xf [seen]
  (fn [rf]
    (let [seen (volatile! seen)]
      (fn
        ([] (rf))
        ([acc] (rf acc))
        ([acc ev]
         (let [id (when (map? ev) (get ev "id"))]
           (cond
             (or (nil? id) (contains? preview-types (get ev "type"))) (rf acc ev)
             (contains? @seen id) acc
             :else (do (vswap! seen conj id) (rf acc ev)))))))))

(defn- deduped-stream
  "s (a tools.agents.stream reducible) behind dedupe-xf, still an
   EventStream (close!, outcome, response delegate to s)."
  [s seen]
  (let [xf (dedupe-xf seen)]
    (reify
      clojure.lang.IReduceInit
      (reduce [_ f init] (transduce xf (fn ([acc] acc) ([acc x] (f acc x))) init s))
      stream/EventStream
      (close! [_] (stream/close! s))
      (outcome [_] (stream/outcome s))
      (response [_] (stream/response s)))))

(defn- last-index
  "Index of the last element of v that is pred, or nil."
  [pred v]
  (loop [i (dec (count v))]
    (cond (neg? i) nil
          (pred (nth v i)) i
          :else (recur (dec i)))))

(defn- settled-event?
  "Idle, terminated or deleted: the session does nothing more by itself."
  [ev]
  (contains? #{"session.status_idle" "session.status_terminated" "session.deleted"}
             (when (map? ev) (get ev "type"))))

(def ^:private answer-types
  #{"user.custom_tool_result" "user.tool_result" "user.tool_confirmation"})

(defn- resumes?
  "ev is a user event that the session, paused at idle, takes up with a new
   turn. An interrupt starts none. After a requires_action only an answer to a
   call does: a message stays queued until the calls are answered."
  [idle ev]
  (let [t (when (map? ev) (get ev "type"))]
    (if (= "requires_action" (stop-reason idle))
      (contains? answer-types t)
      (and (string? t) (str/starts-with? t "user.") (not= t "user.interrupt")))))

(defn- queued?
  "The server had not come to ev when it was listed: its \"processed_at\" is
   there and null (events-and-streaming.md; without the field nothing is
   known)."
  [ev]
  (and (map? ev) (contains? ev "processed_at") (nil? (get ev "processed_at"))))

(defn resume-stream
  "Reconnect to a session without missing events — the docs' three steps:
   open a new stream, list the full event history to seed the seen ids,
   tail the stream skipping them. Returns

     {:history [event ...]   ; the whole persisted history, oldest first
      :stream  reducible}    ; the live stream minus events already in
                             ; :history, and minus repeats of an id

   :stream keeps `sessions-events-stream`'s contract (single use, close!,
   outcome) and feeds `await-idle`. Events without an id and the
   stream-only `event_start`/`event_delta` previews always pass.

   The stream is opened FIRST, so an event emitted while the history is
   listed is in one or the other, or in both and then delivered once. If
   listing the history throws, the stream is closed and the error rethrown.

   A session already paused or terminated shows that only in :history, so
   `await-idle` on :stream alone would wait for an idle that is not coming;
   `await-resumed` settles from the history first:

     (await-resumed (resume-stream client sid))

   opts: :params, extra query params for the stream (e.g. \"event_deltas\")."
  ([client session-id] (resume-stream client session-id nil))
  ([client session-id {:keys [params]}]
   (let [s       (sessions-events-stream client session-id params)
         history (try (vec (sessions-events-list-all client session-id))
                      (catch Throwable t (stream/close! s) (throw t)))
         seen    (into #{} (keep #(when (map? %) (get % "id"))) history)]
     {:history history
      :stream  (deduped-stream s seen)})))

(defn await-resumed
  "`await-idle` for a `resume-stream` result, settling from the history
   when the session is no longer working.

   Settled: the history's last session status event is a
   `session.status_idle`, `session.status_terminated` or `session.deleted`,
   and no user event that starts work (a message, a tool result, a
   confirmation; not an interrupt) follows an idle, or was sent before it and
   is still queued (its \"processed_at\" is null). At a requires_action only a
   tool result or a confirmation starts work: a message, sent before or after
   the idle, waits for the answers. The stream is closed and `await-idle`
   runs over that turn, the history from just after the previous idle or termination up to this one, so the event returns or
   throws exactly as it would have live (a retries_exhausted idle throws
   turn-failed with the last `session.error` of the turn as :error, also
   when the session was rescheduled in between; a termination throws
   session-terminated). That pass uses the default stop reasons: a paused
   requires_action is returned, its `blocking-event-ids` still to answer.

   Otherwise the turn is in progress and this is `(await-idle stream opts)`,
   where a `session.error` the history already has for this turn counts as if
   the stream had brought it: a terminal one throws session-error at once.
   :on-event is not called for the events of that part of the history.

     (await-resumed (resume-stream client sid) {:on-event prn})"
  ([resumed] (await-resumed resumed nil))
  ([{:keys [history stream]} opts]
   (let [history (vec history)
         end-i   (last-index settled-event? history)
         after   (subvec history (if end-i (inc end-i) 0))
         end     (when end-i (nth history end-i))
         settled (and end
                      (not-any? status-event? after)
                      (not (and (= "session.status_idle" (get end "type"))
                                (or (some #(resumes? end %) after)
                                    (some #(and (queued? %) (resumes? end %)) history)))))
         close!  #(when (satisfies? stream/EventStream stream) (stream/close! stream))]
     (if settled
       (let [previous (last-index settled-event? (subvec history 0 end-i))]
         (close!)
         (await-idle (subvec history (if previous (inc previous) 0) (inc end-i)) (select-keys opts [:on-event])))
       (let [error (reduce (fn [last-error ev]
                             (when-let [e (idle-failure ev last-error)]
                               (close!)
                               (throw e))
                             (if (and (map? ev) (= "session.error" (get ev "type")))
                               (get ev "error")
                               last-error))
                           nil after)]
         (await-idle-after error stream opts))))))
