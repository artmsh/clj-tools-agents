# QA scenarios: MCP

Expected results come from [mcp](../mcp.md), the public docstrings and [features](../features.md) M1-M14, with the lead's rulings R1-R14; where these are silent, from the MCP specification 2026-07-28 and, for the older handshake, the 2025-11-25 lifecycle page. Feature IDs, rulings and known tasks stand in parentheses after the expected result. "Unclear" marks a requirement no document settles.

Short error names stand for `:tools.agents.mcp.error/<name>`. "Both modes" means `serve!` with and without `:legacy-handshake?`. "Covered by" names a test only where its assertions would fail; `mcp/` stands for `mcp_test.cljc`, any other prefix for `mcp/<prefix>_test.cljc`, with `_` for `-`.

## Building a server and discovery (M1, M3)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| MCP-1 | `server/discover` on a server with tools only, one with a resource template only, and one with everything, instructions and list-changed flags | Capabilities name exactly what is registered; `supportedVersions` is `["2026-07-28"]`; `instructions` only when given; server info in `_meta` (M1) | medium | unit | part: `conformance/discover-advertises-only-what-is-registered`, `examples/everything-advertises-every-capability-it-implements`; no server with resources only, no absent instructions |
| MCP-2 | Register a server without a name; a tool, resource, template or prompt without a name or handler; two tools or two prompts of one name; a `:json` that is no codec | Construction throws `invalid-registration`, `duplicate-name` or `invalid-options` by `:type` (M1) | medium | unit | part: `conformance/registration-rejects-what-cannot-work` checks server name, tool name and tool handler, not the type; `http-client/injected-json-client-errors-are-mcp-types` the codec; no duplicate names, resources, templates or prompts |
| MCP-3 | Register a template `x://{id`, a template without `:uri-template`, a resource without `:uri`, two resources with one URI | Refused at construction, since no later request can work; a bad template never makes other reads fail (M1). Two equal URIs: requirement unclear | medium | unit | none |
| MCP-4 | `tools/list` on 20 tools, twice; 100 parallel `handle` calls on one server value, each with its own id and progress token | Registration order both times; each result and its notifications carry only their own id and token (M1) | medium | unit | part: `examples/static-documents-are-served-in-a-stable-order`; nothing in parallel |
| MCP-5 | Extension method in `:methods` that returns a map, nil or a string, throws, or throws a protocol error | The map with `resultType`; otherwise a JSON-RPC error with the request id; the server lives (M1) | low | unit | part: `conformance/registered-extension-methods-dispatch`, the map only |

## Tools (M2)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| MCP-6 | Tool returns a string, a block vector, a result map, nil, a number, a map without `content` | `content` is an array of blocks in every reply, once with `resultType`; nil gives an empty one (M2). A map without `content`: requirement unclear, the schema makes the field required | medium | unit | part: `conformance/every-result-carries-a-result-type`, `mcp/tool-result-shapes`; no nil, number, bare vector or map without `content` through `handle` |
| MCP-7 | Tool throws a plain exception with secret `ex-data`, one without a message, and a protocol error | `isError` result with the message but no `ex-data`; the protocol error keeps its code (M2) | high | unit | part: `conformance/a-tool-that-throws-reports-is-error-not-a-json-rpc-error`, `conformance/a-tool-that-raises-a-protocol-error-means-it`; no exception without a message |
| MCP-8 | Tool, resource and prompt handlers throw an `Error`: a failed `:pre` or `assert`, endless recursion | The request gets one answer with its id, `isError` for the tool; the server answers the next request (M2, M7, M9) | high | unit | none |
| MCP-9 | Tool returns, or passes to `:log!`, a value JSON cannot hold: `Date`, set, ratio, infinity, NaN | One valid JSON answer with the request id, an error; never `Infinity` on the wire; the next request is answered (M2, M7, M9) | high | integration | none |
| MCP-10 | `tools/call` with an unknown name, no name, and a name that is a number or a map | -32602, no handler runs (M2) | medium | unit | part: `conformance/unknown-tool-is-invalid-params`, unknown name only |
| MCP-11 | `tools/call` with arguments that break the input schema, with none, and with `arguments` null, an array and a string | Schema breaches reach the handler unchecked, as documented; absent means `{}`; a value that is no object is -32602 (M2, R5) | medium | unit | none |

