# 2. How the ScriptRunner knowledge base works inside Control

For developers and maintainers. How to phrase a request and check the answer: [part 1](01-using-scriptrunner-rag.md).

## Architecture

This is **local delivery of reference material at the model's request**. There is no vector database, no embeddings, no ranking by the request text and no network download of documentation into Jira. The model decides which cards to read and generates Groovy outside the Jira process. `search` is the name of the tool that returns the catalog, not semantic search: it does not take a `query`.

```mermaid
flowchart LR
    subgraph Build[Control build]
        Cards[Markdown and index.txt] --> Jar[Nested control-scriptrunner JAR]
        Meta[Tool descriptions] --> Jar
    end
    subgraph Jira[Jira process]
        Jar --> Corpus[KnowledgeCorpus: loading and in-memory indexes]
        Corpus --> Tools[KnowledgeTools: search, get, check]
        Tools --> Verifier[DraftVerifier: static draft check]
        Endpoint[McpResource and McpServer] --> Tools
    end
    Agent[MCP client and external LLM] <-->|JSON-RPC, read-only in this scenario| Endpoint
```

| Node | Responsibility |
|---|---|
| [`McpResource`](../../src/main/java/ru/rasulov/common/rest/McpResource.java), [`McpServer`](../../control-common/src/main/java/ru/rasulov/common/impl/tools/McpServer.java) | `POST /rest/control/1.0/mcp` inside the Jira context; bearer authentication and the administrator check, JSON-RPC, calling the registered tool |
| [`ToolCatalog`](../../control-common/src/main/java/ru/rasulov/common/impl/tools/ToolCatalog.java) | `initialize` returns `llm/rules.md`; `tools/list` returns descriptions and schemas, including [`llm/scriptrunner/tools.json`](../../control-scriptrunner/src/main/resources/llm/scriptrunner/tools.json) |
| [`KnowledgeTools`](../../control-scriptrunner/src/main/java/ru/rasulov/scriptrunner/impl/KnowledgeTools.java) | `ToolProvider` for three read-only tools. Reads the Jira version and ScriptRunner information by plugin key; builds the context and the response |
| [`KnowledgeCorpus`](../../control-scriptrunner/src/main/java/ru/rasulov/scriptrunner/impl/KnowledgeCorpus.java) | Reads `index.txt` and the listed resources when the provider is created, validates and indexes the cards. Does not read files on each request |
| [`DraftVerifier`](../../control-scriptrunner/src/main/java/ru/rasulov/scriptrunner/impl/DraftVerifier.java), [`GroovyDraftScanner`](../../control-scriptrunner/src/main/java/ru/rasulov/scriptrunner/impl/GroovyDraftScanner.java) | Static check of a Groovy draft and its planned configuration for `check_scriptrunner_draft`: no compilation, no execution, no Jira queries |

Control and `control-scriptrunner` are not installed separately: the module with the references is packed inside the single Control JAR. Whether ScriptRunner is present is checked separately; the server does not call its HAPI to read cards and has no Groovy executor for these tools. More about the transport and rights: [MCP How it works](../mcp/MCP-how-it-works.md).

## Reading protocol

1. **`search_scriptrunner_knowledge`** takes `kind` and optional `target` and `types`. `kind` is one of `listener`, `post_function`, `validator`, `condition`, `behaviour`, `scheduled_job`, `script_field`, `jql_function`, `mail_handler`, `rest_endpoint`, `fragment`, `console`, or `select` when the extension point is unclear from the request. Without `types` the catalog shows recipes, examples, ordinary pitfalls, checklists and references. Response: `context`, the full `contract`, the full critical pitfalls in `mandatory` and a short `catalog` (`id`, `type`, `title`, `summary`). `types:["reference"]` filters only the catalog: the contract and mandatory pitfalls are returned anyway.
2. **The model chooses IDs for the actions.** For example: `reference.hapi.mail` to send email, `reference.hapi.users` when it really needs to find a user or change the assignee. For several actions the cards can be requested together. Neither `search` nor `get` sees the original user request.
3. **`get_scriptrunner_knowledge`** takes `kind`, `target`, `kbVersion` from `search` and up to five IDs. Returns the full `cards` with transitive `requires`, without duplicates; the contract is only referenced by `id` and `revision`. The limit of five applies to the requested IDs, not to the final number of cards with dependencies.
4. **`check_scriptrunner_draft`** takes a concrete `kind` (not `select`), `target` and `kbVersion` from `search`, the exact Groovy `source` (up to 50,000 characters, without code comments) and an optional `config` of the planned UI settings for that kind (listener: `events`, `projects`, `excludeCreate`; post function: `position`; behaviour: `hooks`, `controlledFields`; script field: `viewerDependent`, `searcher`; scheduled job: `actor`, `limit`). Response: `context`, `status` (`CHECKED` or `UNPARSEABLE`), `errors`, `warnings`, `questions` and `notCheckable` (what only a test on Jira can show). The rules tell the model to check every Groovy block before showing it, with at most one retry after fixing it, and to call a block ready only after `CHECKED` with empty `errors`.

