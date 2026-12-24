# QA scenarios

These files list what the library must do, one scenario per row, so that a change can be checked against the requirements and not only against the tests that happen to exist. The requirements are in [features](../features.md); a row says how to see whether one of them holds. 243 rows: [core](core.md) (shared code, Gemini, TypeSafe, fusion), [anthropic](anthropic.md), [openai](openai.md), [mcp](mcp.md).

## Columns

- **ID**: `CORE`, `ANT`, `OAI` or `MCP` and a number. An ID is never used again and never renumbered, so there are gaps.
- **State and action**: the starting state and what is done. A list of values is one table-driven test.
- **Expected**: what a caller or the other side sees. In parentheses the feature (C, A, O, M) and the ruling (R, below) it comes from. "Open:" marks a point nobody has decided.
- **Risk**: high for lost data, a leaked secret, a wrong request or a hang; medium for a wrong result the caller can see; low for the rest.
- **Layer**: unit, or integration when it needs a socket, a file or a process.
- **Covered by**: tests whose assertions fail when the behaviour breaks. "part: … not: …" names what they leave out; "none" means no test. `a/b/x` is the test `x` in `test/tools/agents/a/b_test.cljc`.

Every row holds on the JVM and on Babashka: `script/test-all.sh` runs all suites on both, so no row says so again.

## Keeping them current

- New behaviour: add a row with the next free number of its area and its feature ID. Shared behaviour goes into core once; another area gets a row only for what its own code adds.
- Changed behaviour: change the row in the same commit as the code and the document.
- New test: name it in the row only if it fails when the behaviour is broken on purpose, and shorten the "not:" list. Renamed test: rename it here.
- A row that goes away moves to the table of merged and dropped IDs.
- A decision between two documents, or between a document and the code: add it to the rulings, and cite it in the row.

## By hand

CORE-118 has no test in the gate, because its run takes three times as long as the suites. On macOS, `./script/isolation.sh [REV]` runs all suites with a clean environment and twice at once with fake values for the variables `src` names. A sandbox kills a process that connects beyond loopback or looks up a name. Listening sockets are sampled every second, so a short-lived one can be missed. Last run, 2026-12-24 at 0e42ae0: exit 0, equal counts in all three, 12 live tests skipped in each, no listener beyond loopback.

## Rulings

Decisions made where the documents, the code and the vendors' SDKs disagreed. Missing numbers changed only a document or were replaced.