## Request checking and malformed messages (M3, M7)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| MCP-12 | Request without protocol version, without capabilities, without `_meta`; version a number, capabilities an array | -32602 naming the field, and the handler does not run (M3) | high | unit | part: `conformance/missing-protocol-version-is-invalid-params`, `conformance/missing-client-capabilities-is-invalid-params`, `conformance/absent-meta-entirely-is-invalid-params`; no wrong types, no check that the handler stays idle |
| MCP-13 | Protocol version `2025-06-18` and `2099-01-01` | -32022 with `supported` and `requested` (M3) | high | unit | `conformance/unsupported-protocol-version-is-32022-with-both-lists` |
| MCP-14 | `params` an array, a string, a number; `_meta` a string, an array; plain and `:legacy-handshake?` mode | -32602 with the request id; the next line is answered (M3, M7, R5; known 2124) | high | unit | none |
| MCP-15 | A line holding `5`, `"x"`, `true`, `null`, `[]`, a batch of two; both modes | One -32600 with `"id":null` per line; the next line is answered (M7, R5; known 2124) | high | unit | part: `conformance/malformed-messages-are-invalid-request`, a string given to `handle`, no id check and no legacy mode |
| MCP-16 | `id` null, an object, an array, `true`, `-`, `1e999`; no `method`; `method` a number; `jsonrpc` missing or `"1.0"` | -32600 as valid JSON, with null in place of an unusable id; the next line is answered. The specification allows only string and integer ids (M7, R5) | high | unit | part: `conformance/malformed-messages-are-invalid-request` checks version 1.0 and a missing method; no bad id |
| MCP-17 | Messages with `method` and no `id`: unknown method, `params` an array, `jsonrpc` `"1.0"`, `notifications/cancelled` without `requestId`, `initialize`, `ping`, `tools/call`; both modes | No reply, no handler runs, the next line is answered (M7, R5) | medium | unit | part: `conformance/a-notification-never-gets-a-response`, `stdio/a-notification-from-the-client-produces-no-output`; well-formed cancellation only |
| MCP-18 | Unknown method; `completion/complete` on a server without the hook | -32601 with the id (M3, M4) | medium | unit | part: `conformance/unknown-method-is-method-not-found`; completion without a hook is not tested |
| MCP-19 | `initialize` sent to a server without `:legacy-handshake?` | A JSON-RPC error whose text or data names 2026-07-28, as the versioning page asks (SHOULD) (M3, M8) | low | unit | none |

## Lists, completion, progress and logging (M4)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| MCP-20 | Walk all four lists with 0, 1, n, n+1 and 2n items at page size n, given as a number and per kind | Every item once and in order; no `nextCursor` on the last page, also at exactly 2n; other kinds are not paged (M4, M10) | medium | unit | part: `conformance/pagination-walks-with-an-opaque-cursor`, `conformance/page-size-can-be-scoped-per-list-kind`, `client/list-all-follows-every-cursor`; no empty list or odd boundary, templates and prompts one page |
| MCP-21 | Cursor `""`, `"o"`, `"x1"`, `"o-1"`, `"o1 "`, a 24-digit number, `7`, an object; null | -32602; null counts as absent (M4) | medium | unit | part: `conformance/a-malformed-cursor-is-invalid-params`, `conformance/an-out-of-range-cursor-is-invalid-params`; one malformed string and the overflow |
| MCP-22 | Cursor past the end (`o999` of three items), and a cursor on a list that is not paged | -32602, as a bad cursor (M4). Unclear for a list that has shrunk | low | unit | none |
| MCP-23 | `:page-size` 0, -1, `"10"`, also inside the per-kind map | Refused at construction; no server hands out a cursor that never advances (M1, M4) | medium | unit | none |
| MCP-24 | Completion hook returns 100 and 101 values as vector, lazy seq and completion map; nil; a number; request without `ref` or `argument` | At most 100 values, with true `total` and `hasMore`, whichever shape the hook used; nil gives none; bad input is an error with the id (M4) | medium | unit | part: `conformance/completion-complete-wire-shape`, two values from a vector |
| MCP-25 | Tool reports progress with a string token, token 0, and no token | Notifications carry exactly the token, before the response; none without a token (M4) | medium | unit | part: `conformance/no-progress-notification-without-a-progress-token`, `conformance/progress-notifications-flow-when-a-token-was-sent`; no token 0 |
| MCP-26 | Tool logs at all eight levels: no level asked, `debug`, `error`, `emergency`, and `chatty` | None without a level; at or above the level asked; -32602 for an unknown one (M4) | medium | unit | `conformance/no-log-notification-without-a-log-level`, `conformance/log-notifications-are-filtered-to-the-requested-severity`, `conformance/unknown-log-level-is-invalid-params` |
| MCP-27 | Handler starts a thread that calls `:progress!` and `:log!` after the handler has returned | Nothing for that request follows its response: progress stops at completion, says the specification (M4, M7) | medium | unit | none |
| MCP-28 | Server without `:logging?` whose tool logs, for a request that carries a level | Unclear: the specification forbids log notifications without the declared capability; the documents mention only the level (M4) | low | unit | none |

