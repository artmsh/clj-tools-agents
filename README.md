# toolkit for programmatic agentic coding

Pure-Clojure libraries for talking to LLMs — four provider API clients
(Anthropic, OpenAI, Gemini, TypeSafe), one Model Context Protocol
implementation and an orchestration of several providers — under one shared
base namespace `tools.agents`. Each client whose vendor has an official
Python SDK is ergonomically modeled on it (`client` value standing in for the SDK's constructor,
resource methods matching its `create(**params)` calls, a typed `ex-info`
error hierarchy matching its exception classes); TypeSafe has none, so its
client follows the API's documentation. All run unmodified on **JVM
Clojure** and **Babashka**.

Merged from the formerly separate `corevector-anthropic` and
`corevector-openai` repos — same architecture in both (one shared
function for network I/O, `tools.agents.http/request!`; hand-rolled portable JSON codec, `ex-info`-with-`:type` error
hierarchy, two-runtime test matrix), now sharing one repo, one CI run, and
one `tools.agents.*` namespace root instead of two `corevector.*` ones.

| Library | Namespace | Docs |
|---|---|---|
| Anthropic Messages API | `tools.agents.anthropic` (+ `.batches`, `.credentials`, `.visualize`, `.spec`) | [docs/anthropic.md](docs/anthropic.md) |
| OpenAI Responses, Chat Completions & Decisions APIs | `tools.agents.openai` (+ `.batches`, `.credentials`, `.embeddings`, `.files`, `.fine-tuning`, `.images`, `.realtime`, `.webhooks`) | [docs/openai.md](docs/openai.md) |
| OpenAI Agents API (beta) — managed sessions, turns, subagents, OpenAI-hosted & self-hosted sandboxes, environment templates, vaults & credentials | `tools.agents.openai.agents` | [docs/openai-agents.md](docs/openai-agents.md) |
| Claude Managed Agents (beta) — agents, environments, vaults, credentials, sessions, session event stream, `await-idle`, reconnect | `tools.agents.anthropic.agents` | [docs/anthropic-agents.md](docs/anthropic-agents.md), [vaults](docs/anthropic-vaults.md) |
| Gemini Developer API | `tools.agents.gemini` | [docs/gemini.md](docs/gemini.md) |
| TypeSafe System One — typed questions answered with probabilities (also Experiential Labs' `jev-latest`) | `tools.agents.typesafe` | [docs/typesafe.md](docs/typesafe.md) |
| Model Context Protocol, revision 2026-07-28 — server, client, stdio & Streamable HTTP | `tools.agents.mcp` (+ `.server`, `.client`, `.stdio`, `.http`) | [docs/mcp.md](docs/mcp.md) |
| Multi-provider orchestration — call providers concurrently, fuse successful texts | `tools.agents.fusion` | [docs/fusion.md](docs/fusion.md) |

Each doc covers that library's usage, full API parity table against its
vendor SDK, error hierarchy, retries, and platform notes (streaming, HTTP
server hosting). [docs/divergences.md](docs/divergences.md) tabulates every
contract where the four SDK-backed provider clients deliberately behave
differently — each follows its own vendor SDK rather than the others — plus
a TypeSafe section for the one client with no vendor SDK. docs/mcp.md's
"The everything server, row by row" does the same for the MCP library
against the reference `everything` server. [docs/features.md](docs/features.md)
says why each feature exists, what it promises and where it stops.

## Requirements

- **JVM Clojure** 1.12 (`deps.edn`); no other dependencies.
- **Babashka ≥ 1.12.206**, declared as `:min-bb-version` in `bb.edn`. The
  oldest release all seven suites pass on, bisected over release binaries.
  Below it: 1.12.193–1.12.196 reject `.getCause` on
  `java.nio.channels.ClosedChannelException`, so a refused connection
  surfaces as `:sci/error` instead of the typed connection error. Up to
  1.12.205 the bundled httpkit server never sees a client disconnect, which
  fails the suites' stream-close tests. The library's own close works there.

## JSON: one shared hand-rolled codec

No JSON library is available on both runtimes without adding a dependency
(Babashka bundles one, JVM Clojure does not), so every library here uses the
small hand-written codec in `tools.agents.json` (`src/tools/agents/json.cljc`):

- `write-json` encodes nil/bool/number/string/keyword/vector/seq/map. Map keys
  (strings, keywords or symbols) pass through **verbatim**, with no
  kebab↔snake conversion; a keyword's namespace is dropped. The output is
  always valid JSON (RFC 8259). What JSON cannot say throws instead: a ratio,
  NaN, an infinity, two keys of one map with the same text (`{:a 1 "a" 2}`),
  and any other type. The error names the class of the value, never the value.
  **Every** character below 0x20 is escaped as `\u00XX`, so there is never a raw
  newline, which MCP's stdio framing depends on; a surrogate without its other
  half is escaped too.
- `read-json` decodes objects into maps with **string** keys, arrays into
  vectors, and keeps integers as integers. It accepts one value and white
  space, nothing else: text after the value, numbers JSON does not have
  (`010`, `1.`, `NaN`), numbers a double cannot hold (`1e400`), integers of more
  than 4,300 digits (Python's limit too) and raw control characters in strings
  are parse errors. Of two equal keys the last counts.
- Arrays and objects may be nested **1,000 levels** deep, for reading and
  writing, on every thread of both runtimes. One more is a typed error, not a
  `StackOverflowError`.
- `read-jsonl` decodes JSON Lines from a String or `java.io.Reader` into a
  lazy seq, skipping blank lines. A parse error's message names the 1-based
  line, and its ex-data carries `:line`.
- `(json/codec {:prefix :encode-type :parse-type})` returns
  `{:read :write :read-jsonl :key->str}` bound to one error contract.

Each client namespace keeps its own public `write-json`/`read-json` as thin
wrappers over a codec bound to that namespace's documented error `:type`
keywords and `<ns>/read-json: ` / `<ns>/write-json: ` message prefixes. For
example, `tools.agents.openai` throws `:tools.agents.openai/json-parse-error`,
and `tools.agents.anthropic` throws `:tools.agents.anthropic.error/json-parse`.
A client can swap in another codec with `:json`; see the next section.

## Tool schemas

`tools.agents.schema` provides portable, zero-dependency constructors for
JSON Schema: `object`, `string`, `number`, `integer`, `boolean`, `enum` and
`array`. They return ordinary string-keyed wire maps, with explicit required
fields and verbatim options for constraints and extensions. See
[Schema constructors](docs/mcp.md#schema-constructors) and `examples/mcp/`
for input/output schemas and nested `x-mcp-header` annotations.

The `.spec/` directory contains generated `clojure.spec.alpha` caches;
the maintained design and API documentation lives in `docs/`.

## Bring your own HTTP client / JSON codec

Every client takes `:http` and `:json`. `:http` is a request fn that replaces
`tools.agents.http/request!` for all of its network I/O: anthropic (with
batches, anthropic.agents and the profile / workload-identity token
exchanges `client` resolves), openai (every resource namespace, openai.agents included), gemini,
typesafe, fusion provider specs, and `tools.agents.mcp.http/connect!`. Streaming goes
through it too.

The fn has exactly `request!`'s contract:

- it takes `{:method :url :headers :body :multipart :query :as :timeout-ms
  :connect-timeout-ms}`; `:as` is `:string`, `:bytes` or `:stream`; clients
  always pass both timeout keys, nil meaning disabled (see Timeouts below);
- a `:query` goes before a `#fragment` of the URL, which is not sent;
- it returns `{:status :headers :body}` for **any** status, with lower-cased
  header names, and throws only when no response arrives (the client types
  that as its connection error and retries it);
- for `:as :stream` the body is a `java.io.InputStream`; a String or byte[]
  body is accepted and wrapped;
- it ends the exchange itself after `:timeout-ms`; the client sets no timer of
  its own.

What your fn writes into its own exceptions is your fn's responsibility: the
client repeats their message and attaches them as the cause, so do not put
headers or request bodies there, which may hold credentials.

```clojure
;; pseudocode: adapt a hato-style client
(defn hato-http [{:keys [method url headers body query as timeout-ms]}]
  (let [resp (hato/request {:method method :url url :headers headers :body body
                            :query-params query :timeout timeout-ms
                            :as (case as :stream :stream :bytes :byte-array :string)
                            :throw-exceptions? false})]
    {:status  (:status resp)
     :headers (update-keys (:headers resp) clojure.string/lower-case)
     :body    (:body resp)}))

(anthropic/client {:api-key k :http hato-http})
(fusion/fuse [{:provider :openai :model "m" :http hato-http} ...] prompt)
```

`:json` replaces the built-in codec for a client's wire traffic: request
bodies, responses, error bodies, stream events and JSONL batch results. It is
`{:read (fn [String] value) :write (fn [value] String)}`; `:read-jsonl` is
derived from `:read`. `:read` must return **string-keyed** maps and vectors,
as the built-in codec does, since every accessor here looks keys up as
strings. Anything the codec throws is rethrown as the client's own
`json-parse` / `json-encode` error type, with the codec's exception as the
cause. MCP takes `:json` on `server/server` (used by `handle-http`,
`serve!`, `sse-event` and `stdio/connection`) and on both transports'
`connect!`.

```clojure
;; pseudocode: jsonista, keys left as strings
(def jsonista {:read  #(jsonista.core/read-value %)
               :write #(jsonista.core/write-value-as-string %)})

(openai/client {:api-key k :json jsonista :http hato-http})
(server/server {:name "s" :tools [...] :json jsonista})
```

Some JSON stays on the built-in codec: each namespace's public
`read-json`/`write-json`, `anthropic/accumulate-event`'s tool-input parsing,
`anthropic.visualize`, credential files and token exchanges, and
`openai.batches/batch-input-jsonl` (no client argument). A non-fn `:http` or
a non-codec `:json` throws the client's `invalid-options` error at
construction, and at each request for a client changed with `assoc`. A
credential source you build yourself does not inherit the client's `:http`:
pass it to `tools.agents.openai.credentials/workload-identity-source` and
the metadata providers (`:http`), or to
`tools.agents.anthropic.credentials` constructors (`:http-fn`). See
[docs/divergences.md](docs/divergences.md).

## Timeouts

Every client defaults to the official SDKs' timeouts (openai-python and
anthropic-sdk-python: `httpx.Timeout(timeout=600, connect=5.0)`); python-genai
has none, and the gemini client uses the same values:

| option | default | meaning |
|---|---|---|
| `:connect-timeout-ms` | 5000 | TCP/TLS connect timeout |
| `:timeout-ms` | 600000 | non-streaming calls: deadline for the whole response; streams: deadline for the response **headers**, and for the body when the answer is an error |

Both are client options on `anthropic/client`, `openai/client` (every openai
resource namespace and openai.agents), `gemini/client`, `typesafe/client`,
`mcp.http/connect!` and fusion provider specs. nil disables either. A
number above 1e15, such as `Long/MAX_VALUE`, is cut to 1e15; zero, a negative
number, NaN, an infinity and what is no number are refused with the client's
`invalid-options`. Override per call with `(assoc client :timeout-ms n)`;
`anthropic/request!` and `openai/request!` also take both keys per request.

The body of a 2xx stream is never timed, so a long SSE stream or an MCP
`subscriptions/listen` is not cut; bound a stalled stream with
`tools.agents.stream/close!` from a watchdog. A timeout is retried like any
connection failure (the SDKs retry `APITimeoutError`) and surfaces as the
client's connection-error `:type` with `:timeout? true` in `ex-data` and the
`java.net.http.HttpTimeoutException` as cause; MCP throws
`:tools.agents.mcp.error/transport` with `:timeout? true`. Credential token
exchanges keep their own SDK timeouts (anthropic 30 s, openai 10 s).

## What is never sent again

`:max-retries` and the retry after a 401 are for failures that may pass. Three
things end a call at once, on every client:

- **An interruption** of the calling thread, during a request, while reading a
  stream or in the pause before a retry. The exchange is cancelled and the
  `InterruptedException` itself propagates.
- **A request that cannot be built**: a base URL that is none, a `:path` of
  `request!` that does not begin with `/`, a credential with a line break, a
  header that may not be set or whose value has anything but visible ASCII,
  spaces and tabs (the JDK would send `?` for an `é`). It throws the client's
  `invalid-options`, `invalid-credentials` or `invalid-request` before any I/O.
  `tools.agents.http/request!` on its own throws
  `:tools.agents.http/invalid-request` with `:problem` (`:url`, `:header` or
  `:method`) and the name in `:header`. The value is never shown.
- **A body that can be read only once**: a `java.io.InputStream`, as the body or
  in a multipart part. Its first failure surfaces, a 401 with a refreshable
  credential too. Pass bytes, a `File` or a `Path` to have retries.

## Refreshable credentials: `tools.agents.token`

Static keys (`:api-key`, `:auth-token`) are resolved once by `client`. A
token that expires goes in `:credential-source` instead, on the anthropic,
openai (and so openai.agents) and gemini clients:

```clojure
(require '[tools.agents.token :as token])

(def src (token/token-cache {:fetch! (fn [] {:token (exchange!) :expires-at epoch-ms})
                             :refresh-skew-ms 60000}))
(oai/client {:credential-source src})
```

- The client calls `(token/token! src)` before **every** attempt, retries
  included. The body is still encoded once.
- `token-cache` returns the cached token until `expires-at` minus the skew
  (capped at half the token's lifetime); `nil` `:expires-at` never expires.
  Refresh is single-flight: concurrent callers share one in-flight `fetch!`.
  A failed fetch throws to every waiter and leaves nothing cached, so the
  next call fetches again. Fetch failures propagate as-is; they are not
  retried as connection errors. An interrupted fetch fails only its own
  caller: one of the waiters fetches again.
- A `fetch!` that asks its own source for a token throws
  `:tools.agents.token/recursive-fetch`. A clock that went back behind the time
  of the fetch makes a token that expires stale.
- A source that returns no usable token (nil, blank, not a String, or with a
  character no header can carry) throws the client's `invalid-credentials`, and nothing is
  sent. `token-cache` does not keep such a token: the next call fetches again.
- On a 401 the client calls `(token/invalidate! src used-token)` and retries
  **once**, outside `:max-retries` and without backoff. A second 401 throws
  the usual authentication error (openai also invalidates the token again, as
  openai-python does, so the next call refetches). Static keys never retry a 401.
- `:credential-source` replaces `:api-key`/`:auth-token` and the env vars;
  combining them throws `invalid-credentials` (per-client `:type`).
  Anthropic sends the token as `Authorization: Bearer` plus
  `anthropic-beta: oauth-2025-04-20`, openai as `Authorization: Bearer`,
  gemini as `Authorization: Bearer` instead of `x-goog-api-key`.
- openai only: `:api-key` may be a zero-arg fn (openai-python's callable
  `api_key`, e.g. an Azure Entra token provider). It becomes a source that
  calls the fn before every attempt with no cache and declines
  `invalidate!`, so a 401 is not retried, as in the SDK. See docs/openai.md.
- **Extension point.** Anything satisfying the `tools.agents.token/TokenSource`
  protocol (`-token`, `-invalidate`) is accepted. Workload identity, profile
  files and callable keys (#35–#38) are constructors returning a source,
  wired into each client's private `resolve-client-credentials`; the public
  `resolve-credentials` functions are unchanged.
- **Anthropic Workload Identity Federation** (#35) is the first such source:
  `tools.agents.anthropic.credentials/workload-identity-source`, discovered
  automatically from `ANTHROPIC_FEDERATION_RULE_ID`,
  `ANTHROPIC_ORGANIZATION_ID` and `ANTHROPIC_IDENTITY_TOKEN[_FILE]` when no
  static Anthropic key or token is set. See
  [docs/anthropic.md](docs/anthropic.md#workload-identity-federation).
- **Anthropic profiles** (#36): `ANTHROPIC_PROFILE` / `ANTHROPIC_CONFIG_DIR`
  / `active_config` / `~/.config/anthropic/configs/default.json`, or
  `(anthropic/client {:profile "work"})`. `user_oauth` profiles refresh with
  a `refresh_token` grant and write the new tokens back atomically (0600);
  `oidc_federation` profiles run WIF with a disk cache. See
  [docs/anthropic.md](docs/anthropic.md#profiles).
- **OpenAI Workload Identity Federation** (#38):
  `tools.agents.openai.credentials/workload-identity-source` with a subject
  token provider (`k8s-service-account-token-provider`,
  `gcp-id-token-provider`, `azure-managed-identity-token-provider` or a fn),
  passed explicitly as `:credential-source`; no env vars, as in the SDK.
  Exchanges at `auth.openai.com/oauth/token`, refreshes 1200 s before expiry,
  re-exchanges once on a 401. `admin_api_key` is still not ported. See
  [docs/openai.md](docs/openai.md#workload-identity-federation).

## Usage

```clojure
(require '[tools.agents.anthropic :as anthropic])

(def client (anthropic/client {:api-key (System/getenv "ANTHROPIC_API_KEY")}))
(def messages (anthropic/add-user-message [] "Say hello in one short sentence."))
(-> (anthropic/messages-create client
      {"model" "claude-sonnet-4-6" "max_tokens" 1000 "messages" messages})
    (anthropic/output-text))
```

```clojure
(require '[tools.agents.openai :as oai])

(def client (oai/client {:api-key (System/getenv "OPENAI_API_KEY")}))
(-> (oai/responses-create client
      {"model" "gpt-5.5" "input" "Say hello in one short sentence."})
    (oai/output-text))
```

```clojure
(require '[tools.agents.openai :as oai]
         '[tools.agents.openai.agents :as agents])

(def client (oai/client {:api-key (System/getenv "OPENAI_API_KEY")}))  ;; same client, agents/* just adds "OpenAI-Beta: agents=v1"
(def session (agents/sessions-create client
               {"agent" {"model" "gpt-6-astra" "instructions" "Write clean code, run it, and report the actual output."}
                "environment" {"type" "openai_hosted"}
                "input" "Create tree.py and run it."}))
;; Poll the root turn, not the session (or stream: sessions-create-stream + await-root-turn);
;; a failed turn throws :tools.agents.openai/turn-failed:
(agents/poll-root-turn client (get session "id"))
(agents/items-output-text (agents/sessions-items-list client (get session "id") {"order" "asc"}))
```

```clojure
(require '[tools.agents.gemini :as gemini])

(def client (gemini/client {:api-key (System/getenv "GEMINI_API_KEY")}))
(-> (gemini/generate-content client "gemini-2.5-flash"
      {"contents" [{"role" "user" "parts" [{"text" "Say hello in one short sentence."}]}]})
    (gemini/output-text))
```

```clojure
(require '[tools.agents.mcp.server :as server]
         '[tools.agents.mcp.stdio :as stdio])

(stdio/serve!
 (server/server
  {:name "weather" :version "1.0.0"
   :tools [{:name "get_alerts"
            :description "Get weather alerts for a US state."
            :input-schema {"type" "object"
                           "properties" {"state" {"type" "string"}}
                           "required" ["state"]}
            :handler (fn [ctx args] (fetch-alerts (get args "state")))}]}))
```

See `examples/anthropic/`, `examples/openai/`, `examples/gemini/`,
`examples/mcp/` and `examples/fusion/` for complete, runnable ports of real
usage shapes from each vendor SDK, the MCP reference servers, and
multi-provider orchestration — see each doc's Usage section for the full
list.

## Testing

```
./script/check.sh          # everything main is gated by, about a minute, two or more on a busy machine; also: bb check
./script/check.sh lint     # one or more of the stages lint, static, test, gate
./script/test-all.sh       # the suites alone, on both runtimes
./script/isolation.sh      # macOS, by hand: the suites in a sandbox without network, clean and with fake provider variables
```

| Stage | Checks |
|---|---|
| `lint` | clj-kondo over `src`, `test`, `examples` and `script`: no warnings, on the `:clj` and on the `:bb` reader branches |
| `static` | no Clojure file lies outside `src/tools/agents`, `test/tools/agents`, `examples` and `script`, and none stands in for another; every namespace under `src` and `examples` loads on JVM Clojure and on Babashka; the compiler reports no reflection or boxing in `src`; `deps.edn` has no dependency but Clojure; the shell scripts parse |
| `test` | `script/test-all.sh`: all seven suites (core, anthropic, openai, gemini, mcp, fusion, typesafe) on both runtimes |
| `gate` | `script/gate_test.clj`: the merge gate's own test, in throwaway repositories |

One suite alone: `clojure -M:test-core` or `bb test-core`, and the same for the other names. Test files are
found by name: `test/tools/agents/<suite>_test.cljc` and every `*_test.clj[c]` under
`test/tools/agents/<suite>/` belong to that suite, any other test file to core. A suite or a test file without
tests fails, and so does a `deftest` in a file with another name, a suite that ran fewer tests than it has, and a
test file that changes `clojure.test`.

The simulations and laws in the suites try random cases from fixed seeds. `SIM_SEED=1000000 SIM_FACTOR=50 bb test-core`
starts at another seed, runs 50 times as many cases and prints what they covered; the MCP simulation has its own
`MCP_SIM_SEED`, `MCP_SIM_SEEDS` and `MCP_SIM_FACTOR`. A failure prints its seed and a shrunk case: run the suite with
`SIM_SEED` set to that seed, and the failing case comes first.

The suites are hermetic — mock servers and loopback only; the runner points any other request at a closed port. Independent of the
shell's environment: tests that exercise env fallback inject the lookup, so an exported `OPENAI_API_KEY`,
`ANTHROPIC_API_KEY`, `GEMINI_API_KEY`, `*_BASE_URL` etc. changes no outcome. `check.sh` goes further and
passes none of them on; it also sets a temporary `HOME`. Live tests run only under an explicit
`ANTHROPIC_LIVE=1` / `OPENAI_AGENTS_LIVE=1`, never because a key is present, and never in `check.sh`. See each
doc's Testing section for what each suite covers; the core suite (`tools.agents.json`, the
shared JSON codec, `tools.agents.http`, the shared request function,
`tools.agents.sse`, the pure SSE parser, `tools.agents.retry`, the retry loop
every client runs its per-SDK policy through, and `tools.agents.stream`, the
streaming transport — see docs/openai.md's "Streaming transport") is
documented in those namespaces' docstrings.

`check.sh` needs `clojure` (and a Java that it finds), `bb`, `clj-kondo`, `git` and `perl` on `PATH`; a missing one fails
it. The merge gate needs `java` on `PATH` too.

### The merge gate

`main` moves forward only to a commit whose files pass `script/check.sh`; it may go back to any of its ancestors
without a check, and a failing commit inside a merged branch is such an ancestor. A git `reference-transaction` hook sees to
that for commits, merges, fast-forwards, rebases, resets, pulls, pushes into the clone and `update-ref`, and
`--no-verify` does not skip it. It is local configuration, so every clone installs it once, for all its worktrees:

```
bb install-gate            # writes a stub to .git/hooks
bb install-gate --check    # changes nothing; exit 1 unless the gate is in force
bb gate [REV]              # check a commit now (HEAD by default), so that moving main to it is immediate
```

- The hook runs the checks on a temporary clone of the commit, not on the working tree. A pass is recorded in
  `.git/gate` for the same files, checks and tool versions; the last 20 logs are there too. One run at a time,
  1800 seconds at most (`GATE_LIMIT`), so that a busy machine does not refuse a good commit. Git holds the lock on
  `main` during the run; `bb gate` beforehand avoids that.
- Deleting or renaming `main`, renaming a branch onto it, making it a symbolic ref and writing it in other upper and
  lower case are refused. Replacement objects (`git replace`) are ignored.
- A commit that changes the checks (`script/`, `.clj-kondo/config.edn`, `deps.edn`, `bb.edn`, the test runner) must
  pass `main`'s version of them and its own. To drop a check, to loosen the lint configuration for code that needs it,
  or to change an alias or task that `main`'s checks cannot do without, move `main` twice: first with the change to
  the checks, then with the rest. A changed hook is tested by `main`'s `script/gate_test.clj`.
- **After a refused fast-forward, merge or reset** the working tree already has the refused files, while `main` stayed.
  The gate prints the failing stage, the log and the command that puts the files back, such as
  `git read-tree -m -u <refused commit> HEAD` or `git merge --abort`. After a refused commit the changes are still staged.
- It is a safeguard, not a security boundary: `git -c core.hooksPath=/dev/null ...` bypasses it, and
  `git branch -C <branch> main` calls no hook.
- Nor does it see through tests written to deceive it. A test file runs in the process that counts the tests, so one
  that prints `Ran 1 tests` and calls `(System/exit 0)` passes (without the line it fails). A test that is deleted,
  commented out or asserts nothing, and a `#_:clj-kondo/ignore` or `:clj-kondo/config` in a source file, are left to
  whoever reads the diff.
- `release-install-hook` and `local-ci-hook` use the same hook file. Do not run their `ensure --apply` here: it would
  replace the gate. `bb install-gate --check` tells.
- Remove it with `rm "$(git rev-parse --git-common-dir)"/hooks/{reference-transaction,merge-gate}`.

GitHub CI runs `check.sh`. The Forgejo runner has no `clj-kondo`, so its workflow runs the `static` and `test` stages.

`script/live-check.sh` is OpenAI's manual, non-CI live smoke check against a
real endpoint — see docs/openai.md's Live smoke check section.

## License

Apache License 2.0 — see `LICENSE`.
