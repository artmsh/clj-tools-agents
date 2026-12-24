# tools.agents.anthropic.agents

A pure-Clojure client for [Claude Managed Agents](https://platform.claude.com/docs/en/managed-agents/overview)
(beta, header `managed-agents-2026-04-01`), Anthropic's hosted agent
harness: agents, environments, vaults, credentials, sessions and the session event stream,
named after anthropic-sdk-python's `client.beta.{agents,environments,vaults,sessions}`
tree.

**Sibling of [tools.agents.anthropic](anthropic.md), not a peer library.**
It takes the `AnthropicClient` that `tools.agents.anthropic/client` builds and
sends every request through `tools.agents.anthropic/request!`, so
credentials (`:api-key`, `:auth-token`, `:credential-source`), `:base-url`,
`:max-retries`, timeouts, the retry policy and the
`:tools.agents.anthropic.error/*` error typing are the Messages API's. The
one addition is the beta flag, which is appended to the client's own
`:betas`. `request!` joins `:betas` into the `anthropic-beta` header, so the
flag is comma-joined with the caller's flags and, on a Bearer client, with
`oauth-2025-04-20` rather than replacing either. Build one client and use it
with both namespaces.

It is the Anthropic counterpart of [tools.agents.openai.agents](openai-agents.md);
the helper names (`send-message`, `sessions-events-stream`, an `await-*`
over the stream) follow that namespace where the two APIs have the same
concept, and [divergences.md](divergences.md#hosted-agent-harnesses-openaiagents-vs-anthropicagents)
compares them row by row.

## Where this came from — a primary-source note

Managed Agents shipped after this repo's knowledge cutoff, so every path,
header and JSON shape here was read from Anthropic's raw Markdown pages,
fetched directly with `curl` on **2026-10-20**:

- Guides, `https://platform.claude.com/docs/en/managed-agents/<page>.md`:
  `overview`, `quickstart`, `agent-setup`, `environments`, `sessions`,
  `session-operations`, `events-and-streaming`, `tools`, `reference` (the
  event catalog, rate limits).
- API reference, `https://platform.claude.com/docs/en/api/beta/<resource>/<method>.md`:
  `agents/{create,retrieve,update,list,archive}`, `agents/versions/list`,
  `environments/{create,retrieve,update,list,delete,archive}`,
  `sessions/{create,retrieve,update,list,archive,delete}`,
  `sessions/events/{send,list,stream}`. `agents/delete.md` returns 404: there
  is no documented agent delete.

Every endpoint implemented is one that appears as literal endpoint text on a
reference page (`**POST** /v1/agents`) or in a guide's `curl` example;
nothing is inferred from an SDK method name. The guides' `curl` examples add
`?beta=true` to the three events endpoints and the reference's examples do
not; this client sends it on those three, as the guides do. Two behaviours
are inferred and marked as such in the code: the SSE frame layout of
`/events/stream` (no page shows a raw frame; the reference shows only the
decoded event JSON) and an in-stream error frame, which is assumed to follow
the Messages API's `event: error` / `{"type":"error","error":{...}}` shape.

Vault credential methods were added on **2026-10-26**, ported from
[anthropic-sdk-python's `resources/beta/vaults/credentials.py`](https://github.com/anthropics/anthropic-sdk-python/blob/main/src/anthropic/resources/beta/vaults/credentials.py)
and checked against the
[vault credentials API reference](https://platform.claude.com/docs/en/api/beta/vaults/credentials/create).
They use the same Managed Agents beta header, with no `beta=true` query
parameter. Vault credentials are covered by the local mock server on both
runtimes; they have not been exercised against the live API.

**Live read-only check, 2026-10-20**, through switch.yard's Managed Agents
door (art/switchyard#99; `x-switchyard-provider: anthropic`, Bearer, so the
request carried `anthropic-beta: oauth-2025-04-20,managed-agents-2026-04-01`),
JVM only, GETs only: `agents-list`, `environments-list`, `sessions-list`
returned 200 with the documented shapes. Ids are `agent_011…`, `env_01…`,
`sesn_011…`, matching the fixtures' prefixes (events are `sevt_…` per the
reference; not seen live). An agent carries `"type" "agent"`, `"version"`,
`"model"` as an object (`id`, `effort`, `speed`), `"tools"` with
`default_config.permission_policy`, plus `execution_identity`, which the
pages read do not mention; an environment `"type" "environment"`,
`"state" "active"`, `"scope"`, `"config"` (`cloud`, `packages`,
`networking`); a session `"type" "session"`, `"status" "idle"`, `"usage"`
(with `list_cost` as `{"amount" "0" "currency" "USD"}`), `"stats"`, the
resolved `"agent"` snapshot, `"environment_id"`, `"budget" nil`. The agents
and sessions pages had **no `next_page` key at all** (environments sent
`"next_page" nil`); `list-all` treats a missing key as the end, and the
tests cover both. Retrieve, versions and events list of those objects
returned 404 (`not-found`, correctly typed) because the router serves only
objects created through it.

**Live round trip, 2026-10-20**, same door, JVM, account `artm.ua`:
1. `agents-create` (`claude-haiku-5-5`, no tools), `environments-create`
   (`cloud`) and `sessions-create` returned `agent_01…`, `env_01…` and
   `sesn_01…`.
2. `sessions-events-stream` was opened first, then `send-message "Say
   hello."` was sent.
3. `await-idle` printed one `agent.message` (`"Hello!"`) and returned the
   idle event with `stop_reason` `{"type" "end_turn"}`.
4. `resume-stream` listed a history of nine events, one each of
   `user.message`, `session.status_running`, `session.thread_status_running`,
   `span.model_request_start`, `span.model_request_end`, `agent.message`,
   `session.usage`, `session.thread_status_idle` and `session.status_idle`.
   `await-resumed` settled from that history with `end_turn`, without
   waiting on the stream.
5. `sessions-archive`, `agents-archive` and `environments-archive` succeeded.

`requires_action`, `interrupt`, tool confirmation and the error stop reasons
are still covered by the mock server only. The pages on
budgets, webhooks, outcomes, memory stores, files, skills,
multiagent orchestration, workflow runs and event deltas were not read for
this pass beyond the fields the pages above cite.

## Endpoints

| Function | Method | Path | Source |
|---|---|---|---|
| `agents-create` | POST | `/v1/agents` | agent-setup, quickstart, tools; reference |
| `agents-retrieve` | GET | `/v1/agents/{agent_id}` (`?version=`) | reference |
| `agents-update` | POST | `/v1/agents/{agent_id}` | agent-setup; reference |
| `agents-list` / `-list-all` | GET | `/v1/agents` | reference |
| `agents-versions-list` / `-list-all` | GET | `/v1/agents/{agent_id}/versions` | agent-setup; reference |
| `agents-archive` | POST | `/v1/agents/{agent_id}/archive` | agent-setup; reference |
| `environments-create` | POST | `/v1/environments` | environments; reference |
| `environments-retrieve` | GET | `/v1/environments/{environment_id}` | environments; reference |
| `environments-update` | POST | `/v1/environments/{environment_id}` | reference |
| `environments-list` / `-list-all` | GET | `/v1/environments` | environments; reference |
| `environments-delete` | DELETE | `/v1/environments/{environment_id}` | environments; reference |
| `environments-archive` | POST | `/v1/environments/{environment_id}/archive` | environments; reference |
| `vaults-create` | POST | `/v1/vaults` | SDK vaults.py; [vaults](anthropic-vaults.md) |
| `vaults-retrieve` | GET | `/v1/vaults/{vault_id}` | SDK vaults.py; [vaults](anthropic-vaults.md) |
| `vaults-update` | POST | `/v1/vaults/{vault_id}` | SDK vaults.py; [vaults](anthropic-vaults.md) |
| `vaults-list` / `-list-all` | GET | `/v1/vaults` | SDK vaults.py; [vaults](anthropic-vaults.md) |
| `vaults-delete` | DELETE | `/v1/vaults/{vault_id}` | SDK vaults.py; [vaults](anthropic-vaults.md) |
| `vaults-archive` | POST | `/v1/vaults/{vault_id}/archive` | SDK vaults.py; [vaults](anthropic-vaults.md) |
| `vaults-credentials-create` | POST | `/v1/vaults/{vault_id}/credentials` | SDK; vault credentials reference |
| `vaults-credentials-retrieve` | GET | `/v1/vaults/{vault_id}/credentials/{credential_id}` | SDK; vault credentials reference |
| `vaults-credentials-update` | POST | `/v1/vaults/{vault_id}/credentials/{credential_id}` | SDK; vault credentials reference |
| `vaults-credentials-list` / `-list-all` | GET | `/v1/vaults/{vault_id}/credentials` | SDK; vault credentials reference |
| `vaults-credentials-delete` | DELETE | `/v1/vaults/{vault_id}/credentials/{credential_id}` | SDK; vault credentials reference |
| `vaults-credentials-archive` | POST | `/v1/vaults/{vault_id}/credentials/{credential_id}/archive` | SDK; vault credentials reference |
| `vaults-credentials-mcp-oauth-validate` | POST | `/v1/vaults/{vault_id}/credentials/{credential_id}/mcp_oauth_validate` | SDK; vault credentials reference |
| `sessions-create` | POST | `/v1/sessions` | sessions; reference |
| `sessions-retrieve` | GET | `/v1/sessions/{session_id}` | session-operations; reference |
| `sessions-update` | POST | `/v1/sessions/{session_id}` | session-operations; reference |
| `sessions-list` / `-list-all` | GET | `/v1/sessions` | session-operations; reference |
| `sessions-archive` | POST | `/v1/sessions/{session_id}/archive` | session-operations; reference |
| `sessions-delete` | DELETE | `/v1/sessions/{session_id}` | session-operations; reference |
| `sessions-events-send` | POST | `/v1/sessions/{session_id}/events?beta=true` | events-and-streaming, sessions; reference |
| `sessions-events-list` / `-list-all` | GET | `/v1/sessions/{session_id}/events?beta=true` | events-and-streaming; reference |
| `sessions-events-stream` | GET | `/v1/sessions/{session_id}/events/stream?beta=true` | events-and-streaming; reference |

Documented but not implemented: none of the endpoints on the pages read.
Agents have no delete (the reference page 404s; archive is the documented
end of an agent's life). Pages not read (scheduled deployments, memory
stores, files, skills, webhooks, session threads, workflow runs)
document further endpoints; they are out of scope until someone reads them.
Parent vault create/retrieve/update/list/delete/archive and `vaults-list-all`
are implemented too (#62); see [Vaults and credentials](anthropic-vaults.md)
for the complete SDK parity table, request options and session attachment.

The `agents-*`, `vaults-*` and session resource functions accept wire field
names or kebab-case keyword fields in bodies and list queries, and return kebab-case
keyword response fields. For example, `:mcp-servers` sends `"mcp_servers"`,
and the returned agent has `:mcp-servers`, `:created-at`, and `:id`.
Session create accepts `:environment-id`, `:vault-ids` and `:initial-events`;
session create/retrieve/update/list/archive/delete responses use keyword fields too.
Metadata contents and tool `input_schema`/`output_schema` contents keep
literal keys in both directions, preserving property names and required
field references. String request keys remain literal. Two spellings of one
field in a map, or a namespaced keyword, throw `invalid-argument`; a response
key that would not turn back into itself (`"a-b"`, `"x/y"`) stays a string. Environment and session
event methods (send, list and stream) retain snake_case wire keys.
See [Vaults and credentials](anthropic-vaults.md)
for vault examples. Ids are
URL-encoded into one path segment, and an id that is empty, `"."`, `".."` or no
string throws `:tools.agents.anthropic.error/invalid-argument` before any request, as
`tools.agents.anthropic.batches` does.

**Paging.** Lists return `{"data" [...] "next_page" cursor-or-null}` on the
wire; agent, vault and session resource lists expose
`{:data [...] :next-page cursor-or-null}`. For other resources the string-keyed
wire envelope is returned unchanged,
and the cursor goes back as the `page` query parameter.
`tools.agents.anthropic/list-all` does not apply, because it follows
`has_more`/`last_id`, which these endpoints never return; this namespace has
its own `list-all` (accepting either page envelope) and a `*-list-all` per
list, each a lazy seq that fetches
the next page only when realized that far and stops at a null cursor or an
empty page. Array query parameters (`types`, `statuses`, `event_deltas`) are
vectors and go out as `types[]=a&types[]=b`, the form the guide's `curl`
uses.

**Event helpers** over `sessions-events-send`, each one request:

| Helper | Event(s) sent |
|---|---|
| `send-message` | `user.message`; a string becomes one text block, a vector passes as content blocks |
| `interrupt` | `user.interrupt`, optionally followed by a redirecting `user.message` in the same request |
| `send-custom-tool-result` | `user.custom_tool_result` (`:custom-tool-use-id`, `:content`, `:is-error`) |
| `confirm-tool` | `user.tool_confirmation` (`:tool-use-id`, `:result` `"allow"`/`"deny"`, `:deny-message`) |

## Usage

```clojure
(require '[tools.agents.anthropic :as a]
         '[tools.agents.anthropic.agents :as ma])

(def client (a/client {}))   ; ANTHROPIC_API_KEY, as for messages-create

(def agent (ma/agents-create client {:name "Coding Assistant"
                                    :model "claude-opus-5-5"
                                    :system "You are a helpful coding agent."
                                    :tools [{:type "agent_toolset_20260401"}]}))
(def env (ma/environments-create client {"name" "py" "config" {"type" "cloud"}}))
(def sid (:id (ma/sessions-create client {:agent (:id agent)
                                        :environment-id (get env "id")})))

;; Subscribe first: a stream delivers only events emitted after it opens.
(let [s (ma/sessions-events-stream client sid)]
  (ma/send-message client sid "List the files in the working directory.")
  (ma/await-idle s {:on-event #(when (= "agent.message" (get % "type"))
                                 (run! (comp print (fn [b] (get b "text"))) (get % "content")))}))
```

A turn with custom tools pauses at `requires_action`. `await-idle` has
closed its stream by then, and the session resumes on the last answer and
may finish before a later stream connects, so open the next stream before
answering:

```clojure
(let [idle (ma/await-idle (ma/sessions-events-stream client sid))
      next (ma/sessions-events-stream client sid)]   ; subscribe first
  (doseq [id (ma/blocking-event-ids idle)]
    (ma/send-custom-tool-result client sid {:custom-tool-use-id id :content (run-tool id)}))
  (ma/await-idle next))
```

## Vault credentials

See [Vaults and credentials](anthropic-vaults.md) for parent vault operations
and the additional per-call transport options shared by both resources.

`vaults-credentials-*` functions take `client`, `vault-id`, then
`credential-id` where applicable, followed by the request or query map.
Create and update accept wire keys or kebab-case keyword fields in `auth`:
`static_bearer` stores a
token and MCP server URL, `mcp_oauth` stores an access token and optional
refresh configuration, and `environment_variable` stores a secret name,
value and networking configuration. The API omits secret values from
responses; the client returns kebab-case keyword fields, preserving metadata
keys and response header metadata.

```clojure
(def credential
  (ma/vaults-credentials-create client "vlt_..."
    {"display_name" "My MCP server"
     "auth" {"type" "static_bearer"
             "mcp_server_url" "https://mcp.example.com"
             "token" "my-api-token"}}))

(ma/vaults-credentials-update client "vlt_..." (:id credential)
  {"display_name" "Updated name" "metadata" {"team" "tools" "old-key" nil}})

(ma/vaults-credentials-list-all client "vlt_..."
  {"include_archived" false "limit" 100})
```

Update preserves omitted fields, merges metadata per key (`nil` deletes a
key), and cannot change the credential's auth type. `delete` returns
`{:id "vcrd_..." :type "vault_credential_deleted"}`; `archive` returns
the credential with `archived_at` set. For MCP OAuth credentials,
`vaults-credentials-mcp-oauth-validate` live-probes the configured MCP server
and returns a `vault_credential_validation` map, including `status`
(`valid`, `invalid`, `unknown`), `has_refresh_token`, `mcp_probe`, `refresh`
and `validated_at`.

Every credential function accepts a final optional `{:workspace-id
"wrkspc_..."}` options map, corresponding to the SDK's `workspace_id`.
It sends `anthropic-workspace-id`, overriding a profile workspace for that
call. List and list-all keep query parameters separate from these options;
pass `nil` for the query map when only selecting a workspace:

```clojure
(ma/vaults-credentials-retrieve client "vlt_..." "vcrd_..."
  {:workspace-id "wrkspc_..."})
(ma/vaults-credentials-list-all client "vlt_..." nil
  {:workspace-id "wrkspc_..."})
```

Client `:betas`, timeouts, `:http`, `:json`, authentication and retry policy
apply as usual. `list-all` preserves the query filters and workspace on
every page and follows `next_page` lazily.

## Streaming, await-idle and reconnect

`sessions-events-stream` opens through `request!` with `:as :stream` (added
to `tools.agents.anthropic/request!` for this namespace: a 2xx returns its
unread InputStream body; a non-2xx body is read and typed as usual), and
returns the same single-use reducible as every other `*-stream` in this
repo: retries and HTTP errors happen inside the call, nothing is retried
once reading starts, the reduce closes the connection, a stream never
reduced must be `tools.agents.stream/close!`d, a second reduce throws
`:tools.agents.stream/consumed`, and a mid-stream connection failure throws
`:tools.agents.anthropic.error/api-connection`. Events are the decoded JSON
maps, dispatched on `"type"`, with the SSE frame's name and id in metadata
(`:tools.agents.sse/event`, `:tools.agents.sse/id`); a blank keep-alive frame
is dropped. An `error` frame throws as `messages-stream`'s does (see
[divergences.md](divergences.md#in-stream-error-events)). A body that just
ends reduces like a complete one, with `(tools.agents.stream/outcome s)`
`:eof`.

`stream-until-end-turn` ports the cookbook's
[`managed_agents/utilities.py`](https://github.com/anthropics/claude-cookbooks/blob/bfe50e59dbb4f5546a0af9ca36ebb77e637c9ce1/managed_agents/utilities.py)
(checked on 2026-10-27). For a running session:

```clojure
(ma/stream-until-end-turn client sid)
```

It opens the live stream, prints `agent.message` text blocks to `*out*`
without extra newlines, and prints each `agent.tool_use` name as
`\n[name]\n`, flushing output as it arrives. On `session.status_idle` with
`stop_reason.type` `end_turn`, it closes the stream and calls
`wait-for-idle-status` before returning nil. That companion polls
`sessions-retrieve` every 250 ms for up to 5000 ms, absorbing the race where
the end-turn event arrives before retrieve reports idle and an immediate
archive would fail. `(ma/wait-for-idle-status client sid max-wait-ms)`
overrides that deadline; expiration returns nil too. At least one poll is
made, and the deadline bounds the whole call: a poll's timeout and its retries
are cut to the time left. Only a token exchange keeps its own 30 s. With a
deadline of 0 there is one poll, with the client's own timeout and no retry. An
HTTP error is thrown whatever the deadline, also when no time is left to retry it.

As in the Python helper, termination returns nil immediately without
polling, EOF proceeds to the idle poll, and other idle reasons (including
`requires_action`) and `session.error` events do not stop the loop.
HTTP/SSE errors propagate. Use `await-idle` for typed turn failures and
custom-tool handling. This helper sees only events emitted after it opens;
it does not replay history, so invoke it while the session is running.

`await-idle` reduces a stream (or any collection of events) to the next
`session.status_idle` and stops there. `session.thread_status_idle`, one
thread of a multiagent session, never ends the wait. The events guide is
explicit that idle means "waiting for input", so each stop reason is
surfaced by whether the caller can continue by sending an event:

| `stop_reason.type` | `await-idle` |
|---|---|
| `end_turn` | returns the event. An `interrupt`ed turn ends with the same value; the `user.interrupt` event precedes it on the stream. |
| `requires_action` | returns the event; `(blocking-event-ids ev)` is `stop_reason.event_ids`. Answer every id, then await again; answering only some re-emits an idle with the rest. Open the next stream before answering. |
| `retries_exhausted` | throws `:tools.agents.anthropic/turn-failed`, `:error` the last `session.error`'s error |
| `budget_reached` | throws `:tools.agents.anthropic/budget-reached`; no event resumes it, only `sessions-update` of `"budget"` |
| `refusal` | throws `:tools.agents.anthropic/turn-refused`, `:stop-details` the event's `stop_details` |
| anything else | returns the event (a reason added later) |

Before any idle, a `session.error` whose `retry_status.type` is `"terminal"`
throws `:tools.agents.anthropic/session-error` (`:error`), and
`session.status_terminated` or `session.deleted` throws
`:tools.agents.anthropic/session-terminated` (`:error` the last
`session.error`'s error, or nil). `retrying` (the server is retrying) and
`exhausted` (an idle with `retries_exhausted` follows) do not end the wait.
Events ending with no idle throw `:tools.agents.anthropic/stream-truncated`
(`:outcome`: `:eof`, `:cancelled`, or nil for a collection). Every throw
carries `:status nil :body nil` and the triggering `:event` (not
stream-truncated), the same shape as openai.agents' `turn-failed`,
`turn-cancelled` and `poll-timeout`. `:on-event` sees every event first.
`:stop-reasons #{"end_turn"}` keeps waiting past `requires_action` for a
caller that answers from `:on-event`, which the docs require when a workflow
run is open, because those calls arrive while the session stays running.

`resume-stream` is the guide's "Reconnect without missing events": it opens a
new stream first, lists the whole history (`sessions-events-list-all`), and
returns `{:history [...] :stream reducible}` where the stream skips every id
already in the history and every repeated id. Events without an id pass,
and so do the stream-only `event_start`/`event_delta` previews, which carry
the id of the upcoming persisted event and would otherwise drop the
`agent.message` they announce. If listing fails, the stream is closed and the
error rethrown. A session already paused or terminated shows that only in
the history, so `await-idle` on the tail would wait for an idle that is not
coming. `await-resumed` settles from the history first: when the history's
last session status event is an idle, `session.status_terminated` or
`session.deleted`, it closes the stream and runs `await-idle` over the
history since the previous idle or termination, so a `retries_exhausted` idle
throws `turn-failed` with the last `session.error` of that turn (also when the
session was rescheduled after it), a termination
throws `session-terminated`, and a paused `requires_action` is returned with
the `event_ids` the guide names as the calls still to answer. Otherwise it
awaits the stream, and also when a user event that starts work (a message, a
tool result, a confirmation; not an interrupt) follows the last idle, or was
sent before it and is still queued, with a `processed_at` of null: a turn is
pending then. At a `requires_action` only a tool result or a confirmation counts:
a message sent before or after that idle waits for the answers, so the idle is
returned and names the calls. A `session.error` the history already has for the turn in
progress counts as if the stream had brought it, a terminal one at once;
`:on-event` sees only the events of the stream. `current-idle` is the bare locator (the last status event
when it is an idle, whatever its stop reason).

```clojure
(ma/await-resumed (ma/resume-stream client sid))
```

There is no polling counterpart (`poll-root-turn` on the OpenAI side):
`sessions-retrieve` gives the status (`idle`, `running`, `rescheduling`,
`terminated`) but not why a session went idle, which lives only on the
`session.status_idle` event; poll `sessions-events-list` with
`{"types" ["session.status_idle"] "order" "desc" "limit" 1}` if a stream is
not an option.

## Errors

HTTP errors are `tools.agents.anthropic`'s: `:tools.agents.anthropic.error/*`
from `status->type`, `{:type :status :body :headers}`, messages prefixed
`tools.agents.anthropic.agents/<fn>: `. A 409 (an `agents-update` whose
`"version"` no longer matches) is retried under the SDK's policy like every
409 and then throws `:tools.agents.anthropic.error/api-status`. Session and
turn outcomes are `:tools.agents.anthropic/<name>` keywords, listed above.

## Testing

`test/tools/agents/anthropic/agents_test.cljc` (resources, headers, paging,
helpers), `vault_credentials_test.cljc` (all seven credential methods,
workspace selection, auth maps, nested ids, cursor paging and HTTP errors)
and `agents_stream_test.cljc` (stream, cookbook printing and idle settling,
`await-idle`, the
`requires_action` round trip with two blocking ids, `resume-stream`
dropping duplicates), `turns_test.cljc` (closed streams, exceptions in
`:on-event`, failing history pages), `resume_test.cljc` (what `await-resumed` settles from
the history, cursors and the idle poll's deadline) and `fields_test.cljc`
(keyword and wire spellings, there and back) run against `tools.agents.test-support/start-server!`
in the anthropic suite on both runtimes:

```sh
clojure -M:test-anthropic
bb test-anthropic
```