## Resources, templates and prompts (M1, M4, M10)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| MCP-29 | Read a static resource, a templated one, a static URI that a template also matches; handler returns a string, a map, two contents, nil, a complete result map | `contents` is always an array of contents; the static one wins; cache fields present (M1) | medium | unit | part: `conformance/resources-read-static-and-templated`, `conformance/cacheable-results-carry-ttl-and-scope`; string and map only |
| MCP-30 | Read an unknown URI, one the template handler rejects, no `uri`, a numeric `uri` | -32602, never -32002 (M1) | medium | unit | `conformance/resource-not-found-is-32602-not-32002`, `conformance/resources-read-requires-a-string-uri` |
| MCP-31 | Match `x://{a}{b}`, `x://{f}.json` against `x://a.json.json`, `{a}-{b}` against `1-2-3`, literals such as `.*` and `(`, one name used twice, an empty variable | Every variable is bound or there is no match; literals are plain text; a URI the template can produce is matched (M1) | medium | unit | part: `conformance/uri-template-parsing-and-matching`; single variables, plain separators, empty variable |
| MCP-32 | Read `file:///docs/../../etc/passwd`, `%2e%2e%2f` and `a%20b` through `file:///docs/{name}` | Unclear: the documents do not say whether a variable may hold `/` or `..`, or is percent-decoded. The specification makes sanitising a duty of the server (M1) | high | unit | none |
| MCP-33 | `prompts/get`: a missing required argument, an unknown name, `arguments` an array or a string; handler returns a string, a vector, a map, a number | -32602 for the first three; messages normalised; -32603 for the number (M1, R5) | medium | unit | part: `conformance/unknown-prompt-is-invalid-params`, `conformance/prompts-get-normalises-a-bare-message-vector`; no missing argument, bad shape or other return value |

## Input requests in the middle of a call (M5, M11)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| MCP-34 | Tool asks for input; the client repeats the call with the answers and the state | `input_required` with the requests and state; the retry completes under its own id (M5) | high | unit | `conformance/input-required-round-trip` |
| MCP-35 | Tool needs a capability the client did not declare, with and without its own check; URL mode with only `elicitation` declared | -32021 with `requiredCapabilities`; nothing forbidden is sent (M5) | high | unit | `conformance/undeclared-capability-is-32021-naming-what-is-missing`, `conformance/the-dispatcher-backstops-a-handler-that-forgot-to-check`, `examples/capability-gated-tools-are-listed-and-refuse-at-call-time` |
| MCP-36 | A resource and a prompt handler ask for input: capability declared and not, then the retry with the answer | `input_required`, or -32021 without the capability; the retry completes (M5) | medium | unit | none |
| MCP-37 | Retry with altered `requestState`, `inputResponses` a string or an array, and an unknown key in it | The handler sees state and answers verbatim; the server lives; checking the state is the handler's job (M5) | medium | unit | part: `mcp/retry-fields-read-off-the-followup-request`, well-formed values |
| MCP-38 | `input-required` with neither requests nor state | Throws `invalid-input-required`; as a tool result it becomes an answer with the id (M5) | low | unit | part: `mcp/input-required-shape`, without the type or the tool |
| MCP-39 | Client loop over three rounds: state in the first, none in the second; also with `:id` in the options | A new id each round; the state goes back verbatim and only when the last answer had one; original arguments stay (M11) | high | unit | part: `client/mrtr-round-trip-completes-the-call`; one round, no caller-given `:id` |
| MCP-40 | Server that never stops asking: default, `:max-rounds` 2 and 0 | Exactly 5, 2 and 0 answered rounds, then `mrtr-exhausted` (M11) | medium | unit | part: `client/mrtr-gives-up-rather-than-looping-forever`; the number of rounds is not checked |
| MCP-41 | Server asks for an undeclared capability, or for a declared one without a handler | `undeclared-input-request` or `no-input-handler`; no handler runs, no retry is sent (M11) | high | unit | part: `client/a-client-refuses-an-input-request-it-never-declared`, `client/a-client-without-a-handler-says-so`; the step alone, not that a whole call sends no retry |
| MCP-42 | Server answers `tools/list` or `server/discover` with `input_required` | `mrtr-unsupported-method`; `list-all-tools!` does not return an empty list (M10, M11) | medium | unit | part: `client/mrtr-is-refused-on-methods-that-do-not-support-it`, a local call, not a server answer |

