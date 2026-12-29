# Configuration

## Profiles

| Profile | Turns on |
|---|---|
| default (none) | In-memory store, offline `hashing-v1` embeddings, extractive answers. No infrastructure or keys needed |
| `postgres` | Postgres + pgvector store, Flyway migrations, JDBC trace store (`DB_URL`, `DB_USER`, `DB_PASSWORD`) |
| `openai` | OpenAI-compatible chat and embeddings (`OPENAI_API_KEY`, `OPENAI_BASE_URL` including `/v1`, `CHAT_MODEL`). Embeddings can use another server: `OPENAI_EMBEDDING_BASE_URL`, `EMBEDDING_MODEL`, `EMBEDDING_DIMENSIONS`, `EMBEDDING_QUERY_PREFIX`, `EMBEDDING_DOCUMENT_PREFIX` |
| `ollama` | Local chat (llama3.2) and embeddings (qwen3-embedding:0.6b, 1024 dimensions) (`OLLAMA_BASE_URL`, `CHAT_MODEL`, `EMBEDDING_MODEL`) |
| `rerank` | Cross-encoder reranking: Qwen3-Reranker-0.6B on llama.cpp, or any server with the text-embeddings-inference `/rerank` API (`RERANK_URL`, `RERANK_MAX_CANDIDATES`, `RERANK_TIMEOUT`) |
| `docling` | Docling Serve for PDF, Office files and images: layout, tables, OCR (`DOCLING_URL`). Also accepts xlsx, png, jpg and tiff uploads |

Profiles combine, for example `postgres,ollama,docling,rerank`.

**Groq** serves chat only. Set `OPENAI_BASE_URL=https://api.groq.com/openai/v1` and
`CHAT_MODEL=llama-3.3-70b-versatile`, and keep embeddings on another provider:
`rag.embedding.provider=hashing`, or Ollama with
`spring.ai.model.embedding=ollama rag.embedding.provider=spring-ai rag.embedding.dimensions=1024`.

**Changing the embedding model or its dimensions needs a new database and a re-ingest.** The vector column is
created with the configured dimension, and vectors from two models cannot be compared. The startup check
warns about chunks embedded with another model or another `EMBEDDING_DOCUMENT_PREFIX`; a wrong dimension is rejected when a document is indexed.

## Upgrading from a version without BM25

1. **Stop every running instance first.** This is not a rolling upgrade: migration V3 removes the column old instances
   search, and a document that an old instance activates afterwards would be missing from the new index.
2. Start the new version. Flyway redacts stored headings and the file names on chunks (2.1), then builds the BM25 index for all stored documents (3);
   5,183 short documents took 7 seconds.
3. If old headings or file names may contain personal data, delete those documents, then upload
   them again: their vectors were made from the original text. Uploading alone does nothing, because an identical file
   counts as a duplicate. Deleting removes every stored version, and the document can't be found until indexing finishes.
4. If you set `OPENAI_BASE_URL`, it must now include `/v1`.

## Properties (`rag.*`)

