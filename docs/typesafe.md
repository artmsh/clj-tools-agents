# tools.agents.typesafe

A pure-Clojure client for TypeSafe's [System One API](https://docs.typesafe.ai/api).
Instead of returning text, System One answers typed questions about a `state`
and gives a probability for every option. Runs unmodified on **JVM Clojure**
and **Babashka**.

The namespace has the same per-provider shape as
[tools.agents.gemini](gemini.md): a `TypeSafeClient` record built by `client`,
I/O through `tools.agents.http`, the shared `tools.agents.retry` loop, the
hand-rolled JSON codec, and `ex-info` errors keyed by `:type`. TypeSafe has
no vendor SDK, so the wire documentation is the only spec. Where this client
differs from the others is listed in [divergences.md](divergences.md#typesafe).

## Usage

```clojure
(require '[tools.agents.typesafe :as ts])

(def client (ts/client {}))            ; key from TYPESAFE_API_KEY

(def r (ts/decide client
         {"model"     "jev-latest"
          "state"     {"email" "PAY NOW or your account closes"}
          "questions" {"is_spam" {"type" "noul"
                                  "criteria" {"true" "unsolicited or fraudulent"
                                              "false" "legitimate"}}
                       "tone"    {"type" "choice"
                                  "criteria" {"angry" "hostile" "calm" "neutral"}}
                       "urgency" {"type" "score"
                                  "criteria" ["none" "some" "high"]}}}))

(get (ts/answer r "is_spam") "noul") ;; => 0.93   probability of true
(ts/choice r "tone")                 ;; => "angry"
(ts/probabilities r "tone")          ;; => {"angry" 0.8 "calm" 0.2}
(ts/probabilities r "urgency")       ;; => {"0" 0.1 "1" 0.1 "2" 0.8}
(get (ts/answer r :urgency) "score") ;; => 1.7    probability-weighted level

(ts/models-list client)              ;; => decoded GET /v1/models body
```

## Endpoints

| Function | HTTP | Notes |
|---|---|---|
| `(decide client request)` / `(decide client request opts)` | `POST /v1/systemone` | `request` is passed through to JSON unchanged: `model` (required), `state` (string, map or vector), `questions` (a map keyed by question name) and optional `assets`. Returns the decoded `{"model" "answers" "usage"}`. |
| `(models-list client)` | `GET /v1/models` | Returns the decoded body unchanged, because its shape is not documented. Named to match `models-list` on the other providers. |
| `(request! client fn-name {:method :path :body :headers})` | any | The shared transport the two functions above use. It retries and types errors. |

`decide` takes these opts:

| opt | effect |
|---|---|
| `:images? true` | sends `TypeSafe-Danger-Zone-Images: true`, which `box` questions and image `assets` require |
| `:long-context? true` | sends `TypeSafe-Danger-Zone-Long-Context: true` |
| `:headers {..}` | extra headers for this call only |

Question types are `noul` (`criteria` `{"true" .. "false" ..}`), `choice`
(1 to 255 named `criteria`), `score` (1 to 10 ordered `criteria`, where level
*i* is the *i*-th entry) and `box` (images only). Images go in `assets` as
`data_base64`. The API also accepts `multipart/form-data`, but this client
does not send it.

## Base URLs

| Target | `:base-url` | Key | Extra `:headers` |
|---|---|---|---|
| TypeSafe (default) | `https://api.typesafe.ai` (`default-base-url`) | `TYPESAFE_API_KEY` | none |
| Experiential Labs (`jev-latest`) | `https://api.experientiallabs.ai` (`experiential-base-url`) | `EXPERIENTIAL_API_KEY`, passed as `:api-key` | none |
| switch.yard, `experiential` pool | the router's URL | the router's key | `{"x-switchyard-provider" "experiential"}` |
| Vercel AI Gateway (`typesafe-ai/jev`, `perplexity/pplx-decider-v1.2`, …) | `https://ai-gateway.vercel.sh/typesafe` | `AI_GATEWAY_API_KEY`, passed as `:api-key` | none |
| switch.yard, `vercel` pool | the router's URL (the router adds `/typesafe`, art/switchyard#103) | the router's key | `{"x-switchyard-provider" "vercel"}` |

```clojure
(ts/client {:base-url ts/experiential-base-url
            :api-key  (System/getenv "EXPERIENTIAL_API_KEY")})
```

`:base-url` is the host only, and the library appends `/v1/...` itself. One with
user information (`https://user:password@host`) is refused. It also resolves
from `TYPESAFE_BASE_URL`, a name this library made up; a blank variable counts
as unset. The
client never falls back to `EXPERIENTIAL_API_KEY` on its own. If it did, a
missing `:base-url` would send that key to `api.typesafe.ai`.

Experiential's gateway accepts at most about 32K input tokens, 32 questions,
64 options per choice, and 2 to 10 score levels.

## Accessors

Each accessor takes a `decide` response and a question name, given as a
string or a keyword and matched by its JSON key. All of them return nil, and
never throw, when the question is missing or the value has the wrong shape.

| Function | Returns |
|---|---|
| `(answer response question)` | the raw answer map, e.g. `{"type" "noul" "noul" 0.93}` |
| `(choice response question)` | the top option name of a `choice` answer, nil for any other type |
| `(probabilities response question)` | the `probabilities` map of a `choice` (option to p) or `score` (level to p) answer, with keys as the wire sends them (score levels are the strings `"0"`, `"1"`, ...). nil for `noul`, whose own value already is p(true), and for `box` |

TypeSafe returns `answers` as an object keyed by question name. OpenAI
Decisions returns an array of `{type, name, ...}`. `tools.agents.openai`
offers `answer`, `choice` and `probabilities` with the same contract over
that shape, so swapping providers is a change of ns alias for the reading
side; see [divergences.md](divergences.md#openai-decisions-vs-typesafe).

## Errors and retries

Every error is an `ex-info` whose message starts with
`tools.agents.typesafe/<fn>: `. Its `ex-data` is
`{:type :status :body :headers :retries-taken}`. A 422 also carries
`:detail`, FastAPI's decoded `[{"loc" "msg" "type"}]` vector, and its message
reads `HTTP 422 body.questions.x.criteria: Field required`.

| Condition | `:type` |
|---|---|
| 400 | `:tools.agents.typesafe/bad-request-error` |
| 401 | `:tools.agents.typesafe/authentication-error` |
| 403 | `:tools.agents.typesafe/permission-denied-error` |
| 404 | `:tools.agents.typesafe/not-found-error` |
| 422 | `:tools.agents.typesafe/unprocessable-entity-error` (with `:detail`) |
| 429 | `:tools.agents.typesafe/rate-limit-error` |
| 529 | `:tools.agents.typesafe/overloaded-error` |
| other 5xx | `:tools.agents.typesafe/internal-server-error` |
| other non-2xx | `:tools.agents.typesafe/api-status-error` |
| no response (a timeout adds `:timeout? true`) | `:tools.agents.typesafe/api-connection-error` |
| malformed JSON | `:tools.agents.typesafe/json-parse-error` / `json-encode-error` |
| no key | `:tools.agents.typesafe/missing-credentials` |
| a key that is blank or cannot be sent in a header, such as one ending in a line break; it is not shown | `:tools.agents.typesafe/invalid-credentials` |
| bad `:http`, `:json`, `:base-url` or timeout, `:max-retries` NaN, infinite or beyond a long (`:option` in `ex-data`) | `:tools.agents.typesafe/invalid-options` |
| another header that cannot be sent (its name in `:header`); a `:path` of `request!` that does not begin with `/` or cannot be part of a URL | `:tools.agents.typesafe/invalid-request` |

The last three are thrown before any I/O, have only the keys named here, and are
never retried.

The client retries 429, 529 and transport failures up to `:max-retries`
times (default 2). The backoff is `min(8 s, 0.5 s × 2^n) × (1 − 0.25·rand)`.
It does not honor `Retry-After`, because none is documented. An interruption is
not retried and propagates as `InterruptedException`. Tests rebind
`*sleep-fn*`.

Only the 422 shape is documented. The 401, 429 and 529 bodies are
unverified, so the message extraction accepts either a string `detail` or
an array of them.

## Status

The suite runs against a mock server on both runtimes:
`clojure -M:test-typesafe` and `bb test-typesafe`.

Live, 2026-10-20, on JVM Clojure through switch.yard's `experiential` pool
(art/switchyard#100), with `:base-url "https://switch.yard"` and
`:headers {"x-switchyard-provider" "experiential"}`:

- `decide` against `jev-latest`, with a `noul` and a two-option `choice`,
  returned `{"type" "noul" "noul" 0.98}`, and `choice` returned `"logistics"`
  with `probabilities` `{"logistics" 0.69 "quality" 0.31}`. The response also
  carries `id` (`decision_…`), `provider` (`"typesafe"`) and
  `usage.cost`/`usage.is_byok`, none of which TypeSafe's API page documents.
  Repeated calls are not deterministic: 0.66/0.34 on the first call.
- `models-list` returns the router's own catalogue (`aion-2.0`, …), not
  Experiential's.

Live through Vercel AI Gateway's TypeSafe route, 2026-10-20, using
switch.yard's `vercel` pool (`{"x-switchyard-provider" "vercel"}`; the router
adds Vercel's `/typesafe` prefix, art/switchyard#103):

- **`perplexity/pplx-decider-v1.2`:** `decide` with a noul, a choice and a
  score returned TypeSafe-shaped answers, which `answer`, `choice` and
  `probabilities` read unchanged. Score levels came back keyed `"0"`, `"1"`
  and `"2"`. The response also carries `provider_metadata.gateway.cost` (USD
  string) and `provider_metadata.typesafe.confidence`.
- **`typesafe-ai/jev`:** HTTP 403 "Free tier users do not have access to this
  model", because the router's Vercel account is on the free tier. It is
  typed `permission-denied-error`. The gateway's error comes as an OpenAI-style
  `{"error" {"message" …}}`, not TypeSafe's `detail`, and the message is read
  from it.

Babashka does not trust switch.yard's certificate, so these passes ran on the
JVM only (`-J-Djavax.net.ssl.trustStoreType=KeychainStore
-J-Djavax.net.ssl.trustStore=NONE`). No call has been made against
`api.typesafe.ai` itself: there is no key.