## Subscriptions (M6)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| MCP-43 | Listen with types the server supports and types it does not | First an acknowledgment with only the agreed filter and the subscription id; no response yet (M6) | high | unit | `conformance/listen-acknowledges-first-and-answers-nothing-yet`, `conformance/listen-agrees-only-to-what-the-server-supports` |
| MCP-44 | Two streams with different filters; a change of each type, an update of a subscribed and of another URI, a progress notification | Each stream gets only what it asked for, tagged with its id; `notify!` returns the count (M6) | high | unit | `stdio/notify!-fans-out-only-to-streams-that-asked`, `stdio/resource-updates-reach-only-subscribers-of-that-uri`, `conformance/subscription-notification-honours-the-filter` |
| MCP-45 | Listen with `notifications` absent, a string or an array; `resourceSubscriptions` 5, `"abc"`, `[1]` | -32602, no acknowledgment, no stream opened (M6, R5). An absent filter: requirement unclear | medium | unit | none |
| MCP-46 | `notify!` from four threads while requests are answered, streams open and are cancelled | Every line is one whole message; nothing for a stream precedes its acknowledgment or follows its cancellation; each change after the acknowledgment arrives once (M6, M7) | high | integration | none |
| MCP-47 | Cancel an open stream; cancel an unknown id and a cancellation without an id; listen twice with one id | No notification after the cancel; bad cancels are ignored; a second stream does not silently replace the first (M6). Reuse of an id: requirement unclear | medium | unit | part: `stdio/a-cancelled-notification-closes-the-stream-it-names`; no bad cancel, no reuse |
| MCP-48 | End of input with two open streams | `:on-stop`, then one closure response per stream with its id, then `serve!` returns (M6, M7) | medium | unit | part: `stdio/closing-subscriptions-answers-each-listen-request`, `stdio/serve!-answers-every-line-and-stops-at-eof`; not together |

## Stdio server (M7)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| MCP-49 | Lines `{not json`, a cut-off object, a bad escape, a number `-`, invalid UTF-8, a valid request followed by other text on the line | -32700 with `"id":null` present; no handler runs; the next line is answered (M7, R2, R5; known 2124) | high | unit | part: `stdio/a-bad-line-is-a-parse-error-with-a-null-id`, one line, and it passes when the `id` key is missing |
| MCP-50 | 20,000 nested arrays or objects, alone and inside the arguments of a valid request; both modes | One error reply; the process answers the next line (M7, R5; known 2124). The code for deep but valid JSON is not ruled | high | unit | none |
| MCP-51 | Real child process: about 60 hostile lines from the rows above mixed with valid requests; both modes, JVM and Babashka | Each valid request is answered by id, each hostile one as its row says; stdout holds only JSON lines; exit code 0 at end of input (M7) | high | integration | none |
| MCP-52 | Blank lines, CRLF line ends, a last line without newline, end of input at once | Blank lines are skipped, the others answered, `serve!` returns; `:on-start` and `:on-stop` run once (M7) | medium | unit | part: `stdio/serve!-answers-every-line-and-stops-at-eof`; no CRLF, missing newline or empty input |
| MCP-53 | Tool returns newlines, control characters, U+2028, an emoji, a lone surrogate, 5 MB of text, through real pipes | One line per message; the client reads the same text, or for the surrogate a defined replacement (M7) | high | integration | part: `stdio/tool-output-can-never-break-the-framing`, in process; `stdio/end-to-end-against-the-tutorial-weather-server` has one non-ASCII character |
| MCP-54 | Handler calls `println`; `log!` is called | Only MCP messages on stdout, the log line on stderr (M7). Whether the library must shield stdout from a handler's `println` is unclear | high | integration | part: `stdio/log!-writes-to-stderr-and-never-to-stdout`; no printing handler |
| MCP-55 | Tool sends progress and then works on for 500 ms | The notification is on the pipe before the tool has ended, the response after it (M4, M7) | medium | integration | part: `stdio/notifications-are-written-before-the-response`, the order only |
| MCP-56 | A 3 s tool call, then a second request, a `ping` (older handshake) and a cancellation of the first | All requests are answered, by id; nothing follows a cancelled one (MUST NOT). A prompt answer while a tool runs is unclear: the documents call it vital for `ping`, but describe a serial loop (M7, M8) | medium | integration | none |
| MCP-57 | The client closes its reading end during a response; writing fails | `serve!` ends, `:on-stop` runs, no endless loop (M7) | medium | integration | none |
| MCP-58 | Server with its own `:json` codec | It reads and writes every line, also in legacy mode (M7) | low | unit | `stdio/server-json-codec-frames-the-connection` |

