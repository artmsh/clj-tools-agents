# QA scenarios: shared code, Gemini, TypeSafe, fusion

Expected results come from the [README](../../README.md), [divergences](../divergences.md), [gemini](../gemini.md), [typesafe](../typesafe.md), [fusion](../fusion.md), the docstrings of public functions, and [features](../features.md) C1-C18; where they are silent, from the vendor's Python SDK, named in the row. Feature IDs stand in parentheses after the expected result. "Covered by" names a test only where its assertions fail when the behaviour breaks; test namespaces are below `tools.agents`. "Needs a ruling" marks a row whose requirement is unclear. The other areas test their use of the shared code; these rows test its own contract.

## JSON encoding and decoding (C2)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| CORE-1 | Write, then read back: nil, booleans, integers, doubles, strings, nested maps and vectors, a lazy seq, keys given as string, keyword and symbol | The same data with string keys, vectors and integers kept as integers; key names unchanged (`max_tokens`, `maxOutputTokens`) (C2) | high | unit | json-test/read-json-round-trips, json-test/write-json-collections |
| CORE-2 | Write strings and keys with a quote, a backslash and every character below 0x20 | Valid JSON without a raw control character or newline; reading it gives the input (C2) | high | unit | json-test/write-json-escapes-every-control-character, json-test/write-json-string-escaping |
| CORE-3 | Write NaN, Infinity and -Infinity, as double and float, alone and nested | Typed encode error, as for a ratio; never the bare words `NaN` or `Infinity`, which are not JSON (C2, C10) | high | unit | none |
| CORE-4 | Write a ratio, set, function, character, date, `java.util` map, and maps with a numeric or nil key | Typed encode error with the caller's prefix; no partial output (C2, C10) | medium | unit | part: json-test/write-json-rejects-unsupported leaves out nil key, character, date and Java collections |
| CORE-5 | Write a map whose keys fall together as text: `:a` with `"a"`, `:x/id` with `:y/id` | Never an object with the same member twice; whether a namespace is kept, dropped or refused needs a ruling (C2) | medium | unit | none |
| CORE-6 | Integers at and beyond the range of a long (max / max+1, 30 digits), BigInt, BigDecimal with an exponent, 1e21, 1e-7, -0.0, in both directions | Integers exact in both directions; every number written fits the JSON grammar (C2) | high | unit | part: json-test/read-json-scalars and json-test/write-json-scalars use small numbers only |
| CORE-7 | Read number tokens outside the grammar: `-`, `--1`, `-.5`, `-e`, `1.`, `1.e5`, `01.5`, `-01.5`, `00.1`, `1e`, `1-2`, `+1`, `NaN`, `Infinity`; alone, in an array and as a member | Typed parse error for each; never a symbol or a repaired number (C2) | high | unit | part: json-test/read-json-rejects-leading-zero-numbers has only integers with a leading zero |
| CORE-8 | Read `1e308` / `1e400` and their negatives | The first is the double; the second is not a value that `write-json` later refuses or writes as invalid JSON (error or infinity needs a ruling) (C2) | low | unit | none |
| CORE-9 | Read a complete value followed by more: `{"a":1} x`, `{"a":1}{"b":2}`, `1 2`, `[1]]`, `nullx`, `truefalse`, `0x10` | Typed parse error: malformed input never gives a partial result. Trailing whitespace alone is accepted (C2) | high | unit | none |
| CORE-10 | Read strings with a bad escape: unknown letter, unicode escape with 3 digits, a sign (`+123`) or a space; a raw newline or tab inside the string; no closing quote | Typed parse error for each (C2) | medium | unit | part: json-test/read-json-malformed-throws leaves out sign, space and raw control characters |
| CORE-11 | Surrogates: an escaped pair in upper and lower case hex, a raw pair, a lone half; write a string that holds a lone half and send it as a UTF-8 body | A pair gives one code point. A lone half is read without a crash and leaves as an escape, not as `?` (C2) | medium | unit | part: json-test/read-json-decodes-surrogate-pairs covers pairs only |
| CORE-12 | Every proper prefix of a valid document that has all value kinds | Typed parse error for each prefix, no other exception and no value (C2) | medium | unit | part: json-test/read-json-malformed-throws has 12 fixed inputs |
| CORE-13 | Arrays and objects nested 1,000 / 100,000 deep, read and written, by `read-json`, a client response, an error body and a stream event | 1,000 works. 100,000 gives the typed parse or encode error that `(catch Exception)` sees; no StackOverflowError leaves the library on either runtime (C2, C10) | high | unit | none |
| CORE-14 | Read an object that has a member twice | No exception; the last value is kept, on both runtimes (C2) | low | unit | none |
| CORE-15 | Read empty text, whitespace only, nil, text with a leading BOM, and a value inside JSON whitespace | The last is read; the others give the typed parse error (C2) | low | unit | part: json-test/read-json-malformed-throws has the empty string only |
| CORE-16 | JSON Lines from a String and a Reader: blank lines, CRLF, a bad line in the middle, laziness | One value per line; the bad line throws when it is reached, with its 1-based `:line` (C2) | medium | unit | json-test/read-jsonl-errors-carry-the-line-number, json-test/read-jsonl-is-lazy, json-test/read-jsonl-decodes-one-value-per-line |
| CORE-17 | JSON Lines with a raw U+2028 inside a string, a cut last line, and a Reader checked afterwards | U+2028 ends no line; the cut line is a typed error with its number; the Reader is still open (C2) | low | unit | none |
| CORE-18 | The codec bound to a client's contract: encode, parse and JSON Lines errors | The message prefix and `:type` belong to the calling library (C2, C10) | medium | unit | json-test/codec-carries-the-callers-error-contract, gemini-test/json-codec-error-contract |
| CORE-19 | Read and write a 5 MB string (a base64 image), plain and with escapes, on both runtimes | Correct, and the time grows in step with the length (seconds at most) (C2) | medium | unit | part: json-test/read-json-handles-long-strings stops at 50,000 characters |

