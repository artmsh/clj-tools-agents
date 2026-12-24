# clj-tools-agents features

clj-tools-agents serves a Clojure programmer who wants to call language models, run vendor-hosted agents, or write and use MCP servers from the JVM or a Babashka script without adding a dependency. It was founded on 2026-08-30 by merging two earlier repositories into "Single repo, single base namespace tools.agents (.anthropic / .openai), one CI run" (`f8b71eb`), and has grown since from what programs built on it were missing. The person who maintains it is its developer. Scope: JVM Clojure 1.12, or Babashka 1.12.206 and later.

This file says why each behaviour exists, what a tester can check, and where it stops. The library documents say exactly how it behaves, and they win where the two disagree: [divergences](divergences.md) for differences between the provider clients, and the document named at the head of each section. No Lathe tutorial or OpenSpec root stands behind the project; the behaviour is modelled on the vendors' Python SDKs and on MCP revision 2026-07-28.

Every line completes the sentence **"As a user I want to …"**, except under "Checking the library", where it is **"As the developer I want to …"**. The parentheses at the end of a line name its origin: a commit in this repository, an issue `#n`, or a session directive (`session MM-DD`, 2026). In a chain `A → B`, B replaced A and the line describes B.

A figure marked **main** was measured at `aee41ea` on 2026-12-24 with JDK 27.0.1.1, Clojure CLI 1.12.8 and bb 1.13.231. Other figures are the defaults set in the code. What the library does not do, and where its documents disagree, comes at the end, so that an intention is not read as a guarantee.

## Terms

| Word | One meaning | The other |
|---|---|---|
| client | a provider record from `anthropic/client`, `openai/client`, `gemini/client` or `typesafe/client` | an MCP client, a plain map from `mcp.client/client` |
| credential | what authenticates a request: API key, bearer token, or a `:credential-source` that refreshes one | a secret stored in a vendor's vault for a hosted agent to use |
| agent | a configuration saved at the vendor (`agents-create`) | the hosted program that a session runs from it |
| event | one decoded message of a model stream | one entry in a hosted session's history, sent or received |
| timeout | `:timeout-ms`, a deadline for the response (for a stream, its headers) | the polling deadline of a `wait-*` or `poll-*` function |

## Core: shared behaviour, Gemini, TypeSafe, fusion

Details: [README](../README.md), [divergences](divergences.md), [gemini](gemini.md), [typesafe](typesafe.md), [fusion](fusion.md).

### Every provider client