## Older handshake (M8)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| MCP-59 | `initialize` with 2025-11-25, 2025-06-18, 2024-11-05, 2025-03-26, `1900-01-01`, 2026-07-28, a number, no version | A version the transport serves is echoed; otherwise the latest classic one it serves, never 2026-07-28, which has no `initialize` (M8, R6; known 2124) | high | unit | part: `stdio/legacy-initialize-is-answered-locally-not-by-server-handle` echoes 2025-06-18; `stdio/legacy-initialize-falls-back-to-latest-version-when-the-client-omits-one` pins 2026-07-28, against R6 |
| MCP-60 | `initialize` on servers with tools only, resources only, prompts, completions, subscribe, logging and list-changed flags | Capabilities follow what is registered, less what an older client cannot use here: `subscribe`, `listChanged`, `logging` and `extensions` have no counterpart in this transport (M8, R3) | high | unit | none; `stdio/legacy-initialize-is-answered-locally-not-by-server-handle` pins `tools` alone for a server that has resources, against R3 |
| MCP-61 | `initialize` with and without server instructions | `instructions` present, or the key absent (M8, R7; known 2136) | medium | unit | none |
| MCP-62 | `notifications/initialized`; `ping` with ids 0, `"a"` and 9 | No output; an empty result with the same id (M8) | medium | unit | part: `stdio/legacy-notifications-initialized-produces-no-output`, `stdio/legacy-ping-gets-an-empty-result`; id 9 only |
| MCP-63 | Requests with no `_meta`, with only a progress token, and with a complete one | Missing fields are filled, others kept, a complete one is unchanged; progress reaches the client (M8) | high | unit | `stdio/legacy-tools-call-with-no-_meta-at-all-still-reaches-the-tool`, `stdio/legacy-stamp-meta-repairs-per-field-rather-than-replacing-a-partial-_meta`, `stdio/legacy-stamp-meta-leaves-a-well-formed-_meta-untouched` |
| MCP-64 | Whole classic session on the everything server: handshake, all lists, a read, a prompt, a completion, `logging/setLevel`, `resources/subscribe`, end of input | Every advertised capability works; -32601 only for methods that were not advertised (M8, R3) | high | integration | part: `stdio/serve!-with-legacy-handshake?-completes-a-full-classic-session`, tools only |
| MCP-65 | Client of 2026-07-28 on a server with the option set: discover, call, listen | Same replies as without the option (M8) | medium | unit | none |

## HTTP server, headers and Origin (M9)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| MCP-66 | GET, HEAD, PUT, DELETE and POST with a valid request | 405 with `Allow: POST` for the first four; 200 with JSON (M9) | medium | unit | part: `http/only-post-is-accepted`, `http/a-plain-request-answers-json`; GET only |
| MCP-67 | Origin allowed, foreign, `null`, other port, other case, `http://localhost:3000.evil.example`, absent; as set and as predicate; on a request, a notification and a GET | 403 before any handler runs, unless it matches exactly or is absent (M9) | high | unit | part: `http/origin-is-validated-against-dns-rebinding`, `http-client/serve!-rejects-a-forbidden-origin`; one foreign origin on a request |
| MCP-68 | Foreign Origin on a server without `:allowed-origins` | Served, as documented (M9). Unclear: the specification says servers MUST validate `Origin` | high | integration | none |
| MCP-69 | Each standard header missing, different, in another case; `Mcp-Name` encoded, with broken Base64, with cut-off UTF-8 | 400 and -32020 for each missing, different or broken one; names ignore case; an encoded name equals its plain body value (M9) | high | unit | part: `http/a-missing-required-header-is-32020`, `http/a-header-that-disagrees-with-the-body-is-32020`, `http/header-names-are-matched-case-insensitively`, `http/a-header-mismatch-is-http-400-and-32020`; no encoded or broken name |
| MCP-70 | `Mcp-Param-*` missing, different, encoded, nested; `42.0` for 42 | 400 and -32020 on a mismatch; numbers compare as numbers (SHOULD) (M9) | high | unit | part: `http/param-headers-are-validated-against-the-arguments`, `http/a-param-header-mismatch-is-also-400`; no encoded, nested or numeric case |
| MCP-71 | A recognised `Mcp-Param-*` header for an argument that is absent or null in the body | 400 and -32020: a proxy may route on it (M9; docstring of `validate-param-headers!`: "missing, extra or disagreeing") | high | unit | none |
| MCP-72 | `serve!` on a server with an annotated tool and no `:tools-by-name`; a parameter header disagrees | Unclear: the document promises -32020 for any mismatch, the docstring makes this check optional, the specification requires it (M9) | high | unit | none |
| MCP-73 | Bodies: not JSON, empty, `5`, `[]`, a batch, `null`, `params` an array, `_meta` missing; headers correct | 400 with -32700, -32600 or -32602 as on stdio (M3, M9, R5). -32020 for a missing `_meta` is unclear: both rules apply | medium | unit | part: `http/a-malformed-body-is-a-parse-error`, the first |
| MCP-74 | Notification by POST, with matching headers and with a different `Mcp-Method` | 202 without a body; 400 for the mismatch (M9) | medium | unit | part: `http/a-notification-post-is-202-with-no-body`, matching only |
| MCP-75 | Every protocol error code; an unknown method | The documented HTTP status (M9) | medium | unit | `http/error-codes-map-to-the-statuses-the-spec-pairs-them-with`, `http/an-unknown-method-is-http-404` |
| MCP-76 | Tool that logs and reports progress; text with newlines in a notification | SSE with the notifications first and the response last, `X-Accel-Buffering: no`; each event is one `data:` line (M9) | medium | unit | part: `http/a-request-whose-handler-emits-notifications-answers-sse`; no newline in the data |