## Injected HTTP function and codec (C3)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| CORE-20 | `:json` with `:read` and `:write` that work, that throw, and that throw an error already of the client's type | Used for all wire traffic; a foreign exception becomes the client's parse or encode error with the cause kept; JSON Lines are derived (C3) | high | unit | json-test/wrap-codec-delegates-and-types-errors, json-test/wrap-codec-derives-read-jsonl, gemini-test/injected-json-encodes-and-decodes-the-wire |
| CORE-21 | `:http` on a Gemini client for a call, a stream, a retry and a timeout setting | Every exchange goes through it, with both timeout keys always present (C3) | high | unit | gemini-test/injected-http-carries-generate-content, gemini-test/injected-http-carries-a-stream, gemini-test/injected-http-transport-failure-is-retried-then-typed, gemini-test/timeouts-reach-the-http-fn |
| CORE-22 | `:http` nil, a string, a map or a keyword; `:json` without `:write`; a bad timeout; on Gemini and TypeSafe | `invalid-options` with `:option` when the client is built (C3, C10) | medium | unit | gemini-test/invalid-http-option-is-rejected-at-construction, gemini-test/invalid-json-option-is-rejected-at-construction, typesafe-test/client-defaults-and-validation |
| CORE-23 | An injected function returns a nil body, or a body of a wrong type, with status 200 and with 500, for a call and for a stream | A typed error of the client, or for a stream with a nil body no events and `:eof`; never a NullPointerException or ClassCastException (C3, C10) | medium | unit | part: http-test/stream-body-coerces-injected-bodies tests the helper, not a client |