| Ruling | Rule |
|---|---|
| R1 | MCP over HTTP: every failure to get an answer is `transport` with the original exception as cause; `:timeout? true` only for a timeout. |
| R3, R38 | The older `initialize` reply advertises tools, resources, prompts and completions as registered; never `subscribe`, `listChanged`, `logging` or `extensions`. |
| R4 | `validate-x-mcp-headers` reports an annotation it cannot reach. |
| R5 | MCP: text that is not JSON is -32700; JSON that is no request, a batch included, -32600; a bad `params` or `_meta` -32602; a notification gets no reply; the next line is always answered. |
| R6, R37 | `initialize` echoes 2025-11-25, 2025-06-18, 2025-03-26 and 2024-11-05; anything else gets 2025-11-25. Batches of 2025-03-26 are refused, a documented limit. |
| R7 | `instructions` is in the `initialize` result when the server has them, else the key is absent. |
| R9 | No message, `ex-data` or attached cause contains a key, token or vault secret. A credential that cannot be a header value is `invalid-credentials` before any request, checked at each attempt for a source. |
| R10 | Loopback means the parsed host is localhost, in 127.0.0.0/8 or ::1. A URL with userinfo is refused where a credential would go to it, and the refusal does not print it. |
| R11 | The request loop does not retry a failed token exchange or refresh: one exchange per attempt, two for a 401; a refresh token is posted once. |
| R12 | An id or name in a path is refused when it is empty, no string, `.` or `..`; everything else is percent-encoded. For Gemini model names see R122. |
| R13 | A 2xx body that is JSON of the wrong shape gives `invalid-response` or the client's nearest type. `request!` returns whatever was decoded. |
| R14 | An environment variable set to the empty string is unset. |
| R15 | Anthropic: `:api-key` with `:auth-token` is allowed and the key wins. |
| R16 | Anthropic: a cleartext base URL with only the default profile throws `profile`; errors of the default profile file are swallowed. |
| R17 | Keyword conversion: a response key that would not survive the round trip stays a string; two spellings of one field, or a namespaced keyword, in a request throw `invalid-argument`. |
| R18, R58, R119 | `await-resumed` looks back to the previous idle or terminal status. With another end the history counts as part of the awaited turn. A user event that starts work after the last idle means waiting; an interrupt does not. At a `requires_action` only a tool result or confirmation does: with a message, sent before or after that idle, the idle is returned, so that the caller learns which calls to answer. |
| R19 | A caller's `anthropic-beta` header is joined with the flags the library needs. |
| R20 | `await-idle` returns the event on `requires_action`. |
| R21 | A 2xx token reply that cannot be used is described, never quoted; another status shows the documented fields and 256 characters. |
| R22, R59 | Accumulating a message: an index gap, a repeated start or a delta for a block never started throws; missing usage or stop reason keeps the earlier value; events after `message_stop` change nothing. |
| R24 | An interruption cancels the exchange, reaches the caller as InterruptedException, and nothing is sent again. |
| R25 | A request that cannot be built is a typed error without header values, never retried. What an injected `:http` throws is a connection error and retried. |
| R26 | JSON is strict both ways: no text after the value, no number outside RFC 8259 or beyond a double, no NaN, no two equal keys; a lone surrogate is escaped; a keyword's namespace is dropped; nesting has a limit (R71). |
| R27 | After `close!` no event reaches the reducer, and the outcome is `:cancelled`. |
| R28 | `:timeout-ms` also bounds the body of a non-2xx answer to a stream request; only a 2xx stream is untimed. |
| R29 | Token cache: a waiter does not see another thread's interruption; a source that asks itself gets a typed error; a clock behind the time of the fetch makes the token stale. |
| R30 | A source without a usable token gives `invalid-credentials` and no request. |
| R31 | Gemini `models-list-all` follows the token past an empty page. |
| R32 | `fuse`: a result without text keeps its status but adds nothing to the answer; without any text `fuse` is `:error`. |
| R33 | A Gemini model name that is empty or has `..`, `?` or `&` is refused before a request. |
| R34 | A caller value in a part header cannot have control characters. Numbers an option cannot use, such as infinities, are `invalid-options` at construction. |
| R35 | An error reply to a message whose id cannot be read has no `id` member, because the MCP schemas type it as an optional string or number. |
| R36 | MCP client: a request that cannot be built, a bad credential and userinfo are `invalid-options`; an answer the protocol does not allow is `protocol-violation`; a cause is attached only when it cannot hold a secret. |
| R39 | MCP server: without `:allowed-origins` a non-loopback Origin gets 403, a request without Origin is served; `:any` turns the check off. |
| R40 | Parameter-header annotations come from the server itself; `:tools-by-name` overrides them. A header without its argument is -32020. |
| R41 | Checks over HTTP run in the order body shape, headers against body, version. |
| R42 | A `{var}` in a template matches one non-empty segment without `/`, never `.` or `..`, and is passed on percent-encoded. An operator such as `{+path}` is refused, since no document needs it. |
| R43 | While a handler runs, `*out*` is stderr. Any Throwable from a handler, or from encoding its result, becomes an error answer. |
| R44 | The stdio server is serial: a ping or cancellation waits for the running tool. Accepted limit, no row. |
| R45 | `:close!` and `cancel!` work at any moment and end the blocked call. A child that ignores the end of its input is terminated after a documented grace period, then killed. |
| R46 | A repeated cursor stops `list-all` with `protocol-violation`; `:page-size` is a positive integer; a cursor past the end gives an empty page. |
| R47 | A tool map without `content` gets `[]`; equal URIs and unusable templates are refused; logs need the declared capability; a second listen with an id in use is -32600; a stdio client skips a line that is not JSON; any 2xx answers a notification; the listen filter is required, as in the schema. |
| R48 | An empty webhook secret counts as not given; a `whsec_` secret that is no strict base64 or decodes to nothing is `invalid-webhook-secret`. This departs from the SDK on purpose. |
| R49 | OpenAI: a wait above 120 s stops the retry before `x-should-retry` is read. |
| R50 | Chat tool calls and choices are merged by index and returned in index order. |
| R51 | The deadline of a poll or wait bounds the whole call, each request included; at least one poll is made. |
| R52 | `poll-root-turn` follows the pages until it finds the root turn or passes `:after`. |
| R53 | The exchange's `error_description` is the message, with tokens in it masked; nothing else of the body is shown. |
| R54 | Malformed base64, or bytes left over, in an embedding or image is `invalid-response`. |
| R55 | An upload without `purpose`, or of a file that cannot be read, is `invalid-request` before a request. |
| R56 | 200 MiB and 5 MiB are bounds of the API; the client does not check them. |
| R57 | An entry that is no map in batch input is refused with its position; only a 2xx of a metadata server is a token; an unusable retry header is ignored; an explicit blank key, token or base URL is refused at construction. |
| R60 | What an injected `:http` writes into its own exception is its own responsibility. |
| R61 | A process killed while it writes credentials can leave a temporary file of mode 0600 beside them. Accepted limit. |
| R63 | `:max-retries` outside Anthropic: negatives become 0, fractions are cut, no number gives the default; NaN, infinities and values beyond a long are refused, after `assoc` too. |
| R64 | Responses accumulator: parts are kept by index and never padded; a negative or fractional index is `invalid-response`. |
| R65 | Poll and wait deadlines run on a monotonic clock; an injected `:now-fn` keeps its meaning. |
| R66 | A final answer that arrives after the deadline is returned. |
| R67, R72 | A request with an InputStream as its body or a part is sent once by every client: no retry, no second attempt after a 401. It is not refused, and the documents say so. |
| R68 | At its limit `wait-for-idle-status` returns nil and `files-wait-for-processing` throws `wait-timeout`, as documented. |
| R69 | MCP: a cancelled or closed `:send!` returns nil, a client function such as `call-tool!` ends with a typed error; a cursor for a list that is not paged is -32602; `.` and `..` are recognised percent-encoded too; a late answer to a cancelled request is skipped. |
| R70 | MCP client: a tool with an invalid header annotation is left out of tool lists, and a call of it is `invalid-options`. |
| R71 | JSON may be nested exactly 1,000 levels, reading and writing, on every thread of both runtimes. |
| R73 | Every list-all function stops with `invalid-response` or its nearest type when a page token or cursor comes back that it has already followed. |
| R74, R89 | A request that cannot be built is blamed on what is wrong, in every client: a credential header is `invalid-credentials`; a base URL unusable by itself, or Gemini's `:api-version`, `invalid-options`; anything else `invalid-request`. |
| R75, R92 | One helper reads every error body, and never for longer than the time left, also when closing the body blocks. |
| R76, R96 | `serve!` takes bodies up to `:max-body-bytes`, 4 MiB by default on both runtimes; a larger one gets 413 with a JSON-RPC error and reaches no handler. |
| R77, R97 | `serve!` runs handlers in parallel on both runtimes, before JDK 24 on 200 platform threads at most; `:stop!` ends them and may be called twice. |
| R78 | A notification over HTTP whose header contradicts its body gets 400 with -32020; a missing header is accepted. |
| R79 | An Anthropic token lifetime of 0 or less is accepted: the token serves the request at hand and is not used again. |
| R80 | A client `:base-url` with userinfo is `invalid-options` in every client; a URL of a credential source keeps that source's type. |
| R81 | A `user_oauth` refresh that has begun runs to its end once, whoever is interrupted, and all callers share its result. |
| R82, R98 | A caller's header replaces the client's own in any letter case; a vector gives one header per element. The MCP client refuses headers the protocol computes as `invalid-options`. |
| R83 | What is checked when a client is built is checked again at each request, since `assoc` on a client is documented. |
| R84 | OpenAI: a subject token goes only to https or loopback, and an exchanged token no header can carry is refused and never cached. |
| R85 | A token endpoint's answer is a success only with a 2xx status. |
| R86 | OpenAI functions whose document promises an object throw `invalid-response` for other JSON; `request!` returns what it decoded. |
| R87 | A stream frame with blank data is skipped; an HTTP error leaves `wait-for-idle-status` whatever its limit. |
| R88 | A fetched token no header can carry goes to the callers of that fetch, whose client refuses it, and is not kept. |
| R90 | The `:path` of `request!` begins with `/`; anything else is `invalid-request` before a request. |
| R91 | `fuse`: an interruption of the caller propagates; an InterruptedException a provider throws by itself is only that provider's error. |
| R93 | Gate: main's version of `deps.edn` and `bb.edn` judges a commit too, so a change its checks refuse takes two moves of main. |
| R94 | Gate: of all deletions of main only the git subcommand `pack-refs` passes; a spelling of main in other case is refused; replacement objects are ignored. |
| R95 | Gate: main may go back to a red commit inside a merged branch. Accepted limit. |
| R99 | stdio client: notifications are handled one at a time and in order, before the answers that follow them; a handler may call `:send!` or `:close!`. |
| R100 | `:close!` and `:stop!` do their whole work for an interrupted caller and set its flag again; a second call repeats no old exception. |
| R101 | An interrupted MCP `:send!` throws InterruptedException with the flag cleared; a cancel or close never clears an interruption of somebody else. |
| R102 | stdio client: unread messages do not hold up a write, and a server that has exited ends the waiting requests soon, also when a child of it holds its stdout. |
| R103 | MCP over HTTP: a `:send!` during or after `:close!` returns nil or throws `transport`; it never stays open. |
| R104 | MCP over HTTP: a cancellation that fails on its connection is posted once more, then throws `transport`. |
| R105 | OpenAI: a retry header or webhook timestamp of more than 64 characters is not read: the wait is ignored, the webhook refused. |
| R106 | A header value holds only visible ASCII, spaces and tabs, a credential no tab either. Everything else is refused in every client, naming the header and not the value: the JDK would send `?` for U+0080 to U+00FF. |
| R107 | Chat accumulator: a chunk whose `choices` is no array, or with a part of the wrong type, is `invalid-response`, never an untyped exception. |
| R108 | Anthropic `retry-after`: decimal digits with an optional leading `+`, fraction and exponent. A negative value, and Java's own spellings such as `5d` or `0x1p3`, are ignored. |
| R109 | A schema builder refuses two keys of one map with the same name, such as `"a"` and `:a`. |
| R110 | Anthropic renderer: control characters are shown as escapes; only a line end in text content breaks the line, inside the box. |
| R111 | What JSON reads (R71) the functions that walk data also take, on a thread with the default stack: no recursion over the depth of the data. |
| R112 | `:query` goes before a `#fragment` of the URL, and the fragment is not sent. |
| R113 | `:http` and `:json` are checked at each request too, in all four clients: a bad one put on a client with `assoc` is `invalid-options` before any I/O. |
| R114 | The test runner lets no request leave the machine unless a `*_LIVE` variable is 1, also when a suite is started directly. A test on the built-in transport names a loopback base URL. |
| R115 | MCP: a `:log!` value JSON cannot hold is the tool's own failure on stdio, and a 500 with -32603 over HTTP, where notifications are written with the response. Accepted limit. |
| R116 | nil as `:http` or `:json` put on a client with `assoc` means the built-in one, in all four clients; in the options of the constructor it is `invalid-options`. |
| R117 | A `user_oauth` refresh counts as ended only when it ended with a token: a caller that saw one running which then failed gets its error, never the token it wanted replaced. |
| R118 | MCP: an encoded header value is strictly the Base64 of UTF-8 text, else `invalid-base64` and 400; missing padding is accepted. |
| R120 | A JSON integer of more than 4,300 digits is a parse error at once, as in Python, and the message does not quote it. A number with a fraction or an exponent has no limit, since reading it is linear, and neither has a written number. |
| R121 | `schema/object` takes a sequence of `[name schema]` pairs as well as a map; two of one name are refused (R109). |
| R122 | A `/` in a Gemini model name goes out as it is, as in python-genai, so that a gateway that routes on provider/model works. Each segment between slashes is percent-encoded; an empty one, `.` and `..` are refused. |
| R123 | A finite timeout above 1e15 ms, such as `Long/MAX_VALUE`, is cut to 1e15 in every client and in `http/request!`. NaN, infinities, zero, negatives and what is no number are refused. |
| R124 | The Anthropic `refresh_token` grant takes any 2xx answer with a usable token, as the exchange does (R85), so that a 201 with a rotated token does not lose the login. |

