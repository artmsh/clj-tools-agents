# Anthropic vaults and credentials

The `tools.agents.anthropic.agents` namespace ports Anthropic Python's `client.beta.vaults` and its nested `credentials`
resource. Uses the same `AnthropicClient` as [Messages](anthropic.md) and
[Managed Agents](anthropic-agents.md), including refreshable credentials,
retries, timeouts, custom `:http`/`:json`, response header metadata and
`:tools.agents.anthropic.error/*` errors. Every request adds
`managed-agents-2026-04-01` to the client's `:betas`, preserving caller flags
and the Bearer client's `oauth-2025-04-20` flag.

The contract was read on **2026-10-26** from anthropic-sdk-python revision
[`202db72c87d7c6eaa72129c67ce67fd343a3a20c`](https://github.com/anthropics/anthropic-sdk-python/tree/202db72c87d7c6eaa72129c67ce67fd343a3a20c):
[vaults.py](https://github.com/anthropics/anthropic-sdk-python/blob/202db72c87d7c6eaa72129c67ce67fd343a3a20c/src/anthropic/resources/beta/vaults/vaults.py),
[credentials.py](https://github.com/anthropics/anthropic-sdk-python/blob/202db72c87d7c6eaa72129c67ce67fd343a3a20c/src/anthropic/resources/beta/vaults/credentials.py),
and their request/response types under `types/beta/vaults/` and
`types/beta/beta_managed_agents_{vault,deleted_vault}.py`. The
[create reference](https://platform.claude.com/docs/en/api/beta/vaults/create)
also confirms `/v1/vaults` and the beta header. Vault requests send no
`beta=true` query parameter. Verification uses local mock servers; these
operations have not been exercised against a live Anthropic account.

## Usage

```clojure
(require '[tools.agents.anthropic :as a]
         '[tools.agents.anthropic.agents :as v])

(def client (a/client {})) ; usual Anthropic credential discovery
(def vault (v/vaults-create client {"display_name" "MCP credentials"
                                   "metadata" {"team" "tools"}}))
(def vault-id (:id vault))
(def credential
  (v/vaults-credentials-create client vault-id
    {"display_name" "Tools server"
     "auth" {"type" "static_bearer"
             "mcp_server_url" "https://mcp.example.com/mcp"
             "token" (System/getenv "MCP_TOKEN")}}))

;; Existing saved agent and environment ids; vault_ids attaches the vault.
(v/sessions-create client {"agent" agent-id "environment_id" environment-id
                           "vault_ids" [vault-id]})

(v/vaults-credentials-list-all client vault-id {"include_archived" false})
(v/vaults-update client vault-id {"metadata" {"team" nil "owner" "infra"}})
```

Vault and credential bodies and list queries accept snake_case wire keys
or kebab-case keyword fields: `:display-name` becomes `"display_name"`,
`:include-archived` becomes `"include_archived"`, and nested auth fields
such as `:mcp-server-url` become `"mcp_server_url"`. String keys are literal.
Metadata contents are also literal, including keyword keys: a metadata key
`:team-name` remains `"team-name"`. Two spellings of one field in the same
map, or a namespaced keyword, throw
`:tools.agents.anthropic.error/invalid-argument` before any request. The
[agent and session functions](anthropic-agents.md#endpoints) convert the same
way; the shared JSON codec retains its verbatim contract.

```clojure
(v/vaults-create client {:display-name "Cookbook demo user"
                        :metadata {"internal_user_id" "u_demo_001"
                                   "team" "engineering"}})
```

Omitted fields stay omitted and nil becomes JSON null, including metadata
patches. JSON responses use kebab-case keyword fields, including nested auth
and list page envelopes; a key that would not turn back into itself (it is
empty or has a `-` or `/`) stays a string, so a response can be sent back as an
update. Metadata keys remain literal and dates stay RFC
3339 strings. Response headers stay attached as metadata, so `a/request-id`
continues to work.
A vault has `:id` (`vlt_…`), `:type` `"vault"`, `:display-name`, `:metadata`,
`:created-at`, `:updated-at` and optional `:archived-at`. A credential has
`:id` (`vcrd_…`), `:type` `"vault_credential"`, `:vault-id`, `:auth`, `:metadata`,
timestamps and optional `:display-name`.
The API omits sensitive credential fields from its responses.

Credential `auth` is passed through without a separate constructor:

| `auth.type` | Create fields |
|---|---|
| `static_bearer` | `mcp_server_url`, `token` |
| `mcp_oauth` | `mcp_server_url`, `access_token`; optional RFC 3339 `expires_at`, `refresh` configuration |
| `environment_variable` | `secret_name`, `secret_value`, `networking`; optional `injection_location`. Networking is `{"type" "limited" "allowed_hosts" ["api.example.com"]}` or `{"type" "unrestricted"}`. |

Updates accept `auth`, `display_name` and `metadata`. The credential's auth
type cannot change; the server validates field constraints. Metadata updates
upsert string values, delete nil-valued keys and preserve omitted keys.

## SDK parity and endpoints

All functions below live in `tools.agents.anthropic.agents`. Each accepts
`client` first and a final optional `opts` map after the arguments shown.
Credential functions always take the parent `vault-id` before
`credential-id`; Python takes `credential_id` positionally and `vault_id`
as a keyword argument.

| Python method under `client.beta.vaults` | Clojure function and arguments after client | HTTP endpoint |
|---|---|---|
| `create` | `vaults-create request` | POST `/v1/vaults` |
| `retrieve` | `vaults-retrieve vault-id` | GET `/v1/vaults/{v}` |
| `update` | `vaults-update vault-id request` | POST `/v1/vaults/{v}` |
| `list` | `vaults-list [params]` | GET `/v1/vaults` |
| `delete` | `vaults-delete vault-id` | DELETE `/v1/vaults/{v}` |
| `archive` | `vaults-archive vault-id` | POST `/v1/vaults/{v}/archive` |
| `credentials.create` | `vaults-credentials-create vault-id request` | POST `/v1/vaults/{v}/credentials` |
| `credentials.retrieve` | `vaults-credentials-retrieve vault-id credential-id` | GET `/v1/vaults/{v}/credentials/{c}` |
| `credentials.update` | `vaults-credentials-update vault-id credential-id request` | POST `/v1/vaults/{v}/credentials/{c}` |
| `credentials.list` | `vaults-credentials-list vault-id [params]` | GET `/v1/vaults/{v}/credentials` |
| `credentials.delete` | `vaults-credentials-delete vault-id credential-id` | DELETE `/v1/vaults/{v}/credentials/{c}` |
| `credentials.archive` | `vaults-credentials-archive vault-id credential-id` | POST `/v1/vaults/{v}/credentials/{c}/archive` |
| `credentials.mcp_oauth_validate` | `vaults-credentials-mcp-oauth-validate vault-id credential-id` | POST `/v1/vaults/{v}/credentials/{c}/mcp_oauth_validate` |

Vault creation requires `display_name` and optionally accepts `metadata`;
credential creation requires `auth`. Archives and validation send no body.
Deletes return `{:id ... :type "vault_deleted"}` or
`{:id ... :type "vault_credential_deleted"}`. MCP OAuth validation returns
`:type` `"vault_credential_validation"`, `:status` (`"valid"`, `"invalid"`,
`"unknown"`), `:credential-id`, `:vault-id`, `:has-refresh-token`, `:mcp-probe`,
`:refresh`, `:validated-at`. A negative verdict remains ordinary response data.

Ids must be non-empty strings other than `"."` and `".."`. Invalid ids throw
`:tools.agents.anthropic.error/invalid-argument` before any request;
each valid id is URL-encoded as one path segment.

## Paging and request options

Both list functions return a keywordized page: `{:data [...] :next-page ...}`.
Their optional `params` map accepts `include_archived` (default false),
`limit` (default 20, maximum 100) and `page` (the previous `:next-page`).
`vaults-list-all` and `vaults-credentials-list-all` take the same arguments
and return lazy sequences, using `anthropic.agents/list-all`'s cursor loop.
They stop on an absent/null cursor or an empty page, throw `invalid-response`
when the server repeats a cursor, and retain filters and
request options across pages. Messages' `anthropic/list-all` follows a
different pagination contract and does not apply here.

The optional final `opts` map provides:

| Option | Meaning |
|---|---|
| `:workspace-id` | SDK `workspace_id`; sends `anthropic-workspace-id`, overriding the profile workspace for this request |
| `:headers` | SDK `extra_headers`; merged over workspace and auth headers, whatever the case of their names; a vector sends its header once per element; an `anthropic-beta`, a string or a vector, is joined with the flags the request needs |
| `:query` | SDK `extra_query`; merged over list parameters; string, snake_case keyword and kebab-case keyword spellings address the same wire parameter |
| `:timeout-ms`, `:connect-timeout-ms` | Per-request transport deadlines; nil disables either |
| `:as` | Default `:json` returns keywordized fields; `:response` returns the successful raw response map, `:stream` returns a response with an InputStream the caller must close |

For example, `(v/vaults-list client {"limit" 10} {:workspace-id "wrkspc_…"})`.
Supply nil for `params` to use only options. `*-list-all` always decodes JSON
and advances its own page cursor, even if `opts` contains `:as` or an initial
`:query` page. To change beta flags or retries per call, pass an updated
client, e.g. `(assoc client :betas ["another-beta"])`.

Python's async methods map to the same blocking functions on either runtime.
Raw/streaming response wrappers use `:as` instead of resource proxy objects;
`:response` and `:stream` keep their bodies unmodified.
Additional JSON properties go directly in the request map instead of
`extra_body`. Response request ids use `a/request-id` metadata as elsewhere
in this library. HTTP errors carry `:type`, `:status`, `:body`, `:headers`
with messages prefixed `tools.agents.anthropic.agents/<function>: `.

## Testing

`test/tools/agents/anthropic/vaults_test.cljc` runs in the standard Anthropic
suite on JVM Clojure and Babashka. It checks all 13 endpoints with and without
options, headers, response metadata, null patches, the three auth variants,
lazy pagination and cursor overrides, id encoding/validation, a 401 refresh
followed by a 429 retry, custom codecs, raw/stream responses and HTTP errors.

```sh
clojure -M:test-anthropic
bb test-anthropic
```