## One HTTP exchange (C1, C4)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| CORE-24 | GET, POST, PUT, PATCH, DELETE with a body, query and headers | Method, path, query, headers and body arrive as given (C1) | high | integration | http-test/request-sends-every-method-with-body-query-and-headers |
| CORE-25 | Raw bytes of a request to a cleartext server, on both runtimes | The request line says HTTP/1.1; no HTTP/2 preface and no `Upgrade` or `HTTP2-Settings` header (C1) | high | integration | none |
| CORE-26 | Answers 301, 302, 307 and 308 with a `location` on the same server | Returned as they are after one request; the target is never contacted, so no credential goes there (C1) | high | integration | none |
| CORE-27 | Answers 200, 204, 304, 404 and 500, with and without a body | Returned, never thrown; an empty body is `""` (C1) | medium | integration | part: http-test/response-headers-are-lower-cased-and-repeats-are-vectors has one 429 |
| CORE-28 | Response headers in mixed case, one sent twice | Lower-case names; one value is a String, several are a vector in order (C1) | medium | integration | http-test/response-headers-are-lower-cased-and-repeats-are-vectors, http-test/normalize-headers-lower-cases-and-vectors-repeats |
| CORE-29 | No complete answer: refused, unknown host, closed before the headers, closed in the middle of a Content-Length body | The transport exception, unwrapped; no partial body is returned (C1) | high | integration | part: http-test/transport-failure-throws-unwrapped has only a refused connection |
| CORE-30 | Two calls with a pause in which the server closes the idle connection; `request!`, then a client with retries | The second may fail once at `request!` (Known limits); the client absorbs it and the server handles each logical call once (C1, C5) | medium | integration | none |
| CORE-31 | All 256 byte values sent and received with `:as :bytes` | Unchanged in both directions (C1) | medium | integration | http-test/bytes-round-trip-untouched |
| CORE-32 | A server that never answers, and one that stalls in the body, for `:string`, `:bytes` and `:stream` | HttpTimeoutException near `:timeout-ms`, and the connection is closed; a stream body is not timed (C4) | high | integration | http-test/a-server-that-never-answers-times-out-and-the-connection-is-closed, http-test/a-stalled-body-times-out-a-non-streaming-request, http-test/a-stream-body-outlives-the-request-timeout |
| CORE-33 | Timeout values nil, 0.5, 1, 0, -1, NaN, Infinity, larger than a long, text; at `client` and at `request!` | nil waits; a positive finite number works; all others are refused with a typed error before I/O (C4, C10) | medium | unit | part: http-test/invalid-timeout-values-are-rejected-before-io leaves out Infinity, NaN and huge numbers |
| CORE-34 | A connect that gets no answer (full backlog), with `:connect-timeout-ms` 200 and a long `:timeout-ms` | Fails near 200 ms; at a client a connection error with `:timeout? true`, retried (C4, C5) | medium | integration | part: http-test/timeout-defaults-are-the-sdk-values reads the setting and never lets it expire |
| CORE-35 | Defaults 5 s and 600 s, nil, a value per client, a value per request | Request over client over default; nil disables and does not mean the default (C4) | medium | unit | http-test/timeout-defaults-are-the-sdk-values, gemini-test/client-timeouts-default-to-600-s-and-5-s |
| CORE-36 | A streaming call whose answer is a non-2xx with a body that stalls | Ends by itself with the typed status or connection error; the caller holds no stream that it could close (C4, C9) | high | integration | none |
| CORE-37 | Query maps with nested maps, vectors, nil, empty text, reserved characters; a URL that already has a query | Bracket names, encoded values, empty values dropped, joined with `&` (C1) | medium | unit | http-test/flatten-params-uses-bracket-nesting, http-test/encode-params-url-encodes-names-and-values, http-test/request-query-appends-to-an-existing-query-string |
| CORE-38 | `encode-path-segment` of `/`, `?`, `#`, `%`, space, colon, non-ASCII | One segment, colon literal, UTF-8 bytes in upper-case hex (C1) | high | unit | http-test/encode-path-segment-matches-openai-python-quoting |
| CORE-39 | A path segment of `.`, `..` or `%2e%2e` given as an id | Cannot reroute the request, as the docstring promises; openai-python's `path_template` (`_utils/_path.py`) refuses dot segments (C1) | high | unit | none |
| CORE-40 | Errors that carry no answer, with `timeout-exception?`: wrapped, nested, a refused connection | True only for a timeout anywhere in the cause chain (C4) | low | unit | http-test/timeout-exception?-walks-the-cause-chain |