## HTTP host (M9, M6)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| MCP-77 | `serve!`: 20,000 nested arrays, a tool that fails an assertion, a result JSON cannot hold; then a normal request; JVM and Babashka | Each gets a JSON-RPC error with its HTTP status, not a closed connection or a stack trace; the normal one is served (M9, R5) | high | integration | none |
| MCP-78 | `serve!`: a 1.5 s tool and, 200 ms later, a quick one; a client that never finishes its body and another client; JVM and Babashka | The second client is answered without waiting for the first (M9). The documents do not state it; a listener that one client can block does not serve a network | high | integration | none |
| MCP-79 | 50 parallel clients with distinct arguments; a 10 MB argument; a client that disconnects during a call | Each answer belongs to its request; the large one is served; the others do not notice the disconnect (M9) | medium | integration | none |
| MCP-80 | `serve!` with port 0, a port in use, `:host` default; `:stop!` while a call runs and called twice | Bound to 127.0.0.1 only; the real port returned; an error for a used port; the port is free once `:stop!` returns (M9) | medium | integration | part: `http-client/serve!-round-trips-discover-and-tools-call-over-a-real-socket`, `http-client/serve!-stop-frees-the-port`; no used port, other interface or running call |
| MCP-81 | POST to `/mcp`, `/mcp/x`, `/mcpx`, `/mcp?a=1`, `/other` | `/mcp` served, `/mcpx` and `/other` 404; `/mcp/x` served on the JVM and 404 on Babashka, as documented (M9) | low | integration | part: `http-client/serve!-answers-404-off-its-path`, two paths |
| MCP-82 | Listen against `serve!` through `connect!` | Acknowledgment delivered, then `transport`, since the stream ends there (Known limits) (M6, M9, M13) | medium | integration | part: `http/subscriptions-listen-opens-a-stream-instead-of-answering`, without a socket |

## Header encoding and annotations (M9, M13)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| MCP-83 | Encode and decode ASCII, `""`, outer spaces, CR LF, NUL, emoji, a lone surrogate, text that looks like the marker, `true`, 42 | No control character or non-ASCII byte in the header; decoding gives the value back (M9, M13) | high | unit | part: `http/header-values-round-trip`, `http/ascii-header-values-travel-unencoded`; no empty text, NUL, outer space or lone surrogate |
| MCP-84 | Annotation on a number, an object or an untyped property; empty, with a space, with CR LF; duplicates that differ in case | One reason for each (M13) | high | unit | part: `http/an-annotation-on-a-number-is-rejected`, `http/an-annotation-that-is-not-a-field-name-token-is-rejected`, `http/duplicate-annotations-are-rejected-case-insensitively`; no CR LF, object or missing type |
| MCP-85 | Annotation under `items`, `prefixItems`, `oneOf`, `anyOf`, `allOf`, `not`, `if`/`then`/`else`, `$defs`, `additionalProperties`, at any depth; a property named `x-mcp-header`; the key inside `default`, `const` or `enum` | A reason that names each misplaced one, and no header for it; none for the last two, which are data (M13, R4) | medium | unit | none; `http/annotations-reached-only-through-non-properties-branches-are-invisible` pins an empty report, against R4 |
| MCP-86 | Client gets a tool list with one tool annotated `X\r\nEvil: 1` and one good tool, and calls both with `:tools-by-name` | The bad tool is left out or refused with a typed error, and no request carries the injected header; the good one works (M13). The specification says MUST; the documents do not say who does it | high | unit | none |
| MCP-87 | Call with nested, absent and null annotated arguments | One header per present value (M13) | medium | unit | `http/header-values-come-only-from-arguments-that-are-present`, `http/constructor-annotations-remain-statically-reachable` |

