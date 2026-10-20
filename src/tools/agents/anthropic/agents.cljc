(ns tools.agents.anthropic.agents
  "A pure-Clojure client for Claude Managed Agents (beta), Anthropic's hosted
   agent harness: agents, environments, sessions and the session event
   stream, named after anthropic-sdk-python's `client.beta.{agents,
   environments,sessions}` tree. See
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
     .../agents/versions/list.md.
   Every path below appears there as literal endpoint text (\"**POST**
   `/v1/agents`\") or in a curl example. Nothing has been exercised against
   the live API: no key with Managed Agents access was available.

   SCOPE:
     - Agents: create, retrieve, update, list, list versions, archive.
       (No delete: the reference has no agents delete page.)
     - Environments: create, retrieve, update, list, delete, archive.
     - Sessions: create, retrieve, update, list, archive, delete.
     - Session events: send, list (history).
     - Helpers over events send: `send-message`, `interrupt`,
       `send-custom-tool-result`, `confirm-tool`.

   PAGING: every list endpoint here returns {\"data\" [...] \"next_page\"
   cursor-or-null}; pass the cursor back as the \"page\" query parameter.
   `tools.agents.anthropic/list-all` does NOT apply (it follows
   has_more/last_id, which these endpoints never return); use this
   namespace's `list-all` and the `*-list-all` functions.

   Runs unmodified on JVM Clojure and Babashka."
  (:require [clojure.string :as str]
            [tools.agents.anthropic :as a]
            [tools.agents.http :as http]))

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
  "A caller-supplied id as one URL path segment. An empty or non-string id
   throws :tools.agents.anthropic.error/invalid-argument BEFORE any request
   (as tools.agents.anthropic.batches does): \"\" would otherwise turn a
   retrieve into a list and a delete into a DELETE on the collection."
  [fn-name what id]
  (when-not (and (string? id) (seq id))
    (throw (ex-info (str (caller fn-name) ": expected a non-empty " what " id, got: " (pr-str id))
                    {:type :tools.agents.anthropic.error/invalid-argument :status nil :body nil})))
  ;; URLEncoder is form encoding (space -> +); a path segment needs %20.
  (str/replace (http/url-encode id) "+" "%20"))

(defn- send-request!
  "tools.agents.anthropic/request! with the Managed Agents beta flag and
   error messages labelled \"tools.agents.anthropic.agents/<fn-name>: \".
   opts are request!'s (:method :path :query :body :as ...)."
  [client fn-name opts]
  (a/request! (with-beta client) (caller fn-name) opts))

(defn list-all
  "Lazy seq of every item across the pages `(list-page-fn params)` returns,
   fetching the next page only when the seq is realized that far. Follows
   \"next_page\" (sent back as \"page\"); a null cursor or an empty page ends
   the seq. Other params (\"limit\", filters) carry over to every page."
  [list-page-fn params]
  (lazy-seq
   (let [page (list-page-fn params)
         data (get page "data")
         cur  (get page "next_page")]
     (concat data
             (when (and (seq data) (string? cur) (seq cur))
               (list-all list-page-fn (assoc (dissoc (or params {}) :page) "page" cur)))))))

;; ---------------------------------------------------------------------------
;; Agents
;; Source: agent-setup.md; api/beta/agents/{create,retrieve,update,list,archive}.md,
;; api/beta/agents/versions/list.md.
;; ---------------------------------------------------------------------------

(defn agents-create
  "POST /v1/agents — `client.beta.agents.create(**params)`. `request` is
   passed through to JSON verbatim: \"name\" and \"model\" (a model id string,
   or {\"id\" ... \"effort\" ... \"speed\" ... \"inference_geo\" ...}) are
   required; \"system\", \"description\", \"tools\" (e.g.
   {\"type\" \"agent_toolset_20260401\"}, {\"type\" \"custom\" \"name\" ...
   \"input_schema\" ...}, {\"type\" \"mcp_toolset\" ...}), \"mcp_servers\",
   \"skills\", \"multiagent\", \"metadata\" are optional.

   Returns the agent: the configuration with \"id\", \"type\" \"agent\",
   \"version\" (starts at 1), \"created_at\", \"updated_at\", \"archived_at\"
   and server defaults filled in."
  [client request]
  (send-request! client "agents-create" {:method :post :path "/v1/agents" :body request}))

(defn agents-retrieve
  "GET /v1/agents/{agent_id} — `client.beta.agents.retrieve(agent_id)`.
   params (optional): {\"version\" n} for a specific version."
  ([client agent-id] (agents-retrieve client agent-id nil))
  ([client agent-id params]
   (send-request! client "agents-retrieve"
                  {:method :get :path (str "/v1/agents/" (id-segment "agents-retrieve" "agent" agent-id))
                   :query params})))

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
  (send-request! client "agents-update"
                 {:method :post :path (str "/v1/agents/" (id-segment "agents-update" "agent" agent-id))
                  :body request}))

(defn agents-list
  "GET /v1/agents — one page, `client.beta.agents.list(**params)`. params
   (optional): \"limit\", \"page\" (a previous \"next_page\"),
   \"include_archived\", \"created_at[gte]\", \"created_at[lte]\". Returns
   {\"data\" [agent ...] \"next_page\" cursor-or-nil}."
  ([client] (agents-list client nil))
  ([client params]
   (send-request! client "agents-list" {:method :get :path "/v1/agents" :query params})))

(defn agents-list-all
  "Lazy seq of every agent across pages (see `list-all`)."
  ([client] (agents-list-all client nil))
  ([client params] (list-all #(agents-list client %) params)))

(defn agents-versions-list
  "GET /v1/agents/{agent_id}/versions — one page of the agent's version
   history, `client.beta.agents.versions.list(agent_id)`. params: \"limit\",
   \"page\". Returns {\"data\" [agent ...] \"next_page\" ...}."
  ([client agent-id] (agents-versions-list client agent-id nil))
  ([client agent-id params]
   (send-request! client "agents-versions-list"
                  {:method :get
                   :path   (str "/v1/agents/" (id-segment "agents-versions-list" "agent" agent-id) "/versions")
                   :query  params})))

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
  (send-request! client "agents-archive"
                 {:method :post :path (str "/v1/agents/" (id-segment "agents-archive" "agent" agent-id) "/archive")}))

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
   is passed through verbatim:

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
   a stream delivers only events emitted after it opens."
  [client request]
  (send-request! client "sessions-create" {:method :post :path "/v1/sessions" :body request}))

(defn sessions-retrieve
  "GET /v1/sessions/{session_id}. The session's \"status\" is \"idle\",
   \"running\", \"rescheduling\" or \"terminated\". \"idle\" says the agent
   is waiting, not that the work succeeded: why it stopped is on the latest
   `session.status_idle` event (`sessions-events-list`, `await-idle`)."
  [client session-id]
  (send-request! client "sessions-retrieve" {:method :get :path (session-path "sessions-retrieve" session-id)}))

(defn sessions-update
  "POST /v1/sessions/{session_id} — e.g. {\"agent\" {\"tools\" [...]
   \"mcp_servers\" [...]}} (full replacement; the session must be idle), or
   {\"budget\" {...}} / {\"budget\" nil} (replace or remove the cap, which
   resumes work paused at `budget_reached`). Returns the session."
  [client session-id request]
  (send-request! client "sessions-update"
                 {:method :post :path (session-path "sessions-update" session-id) :body request}))

(defn sessions-list
  "GET /v1/sessions — one page, newest first by default. params:
   \"agent_id\", \"agent_version\", \"statuses\" (vector, sent as
   statuses[]), \"include_archived\", \"order\", \"limit\", \"page\",
   \"created_at[gt|gte|lt|lte]\", \"deployment_id\", \"memory_store_id\".
   Returns {\"data\" [...] \"next_page\" ...}."
  ([client] (sessions-list client nil))
  ([client params]
   (send-request! client "sessions-list" {:method :get :path "/v1/sessions" :query params})))

(defn sessions-list-all
  "Lazy seq of every session across pages (see `list-all`)."
  ([client] (sessions-list-all client nil))
  ([client params] (list-all #(sessions-list client %) params)))

(defn sessions-archive
  "POST /v1/sessions/{session_id}/archive — keeps the history, refuses new
   events. A running session cannot be archived: `interrupt` it and wait for
   idle first. Returns the session."
  [client session-id]
  (send-request! client "sessions-archive"
                 {:method :post :path (str (session-path "sessions-archive" session-id) "/archive")}))

(defn sessions-delete
  "DELETE /v1/sessions/{session_id} — removes the record, its events and its
   sandbox. A running session cannot be deleted: `interrupt` it and wait for
   idle first. Returns {\"type\" \"session_deleted\" \"id\" ...}."
  [client session-id]
  (send-request! client "sessions-delete" {:method :delete :path (session-path "sessions-delete" session-id)}))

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