## Multipart bodies (C1)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| CORE-41 | Fields, repeated names, bracket names, a file part, exact bytes and Content-Length | The documented bytes; a file is streamed from disk and keeps a known length (C1) | high | integration | http-test/multipart-chunks-golden-bytes, http-test/multipart-request-sends-the-encoder-bytes-with-content-length |
| CORE-42 | Part name and filename with quote, CR LF, `; filename=`, backslash, non-ASCII and the text of a boundary, read back by an independent parser | The same number of parts with the same names; no added header or part (C1) | high | unit | part: http-test/multipart-chunks-golden-bytes has quote and non-ASCII, not CR LF |
| CORE-43 | A part `:content-type` that contains CR LF | Refused, or sent so that it adds no header (C1) | medium | unit | none |
| CORE-44 | Two requests in a row; content that contains a line like the boundary | Each request has its own unguessable boundary, and the content arrives whole (C1) | low | unit | none |
| CORE-45 | A File that is missing, is a directory, or is deleted before the retry | A typed or IO error; no request that looks complete with an empty file (C1, C5) | medium | integration | none |
| CORE-46 | A body or part content of an unsupported type; `:body` together with `:multipart` | `invalid-request` before I/O (C10) | medium | unit | part: http-test/multipart-and-body-are-exclusive leaves out unsupported types |

## Retries and credentials together (C5, C6, C10)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| CORE-47 | Loop budget 0, 2; success, retryable and permanent outcomes | Attempts are at most budget + 1; one sleep before each retry; the last outcome reaches `:finish` (C5) | high | unit | retry-test/budget-spent-hands-last-outcome-to-finish, retry-test/max-retries-zero-is-one-attempt, retry-test/non-retryable-outcome-finishes-at-once |
| CORE-48 | 401, then two 500, then 200, with a budget of 2; a second 401; a source that declines | One free retry without sleep, the full budget left; the second 401 is final (C5, C6) | high | unit | retry-test/auth-retry-keeps-the-full-budget, retry-test/second-401-finishes-and-is-invalidated-only-on-request, retry-test/declined-401-falls-through-to-retryable |
| CORE-49 | Client with a token source: 503, 401, timeout, 200 in every order, with a budget of 2 and of 1 | Success exactly when the failures other than the first 401 fit the budget; each attempt carries the current token; `:retries-taken` counts budget retries only (C5, C6) | high | integration | part: retry-test/auth-retry-keeps-the-full-budget tests one order without a client or a timeout |
| CORE-50 | Token source on Gemini, static key on Gemini, 401 each time | The source is invalidated and asked again once; a static key is not retried; no token in `ex-data` (C6) | high | integration | gemini.live-test/credential-source-401-invalidates-and-retries-once-outside-budget, gemini.live-test/credential-source-second-401-surfaces-and-static-key-401-is-not-retried |
| CORE-51 | Headers and body on a retry | A token is fetched for each attempt; the body is byte for byte the same (C5, C6) | medium | integration | gemini.live-test/credential-source-token-requested-per-attempt, typesafe-test/status-429-is-retried-then-succeeds |
| CORE-52 | A request that can never be sent: key with a trailing newline, base URL or model with a space, a restricted header such as `Host` | A typed error at once: no retry and no backoff sleep, since nothing temporary failed (C5, C10) | high | unit | none |
| CORE-53 | A marker key or token, then each failure: refused header value, refused connection, status, parse error; search message, `ex-data` and all causes | The marker appears nowhere (C6, C10) | high | unit | part: gemini.live-test/credential-source-second-401-surfaces-and-static-key-401-is-not-retried searches only the `ex-data` of a 401 |
| CORE-54 | The calling thread is interrupted during the exchange, and during the backoff sleep | The exchange is cancelled and the call ends promptly as interrupted; no further request is sent (C1, C5) | high | integration | none |
| CORE-55 | Backoff of Gemini and TypeSafe for retry 0, at the cap, 53 / 54, and 1,000, with the jitter at both ends | The documented formula, never over 60 s or 8 s, never an exception (C5) | medium | unit | part: gemini-test/retry-delay-ms-exponential-with-jitter stops at 6; typesafe-test/retry-policy-is-pure goes to 10 |
| CORE-56 | `:max-retries` -1, 0, 2.9, text, nil, Infinity on Gemini and TypeSafe, at `client` and through `assoc` | Clamped to 0, truncated, or the default (4 and 2); never an exception (C5) | medium | unit | none |