## Client (M10)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| MCP-88 | Any request, with and without `:advertise-client-info?`, log level and progress token | Version, capabilities and client info on each; the options only on the request that has them (M10) | high | unit | `client/every-request-carries-the-required-meta`, `client/client-info-can-be-suppressed`, `client/opt-ins-are-per-request` |
| MCP-89 | Error answers with each protocol code and one unknown code | The documented `:type`, with `:code` and `:data` (M10) | high | unit | `client/error-responses-become-typed-exceptions`, `client/a-server-error-throws-through-the-client` |
| MCP-90 | Tool answers with `isError` | The result is returned, not thrown (M10) | high | unit | none |
| MCP-91 | Answers: no `resultType`, an unknown one, nil, an array, neither result nor error, an error without code or message | The first counts as complete; the others throw a typed error. The specification calls an unknown `resultType` invalid (M10, R13) | medium | unit | part: `client/result-of-backfills-an-absent-result-type`, `client/result-of-rejects-a-malformed-response`; no unknown type, and no error `:type` checked |
| MCP-92 | `list-all-tools!`: three pages, `nextCursor` `""`, a server that always returns the same cursor | All pages; the empty cursor is followed; the endless one stops with an error (M10). The bound is not documented | medium | unit | part: `client/list-all-follows-every-cursor`, normal pages |
| MCP-93 | `probe!` against a modern server, -32022, other codes, a transport that throws, one that returns nil | `:modern`, `:modern` with versions, `:legacy` for the rest (M10) | medium | unit | part: `client/probe-classifies-a-modern-server`, `client/probe-classifies-a-modern-server-that-refuses-the-version`, `client/probe-falls-back-for-anything-else`; no nil answer |
| MCP-94 | One client used by 20 threads for 200 calls, over stdio and over HTTP | Ids are unique and each caller gets its own answer (M10, M12, M13) | high | integration | part: `client/ids-are-minted-per-send-and-never-reused`, one thread |

## Stdio client and child process (M12)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| MCP-95 | Discover, list and call against a real child | Results as from the server; its stderr goes to `:on-stderr` (M12) | high | integration | `stdio/end-to-end-against-the-tutorial-weather-server` |
| MCP-96 | `:close!` on a child that exits at end of input; `:close!` twice | Exit code 0, no process left; the second call does no harm (M12) | high | integration | part: `stdio/a-server-exits-when-its-stdin-closes`; closed once |
| MCP-97 | `:close!` on a child that ignores end of input, and on one that ignores SIGTERM too | Returns within a bounded time and the child is gone: terminate, then kill (M12; stdio Shutdown, step 3) | high | integration | none |
| MCP-98 | Child that has died before a request, dies while one waits, or cannot be started; `:send!` after `:close!`; `:close!` on a dead child | `transport` with the original exception as cause, never a hang; `:close!` just returns (M12; error table) | high | integration | none |
| MCP-99 | Child writes a line that is not JSON, then the answer; an answer to another id; a notification whose callback throws | Defined and typed: never the wrong answer, and the next request still works (M12). Skip or throw on the bad line is unclear | medium | integration | none |
| MCP-100 | `cancel!` and `:close!` from a second thread while a listen or a slow call holds `:send!` | The cancellation reaches the child at once and the waiting `:send!` returns (M12, M13; docstring of `cancel!`: "on stdio and on HTTP") | high | integration | none |
| MCP-101 | Child writes 1 MB to stderr before it answers; no `:on-stderr`, and one that throws | The child never blocks on its stderr; the answer arrives (M12) | medium | integration | none |