## Open

Printing a client map shows its key. Whether it should is a design question for the owner; no row tests it.

## Merged and dropped IDs

The first review joined 176 rows into others and dropped 4.

Added after the review: ANT-91, ANT-92, MCP-118.

| Area | Merged (old → row that has it now) |
|---|---|
| Core | CORE-4, CORE-5 → CORE-3; CORE-8 → CORE-7; CORE-12, CORE-15 → CORE-9; CORE-17 → CORE-16; CORE-18 → CORE-20; CORE-56 → CORE-22; CORE-28, CORE-31 → CORE-24; CORE-27 → CORE-26; CORE-40 → CORE-29; CORE-34, CORE-83 → CORE-32; CORE-35 → CORE-33; CORE-39 → CORE-38; CORE-43, CORE-44 → CORE-42; CORE-45 → CORE-46; CORE-48 → CORE-47; CORE-51, CORE-99, OAI-28 → CORE-50; OAI-29 → CORE-54; OAI-26 → CORE-55; CORE-58, CORE-62 → CORE-57; OAI-37 → CORE-59; CORE-61 → CORE-60; CORE-66 → CORE-65; CORE-72 → CORE-67; CORE-68, CORE-70, CORE-71 → CORE-69; ANT-22, OAI-54 → CORE-77; CORE-79 → CORE-78; CORE-80 → CORE-81; CORE-103 → CORE-87; CORE-89, CORE-90 → CORE-88; CORE-93 → CORE-92; CORE-96 → CORE-95; CORE-104 → CORE-100; CORE-102 → CORE-101; CORE-106, CORE-107 → CORE-105; CORE-110, CORE-111, CORE-112 → CORE-109; CORE-114 → CORE-113; CORE-117 → CORE-116; CORE-119, CORE-120 → CORE-118 |
| Anthropic | ANT-23 → ANT-3; ANT-71 → ANT-7; ANT-11 → ANT-10; ANT-13, ANT-15 → ANT-14; ANT-26 → ANT-25; ANT-70 → ANT-27; ANT-29, ANT-30 → ANT-28; ANT-32, ANT-33 → ANT-31; ANT-21, ANT-37 → ANT-35; ANT-41, ANT-42 → ANT-38; ANT-44 → ANT-40; ANT-47 → ANT-46; ANT-57, ANT-63 → ANT-48; ANT-56 → ANT-53; ANT-55 → ANT-54; ANT-64 → ANT-59; ANT-62 → ANT-61; ANT-69 → ANT-68; ANT-76 → ANT-72; ANT-74 → ANT-75; ANT-79 → ANT-78; ANT-83 → ANT-82; ANT-88 → ANT-84; ANT-86, ANT-87 → ANT-85; ANT-90 → ANT-89 |
| OpenAI | OAI-27 → OAI-4; OAI-7, OAI-8 → OAI-6; OAI-10, OAI-11 → OAI-9; OAI-14 → OAI-13; OAI-18 → OAI-17; OAI-20, OAI-25 → OAI-19; OAI-21, OAI-23, OAI-24 → OAI-22; OAI-31 → OAI-30; OAI-39 → OAI-32; OAI-36 → OAI-34; OAI-41 → OAI-40; OAI-45 → OAI-44; OAI-51 → OAI-48; OAI-50 → OAI-49; OAI-53 → OAI-52; OAI-64 → OAI-56; OAI-60 → OAI-61; OAI-63 → OAI-62; OAI-65 → OAI-66; OAI-68, OAI-69 → OAI-67; OAI-12, OAI-59, OAI-70, OAI-78 → OAI-71; OAI-73 → OAI-72; OAI-77 → OAI-74; OAI-80, OAI-81 → OAI-79; OAI-85 → OAI-84; OAI-89 → OAI-88; OAI-93 → OAI-90 |
| MCP | MCP-3, MCP-23 → MCP-2; MCP-5, MCP-9, MCP-77 → MCP-8; MCP-11 → MCP-10; MCP-13, MCP-18, MCP-19 → MCP-12; MCP-15, MCP-16 → MCP-14; MCP-21, MCP-22 → MCP-20; MCP-27, MCP-55 → MCP-25; MCP-28 → MCP-26; MCP-30 → MCP-29; MCP-32 → MCP-31; MCP-36, MCP-37, MCP-38 → MCP-34; MCP-40 → MCP-39; MCP-42 → MCP-41; MCP-45 → MCP-43; MCP-50 → MCP-49; MCP-48, MCP-57 → MCP-52; MCP-60, MCP-61 → MCP-59; MCP-62, MCP-65 → MCP-63; MCP-74 → MCP-66; MCP-68 → MCP-67; MCP-71, MCP-72 → MCP-70; MCP-75 → MCP-73; MCP-82 → MCP-76; MCP-79 → MCP-78; MCP-81 → MCP-80; MCP-87 → MCP-83; MCP-85 → MCP-84; MCP-90, MCP-91 → MCP-89; MCP-101 → MCP-95; MCP-97 → MCP-96; MCP-103, MCP-109 → MCP-102; MCP-100, MCP-105 → MCP-104; MCP-58 → MCP-110; MCP-111, MCP-113 → MCP-112; MCP-117 → MCP-115 |

| Dropped | Reason |
|---|---|
| CORE-14 | Both runtimes run the same parser, and no document or ruling promises which of two equal members is kept |
| CORE-30 | "may fail once" cannot fail as a test; that a client retries a transport failure is in CORE-32, OAI-16 and ANT-35 |
| CORE-115 | Every row already runs on both runtimes with the same assertions, which find more than a printed table of the same inputs |
| MCP-56 | The stdio server is serial by decision (R44): a ping or cancellation waits for the running tool, and the document states the limit; answers by id are in MCP-51 |