## Token cache (C6)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| CORE-57 | Clock just before and at `expires-at` minus the skew; skew 0; a 10 s token with a 60 s skew; no expiry | Cached before the point, fetched at it; the skew is capped at half the lifetime; no expiry means until invalidated (C6) | high | unit | token-test/caches-until-refresh-point, token-test/skew-capped-at-half-the-lifetime, token-test/nil-expiry-caches-until-invalidated, token-test/refreshes-after-expiry-with-zero-skew |
| CORE-58 | A token that is already expired, or expires now, when it is fetched | It is returned once, the next call fetches again; no negative arithmetic, no loop (C6) | medium | unit | none |
| CORE-59 | 16 callers on an empty cache; 8 callers on a failing fetch, then another call | One fetch; the failure reaches all 8, is not cached, and the next call fetches (C6) | high | unit | token-test/single-flight-under-concurrency, token-test/failed-refresh-propagates-to-all-waiters-then-recovers |
| CORE-60 | Many client calls get a 401 for the same token at the same time | One new fetch in total; every call succeeds on its second attempt (C6) | high | integration | part: token-test/invalidate-compare-and-clear shows it for sequential calls |
| CORE-61 | `invalidate!` with the used token, with a stale one, without one, and while a fetch is in flight | Only a match (or no argument) clears the cache; a fetch in flight still completes and serves its waiters (C6) | medium | unit | part: token-test/invalidate-compare-and-clear has no fetch in flight |
| CORE-62 | The clock steps forward 1 h, or back 1 h, while a token is cached | Forward costs at most one extra fetch. Back: an expired token is not served for the length of the step, or the 401 path replaces it (C6) | medium | unit | none |
| CORE-63 | The fetching thread is interrupted while others wait; `fetch!` throws an Error; `fetch!` asks its own source | No caller waits for ever, the next call fetches again; whether waiters see the interrupt of another thread needs a ruling (C6) | medium | unit | none |
| CORE-64 | A fetch result that is no map, has a blank token or a text expiry; bad options | Typed error that does not show the token (C6, C10) | medium | unit | token-test/malformed-fetch-result-is-typed-and-redacted, token-test/options-validated |
| CORE-65 | A custom TokenSource returns nil, blank text or a number | A typed error before the request; no `Bearer` header without a token is sent (C6, C10) | medium | unit | none |
| CORE-66 | `:credential-source` that is no TokenSource; one with `:api-key`; a source whose fetch fails | `invalid-credentials` at construction; the fetch failure is thrown as it is and not retried (C6, C10) | medium | unit | part: gemini.live-test/credential-source-conflicts-and-fetch-failures leaves out the value that is no source |

## Server-sent events parser (C7)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| CORE-67 | LF, CRLF, CR and mixed line ends; every split into two chunks and into single characters, also inside a CRLF | The same events for every form (C7) | high | unit | sse-test/all-line-endings, sse-test/chunking-is-transparent, sse-test/crlf-split-across-chunks-does-not-dispatch-twice |
| CORE-68 | A BOM at the start, twice, inside a value, and later in the stream | Only one at the very start is removed (C7) | low | unit | sse-test/leading-bom-is-stripped-once |
| CORE-69 | Comments, unknown fields, no colon, several `data` lines, one or two spaces, empty `data` | As the WHATWG algorithm says (C7) | medium | unit | sse-test/comments-are-ignored, sse-test/field-without-colon-has-empty-value, sse-test/multiple-data-lines-join-with-lf, sse-test/exactly-one-leading-space-stripped |
| CORE-70 | `id` and `retry`: persistence, NUL, not digits | Kept for later events; invalid values ignored (C7) | low | unit | sse-test/id-persists-across-events, sse-test/id-containing-nul-is-ignored, sse-test/retry-accepts-ascii-digits-only |
| CORE-71 | `retry` with 19 / 20 or more digits | The long, or ignored; no exception ends the stream (C7) | low | unit | none |
| CORE-72 | Input ends without the final blank line | The incomplete event is dropped (C8) | high | unit | sse-test/incomplete-trailing-event-is-discarded, sse-test/truncated-vendor-stream-drops-last-event |
| CORE-73 | One `data` line of 10 MB in chunks of 8 KB, and 100,000 small events | Correct, and the time grows in step with the size (C7) | medium | unit | none |

