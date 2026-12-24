# Cross-client divergences

`tools.agents.anthropic`, `tools.agents.openai`, `tools.agents.openai.agents`
and `tools.agents.gemini` share one architecture, but each client follows its
own vendor SDK (anthropic-sdk-python, openai-python, python-genai), so a
number of caller-visible contracts differ on purpose. If you use more than
one client, these are the places not to assume symmetry. This table is the
only place these differences are recorded; the per-client docs link here.
`tools.agents.typesafe` has no vendor SDK and answers no text, so it gets
its own section, [TypeSafe](#typesafe), instead of a column.

`openai.agents` is built on a `tools.agents.openai/client` value and reuses
that namespace's `request!` (codec, retry loop and error typing), so "as
openai" in its column means the same code path, not a copy.

| contract | anthropic | openai | openai.agents | gemini |
|---|---|---|---|---|
| model location | request body `"model"` | request body `"model"` | request body (`sessions-create`'s `"agent"` map passes through) | **URL path**: separate `model` argument, never a request key; a bare id gets `models/` prepended, `models/…`/`tunedModels/…` keep their prefix, each segment of the rest is percent-encoded and a `/` stays |
| `:base-url` shape | host only, default `https://api.anthropic.com`; library appends `/v1/messages` | **includes `/v1`**, default `https://api.openai.com/v1`; library appends `/responses` | the openai client's `:base-url`; library appends `/agents/…` (sessions, environments, templates) and, for vaults, root `/vaults/…` — not under `/agents` although the SDK nests them at `client.beta.agents.vaults` | host only, default `https://generativelanguage.googleapis.com`, plus a **separate `:api-version`** (default `v1beta`): `{base}/{version}/models/{model}:{method}` |
| base-url env var | `ANTHROPIC_BASE_URL` | `OPENAI_BASE_URL` | inherited from the openai client | `GOOGLE_GEMINI_BASE_URL`, this library's own name, not an SDK one |
| credential env vars | `ANTHROPIC_API_KEY`, then `ANTHROPIC_AUTH_TOKEN`, then an explicitly selected profile (`ANTHROPIC_PROFILE`, `ANTHROPIC_CONFIG_DIR` or `active_config`), then Workload Identity Federation (`ANTHROPIC_FEDERATION_RULE_ID` + `ANTHROPIC_ORGANIZATION_ID` + `ANTHROPIC_IDENTITY_TOKEN[_FILE]`), then `~/.config/anthropic/configs/default.json`; profiles and WIF are refreshable sources | `OPENAI_API_KEY` | inherited from the openai client | `GOOGLE_API_KEY`, then `GEMINI_API_KEY` |
| auth header | `x-api-key` **or** `Authorization: Bearer` + `anthropic-beta: oauth-2025-04-20`, chosen by which credential resolved (`:credential-source` → Bearer + oauth beta) | always `Authorization: Bearer` | as openai, **plus `OpenAI-Beta: agents=v1`** on every request | `x-goog-api-key`, bare key, no scheme prefix; a `:credential-source` token goes in `Authorization: Bearer` instead |
| `:credential-source` (`tools.agents.token`) | conflict with `:api-key`/`:auth-token` throws `:tools.agents.anthropic.error/invalid-credentials`; 401 → invalidate + one retry via `request-with-retries!`'s `:on-unauthorized`; an error of the source itself is not retried | conflict with `:api-key` throws `:tools.agents.openai/invalid-credentials`; 401 → invalidate + one retry in `request!`. **Callable `:api-key`** (openai only, the SDK's callable `api_key`) is wrapped as a source called per attempt, no cache, whose `invalidate!` declines, so its 401 is not retried; a non-string/blank return throws `:tools.agents.openai/invalid-api-key`. **Workload identity** (`tools.agents.openai.credentials/workload-identity-source`, the SDK's `workload_identity`) is a token-cache source: exchange at `auth.openai.com/oauth/token` (another `:token-exchange-url` has to be https or loopback), 1200 s refresh buffer, 401 → re-exchange once; no env vars | inherited from the openai client | conflict with `:api-key` throws `:tools.agents.gemini/invalid-credentials`; 401 → invalidate + one retry |
| injected `:http` | every exchange, batches, and the profile / WIF token exchanges resolved inside `client`; a pre-built `:credential-source` uses its own `:http-fn`; non-fn → `:tools.agents.anthropic.error/invalid-options` | every `request!` attempt (all resource namespaces, streaming); `workload-identity-source` and the Azure/GCP metadata providers take their own `:http`, never the client's; non-fn → `:tools.agents.openai/invalid-options` | inherited from the openai client | every exchange, streaming included; non-fn → `:tools.agents.gemini/invalid-options` |
| injected `:json` | request bodies, responses, error bodies, stream events, `batches-results`; errors → `:tools.agents.anthropic.error/json-parse` / `json-encode`; built-in stays for `accumulate-event` tool input, `visualize`, credential files and exchanges | `request!` (all resource namespaces, streams), `batches-results`, `webhooks/unwrap` with `:client`; errors → `:tools.agents.openai/json-parse-error` / `json-encode-error`; built-in stays for `batch-input-jsonl` and WIF exchanges | inherited from the openai client | request bodies, responses, error bodies, stream chunks; errors → `:tools.agents.gemini/json-parse-error` / `json-encode-error` |
| request-key casing | snake_case verbatim (`max_tokens`) | snake_case verbatim (`max_output_tokens`) | snake_case verbatim | **camelCase** verbatim (`maxOutputTokens`), the REST API's own field names |
| HTTP methods | GET, POST, DELETE (`messages-create`/`count-tokens` POST; `anthropic.batches` GET/POST/DELETE); `request!` takes any method | GET, POST, DELETE in its resource methods; `request!` takes any method | GET, POST, DELETE | GET (`models-list`, `models-get`), POST |
| no text in the response | `output-text` **throws** `:tools.agents.anthropic.error/no-text-content` | `output-text` **returns `""`** (`Response.output_text`'s contract); a malformed shape still throws | `items-output-text` **returns `""`**; lenient where openai is strict: a message item's non-array `"content"` counts as empty; a missing `"data"` array or non-string `"text"` still throws | `output-text` **returns `nil`** and never throws, including on malformed shapes (`GenerateContentResponse.text`'s `None`); see [gemini.md](gemini.md#output-text-returns-nil-never-throws) |
| tool calls in the response | `tool-calls` → `[{:id :name :input}]`; `:input` is the API's JSON object, so it cannot fail to parse | `tool-calls` (Chat Completions) / `response-tool-calls` (Responses; `:id` is `call_id`) → `[{:id :name :arguments :input}]`; **`:arguments` is the model-written JSON string**, `:input` it parsed; when it does not parse, **`:error`** (the codec's message) replaces `:input`, no throw. `[]` means no (function) calls on both; openai skips custom-tool calls | none | none |
| message-list helpers | `add-user-message`, `add-assistant-message`, `add-tool-result(s)` | `add-user-message`, `add-assistant-message`, `add-developer-message`, `add-system-message` | none; `send-message` posts a session event | `add-user-message`, `add-model-message` (`user`/`model` roles; system prompt is the top-level `systemInstruction`) |
| error `:type` keywords | `:tools.agents.anthropic.error/<name>`, **no `-error` suffix** (`rate-limit`, `api-status`) | `:tools.agents.openai/<name>-error` | **openai's keywords verbatim** (`:tools.agents.openai/*`); only the message prefix is `tools.agents.openai.agents/<fn>: ` | `:tools.agents.gemini/<name>-error`; 400 is `invalid-argument-error`, 429 is `resource-exhausted-error` |
| 409 | generic `:tools.agents.anthropic.error/api-status` (the SDK has no `ConflictError`) | `:conflict-error` | `:tools.agents.openai/conflict-error` | generic `:api-status-error` |
| 422 | `:unprocessable-entity` | `:unprocessable-entity-error` | as openai | generic `:api-status-error` |
| error `ex-data` | `{:type :status :body :headers}`; no `:retries-taken`; success responses carry response headers as metadata | `{:type :status :body :retries-taken}`; a non-2xx adds `:headers`, and `:request-id` when `x-request-id` is sent | as openai | `{:type :status :body :retries-taken}` |
| default `:max-retries` | 2 | 2 | 2 (openai's default) | **4** (python-genai's `_RETRY_ATTEMPTS = 5` counts the initial call) |
| invalid `:max-retries` | **`client` throws** `:tools.agents.anthropic.error/invalid-max-retries` unless a non-negative integer, and so does each request after an `assoc` | negatives clamp to `0`, fractions truncate, a non-number falls back to the default; **only NaN, an infinity or a number beyond a long throws** `:tools.agents.openai/invalid-options`; re-applied per request, so it holds after `(assoc client :max-retries n)` too | as openai | as openai, with `:tools.agents.gemini/invalid-options` |
| default timeouts | connect 5 s, request 600 s (the SDK's `DEFAULT_TIMEOUT`) | connect 5 s, request 600 s (the SDK's `DEFAULT_TIMEOUT`) | as openai | connect 5 s, request 600 s: **python-genai has no default timeout** (`HttpOptions.timeout` None); this library applies the other SDKs' values, and sends no `X-Server-Timeout` header |
| timeout semantics | `:timeout-ms` is a deadline on the whole response for non-streaming calls and on the response headers only for streams (the body of a 2xx stream is never timed, that of an error answer is); the SDKs' httpx 600 s is a per-read idle timeout, which the JDK does not offer. nil disables; `(assoc client :timeout-ms n)` per call; `request!` opts per request | as anthropic | as openai | as anthropic, per call only (no public `request!`) |
| timeout error | `:api-connection` + `:timeout? true`, cause the `HttpTimeoutException`; retried | `:api-connection-error` + `:timeout? true`; retried | as openai | `:api-connection-error` + `:timeout? true`; retried |
| retryable statuses | 408, 409, 429, any 5xx; plus connection failures | 408, 409, 429, any 5xx, unless `x-should-retry` overrides; plus connection failures | as openai | **408, 429, 500, 502, 503, 504** (no 409, no 501/505+); plus connection failures |
| backoff curve | `0.5s × 2^n`, cap 8s, `× (1 − 0.25·rand)`, float seconds | same curve in integer ms | as openai | `min(60s, 1s × 2^n + U[0, 1s))`, integer ms |
| server retry headers | `retry-after` as decimal seconds only (no `-ms`, no HTTP-date, a negative one is ignored), capped at 60 s, wins outright; `retry-after: 0` retries immediately | `retry-after-ms` > `retry-after` seconds > `retry-after` HTTP-date; honored within `(0, 120]`s, a value `≤ 0` falls back to computed backoff, **> 120s vetoes the retry**, whatever `x-should-retry` says; a value of more than 64 characters is ignored; otherwise `x-should-retry: true`/`false` overrides the status | as openai | **none**: python-genai's retry predicate inspects no headers |
| retry-policy visibility | decision functions private; `request-with-retries!` and `*sleep-fn*` public | `should-retry?`, `retryable-status?`, `retry-delay-ms`, `parse-retry-after-ms` public and pure; the loop itself is public as `request!`; no `*sleep-fn*` | none of its own; every request goes through openai's `request!`; no `*sleep-fn*` | `retryable-status?`, `retry-delay-ms` and `*sleep-fn*` public; no `should-retry?` |
| streaming | **`messages-stream`** POSTs `/v1/messages` with `"stream": true` and returns a single-use reducible of event maps; `accumulate-stream` rebuilds the Message as the SDK's `accumulate_event`. **Terminal event** `message_stop`, but `stream/outcome` is still `:eof` for complete and truncated streams: `stream-complete?` is true iff `message_stop` was seen; truncation never throws. An in-stream `error` event throws, typed from `error.type` (streaming-only `:overloaded`; see [In-stream error events](#in-stream-error-events)). `:stream true` on `messages-create` still throws `:tools.agents.anthropic.error/streaming-unsupported`; see [anthropic.md](anthropic.md#streaming) | **`responses-stream`** returns a single-use reducible of decoded event maps, opened and retried at call time through `request!`; `accumulate-response-stream` returns the terminal event's Response (`failed`/`incomplete` returned, not thrown) or one assembled from deltas; `stream/outcome` is `:eof` either way, so check `stream-complete?`; **`chat-completions-stream`** ends at `data: [DONE]` (`stream/outcome` `:done`) and `accumulate-chat-completion-stream` returns a ChatCompletion-shaped map (`completion-text` works; `stream-complete?` = `[DONE]` seen, when given the stream); `error` events / error chunks throw `:tools.agents.openai/stream-error` ([In-stream error events](#in-stream-error-events)); `:stream true` on `responses-create` / `chat-completions-create` still throws `:tools.agents.openai/streaming-unsupported`; see [openai.md](openai.md#streaming) | `sessions-events-stream` (GET `.../events?stream=true`) and `sessions-create-stream` return a single-use reducible of decoded event maps, opened and retried at call time; an `error` event throws `:tools.agents.openai/stream-error` from the reduce, as on openai; `await-root-turn` also raises on root turn failure and on truncation (`:tools.agents.openai/stream-truncated`); a `stream` true body on any other method still throws `:tools.agents.openai/streaming-unsupported` | no flag to refuse: **`generate-content-stream`** hits the separate `:streamGenerateContent?alt=sse` endpoint and returns a single-use reducible of chunk maps; `accumulate-stream` joins them; an error chunk throws, typed from `error.code` ([In-stream error events](#in-stream-error-events)). **No terminal event**: `stream/outcome` is `:eof` for complete and truncated streams alike, so check `stream-complete?` (`finishReason`/`blockReason`); see [gemini.md](gemini.md#streaming) |

## TypeSafe

`tools.agents.typesafe` (System One, `POST /v1/systemone`) has the shape of
the other provider clients, but it follows only the wire docs. Where it
departs from them:

| contract | typesafe |
|---|---|
| model location | request body `"model"`, as anthropic/openai |
| `:base-url` shape | host only, default `https://api.typesafe.ai`; library appends `/v1/systemone`, `/v1/models`. Experiential Labs (`https://api.experientiallabs.ai`) is a second base URL with the same wire shape |
| base-url env var | `TYPESAFE_BASE_URL`, this library's own name |
| credential env vars | `TYPESAFE_API_KEY` only; `EXPERIENTIAL_API_KEY` is **not** a fallback (pass it as `:api-key`) |
| auth header | `Authorization: Bearer` |
| extra headers | `:headers` client opt on every request (e.g. `x-switchyard-provider`), plus per-call `:headers`, `:images?`, `:long-context?` on `decide` |
| `:credential-source` | not supported |
| request-key casing | snake_case verbatim |
| HTTP methods | GET (`models-list`), POST (`decide`); `request!` takes any method |
| no text in the response | no `output-text`; accessors `answer`, `choice`, `probabilities` take `(response question)` and return nil, never throw |
| error `:type` keywords | `:tools.agents.typesafe/<name>-error`; 422 `unprocessable-entity-error`, 429 `rate-limit-error`, **529 `overloaded-error`** |
| error `ex-data` | `{:type :status :body :headers :retries-taken}`; a 422 adds `:detail` (FastAPI's decoded `[{loc msg type}]`) |
| default `:max-retries` | 2; invalid values as gemini, with `:tools.agents.typesafe/invalid-options` |
| retryable statuses | **429 and 529 only**, plus connection failures |
| backoff curve | `0.5s × 2^n`, cap 8s, `× (1 − 0.25·rand)`, integer ms (openai's curve) |
| server retry headers | none honored (none documented) |
| streaming | none |

### OpenAI Decisions vs TypeSafe

`tools.agents.openai/decisions-create` (`POST /v1/decisions`,
`gpt-6-luna`) is the OpenAI counterpart of `typesafe/decide`. Requests
differ and are passed through verbatim, so building one is per provider.
Reading one is not: both namespaces export `answer`, `choice` and
`probabilities` with the same `(response question)` signature, question as
string or keyword, nil and never a throw on a missing question or a bad
shape.

| | openai `decisions-create` | typesafe `decide` |
|---|---|---|
| content field | `input`: a string, or messages (`input_text` / `input_image` parts; tool calls and outputs also accepted); images as a data URL or an http(s) URL, at most 128 | `state`: string, object or array; images in `assets` as `data_base64`, behind `TypeSafe-Danger-Zone-Images` |
| questions | array of `{type, name, instructions, ...}`, 1–400; `name` optional | object keyed by name |
| yes/no type | `predicate` → `probability` | `noul` → `noul` |
| options | `choices: [{value, description}]`, 2–255; `value` a string **or a boolean** (`"true"` ≠ `true`) | `criteria: {name: description}` |
| ordered levels | `score` with `levels: [{label, description}]`, indexed from 0 | `score` with ordered `criteria` (1–10), level *i* the *i*-th entry |
| answers | array, in question order | object keyed by name |
| refusal | `{"type" "refusal" "name" ...}` answer for any question; others still answered | not documented |
| `(answer r q)` | finds the map by `"name"` in the array; `q` may also be an **integer index** (for unnamed questions); a refusal is returned as data | map lookup by key; an integer or nil `q` returns nil |
| `(choice r q)` | `choice` answers only; a string **or a boolean**, so `false` is an answer | `choice` answers only; a string |
| `(probabilities r q)` | the wire array `[{value, probability[, label]}]` **normalized to a map** `value → p`: choice keys verbatim (strings or booleans), score keys the level index **as a string** (`"0"`, `"1"`, ...), TypeSafe's key shape; score `label`s are dropped from the map and stay on `(get (answer r q) "probabilities")`. nil for predicate and refusal | the wire map verbatim; nil for `noul` and `box` |
| extra answer fields | `confidence` on choice and score; `score` the probability-weighted index | `score` on score answers |
| errors | openai's: `:tools.agents.openai/<name>-error`, a non-2xx carries `:headers` and `:request-id`; retries as openai | typesafe's, see above |

`probabilities` returns a map rather than OpenAI's array so that code
reading `(get (p/probabilities r "tone") "angry")` or
`(get (p/probabilities r "urgency") "2")` runs unchanged against either
alias. The names stay unprefixed (`answer`, not `decision-answer`) for the
same reason; in `tools.agents.openai` they are unrelated to Chat
Completions `choices`.

## Hosted agent harnesses: openai.agents vs anthropic.agents

`tools.agents.openai.agents` ([openai-agents.md](openai-agents.md)) and
`tools.agents.anthropic.agents` ([anthropic-agents.md](anthropic-agents.md))
wrap two hosted harnesses with similar nouns but different models of where
a run's outcome lives. OpenAI records each unit of work as a **turn** object
with its own status and error; Anthropic has no turn resource, and a unit of
work is the span of **events** between two `session.status_idle` events, the
second of which says why it stopped. Each namespace is a sibling of its
provider's client and keeps that client's transport and error typing, so the
HTTP-level rows of the main table apply per provider.

| contract | openai.agents | anthropic.agents |
|---|---|---|
| beta header | `OpenAI-Beta: agents=v1` | `anthropic-beta: managed-agents-2026-04-01`, joined into the client's `:betas` (so with `oauth-2025-04-20` on a Bearer client) |
| path root | `{base-url}/agents/…` (vaults at `/vaults`) | `/v1/agents`, `/v1/environments`, `/v1/vaults/{vault_id}/credentials`, `/v1/sessions` side by side; events endpoints add `?beta=true` as the guide's `curl` does |
| saved agent | create/retrieve/update/list/**delete**; update replaces `metadata` | create/retrieve/update/list/**archive** (no delete), versioned: every change is a new `version`, `version` on update is optimistic concurrency (409), `metadata` merges per key |
| vaults and credentials | `openai.agents/vaults-*`, `/vaults`; credential configuration follows OpenAI's API | [anthropic.agents/vaults-*](anthropic-vaults.md), `/v1/vaults`; vault and credential create/retrieve/update/list/delete/archive, credential MCP OAuth validation; `next_page` paging, auth types `static_bearer`, `mcp_oauth`, `environment_variable`; session attaches `vault_ids` |
| environment | OpenAI-hosted status (`environments-retrieve`) plus reusable templates | a first-class resource: create/retrieve/update/list/delete/archive; a session names it by `environment_id` |
| session config | `sessions-create` takes an inline `agent` or `agent_id`, `environment`, `input` | `sessions-create` takes `agent` (id, pinned `{"type" "agent" "version" n}`, or `agent_with_overrides`), `environment_id`, `initial_events`, `budget` |
| paging | cursor `after` = `last_id` while `has_more` | `page` = previous `next_page` until null; a repeated cursor throws `invalid-response`; this namespace's own `list-all` (not `tools.agents.anthropic/list-all`) |
| unit of work | **session / turn**: `sessions-turns-list`, `latest-root-turn`, statuses `queued` … `completed`/`failed`/`cancelled` | **session / event**: no turn resource; a `session.status_idle` event ends each run with a `stop_reason` |
| outcome API | `await-root-turn` (stream) and `poll-root-turn` (poll) return the completed turn | `await-idle` (stream) returns the idle event; no polling helper, since `sessions-retrieve`'s `status` does not say why it went idle |
| waiting on the caller | turn `waiting`, session `required_actions` (`turn_id`, `call_id`); answered with `send-tool-result` | idle `stop_reason` `requires_action` with `event_ids` (`blocking-event-ids`); answered per id with `send-custom-tool-result` (custom tools) or `confirm-tool` (permission policy `ask`) |
| stop the work | `cancel-turn` (`agent.session.input.cancel`): the turn ends `cancelled`, `await-root-turn` throws `turn-cancelled` | `interrupt` (`user.interrupt`, optionally with a redirecting `user.message`): queued, may wait for running tool calls, ends with idle `end_turn` like a normal finish; nothing throws |
| where a failed run shows | only on the **turn**: `status` `failed` + `error`; the session goes back to `idle` with a nil `error` | on the **events**: `session.error` (with `retry_status` `retrying`/`exhausted`/`terminal`), then idle `retries_exhausted` or `session.status_terminated`; the session `status` reads `idle` or `terminated` |
| failure keywords | `:tools.agents.openai/turn-failed` (`:turn :error`), `turn-cancelled` (`:turn`), `session-failed`, `poll-timeout` (`:turn :timeout-ms`), `stream-truncated`, `stream-error` | `:tools.agents.anthropic/turn-failed` (`:event :error :stop-reason`), `budget-reached`, `turn-refused` (`:stop-details`), `session-error` (`:error`), `session-terminated`, `stream-truncated`; all `:status nil :body nil` on both sides |
| budget | none | `budget_reached` idle; resumed only by `sessions-update` of `"budget"` |
| stream endpoint | `GET …/events?stream=true`, plus `sessions-create-stream` | `GET …/events/stream?beta=true`; no create-and-stream: create without `initial_events`, open the stream, then `send-message`; or create with `initial_events` (the session is already running when the call returns) and catch up with `resume-stream` |
| reconnect | documented as reconcile from `sessions-retrieve` + `sessions-items-list`; no helper | `resume-stream`: new stream, full history, tail minus seen ids; `await-resumed` settles a session already paused or terminated from the history, unless work sent after that is pending (at a `requires_action` only an answer is, not a message) |
| saved output | `sessions-items-list`, `items-output-text` | the event history itself (`sessions-events-list`, `agent.message` events) |

## In-stream error events

One rule covers every `*-stream` function (`anthropic/messages-stream`,
`anthropic.agents/sessions-events-stream`,
`openai/responses-stream`, `openai/chat-completions-stream`,
`openai.agents/sessions-events-stream` and `sessions-create-stream`,
`gemini/generate-content-stream`): an error event is never handed to the
reducer. It throws a typed `ex-info` from the reduce at the point the event
is decoded, so every event before it has already reached the reducer and
nothing after it does; the reduce's `finally` closes the connection,
`(tools.agents.stream/outcome s)` is `:failed`, and nothing is retried. The
ex-data always carries `:status` (nil, except gemini, below), `:body` (the raw
`data:` string), `:error` (the wire error object) and `:event` (the decoded
event, nil only for anthropic's non-JSON error data). Each pure accumulator
that can be fed a plain collection (`anthropic/accumulate-event`,
`openai/accumulate-response-event`, `openai/accumulate-chat-completion-chunk`,
`gemini/accumulate-chunk`, `openai.agents/await-root-turn`) throws the same
`:type` for the same event, with `:body` nil, so a fixture reduced without
the transport fails identically. Over a stream, `await-root-turn`'s
`:on-event` never sees the error event, because the stream throws first.

The rule is what all three SDKs do, read at their `main` heads:

- anthropic-sdk-python `src/anthropic/_streaming.py` (@ 7e5ca5c)
  `Stream.__stream__` raises `_make_status_error(...)` on `sse.event ==
  "error"`, falling back to the raw `sse.data` as body when it is not JSON.
- openai-python `src/openai/_streaming.py` (@ d421d7a) `Stream.__stream__`
  raises `APIError` on any decoded data whose top-level `"error"` is truthy
  (outside Assistants `thread.*` frames). The agents resources stream through
  that same generic class (`resources/beta/agents/sessions/events.py` and
  `sessions.py`, `stream_cls=Stream[AgentSessionEvent]`), and the agents
  `error` event (`types/beta/agent_session_error_event.py`) carries a required
  top-level `error: SessionError`, so the SDK raises there too; its
  `lib/streaming/agents` `AgentSessionStream` iterates that `Stream` and
  never sees the event.
- python-genai `google/genai/_api_client.py` (@ b88fded)
  `BaseApiClient.request_streamed` raises `APIError.raise_error(code, ...)` on
  a chunk whose JSON starts with `{"error":`.

MCP Streamable HTTP (`tools.agents.mcp.http`) is outside this rule: its SSE
stream carries JSON-RPC messages, and an error there is the `"error"` member
of the response to one request, surfaced by that request's call, not a
stream-level event.

What still differs per client is typing, each following its SDK or the
provider's documented error table:

| | anthropic | openai / openai.agents | gemini |
|---|---|---|---|
| detected on | SSE event name `error`, or data `"type": "error"` (the SDK checks the name only) | a truthy top-level `"error"`; plus the Responses `error` event `{"type" "error" "code" "message" "param"}`, which has no `"error"` key: openai-python **yields** it as `ResponseErrorEvent`, this client throws it so the rule holds (`:error` is then its `code`/`message`/`param`) | a top-level `"error"` map anywhere in the chunk (the SDK needs it first in the serialized JSON) |
| `:type` | from `error.type` (`overloaded_error` → `:overloaded`, ...); the SDK's status-only dispatch sees 200 and raises a plain `APIStatusError` | always `:tools.agents.openai/stream-error` (`APIError`) | `error.code` taken as the status (`APIError.raise_error(code)`), which also fills `:status` |
| extra ex-data | `:headers` (the 2xx response's), `:error-type` | none | `:retries-taken` |
| message | `<fn>: stream error <error.type> <message>` | `<fn>: stream error: <message>` | `<fn>: stream error <code> <message>` |

Shared by all four: the default JSON codec, `tools.agents.json` (verbatim
string/keyword map keys, no case conversion; only the error `:type` keywords
and message prefixes are per client), one function for network I/O,
`tools.agents.http/request!`, with no reader conditional, a bad `:http` or `:json` refused at
construction and again at each request (nil put on a client with `assoc` is
the built-in one), typed `ex-info` errors with a status→`:type`
mapping (the keyword spellings differ, see above), and the two-runtime test
harness.

Per-client background for these rows: [anthropic.md](anthropic.md#retries),
[openai.md](openai.md#retries), [openai-agents.md](openai-agents.md#error-hierarchy),
[gemini.md](gemini.md#retries), [typesafe.md](typesafe.md#errors-and-retries).