| Property | Default | Effect |
|---|---|---|
| `store` | `memory` | `memory` or `postgres` |
| `embedding.provider` | `hashing` | `hashing` (offline) or `spring-ai` (whichever `EmbeddingModel` `spring.ai.model.embedding` selects) |
| `embedding.dimensions` | `384` | Must match the model; the pgvector column is created with it. A mismatch fails fast |
| `embedding.batch-size` | `64` | Texts per embedding request during ingest |
| `embedding.model-name` | | Stored on every document version, used to detect stale vectors after a model change |
| `embedding.query-prefix` / `document-prefix` | | Text put in front of questions / passages before embedding. Qwen3, nomic, e5 and similar models are trained with one; the `ollama` profile sets it for Qwen3 |
| `generation.provider` | `extractive` | `extractive` (no LLM) or `llm` |
| `generation.rewrite-follow-ups` | `true` | Rewrite follow-ups into standalone questions with the LLM |
| `generation.utility-model` | | A cheaper model (same provider) for rewriting, reformulation and evaluation judging; empty means the main model |
| `generation.log-requests` | `false` | Log every LLM request and response through Spring AI's `SimpleLoggerAdvisor` (set `logging.level.org.springframework.ai.chat.client.advisor=DEBUG`) |
| `chunking.parent-tokens` / `child-tokens` / `child-overlap-tokens` | 700 / 180 / 40 | Small-to-big chunk sizes (ADR 4) |
| `retrieval.mode` | `hybrid` | `hybrid`, `vector` or `keyword` (the last two are for ablations) |
| `retrieval.candidate-k` | `30` | Candidates taken from each search before fusion |
| `retrieval.top-k` | `6` | Chunks kept after reranking |
| `retrieval.rrf-k` | `60` | RRF constant |
| `retrieval.dedup-jaccard` | `0.9` | Near-duplicate threshold |
| `rerank.provider` / `url` / `timeout` | `none` / / `5s` (`15s` in the `rerank` profile) | `tei` for a cross-encoder; falls back to fused order on failure |
| `rerank.max-candidates` | `20` (`10` in the `rerank` profile) | How many fused hits the cross-encoder reads. The main cost knob on a CPU |
| `parsing.provider` / `url` / `timeout` | `builtin` / / `10m` | `docling` for Docling Serve; the timeout covers one document including its time in Docling's queue |
| `parsing.ocr` | `true` | Let Docling read text from scans and images |
| `confidence.high` / `medium` / `low` | 0.8 / 0.6 / 0.42 | Thresholds on confidence (ADR 5) |
| `confidence.corrective-retry` | `true` | Reformulate and retry once when confidence is LOW or NONE |
| `context.max-tokens` | `3000` | Hard budget for the evidence sent to the model |
| `context.parent-expansion` | `true` | Send parent passages instead of child hits when they fit |
| `cache.enabled` / `similarity` / `ttl` / `max-entries` | true / 0.97 / 1h / 2000 | Semantic answer cache |
| `ingestion.worker-threads` / `queue-capacity` | 2 / 100 | Indexing concurrency and back-pressure |
| `ingestion.redact-pii` | `true` | Redact emails, phone numbers, SSNs, IBANs and Luhn-valid card numbers before indexing |
| `ingestion.allowed-extensions` | pdf, docx, doc, pptx, html, htm, md, markdown, txt, csv | Upload allow-list |
| `conversation.max-turns` / `max-conversations` | 6 / 10000 | Conversation memory bounds |
| `security.api-keys[]` | two dev keys | `{name, key, spaces[]}`; keys must be at least 16 characters; `*` is a wildcard |
| `security.jwt.issuer-uri` | | OIDC issuer (Keycloak realm, Okta, Entra ID). Enables bearer tokens; signing keys come from the issuer's JWKS |
| `security.jwt.hmac-secret` | | Alternative to issuer-uri: shared HS256 secret (≥ 32 bytes) for service-to-service calls and tests |
| `security.jwt.audience` | | When set, tokens must contain this audience |
| `security.jwt.spaces-claim` | `spaces` | Claim holding the caller's spaces: a list, or a space/comma separated string |
| `rate-limit.enabled` / `requests-per-minute` / `burst` | true / 30 / 10 | Per-caller token bucket on chat and upload |
| `eval.run` | `false` | Run the evaluation and exit (docs/EVALUATION.md) |
| `eval.judge` | `true` | Also grade each answer with the chat model: three more calls per answer |

MCP server (`spring.ai.mcp.server.*`): `name: grounded-rag`, `protocol: streamable`, endpoint `/mcp`.
Set `spring.ai.mcp.server.enabled=false` to turn it off. Conversation memory keeps the last
`2 × conversation.max-turns` messages per conversation.

**Production checklist:**
- Replace the dev API keys (`RAG_DEMO_KEY`, `RAG_ADMIN_KEY`, or `RAG_SECURITY_APIKEYS_<n>_*`).
- Use the `postgres` profile.
- Set `embedding.model-name`.
- Expose `/actuator/prometheus` only to the metrics network.