## Stream life cycle (C7, C8, C9)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| CORE-74 | Events while the server still sends; early stop; an exception in the reducer | Each event is delivered at once; the connection closes in all cases; the exception is unchanged (C7) | high | integration | stream-test/events-are-delivered-before-the-stream-ends, stream-test/early-termination-closes-the-connection, stream-test/exception-in-reducer-closes-the-connection |
| CORE-75 | A UTF-8 body read one byte at a time, with 2, 3 and 4 byte characters and CRLF; a body with invalid UTF-8 | Characters are whole; invalid bytes become U+FFFD and do not end the stream (C7) | high | unit | none |
| CORE-76 | Reduce twice; two threads reduce at once; reduce after `close!` | One reduce gets the events, any other throws `consumed`; after `close!` the first returns its init (C7) | medium | integration | part: stream-test/a-stream-is-single-use has no concurrent reduce |
| CORE-77 | `close!` from another thread while the reduce waits in a read, repeated, and called twice | The reduce returns what it had; the outcome is `:cancelled`; the server sees the disconnect (C8) | high | integration | stream-test/close-from-another-thread-unblocks-a-pending-read |
| CORE-78 | `close!` while events are still buffered: from the reducing function, from another thread, with a body that is a String, bytes or a socket | No events after the buffer in hand; the outcome is `:cancelled`, not `:eof` (C8) | high | unit | none |
| CORE-79 | `close!` around the end of the body, and after the reduce has finished | The outcome matches what the reducer got: `:eof` only if the body really ended; a finished outcome does not change (C8) | medium | integration | none |
| CORE-80 | `outcome` after a done marker, the end of the body, an early stop, a failure, and before the end | `:done`, `:eof`, `:reduced`, `:failed`, nil (C8) | medium | integration | stream-test/decode-and-done?, stream-test/eof-without-a-terminal-event-is-reported-not-thrown, stream-test/early-termination-closes-the-connection, stream-test/mid-stream-disconnect-throws-from-reduce |
| CORE-81 | The connection breaks inside a chunk | Events before it are delivered, then the client's connection error with the IOException as cause (C8, C10) | high | integration | stream-test/mid-stream-disconnect-throws-from-reduce, gemini.stream-test/transport-failure-mid-stream-is-a-connection-error |
| CORE-82 | Opening: 503 then 200; a final 429; refused connection | Retried before the first byte only; a final non-2xx throws at the call with its body as text (C5, C7) | high | integration | stream-test/open!-retries-before-the-first-byte-only, stream-test/non-2xx-reads-the-body-as-a-string-before-any-stream, gemini.stream-test/opening-request-is-retried-per-the-gemini-policy |
| CORE-83 | A stream that lasts longer than `:timeout-ms` | Not cut (C4) | high | integration | gemini.stream-test/a-stream-is-not-cut-by-the-request-timeout |

## Tool schemas (C11)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| CORE-84 | Each constructor, options that override, nested objects, raw schemas, `:required` nil, empty and given | The documented string-keyed map; nothing is inferred or checked (C11) | medium | unit | schema-test/primitive-constructors-and-verbatim-overrides, schema-test/objects-keep-required-explicit-and-encode-names, schema-test/nested-arrays-enums-and-raw-schemas-compose |

## Gemini requests and answers (C12)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| CORE-85 | `generate-content` and `count-tokens`: path, `x-goog-api-key`, camelCase body, base URL with and without a slash, bare and prefixed model | As documented; the key is not in the body (C12) | high | integration | gemini.live-test/posts-to-models-generate-content-with-required-headers, gemini.live-test/count-tokens-posts-to-count-tokens-path-and-decodes, gemini.live-test/bare-model-id-gets-models-prefix-tuned-model-id-does-not, gemini.live-test/base-url-with-trailing-slash-still-builds-correct-path |
| CORE-86 | Model nil, empty, with `?`, `&`, `#`, a space or `..`, on generate, count, stream and get | `invalid-request` before I/O, as python-genai's `t_model` (`_transformers.py`) refuses empty, `..`, `?` and `&`; never another endpoint (C12, C10) | high | unit | part: gemini.models-test/get-404-is-typed-and-empty-model-throws-before-io and gemini.models-test/get-prefixes-bare-ids-and-encodes-the-rest cover `models-get` only |
| CORE-87 | Key from the option, `GOOGLE_API_KEY`, `GEMINI_API_KEY`, both, none, and empty values | That order; an empty variable counts as not set; none throws before a request (C12, C10) | high | unit | part: gemini-test/resolve-credentials-google-api-key-env-beats-gemini-api-key-env and its neighbours leave out empty values |
| CORE-88 | Final answers 302, 400, 401, 403, 404, 409, 422, 429, 500, 504, 529 | The documented `:type`; 409 and 422 are `api-status-error`; `:status`, `:body`, `:retries-taken` present (C10, C12) | medium | unit | part: gemini.live-test has 400, 401, 429, 500 and gemini.models-test 404 |
| CORE-89 | Error bodies: nested, flat, not JSON, empty | The message, else the raw body, else only the status (C10) | low | integration | part: gemini.live-test/non-2xx-throws-with-status-and-extracted-message-nested-error-shape and its two neighbours leave out the empty body |
| CORE-90 | Which statuses are retried | 408, 429, 500, 502, 503, 504 and no other (C5) | medium | unit | gemini-test/retryable-status-matches-python-genai-set |
| CORE-91 | `output-text` on several text parts, thoughts, a tool call, a blocked answer, and wrong shapes at every level | The text of candidate 0 without thoughts, else nil; never an exception (C12) | high | unit | part: gemini-test/output-text-joins-text-parts and its neighbours have no wrong shapes |
| CORE-92 | `models-list-all` over three pages, without a token, and taking two items | Lazy; every model once; ends at an absent or empty token (C12) | medium | integration | gemini.models-test/list-all-walks-page-tokens-lazily, gemini.models-test/list-all-stops-without-token |
| CORE-93 | `models-list-all` where a page is empty but has a token | docs/gemini.md follows the token until it is absent; the docstring stops: needs a ruling (C12) | low | unit | none |

