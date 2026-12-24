# tools.agents.mcp

A pure-Clojure implementation of the [Model Context
Protocol](https://modelcontextprotocol.io/docs/2026-07-28), revision
**2026-07-28** — server, client, and both transports — ergonomically modeled
on the official [Python
SDK](https://github.com/modelcontextprotocol/python-sdk): a `server` config
map standing in for `MCPServer(...)`, descriptor maps standing in for its
`@mcp.tool()` / `@mcp.resource()` / `@mcp.prompt()` decorators, a handler
`ctx` map standing in for its `Context`, and a typed error hierarchy matching
its exception classes.

Runs unmodified on **JVM Clojure** and **Babashka**.

It shares its architecture with the provider clients in this repo, such as
[tools.agents.anthropic](anthropic.md) and [tools.agents.openai](openai.md):
a single leaf for HTTP I/O, a hand-rolled portable JSON codec, `ex-info` errors
with a `:type`, and tests on both runtimes. Two things differ, because those
are clients of an HTTP API and this is a *protocol* implementation. Its core is
a **pure function**: `server/handle` takes a message and returns everything it
produced, and the transports are thin shells around it. And its server and
client are plain maps, where the provider clients are records.

| Namespace | What it is |
|---|---|
| `tools.agents.mcp` | Protocol constants, JSON codec, JSON-RPC framing, typed errors, `_meta` helpers, content-block and MRTR constructors |
| `tools.agents.mcp.server` | `server` (registration), `handle` (pure dispatch), capabilities, pagination, URI templates |
| `tools.agents.mcp.client` | `client`, typed requests, MRTR retry loop, pagination walkers, the backward-compatibility probe |
| `tools.agents.mcp.stdio` | stdio transport, both halves (`serve!`, `connect!`) |
| `tools.agents.mcp.http` | Streamable HTTP transport, both halves (`handle-http`/`serve!`, `connect!`) |

## Changed behaviour

Three changes of December 2026 can affect a server that worked before:

| Changed | Before | Now | What to do |
|---|---|---|---|
| `Origin` over HTTP | Every origin was served unless `:allowed-origins` was set | Without the option, only a page from a loopback host (`localhost`, `127.0.0.1`, `[::1]`) is served; any other `Origin` gets 403. A request without `Origin`, which is every client but a browser, is not affected | Name the origins your pages come from: `:allowed-origins #{"https://app.example"}`, or a predicate. `:any` turns the check off |
| `http/serve!` handlers | One request at a time on the JVM, up to four on Babashka | Requests run beside each other, each on a thread of its own | Keep state that handlers share in an atom or behind a lock. A handler that must not run twice at once needs a lock of its own |
| Variables of a `:uri-template` | A variable could match text with a `/` in it | A variable is one path segment: never empty, no `/`, never `.` or `..` | Use one variable per segment (`docs://{folder}/{name}`), or register the resources one by one |

Smaller ones:

- An HTTP server checks `Mcp-Param-*` headers against its own tools'
  `x-mcp-header` annotations. Before, it did so only with `:tools-by-name`,
  which now overrides them. A client that leaves such a header out gets -32020.
- A `=?base64?...?=` header that is not the Base64 of UTF-8 text gets -32020.
  Before, some of them were read as if they were.
- What a handler prints with `println` goes to stderr on stdio, no longer into
  the protocol stream.
- `server/server` refuses more at construction: resources without a `:uri` or
  with the same one, a `:page-size` that is not positive, and URI templates it
  cannot match (operators such as `{+path}`, a repeated variable, two variables
  side by side).
- `stdio/connect!` no longer returns `:reader` and `:writer`. Its `:close!` ends
  a server that ignores the end of its input, after `:close-timeout-ms`.
- `http/connect!` applies `:timeout-ms` to a JSON body too, and throws
  `::error/transport` where the original exception came through before. That
  exception is now the cause.
- `http/serve!` limits a request body to 4 MiB. A larger one needs
  `:max-body-bytes`.
- `http/serve!` answers on `:path` only. On the JVM, paths below it (`/mcp/x`)
  were served as well, on JDK 21 also `/mcpx`.
- `http/connect!` refuses `:headers` that follow from the message
  (`Content-Type`, `Accept`, `MCP-Protocol-Version`, `Mcp-Method`,
  `Mcp-Name`, `Mcp-Param-*`). After `:close!`, its `:send!` throws.
- `stdio/connect!` runs `:on-notification` for one message at a time, also when
  several threads wait, and returns an answer after the handlers of all earlier
  messages. A handler that waits for a request of another thread waits for ever.
- An interrupted `:send!` throws `InterruptedException` with the thread's flag
  cleared, on both transports.

## Usage

### A server

```clojure
(require '[tools.agents.mcp.server :as server]
         '[tools.agents.mcp.stdio :as stdio])

(def srv
  (server/server
   {:name "weather"
    :version "1.0.0"
    :tools
    [{:name "get_alerts"
      :description "Get weather alerts for a US state."
      :input-schema {"type" "object"
                     "properties" {"state" {"type" "string"
                                            "description" "Two-letter US state code"}}
                     "required" ["state"]}
      :handler (fn [ctx args]
                 ((:log! ctx) "info" (str "alerts for " (get args "state")))
                 (fetch-alerts (get args "state")))}]}))

(stdio/serve! srv)   ;; blocks until EOF on stdin
```

A tool handler returns a string, a vector of content blocks, or a full result
map — `mcp/tool-result`, `mcp/tool-error` and `mcp/text`/`mcp/image`/
`mcp/audio`/`mcp/resource-link`/`mcp/embedded-resource` build the latter two.
Arguments always arrive as a map, but are not checked against the input schema.

Whatever a handler does, the request gets one answer and the server goes on. A
tool that throws, an `Error` included, gives a result with `isError` and the
message of the exception, never its `ex-data`. In a resource, prompt, completion
or `:methods` handler the same gives -32603. So does a value that JSON cannot
hold, such as a date, a set or a ratio.

`stdio/serve!` handles one message at a time, in the order they arrive. A slow
tool keeps the next request waiting, also a `ping` or a cancellation. A server
with slow tools and an impatient client is better off on HTTP.

A URI template takes plain `{variable}`s. Each matches one path segment and
reaches the handler as it stands in the URI, still percent-encoded.

> **Decode with care.** After decoding, `a%2Fb` is `a/b` and `%2e%2e%2fsecret` is
> `../secret`. A handler that decodes a variable and opens a file with it has to
> check the result against its root directory itself.

### A client

```clojure
(require '[tools.agents.mcp.client :as client]
         '[tools.agents.mcp.stdio :as stdio])

(def transport (stdio/connect! ["python" "-m" "my_server"] {}))
(def c (client/client {:name "my-app" :version "1.0.0"
                       :capabilities {"elicitation" {}}
                       :send! (:send! transport)}))

(client/discover! c)                                  ;; server/discover
(client/list-all-tools! c)                            ;; walks nextCursor
(client/call-tool! c "get_alerts" {"state" "CA"})
((:close! transport))                                 ;; ends the server, returns its exit code
```

`stdio/connect!` returns `{:send! :process :close!}`. `:close!` closes the
server's input and waits `:close-timeout-ms` (default 2000) for it to exit; then
it sends SIGTERM to the server and everything it started, waits as long again,
and sends SIGKILL to what is left. It may be called at any time and again, and
an interruption of its thread does not cut it short. A server that cannot be
started, or that exits while a call waits, throws `::error/transport`, also when
a child of the server still holds its stdout. A line that is not a JSON object is
skipped, since some servers print to their stdout.

`:on-notification` is called for one message at a time, in order, on a thread
that waits in `:send!`. An answer is returned after the handlers of all messages
before it. A handler may itself send a request, cancel one, or close the
transport: its own `:send!` does not wait for it, and messages that are queued
behind it stay queued until it is done. It must not wait for a request that
another thread sent, since that one waits for the handler. What a handler throws
comes out of the `:send!` on whose thread it ran.

### Over Streamable HTTP

```clojure
(require '[tools.agents.mcp.http :as http])

(def endpoint (http/serve! srv {:port 8000}))          ;; {:port :server :stop!}
(def c (client/client {:send! (:send! (http/connect! "http://127.0.0.1:8000/mcp"))}))
(:stop! endpoint)
```

`serve!` runs on both runtimes with zero external dependencies: JVM
Clojure hosts on the JDK's `com.sun.net.httpserver`, Babashka on the
`org.httpkit.server` compiled into the bb binary. Both bind `127.0.0.1` by
default, take `:port` 0 for an OS-assigned port (read it back from `:port`),
and answer 404 off `:path` (default `/mcp`). It is compared exactly, without the
query: `/mcp/x` and `/mcp/` get 404 too. Handlers run in parallel, each request on a
virtual thread of its own. A JDK before 24 gets at most 200 platform threads
instead, because a virtual thread that waits for a slow client would hold its
carrier there; 200 silent connections keep the others waiting. `:stop!`
interrupts the handlers still running, returns once the port is free, and may be
called again. On Babashka httpkit may print a `ConcurrentModificationException`
while it stops; that is a race of its own and harmless.

A request body may have `:max-body-bytes` (default 4 MiB). A longer one is
answered with 413 and a JSON-RPC error, and no handler runs. Beyond twice the
limit the rest is not read: httpkit answers 413 in plain text, the JDK's
server closes the connection.

On Babashka, httpkit reserves the announced length of a body before a byte of it
has arrived: up to twice the limit, 8 MiB per connection by default. A heap that
is full ends its loop for good, and the server with it. Put a server on Babashka
that strangers can reach behind a proxy that limits connections and bodies.
httpkit also takes about 8 kB for all headers of a request and answers more with
a plain-text 431, so long `Mcp-Param-*` values do not get through.

A `subscriptions/listen` answer is one buffered SSE body on both runtimes, so
the stream ends after the acknowledgment; progress and log notifications too
are sent together with the response. `http/handle-http` is a function from an
HTTP request map to an HTTP response map, so plugging it into a server you
already run is the whole integration.

`http/connect!` returns `{:url :send! :close!}`. A JSON answer is returned
as the response, whatever its HTTP status (a 4xx carrying a JSON-RPC error is
that error, typed by `client/result-of`); any 2xx to a notification returns
nil. An SSE answer is read incrementally through `tools.agents.stream` and
the shared `tools.agents.sse` parser: every message other than the response
to the request's id goes to `:on-notification` the moment its event
arrives, and the response ends the stream and closes the connection.
Cancelling — `notifications/cancelled` for that request id, or `:close!` for
every in-flight request — works at any moment, closes the connection and makes
the pending `:send!` return nil. A typed function such as `call-tool!` throws
then, since it has no result. `:close!` is final: a later `:send!` throws
`::error/transport`. A cancellation whose connection fails before a response is
posted once more.

`:headers` adds headers of your own, such as `Authorization`. Names are compared
in any letter case, a vector is one header per element, and nil is none. The
headers that follow from the message (`Content-Type`, `Accept`,
`MCP-Protocol-Version`, `Mcp-Method`, `Mcp-Name`, `Mcp-Param-*`) are refused.

It throws, always with a `:type`:

- `::error/invalid-options`, before anything is sent, for a URL that is not
  absolute http(s) or has user information in it, a header that cannot be sent,
  or a call of a rejected tool (below). The message names the option or the
  header and never shows its value.
- `::error/transport` when the connection fails, the body is empty, the stream
  ends before the response, or the answer is no JSON-RPC message and has an
  error status, with
  `:status` and the original exception as cause where there are any.
- `::error/json-parse` for a body that is not JSON, and
  `::error/protocol-violation` for JSON that is no answer to the request, such
  as one with another id.

Timeouts: `(http/connect! url {:timeout-ms ms :connect-timeout-ms ms})`,
defaults 600000 and 5000 (the provider clients' SDK values), nil disables
either. `:timeout-ms` bounds the wait for the response headers and the reading
of a JSON body. When it runs out, `::error/transport` has `:timeout? true`
and the exception as cause. An SSE stream is not timed, so a
`subscriptions/listen` stream lives as long as the server holds it (this
revision has no long-lived GET stream).

The transport learns from `tools/list`, and so from `list-all-tools!`, which
arguments a tool wants mirrored in `Mcp-Param-*` headers, and sends them on the
calls that follow. `:tools-by-name` supplies the definitions of tools that were
not listed. A tool whose annotations break the rules is left out of the list,
as the specification requires, and `:on-rejected-tool` is called with
`{:name :problems :tool}`.

`(http/connect! url {:http f})` sends every POST through `f` instead of
`tools.agents.http/request!` (same contract, called with `:as :stream`; a
String body is accepted). See the README's "Bring your own HTTP client / JSON
codec".

`:json` on `server/server` is the codec the server side encodes and decodes
with: `handle-http` (and so `serve!`'s handler threads), `sse-event`'s
2-arity `(sse-event srv message)` and `stdio/connection`. It travels on the
server map, not a dynamic var. The client side takes its own `:json` on
`http/connect!` and `stdio/connect!`. A codec exception surfaces as
`::error/json-parse` / `::error/json-encode` with the original as cause; on
the server a request body the codec cannot read is a -32700 response.
`serve!`'s last-resort 500 body is always encoded with the built-in codec.

### Examples

- `examples/mcp/weather.cljc` — a line-for-line port of the official [Build an
  MCP server](https://modelcontextprotocol.io/docs/2026-07-28/develop/build-server)
  tutorial, which is how this library is verified against the reference.
- `examples/mcp/everything.cljc` — a port of the reference [`everything`
  server](https://github.com/modelcontextprotocol/servers/tree/main/src/everything):
  16 tools, 107 resources, 3 templates, 4 prompts, completions, progress,
  logging, subscriptions and MRTR.
- `examples/mcp/search.cljc` — a port of this repo's own TypeScript
  `mcp-servers/search-mcp` (a single tool over a self-hosted SearXNG
  instance): same env var, same error contract, now on stdio via
  `tools.agents.mcp.stdio` instead of the TS SDK.

## Design notes

### The revision this targets, and what it removed

2026-07-28 is the **stateless** revision. Almost every design choice below
follows from that one fact, so it is worth stating what is gone:

| Gone | Replaced by |
|---|---|
| `initialize` / `notifications/initialized` | `server/discover`, an ordinary cacheable request |
| Sessions, `Mcp-Session-Id` | Nothing. Per-request `_meta` carries what a session used to (SEP-2567) |
| The HTTP `GET` endpoint, `resources/subscribe` / `unsubscribe` | `subscriptions/listen` (SEP-2575) |
| Server→client requests (sampling, elicitation, roots) | MRTR: the server *returns* an `input_required` result and the client retries (SEP-2322) |
| `ping`, `logging/setLevel` | Transport keepalive; per-request `io.modelcontextprotocol/logLevel` |
| SSE resumability, `Last-Event-ID` | Nothing — a dropped stream is re-established, not resumed |
| Error codes `-32002`, `-32042` | `-32602` for a resource that does not exist |
| Tasks in the core protocol | The `io.modelcontextprotocol/tasks` extension |

Three error codes are new: `-32020` HeaderMismatch, `-32021`
MissingRequiredClientCapability, `-32022` UnsupportedProtocolVersion.

Because there is no handshake, **every request must carry
`io.modelcontextprotocol/protocolVersion` and
`io.modelcontextprotocol/clientCapabilities` in `params._meta`**, and a
request missing either is malformed. `server/validate-request-meta!` rejects
it with `-32602` before any handler runs; `client/request` stamps both on
every outgoing request so a caller cannot forget.

### `handle` is a pure function

```clojure
(server/handle srv message)
;; => {:response      <json-rpc response, or nil>
;;     :notifications [<in order, already gated>]
;;     :subscription  {:id .. :filter ..}   ;; subscriptions/listen only
;;     :cancelled     {:request-id .. :reason ..}}
```

No I/O, no globals, no clock. The transports do nothing but frame bytes and
call it, which is why the conformance suite can assert the spec's MUSTs
directly against `handle` on both runtimes with no server running, and
why the client suite can loop a real client into a real server in-process
without a mock at either end.

The spec's MUST/MUST-NOTs live in the **dispatcher**, not in handlers:
`resultType` and `_meta.serverInfo` are stamped once for every result;
`ttlMs`/`cacheScope` once for every cacheable one; progress notifications are
dropped unless the request carried a `progressToken`; log notifications are
dropped unless it carried a `logLevel` and the message meets it. A handler
that calls `(:progress! ctx)` unconditionally is still conformant — the
conformance suite proves this with a deliberately careless handler.

### Parity with the Python SDK

#### Server construction

| Python SDK | tools.agents.mcp |
|---|---|
| `MCPServer(name, version=..., instructions=...)` | `(server/server {:name .. :version .. :instructions ..})` |
| `@mcp.tool()` on a typed function | `:tools [{:name .. :input-schema .. :handler (fn [ctx args])}]` |
| `mcp.add_tool(...)` / `remove_tool(name)` | Rebuild the map, or `assoc` into `:tools` — a server is a value |
| `@mcp.resource("uri://x")` | `:resources [{:uri .. :handler (fn [ctx uri])}]` |
| `@mcp.resource("uri://{id}")` (templated) | `:resource-templates [{:uri-template .. :handler (fn [ctx uri vars])}]` |
| `@mcp.prompt()` | `:prompts [{:name .. :arguments .. :handler (fn [ctx args])}]` |
| `@mcp.completion()` | `:completions (fn [ctx ref argument context])` |
| `mcp.run(transport="stdio")` | `(stdio/serve! srv)` |
| `mcp.run(transport="streamable-http")` | `(http/serve! srv {:port ..})` |
| `mcp.streamable_http_app()` (ASGI app) | `http/handle-http` — a function of a request map |
| Capabilities inferred from what is registered | Same: `server/capabilities` derives them, so a server cannot advertise `tools` while having none. The older handshake names the same kinds (see [Legacy-client compatibility](#legacy-client-compatibility)) |

**The deliberate divergence, and it is the tutorial's own headline.** Python
writes `state: str` plus a docstring and the SDK *derives* the JSON Schema,
the description and the argument descriptions from them. Clojure has no type
hints to derive a schema from, and a metadata-scraping layer to fake one
would fight this repo's data-transparency idiom — the same idiom that has
`tools.agents.anthropic` pass `"max_tokens"` through verbatim rather than
kebab-casing it. So `:input-schema` is explicit JSON Schema data, either
hand-written or built with `tools.agents.schema`'s plain constructors.
Everything else about a tool is the SDK's shape.

Registration is otherwise **declarative rather than imperative**: the Python
SDK mutates a server object through decorators, this takes one map. Wire
values inside it are string-keyed and pass through verbatim
(`"inputSchema"`, `"annotations"`, `"outputSchema"`); config around them is
keyword-keyed and kebab-cased (`:input-schema`, `:mime-type`). That split is
the same one the provider clients use.

#### Schema constructors

`tools.agents.schema` builds the same string-keyed maps accepted by
`:input-schema`, `:output-schema` and elicitation forms. It has no dependency
or inference layer and runs on both JVM Clojure and Babashka:

```clojure
(require '[tools.agents.schema :as schema])

(schema/object
  {:message (schema/string {"description" "Message to echo"})
   :nested (schema/object
             {:tenant (schema/string {"x-mcp-header" "X-Tenant"})})}
  [:message])
;; => {"type" "object"
;;     "properties" {"message" {"type" "string" "description" "Message to echo"}
;;                   "nested" {"type" "object"
;;                             "properties" {"tenant" {"type" "string"
;;                                                      "x-mcp-header" "X-Tenant"}}}}
;;     "required" ["message"]}
```

| Constructor | Arguments |
|---|---|
| `string`, `number`, `integer`, `boolean` | `[]` or `[opts]` |
| `enum` | `[values]` or `[values opts]`; untyped unless opts adds `"type"` |
| `array` | `[items]` or `[items opts]` |
| `object` | `[]`, `[properties]`, `[properties required]`, `[properties required opts]` |

The properties of `object` are a map or a sequence of `[name schema]` pairs.
Property and required names accept strings or keywords, encoded with `name`
without changing punctuation. Two keys of one map with the same name, such as
`"a"` and `:a`, throw `:tools.agents.schema/duplicate-property` with the name
in `:property`, since one of them would be lost. Child schemas pass through
verbatim, so raw maps, `$ref`/composition schemas and boolean schemas compose
with builders. Trailing opts merge verbatim **over** generated fields; use
wire keys such as `"enum"`, `"default"`, `"minimum"`, `"maximum"`, `"title"`,
`"description"` and `"x-*"`. There is no key translation and no other
validation. For a typed enum, use `(schema/string {"enum" ["error"
"success"]})`.

Required fields are explicit: omitted or nil means no `"required"` field;
`[]` means an empty one. Defaults do not imply optionality. For object opts
without required fields, use `(schema/object properties nil opts)`. No
`"additionalProperties"` policy is imposed. The examples use these builders
for inputs, outputs and the elicitation form; their original literal values
are pinned in the portable test suite. Nested `"x-mcp-header"` annotations
remain reachable through the same `"properties"` chains.

#### The handler context

| Python `Context` | ctx map key | Note |
|---|---|---|
| `await ctx.report_progress(p, total, message)` | `(:progress! ctx)` | No-op unless the request carried a `progressToken` |
| `await ctx.log(level, data)` / `.debug` / `.info` / `.warning` / `.error` | `(:log! ctx)` | Needs `:logging? true` on the server, and is gated on the request's `logLevel`; one function, not five |
| `ctx.client_capabilities` | `:client-capabilities` | |
| `ctx.protocol_version` | `:protocol-version` | |
| `ctx.request_id` | `(get (:request ctx) "id")` | |
| `ctx.input_responses` / `ctx.request_state` | `:input-responses` / `:request-state` | The MRTR retry legs |
| `await ctx.elicit(...)` / `.elicit_url(...)` | `(mcp/input-required {:input-requests {"k" (mcp/elicit-form ...)}})` | Returned, not awaited — see MRTR below |
| `await ctx.read_resource(uri)` | Call the resource's `:handler`, or `server/handle` with a `resources/read` | |
| `await ctx.notify_resources_changed()` etc. | `(stdio/notify! conn mcp/resources-list-changed-notification)` | A transport concern here, not a request concern |
| `ctx.headers` | Passed into `handle-http` by the host | |
| `ctx.session` | — | There are no sessions in this revision |

`:emit!` is also on the ctx map, but `:progress!` and `:log!` are the
sanctioned way to notify: they are pre-gated, so a handler that ignores the
spec's MUST-NOTs still obeys them. Once the request has been answered they do
nothing, so a thread that outlives its handler cannot send a late
notification.

#### Client

| Python `Client` | tools.agents.mcp.client |
|---|---|
| `Client(transport)` | `(client/client {:send! ..})` |
| `await client.list_tools()` / `list_prompts()` / `list_resources()` / `list_resource_templates()` | `list-tools!` / `list-prompts!` / `list-resources!` / `list-resource-templates!` |
| — (manual `cursor` loop) | `list-all-tools!` etc. — walk `nextCursor` to exhaustion |
| `await client.call_tool(name, args)` | `(call-tool! c name args)` |
| `await client.read_resource(uri)` | `(read-resource! c uri)` |
| `await client.get_prompt(name, args)` | `(get-prompt! c name args)` |
| `await client.complete(ref, argument)` | `(complete! c ref argument context)` |
| `client.listen(...)` | `(client/listen! c filter)` builds the request; sending it over either transport's `:send!` blocks for the life of the stream, with each notification going to that transport's `:on-notification` as it arrives. Give it a thread of its own; other threads go on using the same client |
| `client.server_capabilities` / `server_info` / `instructions` | Fields of `(discover! c)` — there is no cached handshake to read them from |
| `@deprecated send_ping`, `set_logging_level`, `subscribe_resource`, `unsubscribe_resource` | **Not exposed.** The Python SDK keeps them, marked deprecated, to drive 2025-era servers; this library implements one revision |
| `input_handlers` for elicitation/sampling/roots | `:input-handlers {"elicitation/create" (fn [req] result)}` |

Everything is synchronous. There is no `async`/`await` to mirror: `:send!` is
one function of a request map to a response map, and a caller who wants
concurrency has `future` and their own thread pool: one client, and one
transport, may be used from many threads at once. The provider clients are
synchronous too.

An answer is checked before it is returned. One with another id or an unknown
`resultType`, and a list whose `nextCursor` repeats, throw
`::error/protocol-violation`; without the last check `list-all-tools!` would
never end.

### Multi round-trip requests (MRTR)

This replaces server-initiated requests, and it is the largest behavioural
change in the revision. A server that needs something from the client
**returns** it:

```clojure
:handler
(fn [ctx args]
  (if-let [answer (get (:input-responses ctx) "confirm")]
    (mcp/tool-result (str "you said " (get-in answer ["content" "ok"])))
    (mcp/input-required
     {:input-requests {"confirm" (mcp/elicit-form "Proceed?" schema)}
      :request-state "step-1"})))
```

The client retries the *same* request with `inputResponses` and the echoed
`requestState`, under a **new JSON-RPC id** — the two legs are independent
requests, not a continuation. `client/with-mrtr` runs that loop, bounded by
`:max-rounds` (default 5), and refuses on the client's own side to answer an
input request for a capability the client did not declare. On the server
side, `mcp/require-capabilities!` raises `-32021` with
`data.requiredCapabilities` naming what was missing.

Only `tools/call`, `resources/read` and `prompts/get` may return
`input_required`.

### subscriptions/listen

One long-lived request replaces the HTTP GET endpoint and the old
subscribe/unsubscribe pair. `handle` answers it with `:subscription
{:id :filter}` and **no response** — the response comes only at graceful
closure (`server/close-subscription`). The first message on the stream is
`notifications/subscriptions/acknowledged`, and every message on the stream
carries `_meta.io.modelcontextprotocol/subscriptionId`.

`server/subscription-notification` returns `nil` for a notification type the
subscription did not ask for, which is how "the server MUST NOT send
notification types the client did not request" is enforced at the one place
notifications are tagged. Request-scoped notifications (`progress`,
`message`) are deliberately *not* deliverable on a listen stream: the spec
confines them to the response stream of the request they belong to.

The filter is required: a listen without `notifications`, or with a malformed
one, is -32602 and opens no stream. On stdio a second listen under the id of an
open stream is -32600, and `stdio/notify!` may be called from any thread: a stream
gets every change after its acknowledgment once, and none after its
cancellation.

On stdio, `notifications/cancelled` closes the stream. On Streamable HTTP
the stream is the listen request's own SSE response, read live by
`http/connect!`: the server ends it gracefully with the closure response,
and the client ends it by closing the connection — `client/cancel!` (which
also POSTs `notifications/cancelled`) or the transport's `:close!`. A
cancelled `:send!` returns nil.

### Streamable HTTP: header mirroring

SEP-2243 collapsed the transport to a single POST endpoint whose required
headers duplicate what is already in the body, so a proxy can route without
parsing JSON:

- `MCP-Protocol-Version`, `Mcp-Method`, and `Mcp-Name` (the tool/prompt/
  resource the request targets)
- `Mcp-Param-{Name}` for any tool argument the tool's schema marks with an
  `x-mcp-header` annotation

`serve!` and `handle-http` find the annotated tools on the server itself;
`:tools-by-name` overrides them. `http/validate-x-mcp-headers` lists what is wrong
with the annotations of a schema, among it one that no header can come from,
such as an annotation under `items` or `oneOf`.

Any mismatch between a header and the body is `-32020` + HTTP 400 — the
server never resolves the disagreement in the body's favour. Non-ASCII header
values use the spec's `=?base64?<b64>?=` sentinel. It is read strictly: a value
that is not the Base64 of UTF-8 text (misplaced padding, an impossible length,
an overlong form) is `-32020` + HTTP 400 too, since a proxy might read it as
something else. Padding may be missing. `http/base64-decode` throws
`::error/invalid-base64` for such a value. Half a surrogate pair has no UTF-8:
a client sends `?` for it, which a server then refuses as a mismatch.

A body is checked in a fixed order: its shape (-32700, -32600, -32602), the
headers against it (-32020), the protocol version (-32022).

`handle-http` also validates `Origin` (403 on a disallowed one; only loopback
hosts are allowed unless `:allowed-origins` says otherwise), answers a
notification POST with 202 and no body (400 when a header it does send
contradicts the body), sets `X-Accel-Buffering: no` on SSE
responses, and returns 405 for anything but POST.

### Error hierarchy

Every error is an `ex-info` whose `ex-data` carries a `:type` keyword, the
same convention the provider clients use. Protocol errors additionally carry `:code`
and, where the schema fixes one, `:data`.

| `:type` | Raised when |
|---|---|
| `::error/parse` | `-32700` — the peer sent unparseable JSON |
| `::error/invalid-request` | `-32600` |
| `::error/method-not-found` | `-32601` |
| `::error/invalid-params` | `-32602` — including *resource not found*, which lost its own code in this revision |
| `::error/internal` | `-32603` |
| `::error/header-mismatch` | `-32020` — an HTTP header disagreed with the body |
| `::error/missing-client-capability` | `-32021` — carries `data.requiredCapabilities` |
| `::error/unsupported-protocol-version` | `-32022` — carries `data.supported` and `data.requested` |
| `::error/api` | A server error whose code is not one of the above |
| `::error/protocol` | Internal marker for "this ex-data already holds the wire shape" |
| `::error/json-parse` / `::error/json-encode` | The codec (`mcp/read-json`/`write-json`, thin wrappers over the shared `tools.agents.json` — see the README's "JSON: one shared hand-rolled codec" section) |
| `::error/invalid-registration` / `::error/duplicate-name` | `server/server` rejected a bad descriptor or URI template, or two tools, prompts or resources with the same name or URI |
| `::error/invalid-input-required` | `mcp/input-required` was given neither `inputRequests` nor `requestState` |
| `::error/mrtr-exhausted` / `::error/mrtr-unsupported-method` | The client's MRTR loop hit `:max-rounds`, or the server asked for MRTR on a method that may not use it |
| `::error/undeclared-input-request` / `::error/no-input-handler` | The server asked for a capability the client never declared, or one it declared without wiring a handler |
| `::error/transport` | The transport failed underneath a request: no connection, a server process that cannot be started or has ended, a stream or body cut off, an HTTP error status without a JSON-RPC body (`:status`). The original exception is the cause; `:timeout? true` when `http/connect!`'s `:timeout-ms` ran out |
| `::error/protocol-violation` | The peer answered with something the protocol does not allow: another id, neither result nor error, an unknown `resultType`, a cursor that repeats |
| `::error/invalid-options` | `http/connect!` got a URL or header that cannot be used, a non-fn `:http`, a `:timeout-ms`/`:connect-timeout-ms` that is neither nil nor a positive number, or a call of a tool with invalid header annotations; `stdio/connect!` got a command that is no vector of strings; `http/serve!` or `handle-http` got a bad `:allowed-origins` or `:max-body-bytes`, `server/server` a bad `:page-size`; `server/server`, `http/connect!` or `stdio/connect!` got a `:json` that is not a `{:read :write}` codec map |

`:type` values are flat keywords, not a `derive` hierarchy: flat keywords
compare and pattern-match the same everywhere, and nothing here needs
hierarchical dispatch.

### Legacy-client compatibility

`server/handle` implements only revision 2026-07-28 (SEP-2575), which
removed the `initialize` handshake and protocol-level sessions entirely — by
design, per its own docstring. A client still speaking an earlier revision's
classic handshake gets a flat `-32602` from `server/handle` on its very
first message, because that revision's `initialize` request carries no
`_meta` at all. This is not hypothetical: as of this writing, every
general-purpose MCP client this library has been run against in practice
(Claude Code's own) still sends the classic handshake.

`tools.agents.mcp.stdio/serve!` takes `:legacy-handshake? true` to bridge
this without touching `server/handle` itself:

```clojure
(stdio/serve! srv {:legacy-handshake? true})
```

What it does, all in the transport layer, none of it in the protocol core:

- Answers `initialize` locally with a classic `InitializeResult`.
  `server/handle` never sees this request. `protocolVersion` is the one the
  client asked for when it is 2025-11-25, 2025-06-18, 2025-03-26 or
  2024-11-05, and 2025-11-25 otherwise. `serverInfo` and `instructions` are
  the server's own. `capabilities` names what is registered of `tools`,
  `resources`, `prompts` and `completions`; never `subscribe`, `listChanged`
  or `logging`, which need requests those revisions do not have.
- Leaves `notifications/initialized` without an answer, like every
  notification.
- Answers `ping` with an empty result. `server/handle` has no `"ping"`
  method — the stateless revision has no session to keep alive — but a
  legacy client's keepalive MUST get a prompt response or it may drop the
  connection mid-session. That failure mode is invisible to a startup-time
  smoke test: it only shows up minutes into a real session.
- Repairs (not replaces) every other request's `_meta`: fills in
  `io.modelcontextprotocol/protocolVersion` and
  `.../clientCapabilities` only if missing, leaving any `_meta` the client
  did send — a legacy `tools/call` typically carries its own `_meta` (a
  `progressToken`), just never those two required fields. An
  all-or-nothing "stamp only if `_meta` is entirely absent" guard would
  therefore stamp nothing on exactly the requests that need it; clobbering
  the whole map instead would silently drop `progressToken`, which
  `server/handle` correlates progress notifications by.

The three pieces are individually public — `legacy-initialize-response`,
`legacy-stamp-meta`, and the line-level dispatcher `handle-line-legacy!` —
for a caller building its own loop instead of using `serve!` directly (e.g.
one layering additional interception, the way a private deployment's TLS
setup might sit beside this in the same process). `handle-line-legacy!` is
to `handle-line!` exactly as `:legacy-handshake? true` is to the default:
same signature, same return shape, with `initialize` and `ping` answered and
`_meta` repaired in front of `handle-message!`.

Two things of the older revisions are missing. A JSON-RPC batch, which 2025-03-26
had, is refused with -32600. And list changes and
resource updates do not reach such a client, since it cannot open a
`subscriptions/listen` stream.

This is opt-in and additive — plain `serve!` (the default,
`:legacy-handshake?` unset) is unchanged, and `server/handle` gained no new
surface at all. Leave it off for a revision-2026-07-28-native client, or a
test harness driving the server directly through JSON that already carries
`_meta`.

### Verification against the build-server tutorial

`examples/mcp/weather.cljc` is the tutorial's server, function for function —
`make_nws_request` → `http-get-json!`, `format_alert` → `format-alert`,
`get_alerts`, `get_forecast`, and `mcp.run(transport="stdio")` →
`stdio/serve!`. `test/tools/agents/mcp/examples_test.cljc` drives it two
ways: directly (every branch of both tools, including the three failure
paths the tutorial's `try/except` swallows) and end-to-end through a real
`client` over a real stdio subprocess, asserting the tool list, the schemas,
and byte-exact tool output.

The tutorial's logging section is honoured the way it insists: a stdio server
must never write to stdout, so `stdio/log!` writes to stderr, and a test
asserts that calling it puts nothing on stdout.

Two tutorial facilities have no equivalent here and their absence is the
divergence noted above: schema inference from type hints, and `Context`
injection by parameter *name* (`ctx` is always the handler's first argument).

### The everything server, row by row

The reference server registers 19 tools; this port registers 16.

| Reference | Port | Why |
|---|---|---|
| `echo` | `echo` | |
| `get-sum` | `get-sum` | |
| `get-tiny-image` | `get-tiny-image` | Same base64 payload, byte for byte |
| `get-annotated-message` | `get-annotated-message` | |
| `get-env` | `get-env` | |
| `get-structured-content` | `get-structured-content` | |
| `get-resource-links` | `get-resource-links` | |
| `get-resource-reference` | `get-resource-reference` | |
| `trigger-long-running-operation` | `trigger-long-running-operation` | Sleep is injected (`:sleep-fn`) so the test suite does not actually sleep |
| `trigger-elicitation-request` | `trigger-elicitation-request` | Now MRTR, not a server→client request |
| `trigger-url-elicitation` | `trigger-url-elicitation` | Same |
| `trigger-sampling-request` | `trigger-sampling-request` | Same |
| `get-roots-list` | `get-roots-list` | Same |
| `toggle-simulated-logging` | **`emit-simulated-logs`** | The reference toggles a per-session interval timer. There are no sessions and no server-push channel for request-scoped logs, so the tool emits its logs on the calling request's own stream, gated by that request's `logLevel`. A toggle would have nothing to toggle |
| `toggle-subscriber-updates` | **`touch-resource`** | Same reason: the reference's timer pushes `resources/updated` to session subscribers. Here a tool call bumps a resource's version and the notification fans out to whatever `subscriptions/listen` streams asked for that URI |
| `gzip-file-as-resource` | **`register-resource`** | The reference fetches an arbitrary URL and gzips it — neither of which a zero-dependency library provides. The interesting half is `registerSessionResource`, so the port keeps that: `register-resource` stores a caller-supplied payload and returns a `resource_link`. Session-scoped `demo://resource/session/<name>` becomes handle-scoped `demo://resource/registered/{handle}`, because SEP-2567 requires cross-request state to be named by an explicit identifier the client passes back |
| `simulate-research-query` | — | Tasks |
| `trigger-sampling-request-async` | — | Tasks |
| `trigger-elicitation-request-async` | — | Tasks |

The three Tasks tools are not ported because Tasks left the core protocol in
this revision for the `io.modelcontextprotocol/tasks` extension.
`server/server`'s `:methods` option — a map of method name to `(fn [ctx
request] result)` — is the seam an extension is built on, and it is the only
thing the port would need.

Resources, prompts and completions:

| Reference | Port |
|---|---|
| 7 static documents at `demo://resource/static/document/<name>`, read from `src/everything/docs/*.md` | Same 7 names and URIs, held in source. A server that needs its own working directory to answer `resources/read` is a worse demonstration than one that does not |
| 2 templates (`demo://resource/dynamic/text/{id}`, `.../blob/{id}`) | Same 2, plus `demo://resource/registered/{handle}` for `register-resource` |
| Nothing listed beyond the static documents | **Added:** 100 numbered resources (odd ids text, even ids blob) matching the templates' URIs, so that `resources/list` pagination is reachable at all — no other primitive here exercises it |
| `PAGE_SIZE = 10` over everything | `:page-size {:resources 10}`. A server whose purpose is to be explored must not hide 6 of its 16 tools behind a cursor |
| 4 prompts: simple, args, completions, embedded resource | Same 4 |
| Completions for prompt arguments, context-sensitive | Same, through the single `:completions` hook |

Everything impure is injected — `:timestamp-fn`, `:sleep-fn`, `:notify!`,
`:store` — so `everything-server` is a pure function of its inputs and the
suite can assert byte-exact output rather than shapes.

### Platform support

| | JVM Clojure | Babashka |
|---|---|---|
| Server core, both transports' pure halves | ✓ | ✓ |
| stdio `serve!` (be a server) | ✓ | ✓ |
| stdio `connect!` (drive a subprocess server) | ✓ | ✓ |
| HTTP `connect!` | ✓ | ✓ |
| HTTP `serve!` | ✓ `com.sun.net.httpserver` | ✓ built-in `org.httpkit.server` |

## Testing

```
clojure -M:test-mcp                             # JVM Clojure
bb test-mcp                                     # Babashka
./script/test-all.sh                            # every runtime, every library
```

The suite is hermetic: loopback only, ephemeral ports, and the only
subprocesses are the example servers, a server made to misbehave
(`hostile.cljc`), and small shell scripts that play a bad server.

- **`mcp_test.cljc`** — the core namespace: the JSON codec's error contract
  and framing safety (codec behaviour itself — round trips, full C0 escaping,
  surrogate pairs, JSON Lines — is `tools.agents.json-test` in the core
  suite), JSON-RPC framing, typed
  errors, `_meta` construction and extraction, capability helpers, content
  blocks, notifications, MRTR constructors. Opens with literal-value
  assertions on every protocol constant.
- **`conformance_test.cljc`** — one test per normative clause `server/handle`
  enforces: `resultType` on every result, `ttlMs`/`cacheScope` on every
  cacheable one, `serverInfo` stamping, `-32602` for missing or invalid
  `_meta`, the fixed `-32022` data shape, progress and log gating, `emit!`
  ordering, "`handle` never produces a JSON-RPC request" (there are no
  server-initiated requests in this revision), capability truthfulness, MRTR
  round trips, `-32021` both when a handler checks and when it forgets,
  pagination including per-kind page size, `subscriptions/listen` and its
  filter, and every malformed-message branch.
- **`client_test.cljc`** — a real client looped into a real server
  in-process, `server/handle` as `:send!`. Not a mock: request `_meta`, id
  minting (including MRTR's new-id-per-leg rule), per-request opt-ins,
  `result-of` backfill, code→`:type` mapping, discovery, pagination walking,
  the MRTR bound, refusal to answer an undeclared capability, `listen!` /
  `cancel!`, and all three `probe!` classifications.
- **`http_test.cljc`** — RFC 4648 Base64 vectors, UTF-8 round trips including
  astral planes, the header sentinel, `x-mcp-header` validation, `Mcp-Name`
  mirroring, every `-32020` case, code→status mapping, SSE framing (parsed
  back with the shared `tools.agents.sse`), and `handle-http` end to end
  (JSON, 405, 403, `-32700`, 202, SSE, listen streams).
- **`http_client_test.cljc`** — `http/connect!` over a real loopback socket
  (`tools.agents.test-support` mock, ephemeral ports), identical on both
  runtimes: mirrored headers as they arrive on the wire, `handle-http` JSON
  answers including a typed 404, 202 → nil, empty body and truncated
  streams as `::error/transport`; a notification observed while the server
  is still holding the response back; a `subscriptions/listen` stream
  delivering acknowledgment and change notifications live, then ending on
  the graceful-closure response; and `client/cancel!` and `:close!` each
  closing the connection, observed server-side as a disconnect.

  `http/serve!` on both runtimes, port 0: `server/discover` →
  `tools/list` → `tools/call` through `connect!`, the server codec on its
  handler threads, 404 off `:path`, a 403 for a forbidden `Origin`, and
  `:stop!` releasing the port.
- **`stdio_test.cljc`** — framing (one message per line; tool output that
  contains newlines cannot break it), `-32700` without an `id`, notification
  ordering, listen/notify/cancel/close, `log!` writing nothing to stdout, and
  a real subprocess round trip against the weather server.
  Legacy-handshake compatibility: `initialize`
  answered without reaching `server/handle` (and its version-omitted
  fallback), `notifications/initialized` and `ping` handled,
  `legacy-stamp-meta` repairing a partial `_meta` without losing
  `progressToken` (asserted by checking the progress notification it still
  drives) versus leaving a well-formed one untouched, the parse-error path
  unchanged, and a full classic session end to end through `serve!
  {:legacy-handshake? true}`.
- **`examples_test.cljc`** — both example servers, including every divergence
  claimed above: `resources-paginate-but-tools-do-not`,
  `static-documents-are-served-in-a-stable-order`,
  `the-tasks-tools-are-deliberately-absent`, handles replacing session
  resources, `touch-resource` reaching a notification sink, MRTR replacing
  server-initiated requests, and capability-gated tools that list
  unconditionally but refuse at call time. `examples_input_test.cljc` adds the
  arguments their schemas do not allow.
- **`survival_test.cljc`**, **`json_wire_test.cljc`** — whatever a handler throws
  or returns and whatever arrives, there is one answer and the next message is
  served, on stdio, with the older handshake and over HTTP.
- **`server_rules_test.cljc`**, **`results_test.cljc`**, **`registration_test.cljc`**,
  **`uri_template_test.cljc`**, **`subscriptions_test.cljc`**,
  **`client_rules_test.cljc`** — one table of cases per rule.
- **`http_rules_test.cljc`**, **`param_headers_test.cljc`**,
  **`http_host_test.cljc`**, **`http_client_rules_test.cljc`** — the same for
  Streamable HTTP: headers, status codes, parallel handlers, the body limit,
  and how a request fails, times out or is cancelled.
- **`stdio_client_test.cljc`**, **`child_process_test.cljc`** — `connect!`
  against servers that hang, die or talk nonsense, and each example started as
  a process of its own.
- **`simulation_test.cljc`** — random messages, headers, streams, lists and
  answers against a model written from this document (`simulation.cljc`). The
  seeds are fixed; `MCP_SIM_SEED`, `MCP_SIM_SEEDS` and `MCP_SIM_FACTOR` choose
  others and longer runs. A failure prints its seed and the smallest case that
  still shows it.

## License

Apache License 2.0 — see `LICENSE`.