## HTTP client (M13)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| MCP-102 | Notification sent while the server holds back the response | `:on-notification` runs first; nothing after the response is read (M13) | high | integration | `http-client/a-notification-is-delivered-before-the-response-arrives` |
| MCP-103 | Listen stream: live changes, then the closure response | Changes arrive live; `:send!` returns the closure (M13) | high | integration | `http-client/listen-delivers-notifications-live-then-closes-gracefully` |
| MCP-104 | `cancel!` and `:close!` during an open listen stream | `:send!` returns nil and the server sees the disconnect (M13) | high | integration | `http-client/cancelling-a-listen-closes-its-connection` |
| MCP-105 | `cancel!` and `:close!` while a call still waits for headers, or while its JSON body arrives; also through `call-tool!` | The same: the document says "every in-flight request" (M13). What `call-tool!` returns then is unclear | high | integration | none |
| MCP-106 | Connection refused, unknown host, reset before the headers, reset inside a JSON body, inside an SSE stream, stream ended early, empty body | `transport` with the original exception as cause where there is one; `:timeout? true` on none of them (M13, R1) | high | integration | part: `http-client/a-stream-cut-off-mid-body-is-a-transport-error`, `http-client/a-stream-that-ends-before-responding-is-a-transport-error`, `http-client/an-empty-body-is-a-transport-error`; not refused, unknown host, or a reset outside SSE |
| MCP-107 | Headers later than `:timeout-ms`; a stream longer than it; nil; 0 | `transport` with `:timeout? true`; the stream lives; nil waits; 0 is `invalid-options` (M13) | high | integration | `http-client/a-server-that-never-answers-is-a-timed-out-transport-error`, `http-client/a-listen-stream-outlives-the-request-timeout`, `http-client/timeouts-default-to-the-sdk-values-and-reach-the-http-fn` |
| MCP-108 | Answers: HTML with 502, 204 to a notification, a JSON answer with another id, an array, an SSE event that is not JSON | A typed error with the HTTP status; never another request's answer as the result (M13, R13). Accepting 204 is unclear | medium | integration | none |
| MCP-109 | `:on-notification` throws | The exception reaches the caller, the connection is closed, the next request works (M13) | low | integration | none |
| MCP-110 | Injected `:http` and `:json`; bad values of either | Every POST and body goes through them; `invalid-options` (M13) | medium | unit | `http-client/injected-http-carries-every-post`, `http-client/injected-json-on-both-ends`, `http-client/invalid-http-option-is-rejected`, `http-client/injected-json-client-errors-are-mcp-types` |
| MCP-116 | `connect!` with a marker secret in an `Authorization` header: a value with a newline, a refused connection, a timeout, a 401; a URL with userinfo, and one that cannot be parsed | The marker is nowhere in message, `ex-data` or any cause; the bad value and the URL with userinfo are refused before any request with a typed error (M13, R9, R10). Which MCP type this is: unclear, there is no `invalid-credentials` | high | unit | none |

## Examples (M14)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| MCP-111 | Everything server: list tools, resources, templates, prompts | 16, 107, 3 and 4 (M14) | low | unit | part: `examples/resources-paginate-but-tools-do-not`; templates and prompts are not counted |
| MCP-112 | Every everything tool with good arguments, and each argument missing, of the wrong type, or far out of range (`steps` 1e9 or `"x"`, `duration` -1) | The documented text; -32602 or `isError` for bad input, in bounded time (M14) | medium | unit | part: `examples/tools-that-map-straight-across-from-the-reference-server`; five bad inputs, none for the long operation |
| MCP-113 | Read dynamic resources `1`, `9999`, `0`, `-1`, `1.5`, `1abc`, `01`, 30 digits | Served for a positive integer, -32602 for the rest (M14) | medium | unit | part: `examples/generated-resources-are-a-pure-function-of-their-inputs`; 3, 4, 9999 and 0 |
| MCP-114 | `-main` of each example in a child process; everything also with `--http`; register, listen, touch over stdio | Discover works, stdout is clean; the listener gets the update; the process ends at end of input (M6, M7, M14) | medium | integration | none; `tools.agents.mcp.stdio-child` runs the weather server, not its `-main` |
| MCP-115 | Weather: alerts, forecast, failed fetches; search: result, bad status, transport failure | The tutorial's and the original's texts (M14) | low | unit | `examples/get-alerts-covers-the-three-branches`, `examples/get-forecast-error-paths-mirror-make-nws-request`, `examples/search-reports-a-transport-failure-the-same-way-the-ts-original-did` |
| MCP-117 | Search example with `SEARXNG_URL` unset, set, and set to the empty string | The default, the value, the default (M14, R14) | low | unit | none |