## Gemini streaming (C13, C9)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| CORE-94 | Request line, `alt=sse`, headers, body; chunks joined with `accumulate-stream` | The same accessors read the joined response (C13) | high | integration | gemini.stream-test/request-line-headers-and-body, gemini.stream-test/multi-chunk-text-accumulates-and-output-text-reads-it |
| CORE-95 | Join: thoughts and answer, tool calls, code execution, several candidates out of order, usage, prompt feedback | The table in docs/gemini.md (C13) | high | unit | gemini-test/accumulate-keeps-thought-and-answer-text-apart, gemini-test/accumulate-non-text-parts-arrive-whole, gemini-test/accumulate-groups-candidates-by-index-into-a-sorted-vector, gemini-test/accumulate-top-level-fields |
| CORE-96 | Any list of chunks, joined at once or in two halves that are then joined | The text equals the chunk texts in order; the split does not change the result (C13) | medium | unit | none |
| CORE-97 | A stream cut at a chunk boundary; one with a finish reason; a blocked prompt; one candidate of two unfinished | `stream-complete?` is false, true, true, false; the outcome is `:eof` for all (C8, C13) | high | integration | gemini.stream-test/a-stream-cut-at-a-chunk-boundary-is-eof-but-not-complete, gemini-test/accumulate-blocked-prompt, gemini-test/accumulate-groups-candidates-by-index-into-a-sorted-vector |
| CORE-98 | An error chunk after a good one; an error without a code; the same through `accumulate-chunk` | Typed from the code; earlier chunks delivered, none after; not retried; the connection closes (C9) | high | integration | gemini.stream-test/error-chunk-mid-stream-throws-typed-after-earlier-chunks, gemini-test/accumulate-throws-typed-on-an-error-chunk |
| CORE-99 | A 401 when a stream is opened with a token source, then with a static key | One refresh and retry; the static key fails at once (C6, C7) | high | integration | gemini.stream-test/credential-source-401-invalidates-and-retries-the-opening-request-once |