- **C1** run the same code on the JVM and Babashka with no dependency, in order to use one library in services and in scripts. Each public function gives the same result on both. HTTP goes through one `http/request!`, pinned to HTTP/1.1 because an HTTP/2 upgrade offer to a cleartext reverse proxy came back as an empty 502. It returns any status, throws only when no response arrived or the request cannot be built, and does not follow redirects. (`f8b71eb`, `83237b6`, #20, `71547e5`, #51)
- **C2** have JSON keys arrive and leave exactly as the vendor writes them, in order to read the vendor's documentation without a translation table. Decoded objects have string keys, and integers stay integers. JSON is strict both ways: whatever RFC 8259 does not allow, and nesting beyond 1,000 levels, is a typed error of the calling library on read and on write, and an encoding error names the class of a value but not the value. Only the Anthropic agent, vault and session functions convert keys (A15). (`7322b7f`, #11, `b69f829`, `399ee81`)
- **C3** supply my own HTTP function and JSON codec with `:http` and `:json`, in order to add headers, record traffic or use a faster parser. An invalid value is refused when the client is built. A few internal uses, such as credential files, keep the built-in codec; the README lists them. (`9d4cdfb`, `3d4a3fd`, #10)
- **C4** have a stalled server give up by itself, in order not to hang a program. Connecting is limited to 5 s and a response to 600 s; `nil` removes either limit, and an expired one is reported with `:timeout? true` and retried. A stream is timed until its headers arrive, and an error answer to it until its body is read; a stream that stalls later waits until `close!`. (`cc2d767`, `442ca51`)
- **C5** have temporary failures retried within a fixed budget, in order to survive rate limits and dropped connections. `:max-retries` counts retries, and headers are rebuilt for each attempt. Which statuses count, the delay and the default count follow each vendor's SDK, so they differ by client. Never sent again: a call whose thread was interrupted, which throws that `InterruptedException`, a request that cannot be built, and a body read from an `InputStream`. (`471e72a` → `f1bcb4b`, #50, `841f517`, `16f8e5c`)
- **C6** use credentials that expire, in order to work without long-lived keys. A `token-source` refreshes before expiry, lets one caller fetch while the others wait, does not cache a failed fetch, and after a 401 discards the token and retries once outside the budget. When the fetching caller is interrupted, a waiting one fetches again. A source without a usable token throws, and nothing is sent. (`d68c3b5`, #34, `75ceacd`)
- **C7** read a streamed answer as a reducible of decoded events, in order to show text as it is written. The request is sent when the function is called and retried only before the first byte. The connection closes at the end, on early termination and on an exception, and a second reduce throws `consumed`. (`ce1cfd1`, #42, `a9e1493`, #21)
- **C8** tell a complete stream from a cut one, in order not to treat half an answer as whole. A truncated body is not an error by itself, so each client has a completeness check, and `stream/outcome` says how reading ended. `close!`, from any thread, ends the reduce with the events delivered so far; none follows it, also none already read, and the outcome is `:cancelled`. (`a9e1493`, #12, `e530154`)
- **C9** have an error event inside a stream thrown as a typed exception in every client, in order to handle it like any other API error. Events before it have already reached the reducer. (`cdcffaa`, #46)
- **C10** catch errors by a flat `:type` keyword with the status and body beside it, in order to handle failures without exception classes. Missing or unusable credentials and invalid options throw before any request, and no error of the library shows a credential. (`f8b71eb`, `16f8e5c`, `b94ec85`)
- **C11** build tool schemas with `tools.agents.schema`, in order to avoid hand-writing nested string-keyed maps. The result is a plain JSON Schema map. The constructors do not validate it, and `:required` must be given explicitly. (`e780718`, #45)

### Gemini and TypeSafe

- **C12** generate content, count tokens and list models with Gemini, in order to use it beside the other providers. The model is an argument rather than a request key, request keys are camelCase, `GOOGLE_API_KEY` wins over `GEMINI_API_KEY`, and `output-text` returns `nil` instead of throwing, all because python-genai does so. A model name that would address another endpoint is refused. `models-list-all` follows every page token once and throws when one comes back. (`97cea99`, `de86e82`, #58)
- **C13** stream Gemini content and join the chunks into one response, in order to read it with the same accessors. `stream-complete?` looks for a finish or block reason, since Gemini sends no closing event. The test stream is synthetic, not captured from Google. (`c33358c`, #24)
- **C14** ask TypeSafe typed questions about a state and read `answer`, `choice` and `probabilities`, in order to get a probability for each option in place of prose. The accessors return `nil` for a missing answer, `probabilities` also for the question types without any. Only `TYPESAFE_API_KEY` is read from the environment, so another vendor's key is never sent to TypeSafe. Streaming, multipart images and refreshable credentials are not offered. (`0d99f19`, #57, `373bebf`, session 10-20)

### Several providers at once

- **C15** send one prompt to several providers concurrently and get the answers in the order I listed them, in order to compare or combine them. `fuse` joins the texts with fixed formatting and no judge model; an answer without a text adds nothing. (`b36e5fe`, #6 → `d16a0f6`, #8)
- **C16** lose only the provider that failed, in order to keep the other answers. The failure, an `Error` too, is returned as a result with `:status :error`; the whole call is `:error`, with a `nil` answer, only when no provider gives a text. Interrupting the caller stops them all. OpenAI and Anthropic are built in, and any other provider needs a `:call` function. (`b36e5fe`, #6, `f65f5e1`)

### Checking the library

- **C17** run all seven suites on both runtimes with one command and no network, in order to trust a change before merging it. `script/test-all.sh` exits non-zero if any suite fails. **main**: 1093 tests on the JVM and 1095 on Babashka, in 55 s. (`f8b71eb`, `0d99f19`)
- **C18** get the same result whatever keys my shell exports and while another checkout is testing, in order not to chase false failures. Environment lookups are injected, and every mock server binds port 0 on loopback. Live tests need `ANTHROPIC_LIVE=1` or `OPENAI_AGENTS_LIVE=1` as well as a key. (`19b9c40`, #47, `f5d6adc`, `24c282b`, #48)

## Anthropic

Details: [anthropic](anthropic.md), [anthropic-agents](anthropic-agents.md), [anthropic-vaults](anthropic-vaults.md).

### Messages

- **A1** create a message or count its tokens from a plain request map, in order to use any field Anthropic adds without waiting for a release. The body is sent as given, and `:betas` become one header. `:stream true` is refused here and has its own function. (`f8b71eb`)
- **A2** read the reply's text with `output-text` and its request id with `request-id`, in order to show an answer and quote the id to support. All text blocks are joined, and a reply without any throws. The id is metadata, so the decoded body stays as sent. (`f8b71eb`, `a86d141`, #3)
- **A3** read tool calls and append their results, in order to write a tool loop. Results of parallel calls go back in one user turn, as the API requires. (`f8b71eb`)
- **A4** write content blocks as short vectors, in order to compose prompts with ordinary Clojure. `nil` items are dropped, and an unknown form throws `invalid-content-block`. (`f8b71eb`)
- **A5** stream a message and rebuild it as the map `messages-create` would return, in order to reuse the same accessors. The stream is complete once `message_stop` arrives, and an event sequence that breaks the protocol throws. An overload reported inside the stream is typed `overloaded`; a 529 before it is `internal-server`. (`5b32bb2`, #22)
- **A6** submit message batches, follow them and read the results lazily, in order to process many requests offline. Results are read line by line and keyed by `custom_id`; the library makes that one request and does not first check that the batch has ended. (`d12b144`, #13)
- **A7** list and retrieve models, in order to choose one at run time or check that a gateway serves it. `models-list-all` follows the paging. (`de86e82`, #58)
- **A8** print a conversation as text and check requests with `clojure.spec`, in order to debug one. Printing shortens long blocks; the specs are not applied unless I instrument them. (`f8b71eb`)
- **A9** have a retry respect the server's `retry-after`, in order not to be limited again. Statuses 408, 409, 429 and 5xx and failed connections are retried twice by default. Only a value in seconds is honoured, and it is capped at 60 s. A failed token exchange or refresh is not repeated. (`f8b71eb`, `471e72a`)

### Credentials

- **A10** have credentials found in the Python SDK's order, in order to move between the two without reconfiguring. The order is explicit option, environment key or token, named profile, workload identity, then the default profile. A blank variable is unset. An API key wins over a token; only `:credential-source` and `:profile` conflict with other credentials and throw. A credential that no header can carry is refused without showing it. (`f8b71eb`, `221ef42`, `700b6f5`, #14)
- **A11** authenticate with a workload identity token, in order to run in CI without a stored key. The identity file is read again for each exchange, the exchange goes only to HTTPS or to a host that really is loopback, and errors never contain a token. (`221ef42`, #35)
- **A12** use a profile written by `ant auth login`, in order to share that login. A refreshed token is written back atomically with mode 0600, also when the caller that began the refresh is interrupted, and a credentials file that is a symlink or readable by others is refused. No lock guards two processes that refresh together. (`700b6f5`, #36)

### Managed agents

- **A13** manage agents, environments and sessions, in order to run a task on Anthropic's hosted harness from Clojure, which previously needed curl. Every request carries the managed-agents beta header, and an empty id throws before any request. Agents are versioned and archived, not deleted. (`e786d00`, `5a9a117`, #56)
- **A14** store vaults and their credentials, in order to give a hosted agent access to other services. All operations of the SDK's two resources are present, with paging. (`2819f17`, #61, `6935660`, #62)
- **A15** pass and read kebab-case keywords for agents, vaults and sessions, in order to write ordinary Clojure maps. String keys still work, metadata and tool schemas are never converted, and two spellings of one field throw. Environments and events keep the wire's string keys. (`c86d977` → `3428729` → `9600f53` → `aee41ea`, #63)
- **A16** send a message, an interrupt, a tool result or a tool confirmation, and wait for the session to go idle, in order to drive a turn to its end. `await-idle` returns the event on a normal stop and when the session waits for my answer (`requires_action`). It throws a typed error when the session failed, was refused or out of budget, or the stream was cut. (`e786d00`, `5a9a117`, #56)
- **A17** reconnect to a session after a lost stream, in order not to lose or repeat events. `resume-stream` opens the new stream before reading the history and drops events already seen, by id. `await-resumed` answers from the history when the turn is already over, and waits when work I sent is still pending. (`5a9a117`, #56)
- **A18** stream until a turn ends and then wait for the session status to settle, in order to send the next request without a conflict. The status is polled every 250 ms for up to 5 s, a limit that bounds the whole call. (`6a8d5e1`)

## OpenAI

Details: [openai](openai.md), [openai-agents](openai-agents.md).

### Responses, chat and decisions

- **O1** create a response or a chat completion from a plain request map, in order to use either API and any field. `:base-url` includes `/v1`, which is also how Azure's v1 endpoint and compatible gateways are reached. (`f8b71eb`, `21ac3a4`, #39)
- **O2** read text and tool calls without walking the response, in order to dispatch on them directly. Missing text gives `""` from `output-text`. Tool arguments written by the model may be invalid JSON, so such a call carries `:error` in place of `:input` and does not throw. (`3b817de`, #53)
- **O3** stream either API and rebuild the final object, in order to show progress. A failed or incomplete response is returned as data; an error event throws. For chat, only `[DONE]` proves completeness, so pass the stream itself to `stream-complete?`. Items, parts and tool calls are placed by their index, whatever order they arrive in. (`3468a36`, #23, `141e103`, #43)
- **O4** ask typed questions through the Decisions API with the accessors of C14, in order to swap it with TypeSafe. A refusal is returned as data. (`e433f73`, #60)
- **O5** give the key as a string or as a function, in order to rotate it. The function is called for every attempt and its value is not cached. A key that no header can carry throws before any request, without printing it. (`f73e893`, #37)
- **O6** authenticate with a workload identity token from Kubernetes, Azure or Google Cloud, in order to run without a stored key. The token is refreshed 1200 s before expiry, or halfway through a shorter life, and errors never contain it, not even when the token server quotes it. It is exchanged only over https or on this machine. (`4bd8c50` → `e85c9af`, #38)
- **O7** have a retry follow the server's headers, in order to wait as long as it asks. The wait is `retry-after-ms`, then `retry-after` in seconds or as a date; above 120 s nothing is retried. Otherwise `x-should-retry` decides, then the status. A value that makes no sense is passed over. (`f8b71eb`, `471e72a`)
- **O8** find the headers, request id and retry count in an error, in order to report it or read what a gateway put there. (`d08a4a1`, #54)
- **O9** call an endpoint that has no function yet with `request!`, in order not to wait for one. It has the same retries, credentials and errors, and returns JSON, text, bytes or a stream. An `InputStream` can be read only once, so a request with one is sent once. (`217ecbe`, #41)

### Other resources

- **O10** create embeddings, in order to search by meaning. They are requested as base64 and decoded to numbers unless I choose the format. (`08de24d`, #26)
- **O11** upload, list, download and delete files, in order to feed batches and fine-tuning. A `File` or `Path` is streamed from disk. `files-wait-for-processing` polls every 5 s for up to 30 min, a limit that bounds the whole call. (`ac8f5ec`, #27)
- **O12** generate, edit and vary images and get their bytes, in order to save them. Streaming partial images is not offered. (`db8103e`, #29)
- **O13** build a batch file, submit it and read results by `custom_id`, in order to match answers that arrive in any order. A request that is no map, or whose `custom_id` is missing or repeated, is refused while the file is built, so none is dropped unnoticed. (`a33e182`, #28)
- **O14** run fine-tuning jobs and manage checkpoints and models, in order to train from Clojure. Checkpoint permissions need an admin key, passed as `:api-key`. (`d83c040`, #30, `de86e82`)
- **O15** verify and decode a webhook, in order to trust its sender. The signature is compared in constant time, a timestamp more than 300 s off is refused, and so is a secret that decodes to no key, with which anybody could sign. (`9725262`, #31)
- **O16** mint a realtime client secret, in order to let a browser connect without my key. The WebSocket session itself is not offered. (`9640f46`, #33)

### Hosted agents

- **O17** manage saved agents, sessions, items, turns and subagents, in order to run a task on OpenAI's hosted harness. Every request carries the agents beta header. (`4ac00ac`, #7, `20b9c8d`, #18, `210cdfd`, `0a69c9c`, #49)
- **O18** follow a turn by streaming with `await-root-turn` or by polling with `poll-root-turn`, in order to learn how it ended. The answer comes from the turn, because a failed turn leaves its session `idle` with no error. Both throw typed errors for a failed or cancelled turn; polling returns a turn that is waiting for me, finds the turn behind any number of subagent turns, and has a deadline for the whole call. (`2bb514a` → `bbd098e`, #55, `bc7b33f`, #25)
- **O19** exchange files with a session's environment and download artifacts, in order to give it input and keep its output. Content is held in memory as bytes. The API allows 200 MiB for an artifact and 5 MiB for an inline file; the library checks neither. (`83a88eb`, #19)
- **O20** manage environment templates, vaults and vault credentials, in order to reuse a setup and its secrets. Secrets never appear in an exception. (`883c969`, `7934144`, #49)
- **O21** get the command that connects my own machine as a session's executor, in order to run its tools on my infrastructure. The function returns the arguments and starts nothing. (`4ac00ac`, #7)

## MCP

Details: [mcp](mcp.md).

### Writing a server

- **M1** declare tools, resources, templates and prompts as data and get a server, in order to test it as a function from message to response. `handle` does no I/O, and capabilities follow from what is registered. A missing handler or a duplicate tool or prompt name is refused at construction. (`926c979`)
- **M2** return a string, vector or map from a tool, in order not to build result envelopes. An exception in a tool becomes a result with `isError`, which the model can read. Arguments are not checked against the input schema. (`926c979`)
- **M3** have each request checked for its protocol version and client capabilities, in order to follow a revision that has no handshake. Missing metadata gives -32602; an unsupported version gives -32022 with the supported list. (`926c979`)
- **M4** page long lists, complete arguments, and report progress and log lines, in order to serve large catalogues and slow tools. A bad cursor gives -32602, completions stop at 100 values, and progress and logs are sent only to a client that asked. (`926c979`, `b98350b`)
- **M5** ask the client for input in the middle of a call, in order to confirm or complete it. The server returns an input request and the client repeats the call with the answer. Protecting `requestState` from tampering is the handler's job. (`926c979`)
- **M6** notify subscribers of changes, in order to keep their lists fresh. A listener first gets an acknowledgment and then only what it asked for. (`926c979`, `b98350b`)

### Transports

- **M7** serve over stdio, in order to be started by a desktop client. Each message is one line, stdout carries nothing else, `log!` writes to stderr, and end of input ends the server. A malformed message should get an error and leave the server running; today some end it (Known limits). (`cbb0346`, #64)
- **M8** accept clients that still send the older `initialize`, in order to work with Claude Code. This is opt-in with `:legacy-handshake?`, and answers in the transport without changing the core. (`b39620a` → `957cfbf`)
- **M9** serve over Streamable HTTP on both runtimes, in order to reach a server over the network. It listens on 127.0.0.1 unless told otherwise; port 0 picks a free port and `:stop!` releases it. Only POST is accepted, mismatched mirrored headers give 400, and a foreign `Origin` gives 403 only when `:allowed-origins` is set. (`b8bf4c3` → `678ec02`, #59)

### Using a server

- **M10** discover a server, call its tools, and read its resources and prompts, in order to use it from code. Protocol errors are thrown with their own types; a tool's `isError` result is returned. (`1e11fc0`)
- **M11** have a server's input requests answered by my handlers, in order to finish such calls automatically. At most 5 rounds are made, and a request for a capability I did not declare is refused. (`1e11fc0`)
- **M12** start a stdio server as a child process and stop it cleanly, in order to leave no process behind. `:close!` closes its input and waits for it to exit. (`cbb0346`)
- **M13** receive HTTP notifications as they arrive, in order to react while a stream is open. Sending a listen request blocks its thread for the life of the stream; `cancel!` or `:close!` ends it. (`5e21549`, #44)
- **M14** start from working examples, in order to see each part of the protocol in use. The everything server has 16 tools, 107 resources, 3 templates and 4 prompts (**main**); weather and search are small ones. (`b98350b`, `cbb0346`, `e595fe9`)

## Known limits

- **Stdio server:** valid JSON that is not a request object, a batch, or `params` or `_meta` of the wrong shape ends the process, as does very deep nesting. The -32700 reply has no `"id": null`. (#64, dk 2124)
- **Older MCP handshake:** the reply omits `:instructions`, echoes any protocol version, and always advertises `tools` alone, so such a client is not told of resources or prompts (`src/tools/agents/mcp/stdio.cljc:151-165`). (#64, #65, dk 2136)
- **HTTP server streams:** notifications are collected and sent with the response, so progress is not live and a listen stream ends after its acknowledgment. The JVM matches `:path` as a prefix and Babashka exactly. (`b8bf4c3`, `678ec02`)
- **MCP Tasks and other revisions** are not implemented, apart from the older handshake over stdio. (`926c979`)
- **Anthropic profile write-back:** a process killed during it can leave a temporary file with tokens, mode 0600, beside the credentials file. (`700b6f5`)
- **Not verified live:** Anthropic workload identity, profiles and vaults; OpenAI workload identity and Azure, and in its Agents API event streaming, vaults, templates, subagents and session updates; TypeSafe's own host, which was reached only through a gateway. They are tested against mock servers built from the vendors' documents. (`221ef42`, `700b6f5`, `6935660`, `4bd8c50`, `21ac3a4`, #49, `e5e53a3`)
- **Not ported from the OpenAI SDK:** Assistants, the Realtime WebSocket, `admin_api_key`, the older Azure client, X.509 workload identity, multi-part uploads, graders and parsing of structured output. (#15, #16, #40)
- **Not ported from the Anthropic SDK:** `with_options`, the stream helper object, parsed output and the guard against very long non-streaming requests. (`f8b71eb`, `5b32bb2`)
- **Not ported from python-genai:** files, caches, tunings, embeddings, chats, the Live API and Vertex AI. (`97cea99`)
- **Reused connections:** one the server has already closed fails once. Retries hide this, but `http/request!` and `:max-retries 0` show it. (#48)
- **Minimum Babashka:** CI installs the latest release, so 1.12.206 is not tested on each change. Windows is not tested at all. (`71547e5`, `eb06c7a`)

## Contradictions

Left as they are, because this pass writes no other document. The code was run on Babashka where a line says "run"; the others were compared by reading.

- **HTTP code per runtime:** `src/tools/agents/mcp/stdio.cljc:7-9` describes a leaf behind a reader conditional; `http/request!` has none, as `docs/openai.md` and `docs/divergences.md` say. (`83237b6`)
- **Records or maps:** `docs/mcp.md:16-19` and `src/tools/agents/mcp/server.cljc:96-97` say the provider clients are plain maps; they are records, and only the MCP server and client are maps (run). (`7190a4e`)
- **Suite sizes:** `docs/mcp.md:563-565` gives old counts for every suite but MCP and omits TypeSafe; **main** has 118 core, 320 Anthropic, 342 OpenAI, 78 Gemini, 9 fusion and 16 TypeSafe tests on the JVM. (`cbb0346`)
- **Listening over stdio:** a comment at `src/tools/agents/mcp/stdio.cljc:335-338` says `:send!` cannot carry it; `docs/mcp.md:312` says it can, and it did (run). (`5e21549`)
- **MCP transport failures:** `docs/mcp.md:416` types any failure as `transport`; `docs/mcp.md:118-119` says all but a timeout propagate unwrapped, and a refused connection did (run). (`cc2d767`)
- **MCP parse error id:** `docs/mcp.md:612` promises a null id; the reply has no `id` key (run). (#64)
- **Advertised capabilities:** `docs/mcp.md:217` says a server cannot advertise tools it lacks; the older handshake always advertises them, also for a server with resources only (run). (`957cfbf`)
- **Misplaced header annotations:** `src/tools/agents/mcp/http.cljc:217-218` says `validate-x-mcp-headers` reports an `x-mcp-header` under `items` as unreachable; it returns no problem (run). (`b8bf4c3`)