Arguments of the first call:

```json
{"kind":"listener","types":["reference"]}
```

For the second call, copy the `context.target` JSON object and the `context.kind` and `context.kbVersion` strings from the first response; add `ids: ["reference.hapi.mail", "reference.hapi.users"]`. Do not copy `context.instance` instead of `target`. The call returns Markdown content, not a URL: the model needs neither a browser nor the internet.

`context` also contains `assurance`: `VERIFIED_ON_PAIR` if the contract for this pair was verified at runtime, `DOCUMENTED_ONLY` if it is pinned documentation only. The second is not proof of compatibility with the installed pair.

### Versions and refusals

| Condition | What the server does |
|---|---|
| `target` not given, the installed pair is in the corpus | Uses this pair; `MATCH`. The `enabled` flag reports the ScriptRunner state separately. |
| `target` not given, the installed pair is not in the corpus | Takes a reference pair with the same Jira version if there is one, otherwise the first available; `MISMATCH`. The `instance` and `target` fields stay different. |
| ScriptRunner is absent | Without `target`: `SCRIPTRUNNER_ABSENT`. With a valid explicit `target`: the reference is returned with `NO_SCRIPTRUNNER`. |
| An unsupported explicit `target` is given | `VERSION_NOT_VERIFIED`, without substituting the target pair. `check_scriptrunner_draft` always needs an explicit `target` from the corpus. |
| The corpus changed between `search` and `get` or `check` | `KB_VERSION_CHANGED`: a new `search` before reading cards or checking. |
| There is not exactly one contract for the pair, or a requested ID or dependency is unavailable | `CONTRACT_UNAVAILABLE` or `CARD_NOT_IN_CONTEXT`; no partial set is returned. |
| The caller is not logged in or not an administrator | The MCP guard rejects the request before any cards are returned (HTTP 401 or 403 respectively). |

`kbVersion` is SHA-256 over the sorted paths and contents of the cards with normalized CRLF. It is the version of the **corpus**, not the JAR version, not a session number and not a compatibility confirmation. Changing only `rules.md` or a tool description does not change this hash. If the MCP client holds an old `initialize` or `tools/list`, reconnect it after the update and start a new conversation.

## Instructions: adding or fixing a reference

1. Open [`kb/index.txt`](../../control-scriptrunner/src/main/resources/llm/scriptrunner/kb/index.txt). A general operation that does not depend on the script's input variables goes into `kb/reference/`. Take the format of the [Mail card](../../control-scriptrunner/src/main/resources/llm/scriptrunner/kb/reference/reference.hapi.mail.md): `type: reference`, `status: documented`, `kinds` with the script kinds it applies to, `sources` in the YAML. Add the path to `index.txt`; when changing an existing card, increase `revision`.
2. Put a **ready-to-use fragment** into the body, explain the inputs, the return value or side effect and the limitations. Do not add a link instead of instructions. `sources` are for the maintainer and are checked on loading; they are not serialized into the MCP response. Do not repeat URLs in the card body: a body with a link fails loading. A `reference` has no `verifiedOn` and no `requires`; its source is a pinned path to the Adaptavist documentation or the Jira Javadoc. Do not add made-up data of a specific instance.
3. Tell the card purposes apart. A `contract` explains the bindings and lifecycle of a **specific** kind of script, one per kind and pair; a `reference` does not assume `event` and fits other kinds; verified `recipe` and `example` cards need actual verification facts for the pair (`verifiedOn`).
4. If the model needs to find the operation itself, give it a short hint in `summary` and, when really needed, in [`rules.md`](../../src/main/resources/llm/rules.md) or the `search` description. Do not move the whole syntax there: a short rule tells **when to take the card**, the full text explains **how to call the API**. Do not turn the catalog into an allowlist of operations.
5. Check reading through MCP and compile the example against the target libraries without running it. One card is limited to 6,000 characters, one catalog summary to 300, and the sum of catalog summaries for a pair to 8,000; a corpus over these limits fails loading. If the general MCP response limit is exceeded, nothing is silently truncated.

### How to check a change

- **Server:** `KnowledgeToolsTest`, `DraftVerifierTest`, `McpServerTest`, `ToolCatalogTest`; after building and installing, `search`/`get` on a test Jira. Check the ID, the revision and the content. For a general reference, check that the text and the example are there in full and there is no external link.
- **Example:** compare the public signatures, compile the Groovy without running it. The dynamic properties of `event`, permissions and side effects can be wrong even when it compiles.
- **Model answer:** evaluate the Groovy itself separately on a new request, on a positive and a close negative event. A trace with the card found proves delivery, not a correct answer; `CHECKED` proves only that the static check found no errors. Real emails or changes need a separate test on a test instance and permission.

Control has no automatic installation of scripts and does not run them: all three reference tools only read. `configure_listener`, `configure_scheduled_job` and `configure_behaviour_script` write configuration only at a separate request, after a preview and a confirmation.