## TypeSafe (C14)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| CORE-100 | `decide` with the question types, and `models-list` | Documented path, Bearer key, body unchanged; answers readable with the accessors (C14) | high | integration | typesafe-test/decide-posts-systemone-and-decodes-noul-choice-score, typesafe-test/models-list-gets-v1-models |
| CORE-101 | Accessors with a missing question, wrong shapes, a question that is no name | nil, never an exception (C14) | medium | unit | typesafe-test/accessors-never-throw |
| CORE-102 | `probabilities` on a `noul` and a `box` answer that carry a `probabilities` field | nil, as docs/typesafe.md says for both types (C14) | low | unit | none |
| CORE-103 | Environment with only another vendor's key; with `TYPESAFE_API_KEY` empty | `missing-credentials` before a request; no other key is ever sent (C14, C10) | high | unit | part: typesafe-test/resolve-credentials-precedence and typesafe-test/missing-key-throws-before-any-request leave out the empty value |
| CORE-104 | Extra headers from the client and the call, the same name in both, in mixed case; `:images?`, `:long-context?` | Lower-case names; the call wins over the client (C14) | medium | integration | part: typesafe-test/danger-zone-headers-and-per-call-headers and typesafe-test/base-url-and-extra-header-override have no conflict |
| CORE-105 | Final answers 302, 400, 401, 403, 404, 422, 429, 500, 503, 529, with `detail` as text, list, or a gateway's `error` | The documented `:type`, message and `:detail` (C10, C14) | medium | unit | part: typesafe-test/status-types, typesafe-test/status-422-is-typed-with-decoded-detail and typesafe-test/gateway-error-envelope-gives-the-message leave out 302, 400 and 503 |
| CORE-106 | 429 and 529 with `retry-after: 30`; 500 and 503 | Only 429 and 529 are retried, after the computed delay and not the header's (C5, C14) | medium | unit | part: typesafe-test/status-529-spends-the-budget-then-throws-typed does not look at the delay |
| CORE-107 | A 2xx with an empty body, and with malformed JSON | nil; `json-parse-error` after one request (C14, C10) | low | unit | part: typesafe-test/malformed-2xx-is-a-parse-error-not-retried leaves out the empty body |

## Several providers (C15, C16)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| CORE-108 | A slow and a fast provider | They run at the same time; results keep the order of the specs (C15) | high | unit | fusion-test/parallel-preserves-provider-order |
| CORE-109 | One provider throws, two succeed | The answer joins the two texts in order; the failure is a result with `:status :error` (C16) | high | unit | fusion-test/fuse-joins-successful-texts, fusion-test/provider-call-captures-errors |
| CORE-110 | All providers fail; the list of specs is empty | `:error`, answer nil, texts empty, one result per spec (C16) | high | unit | none |
| CORE-111 | One provider fails with an Error and not an Exception, such as a StackOverflowError from a hostile answer | Only that provider is lost; the call returns the other answers (C16) | high | unit | none |
| CORE-112 | A successful provider without text: nil from a `:call`, an empty OpenAI answer, an Anthropic answer without text | No empty line or nil in the joined answer, and `:ok` only when there is text; needs a ruling (C15, C16) | medium | unit | none |
| CORE-113 | A built-in provider with system prompt, `:max-tokens`, no `:id`, `:auth-token`, token source, codec and timeouts | The documented request for each vendor; `max_tokens` 1024 by default; the id falls back to the provider (C15) | medium | unit | part: fusion-test/provider-http-is-forwarded-to-the-client, fusion-test/provider-json-is-forwarded-to-the-client and fusion-test/provider-timeouts-are-forwarded-to-the-client leave out system prompt, max tokens and the default id |
| CORE-114 | An unknown provider without `:call`, and an unknown one with it | A result with `:status :error` and `unsupported-provider` (R8); the second works (C16) | low | unit | part: fusion-test/provider-call-rejects-unsupported-provider leaves out the second |

## Both runtimes and the test run (C1, C17, C18)

| ID | State and action | Expected | Risk | Layer | Covered by |
|---|---|---|---|---|---|
| CORE-115 | One table of inputs and results for the public pure functions (codec, encoders, parser, schema, delays), printed on the JVM and on Babashka | No difference, error types included (C1) | high | integration | part: the same suites run on both, but nothing compares results outside their assertions |
| CORE-116 | `script/test-all.sh` with one failing assertion in any suite, on either runtime | Non-zero exit; all other suites still run (C17) | high | integration | none |
| CORE-117 | Every test namespace below `test/` | Listed in exactly one runner, so that no file is silently left out (C17) | high | unit | none |
| CORE-118 | All suites with fake values exported for each provider key and base URL | The same counts and results as with a clean environment (C18) | high | integration | none |
| CORE-119 | Two checkouts run all suites at the same time | Both pass; every server is on 127.0.0.1 with a port from the system (C18) | medium | integration | none |
| CORE-120 | Provider keys exported without `ANTHROPIC_LIVE` or `OPENAI_AGENTS_LIVE`; then the variable without a key | No connection leaves the machine; the live tests report themselves as skipped (C18) | high | integration | none |
