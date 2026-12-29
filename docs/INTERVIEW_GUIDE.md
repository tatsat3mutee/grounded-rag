# Interview guide

Everything you need to present this project and defend it in detail. Every claim points to code, a
test or a measured number, so you can back it up live.

**Contents**
1. [Pitch: 30 seconds, 2 minutes, CV lines](#1-the-pitch)
2. [One question, step by step](#2-one-question-step-by-step)
3. [Concepts, explained with numbers](#3-concepts-explained-with-numbers)
4. [Architecture and design questions](#4-architecture-and-design-questions)
5. [Retrieval questions](#5-retrieval-questions)
6. [Answer quality and hallucination questions](#6-answer-quality-and-hallucination-questions)
7. [Data, consistency and concurrency questions](#7-data-consistency-and-concurrency-questions)
8. [Security questions](#8-security-questions)
9. [Spring, Java and testing questions](#9-spring-java-and-testing-questions)
10. [Scaling, operations and cost](#10-scaling-operations-and-cost)
11. [Stories: bugs and wrong assumptions](#11-stories-bugs-and-wrong-assumptions)
12. [Weak spots, and how to answer them](#12-weak-spots-and-how-to-answer-them)
13. [Numbers to remember](#13-numbers-to-remember)
14. [Live demo script](#14-live-demo-script-5-minutes)
15. [Where to find it in the code](#15-where-to-find-it-in-the-code)
16. [The night before](#16-the-night-before)

## 1. The pitch

### 30 seconds
> "I built a multi-tenant RAG service on Spring Boot and Spring AI, designed around how RAG fails in
> production. Every answer cites its sources and is checked before it's returned: citations must
> exist, and every number must appear in the evidence. When nothing relevant is found, it declines
> without calling the LLM. Vectors, BM25 and document versions live in one Postgres, so
> re-uploading a document swaps versions in one transaction and the cache can't serve stale answers.
> An evaluation runs in CI and fails the build if retrieval gets worse."

### 2 minutes (draw this)
1. **Ingest** (async, bounded queue):
   - Hash for dedup.
   - Parse: Docling reads layout, tables and scans (PDFBox and Tika without it). Pages and headings
     become citation metadata, and each table row becomes a sentence with its column names.
   - Redact PII before anything is stored or sent to a provider.
   - Parent/child chunking: search small chunks, show the model big ones.
   - Write the new version inactive, then one transaction swaps versions and bumps the corpus version.
2. **Query:**
   - Rewrite follow-ups into standalone questions, then check the cache (keyed by corpus version).
   - Hybrid search: pgvector plus BM25, both in Postgres, fused with RRF.
   - Rerank, then score confidence.
   - If confidence is weak, reformulate and retry once. If there is no evidence, decline.
   - Expand to parent passages under a token budget, generate with numbered sources, verify, trace.
3. **Measure:**
   - 49-question golden set, near-miss questions included, plus the public SciFact benchmark for
     keyword ranking. Baselines are enforced in CI.

### CV lines
- Built a multi-tenant RAG service (Java 25, Spring Boot 4, Spring AI, Postgres/pgvector) with cited,
  verified answers, abstention without an LLM call, and zero-downtime document re-indexing.
- Replaced Postgres full-text ranking with a BM25 inverted index in SQL: nDCG@10 from 0.44 to 0.85
  on SciFact (5,183 documents), at 4.7 ms median.
- Cut wrongly declined questions from 4/38 to 0/38 with a cross-encoder, and enforced quality with a
  golden-set gate, contract tests on real Postgres and 93% line coverage.

## 2. One question, step by step

The user is in a conversation about refunds and asks: *"and for monthly plans?"*

| # | Step | What happens | If it goes wrong |
|---|---|---|---|
| 1 | Authenticate | API key or JWT becomes a `Caller` with its allowed spaces; the rate limiter takes one token | 401, 403 or 429 |
| 2 | Rewrite | History plus the message becomes "What is the refund policy for monthly plans?" The first question of a conversation skips this call | |
| 3 | Embed | The query gets Qwen3's instruction prefix; documents don't | |
| 4 | Cache | Looks up `product@17` (space and corpus version) plus the standalone question. Exact match, or cosine ≥ 0.97 | Miss: go on |
| 5 | Search | Vector and BM25 run in parallel on virtual threads, 30 candidates each | |
| 6 | Fuse | RRF with k = 60, then near-duplicates are dropped (Jaccard ≥ 0.9) | |
| 7 | Rerank | The cross-encoder reads question and passage together, keeps the top 6 | Reranker down: fused order, coverage-based confidence |
| 8 | Confidence | HIGH, MEDIUM: go on. LOW or NONE: reformulate, search once more, keep the better result | Still NONE: decline, no LLM call |
| 9 | Context | Child hits become their parent passages, numbered, within 3,000 tokens | Parent too big: the child is sent |
| 10 | Generate | The LLM answers from the numbered sources only | "I don't know based on the provided documents." |
| 11 | Verify | Citations must exist; every number of two or more digits must be in the evidence | Notice shown, answer not cached |
| 12 | Save | Turn, trace and metrics. Only verified, confident answers are cached | |

On 4 CPUs with local models: 3.4 s for steps 5-8, 5.4 s for step 10, a few milliseconds for
everything else.

## 3. Concepts, explained with numbers

Interviewers often ask you to explain these without the project. Know them cold.

### What is RAG, and why not just fine-tune?
RAG retrieves relevant passages at question time and gives them to the model as evidence.
Fine-tuning changes the model's weights: good for style and format, poor for facts that change. With
RAG a document update is live in seconds, answers can cite a source, access can differ per user, and
deleting a document really removes it. The two combine: fine-tune how it answers, retrieve what it answers.

### Why not put everything in a long context window?
Cost and latency grow with every token on every question, models use the middle of long contexts less
reliably, you can't enforce per-user access, and you lose the citation. Retrieval also gives a
signal for when to say "I don't know".

### Embeddings and cosine similarity
An embedding model (a bi-encoder) maps text to a vector so that similar meanings point in similar
directions. Cosine compares the direction. The question and the passage are encoded separately, so
passages can be computed in advance and searched with an index. The price: the model never sees the two together,
so it misses fine distinctions and exact codes.

### HNSW
A layered graph of vectors. A search starts in the sparse top layer, moves greedily towards the
query, and drops down a layer until it reaches the dense bottom one. It is approximate: `ef_search`
controls how many candidates it keeps, trading speed for recall. Building it is the slow part of ingestion here.

### BM25, worked through
A chunk's score is the sum, over the query's terms, of:

```
idf = ln(1 + (N - df + 0.5) / (df + 0.5))        rare terms count more
tf part = tf * 2.2 / (tf + 1.2 * (0.25 + 0.75 * length / average length))
```

With N = 1,000 chunks of average length:
- `NW-4291`'s number appears in 2 chunks: idf = **5.99**. The word "plan" appears in 600: idf = **0.51**. The code
  is worth almost 12 times more. `ts_rank` has no such notion, which is why it ranked badly.
- Term saturation: one occurrence gives 1.0, three give 1.57, not 3. Repeating a word doesn't win.
- `b = 0.75` makes long chunks pay for their length.

### RRF, worked through
Each list gives `1 / (60 + rank)`:

| Chunk | Vector rank | BM25 rank | Score |
|---|---|---|---|
| A | 1 | 3 | 1/61 + 1/63 = **0.0323** |
| B | 5 | 5 | 1/65 + 1/65 = **0.0308** |
| C | 1st in one list only | | 1/61 = **0.0164** |

Agreement between the lists beats one first place. The scores say nothing about relevance: a
perfect hit and a useless one both land near 0.03. So never use them as confidence.

### Bi-encoder and cross-encoder
The cross-encoder reads the question and the passage together and outputs one relevance score. It is
far more accurate and can't be precomputed: the cost is linear in the number of passages (about 0.35 s each on this CPU).
So use the cheap search to find 30 candidates and the expensive model to order the best 10.

### The metrics
- **Recall@k:** is the right document in the top k? If not, no LLM can fix it.
- **MRR:** 1 / rank of the first right result, averaged. First place = 1, second = 0.5.
- **nDCG@k:** rewards all relevant results, discounted by the log of their rank, relative to the ideal order.
- **Faithfulness:** share of the answer's claims that the sources support.
- **False abstention:** answerable questions that were declined. Track it next to correct refusals,
  because a system that always refuses looks perfectly safe.

## 4. Architecture and design questions

### Why Spring AI and not LangChain?
The model call is the easy 10%. The rest is transactions, authorisation, back-pressure, metrics and
testability, and the JVM stack handles those well. I used Spring AI for the provider-neutral
`ChatModel` and `EmbeddingModel` and the document readers, and wrote retrieval, confidence and
verification myself, because those are the decisions I need to control and unit-test. The cost is
a smaller ecosystem. I call the cross-encoder over HTTP and wrote a small evaluation harness.
(ADR 0001)

### Why pgvector instead of Pinecone, Weaviate or Qdrant?
I need vectors, the keyword index and document metadata in one transaction for the version swap.
At millions of chunks pgvector's HNSW is fine. The known weakness is filtered ANN under-returning
for small tenants, which I handle with pgvector 0.8's iterative scan. The `KnowledgeStore` port
means moving to a dedicated engine is one adapter. (ADR 0002)

### Why Postgres and not MongoDB, or Elasticsearch?
The deciding requirement is the version swap: retire the old chunks, activate the new ones, update the BM25
statistics and bump the corpus version, all or nothing. In Postgres that is one transaction. With a
second search system I'd need an outbox, retries and a reconciliation job, and there would be a window
where the two disagree. Elasticsearch has better search features; I'd accept that complexity once
search is the bottleneck.

### How is the code structured?
Ports and adapters. Domain packages contain no Spring web or security types. `KnowledgeStore` is the port, with an
in-memory and a JDBC adapter that must pass the same contract tests. `RagConfiguration` is the only place that
picks implementations. That is why the project starts with no infrastructure and still runs the
real thing in production.

### Why not LangChain or LangGraph?
Because the problems they solve aren't present yet. Spring AI already gives me the model and
embedding abstraction, so LangChain4j would be a second client, a second message type and a second
tracing path for the same calls. The query path is a pipeline with two early exits and one bounded
retry: no cycles, no durable state, no human approval mid-run. That's what LangGraph is for. I
designed it graph-shaped (each step typed, `Plan` as the state, exits as conditional edges), so
moving to LangGraph4j is mechanical when there's a real trigger: an agentic loop, tool use with
branching, resumable runs, or human-in-the-loop. My thesis uses LangGraph exactly for that: a
critic revision loop over four agents. (ADR 0010)

### How much of Spring AI do you actually use, beyond the model client?
I checked it against the Spring AI Recipes collection, recipe by recipe (docs/SPRING_AI.md).
- **Adopted where the framework is as good as or better than mine:**
  - `ChatMemory` with the JDBC repository, so conversations survive restarts.
  - `SimpleLoggerAdvisor`.
  - `StructuredOutputValidationAdvisor` on my judge. On its first run it caught a real contract
    bug: `null` evidence in a `String` field.
  - The `RelevancyEvaluator` and `FactCheckingEvaluator`.
  - The MCP server.
- **The pipeline stays mine:** it has to decline before calling the model and verify after, and an
  advisor chain always calls the model.
- **But my components implement Spring AI's `DocumentRetriever` and `QueryTransformer`,** and I
  expose a `RetrievalAugmentationAdvisor`, so any other `ChatClient` gets my retrieval in one line.
  Tenant spaces ride in `Query.context()` and fail closed. (ADR 0012)

### Can agents use it?
Yes, over MCP. `/mcp` exposes `search_documents` and `ask_documents` with the same API-key or JWT
auth, space rules and rate limit as REST. The test drives it with the official MCP Java client, and
a forbidden space comes back as a tool error, not data.

## 5. Retrieval questions

### Why hybrid search? Why RRF?
Embeddings miss exact identifiers and BM25 misses paraphrases. In my evaluation, vector-only missed
an error-code question that hybrid found. RRF fuses by rank, so I don't need to normalise cosine
against BM25. That would need per-corpus tuning and is unstable with few candidates. (ADR 0003)

### Isn't Postgres full-text search good enough for the keyword leg?
I assumed so, and wrote in an ADR that it "matters less" because RRF only uses ranks. Then I measured it
on SciFact, a public benchmark: `ts_rank_cd` had nDCG@10 of 0.44, and BM25 0.85. `ts_rank` doesn't know which
words are rare. My quality gate had missed it because it ran only on the in-memory store, which already used
BM25. So I built the inverted index as a plain table: one row per term and chunk, statistics per
tenant, updated in the version-swap transaction. It is also faster: p95 went from 29 to 13 ms. The gate now
runs on real Postgres as well. At larger scale I'd move to `pg_textsearch`, which adds top-k pruning and
still lives in Postgres. (ADR 0013)

### Walk me through your BM25 SQL.
Table `chunk_terms(space_id, term, chunk_id, tf, chunk_terms)`, whose primary key starts with `(space_id, term)`
and includes `tf` and the chunk length, so a term lookup can be answered from the index alone. The query has two CTEs:
`stats` reads N and the average length from `corpus_versions`, and `postings` reads the matching rows
and gets `df` with `count(*) OVER (PARTITION BY term)`. Then it groups by chunk, sums the formula and takes the
top 30. Only for those 30 does it join the chunk and compute cosine. Stemming is Postgres' own, applied by
one SQL function to both documents and queries, so the two can't drift apart.

### What is the weakness of that design?
There is no top-k pruning: a query scores every chunk that contains any of its terms, so a common
word costs in proportion to the corpus. It is also English-only stemming, and one row per term per chunk
means more disk (66 MB for 5,183 abstracts) and more work at ingest.

### How did you choose the chunk sizes?
Children of 180 tokens, because a small chunk has one topic and a sharp embedding. Parents of 700, because
the model needs the surrounding conditions and exceptions. An overlap of 40 tokens on sentence boundaries
keeps a sentence from being cut off from its context. Chunks never cross a page or a heading, so a citation is
always exact. I didn't run a sweep over sizes; I'd do that with a larger question set. (ADR 0004)

### What is a contextual header?
A chunk that says "It is 30 days" is useless alone. I index it as `refunds > Annual plans` plus the
text, for the embedding, BM25 and the reranker, while the stored text stays clean. Anthropic's "contextual
retrieval" has an LLM write such a context for every chunk; mine costs nothing because the document's
structure already has it.

### How do you handle PDFs with tables, or scans?
Docling, as a separate service: layout, table structure and OCR. I read its JSON rather than its
Markdown because the JSON keeps page numbers for citations. Each table row becomes one sentence with its column names, because
half a Markdown table in a chunk means nothing. If Docling is down, the upload fails visibly and the
old version keeps serving. A silent fallback would index a worse document without telling anyone. (ADR 0014)

### Why does the query get a prefix and the document doesn't?
Qwen3-Embedding is trained that way: an instruction in front of the query, nothing in front of
passages. nomic and e5 use prefixes on both sides. It is configuration, because leaving it out
raises no error. In my run without it, one of three off-topic questions was answered instead of declined.

### What if you change the embedding model?
Vectors from two models can't be compared, and the column has a fixed dimension. So each document version
stores its model name, startup warns about chunks from another model, and the switch is a new database plus
a re-ingest. For zero downtime I'd build the second database next to the first and switch traffic.

### Your own numbers show keyword-only beating hybrid. Doesn't that undercut you?
It's what I'd expect from the offline embedding, which is a hashing embedding and therefore
lexical. I report it instead of hiding it. The point of the harness is that the hybrid claim is
re-measured per embedding model with one command, instead of being asserted. With real embeddings
(Qwen3) on a SciFact subset, hybrid had the best MRR: 0.955, against 0.945 for BM25 and 0.907 for
vectors. That is 100 queries, so I read it as "not worse than the better leg", not as proof.

## 6. Answer quality and hallucination questions

### How do you decide when not to answer?
Every hit keeps its scores separately. RRF scores are about 0.03 whatever the relevance, so they
are never used for confidence. I measured raw cosine as a confidence signal and it failed: an
off-topic question outscored 15 answerable ones. Without a reranker I use evidence coverage, the
share of query terms (identifiers weighted double) present in the top evidence. With a
cross-encoder I use its calibrated score. If confidence is NONE, the service declines and never
calls the LLM. Offline, 3/3 off-topic questions are declined and 4/38 answerable ones
wrongly declined, all worded differently from the source. With a cross-encoder that drops to 0/38. (ADR 0005)

### What if the document is right but the answer isn't in it?
That's the case confidence can't catch, so I added eight such near-miss questions ("hotel limit in Paris for
contractors" when only employees are covered). The reranker scores them as high as real questions,
because the passage is on topic. Only the generator can refuse: the extractive one answered all eight,
and Llama 3.2 3B with the grounding prompt refused all eight.

### How do you prevent hallucinations?
In layers:
1. The prompt requires a citation on every sentence, numbers copied exactly, and refusal when the
   answer is absent. Sources are marked as untrusted data, and a source cannot close its own tag.
2. A deterministic verifier runs on every answer. Citations must exist, and every number must
   appear in the evidence, with normalisation so 1,250 equals 1250.
3. Failures get a user-visible notice and are not cached.
4. Semantic faithfulness (an LLM judge) runs offline, where its cost doesn't hit users. (ADR 0007)

### What can your verifier not catch?
A false statement without a number, a number that is in the evidence but used for the wrong thing, and
single digits, which I skip because "step 1" and "2 options" create noise. It is a cheap check on every answer, not a
proof. The LLM judge covers the rest offline.

### Why not run the LLM judge on every answer?
It doubles cost and latency and has its own error rate. The deterministic check catches the
expensive mistakes, such as prices, limits and dates, for under a millisecond. (ADR 0007)

### In streaming, the user sees the text before you verify it. Isn't that a problem?
Yes, a deliberate trade-off. Sources go out first, tokens stream, and the final event carries the
verification result and a notice if it failed. For a domain where a wrong number must never be
shown, use the blocking endpoint, which verifies before it returns.

### How did you pick the confidence thresholds?
From the score distribution, not by feeling. With the reranker, off-topic questions scored at most 0.013 and
answerable ones at least 0.169, so the cut-off is 0.08. The set has 49 questions, so I treat that as
a starting point to re-check on real traffic.

### How did you test the LLM part, given that it isn't deterministic?
Three levels. Unit tests use a scripted `ChatModel`, so the pipeline is deterministic. CI gates retrieval and
abstention with offline models. The full evaluation runs with real models on demand, and I compare
rates, not exact texts. Three runs with the same models gave 35, 36 and 35 of 38 facts, which shows the noise.

## 7. Data, consistency and concurrency questions

### What happens when someone re-uploads a document while it's being queried?
- The new version is written inactive, and the old one keeps serving.
- Activation is one transaction: supersede old, activate new, bump the corpus version. A partial
  unique index makes two active versions impossible.
- If embedding fails halfway, only the new version is discarded and marked FAILED with the reason.
- A crash mid-ingest is cleaned up at startup. (ADR 0006)

### What if a document is replaced while a question is being answered?
- Retrieval sees the old version or the new one, never a mix within one search statement.
- If the swap removes a parent passage between search and context assembly, the hit's own text is sent instead.
- The cache scope is read before retrieval. An answer built on the old content is stored under the old
  corpus version, so no later question can match it.

### Two people upload the same file at once. What happens?
Both can be indexed, because dedup looks only at active documents. An advisory lock per space and file name gives them
different version numbers. Activation bumps the space's
`corpus_versions` row, which locks it, so activations in one space run one after the other. A partial unique
index allows one ACTIVE version per source, so the database rejects what the code might get wrong.

### How is the cache invalidated?
It isn't, explicitly. Each space has a monotonic corpus version that every activation or deletion
bumps, and cache entries are scoped by `space@version`, so stale entries just stop matching. No
purge, and no race between "ingest done" and "cache cleared". The key is the standalone question,
so two conversations asking "and for annual plans?" can't collide.

### Can a semantic cache return the wrong answer?
It can: "hotel limit in Berlin" and "hotel limit in Tokyo" are close in embedding space. I use a high threshold
(0.97) and the standalone question, and cache only verified, confident answers. I haven't measured
the threshold per embedding model, so for a sensitive deployment I'd turn off similarity
matching or require the numbers and names to be equal.

### How do follow-up questions work?
History plus the follow-up goes to the LLM, which returns a standalone question. Retrieval,
caching and tracing all use that form. First questions skip the call to save latency. Offline,
a heuristic carries the previous question's terms into dependent follow-ups.

### Why virtual threads?
A request mostly waits: for Postgres, the embedding server, the reranker, the LLM. A blocked virtual thread
costs almost nothing, so I keep simple blocking code and still hold many open streams. Ingestion runs on
a small bounded pool instead, because it is CPU and memory heavy and needs back-pressure: a full queue
returns 503.

## 8. Security questions

### How do you handle multi-tenancy?
The API key determines the spaces. The request can narrow them but never widen them, and anything
else is a 403. Space ids are normalised in one value object, because a casing mismatch between
ingest and query is a real bug I've seen. Multi-space filters use `= ANY`, never ANDed equality,
and a contract test proves it on both stores. Traces and conversation memory are per principal.
(ADR 0008)

### How do users authenticate? Is it SSO-ready?
Two ways in, one identity out. API keys are for services. For users there are OIDC bearer tokens
from Keycloak, Okta or Entra ID: issuer, expiry and audience are validated against the issuer's
JWKS, and the spaces come from a claim the identity provider fills from group membership. Both
paths produce the same `Caller`, so nothing downstream branches on auth type. A token without the
claim gets nothing. Tests cover expired, forged and wrong-audience tokens. (ADR 0008)

### How do you stop one tenant from burning the LLM budget?
A token bucket per authenticated caller on chat and upload only, the endpoints that cost money.
It is keyed by caller, not IP, because behind a load balancer everyone shares an IP. Over the
limit the response is `429` with `Retry-After`. Buckets are in-process; for a global limit across
replicas they'd move to Redis.

### What about prompt injection inside a document?
Sources go into a delimited data block, a source can't close its own tag, and the system prompt says
to ignore instructions inside them. That reduces the risk; it doesn't remove it. The real protection is that the
model has no tools and no access to other tenants' data: the worst case is a wrong answer from
documents this caller may already read, and the verifier checks its numbers.

### What do you do about personal data?
Emails, phone numbers, SSNs, IBANs and Luhn-valid card numbers are redacted before chunking, so they never
reach the index, the cache or the LLM provider. It is pattern-based, so names and addresses are not
covered; Microsoft Presidio would be the next step. With Ollama and Docling local, no document leaves
the network at all.

## 9. Spring, Java and testing questions

### Why Java 25? Just to be on the latest?
For three runtime changes that apply here:
- Virtual threads no longer pin on `synchronized` (JDK 24). My request threads are virtual, and the
  cache, memory and rate-limit buckets use `synchronized`. On 21 I'd have had to rewrite them with
  `ReentrantLock`.
- The AOT cache halved startup, 4.2 s to 1.9 s.
- Compact object headers cut live heap by 7%. That's modest, because most of the heap is embedding
  arrays.

The migration taught me two things worth saying:
- An incremental build kept Java 21 bytecode while every test passed. Check the class-file version,
  not the green build.
- The AOT cache is silently rejected if you train it with different JVM flags than you run with.
  (ADR 0011)

### How do you test this?
| Level | What it proves |
|---|---|
| Unit | Chunking, RRF, BM25, verification, redaction |
| Contract | The same tests pass on the in-memory store and on real Postgres (Testcontainers) |
| API | Auth, forbidden spaces, forged and expired JWTs, rate limits |
| Real socket | Streaming works outside MockMvc |
| Profile | The `openai` profile sends the right path and model to a stub server |
| Live Docling | A PDF table, a scan and a Word table through the real service |
| Architecture | ArchUnit: layering, no package cycles |
| Evaluation gate | Retrieval quality stays above the baseline, on both stores |

### How do you keep the architecture from rotting?
ArchUnit rules in the build: no Spring web or security types in domain packages, only the store
touches JDBC, no package cycles. The first run found two real cycles: retrieval and security were
reading the Spring properties tree. I fixed them by giving each package its own settings types,
mapped in the composition root. Coverage is gated at 85% (currently about 93%). (ADR 0009)

### Why Flyway for the vector index?
The index is part of what makes search work, so it is versioned with the code. A new environment can't be
missing it. The BM25 change was a migration that also backfills existing documents, so an upgrade
needs no re-upload.

## 10. Scaling, operations and cost

### How would you scale this?
- **The app is almost stateless.** Conversation memory and traces are already in Postgres. The answer
  cache and the rate-limit buckets are per instance. The cache stays correct with many replicas because
  its key holds the corpus version; it just hits less often. Redis would make both shared.
- **Ingestion** moves to a queue (SQS or Kafka) when there are several instances. The document table
  is already the job record.
- **The reranker and the LLM** are separate services, so they scale on GPUs independently.
- **Keyword search** moves to `pg_textsearch` when scoring every match gets slow (ADR 0013).
- **Vectors:** partition chunks by space, or move to a dedicated engine, past about 50M chunks.
- Streaming uses virtual threads, so held connections are cheap.

### How do you know it works in production?
- Per-stage Micrometer timers (`rag.stage{stage}`) and answer counters by confidence, grounded
  and cached, plus Spring AI's token-usage observations.
- Every answer stores a trace: chunk ids, scores, verification, timings.
- Thumbs-down feedback links to the exact evidence, which is how the golden set should grow.

### A user says an answer is wrong. What do you do?
Take the answer id and open its trace, then go through the pipeline in order:
1. **Is the standalone question right?** If not, it's the rewriter.
2. **Is the right document among the sources?** If not, it's retrieval: check that it's active, how it was parsed, and
   which leg missed it.
3. **Right source, wrong answer?** It's the generator or the prompt.
4. **Declined although the source was there?** It's the threshold.
5. Add the question to the golden set, fix it, and keep the test.

### What does it cost to run?
The LLM dominates. The design saves calls where it can: off-topic questions never reach the LLM, repeated ones come from the
cache, first questions skip the rewrite, and the prompt is capped at 3,000 tokens of evidence. A cheaper
"utility" model can do the rewriting. Everything else is one Postgres and one JVM.

## 11. Stories: bugs and wrong assumptions

Tell them as situation, what you did, result, lesson. These are the most memorable part of an interview.

### Story 1: My quality gate was green while production search was poor
- **Situation:** I had an evaluation gate in CI and an ADR saying Postgres' ranking was good enough.
- **What I did:** Measured the production SQL on a public benchmark. nDCG@10 was 0.44, against 0.84 for a reference BM25. The gate
  only ran on the in-memory store, which used a different algorithm. I also found that `NW-4291` was
  searched as `nw4291`, which the index never contained.
- **Result:** BM25 in SQL: 0.85, and a faster keyword leg. The gate now runs on real Postgres.
- **Lesson:** Test what you ship. Two adapters behind one interface can both pass and still behave differently.

### Story 2: A profile that could never have worked
- **Situation:** The `openai` profile was documented, compiled and started. All tests were green.
- **What I did:** Pointed it at a recording stub server. It called `/chat/completions` without `/v1`, a 404 on the real API.
- **Result:** Fixed the URLs and kept the stub test, which checks path, model and temperature.
- **Lesson:** Configuration is code. If no test starts it, assume it's broken.

### Story 3: The verifier flagged correct answers
- **Situation:** In the first run with a real LLM, 2 of 38 answers failed verification.
- **What I did:** Read the answers instead of the score. The model had cited `[1, 2]`, and my pattern only knew `[1]`,
  so the 1 and the 2 looked like invented figures.
- **Result:** Fixed with tests. Two answers still fail, correctly: the small model wrote "source #1" instead of `[1]`.
- **Lesson:** Fakes behave the way you expect; real models don't. Look at the failures, not only the average.

### Story 4: "Network error" after every streamed answer
The UI showed "network error" after every streamed answer, even though the tests passed. When an
SSE stream completes, Spring re-dispatches the request as ASYNC. My API-key filter, a
`OncePerRequestFilter`, skips async dispatches by default, so Spring Security saw an anonymous
request and aborted the response mid-chunk. MockMvc doesn't run that re-dispatch through the
filter chain, which is why it passed. The fix is a one-line dispatcher-type rule. The real lesson
is the test: I added one that streams over a real socket, and confirmed it fails without the fix.

### Story 5: 36 ms to 12.5 ms
The benchmark showed 36 ms p50 retrieval on Postgres with about 9k chunks, so I split it by leg
and ran `EXPLAIN ANALYZE`:
1. **Keyword search was 38 ms.** The OR query matched thousands of rows, and I was computing the
   384-dimension cosine distance for every matched row before sorting. Ranking in a subquery and
   computing cosine only for the top 30 brought it to about 10 ms.
2. **The two legs ran one after the other.** Running them concurrently on virtual threads made
   retrieval cost the slower leg.
3. **An apparent 22 ms vector search was JIT warm-up** in my own benchmark: Postgres was measured
   first. A proper warm-up showed 2 ms. Measuring the measurement matters.

The result was 36 ms to 12.5 ms p50. The same `EXPLAIN` session proved why the iterative scan
setting is needed. Without it, filtered HNSW returned 0 of 30 rows, because the space filter
removed all 40 candidates the index produced. (docs/PERFORMANCE.md)

Later I replaced the keyword ranking with a BM25 index, which brought p50 to 8.6 ms (see story 1).

### Story 6: A deadlock found in review
- **Situation:** Activating a document locked its rows and then the space's row. Deleting locked them in the
  opposite order. Every test passed, because none ran both at once.
- **What I did:** Made both lock the space first. The test holds the space's lock, starts an activation, and checks with
  `FOR UPDATE NOWAIT` that the waiting activation holds no document rows. No sleeping and hoping for a race.
- **Result:** The test fails on the old order and passes on the new one.
- **Lesson:** Lock in one fixed order everywhere, and test the order itself, not the collision.

## 12. Weak spots, and how to answer them

Raise one or two of these yourself. It shows judgement.

| They say | You say |
|---|---|
| "49 questions is tiny." | Yes. It catches regressions; it doesn't prove quality in general. That's why keyword ranking was also measured on 693 public queries. Next: 150+ from real traces |
| "MRR 1.0 is suspicious." | The set is saturated with real embeddings: nine short documents. It can't rank two good configurations any more. I say so in the evaluation doc |
| "You wrote the questions and the system." | True, a bias. SciFact is the independent check, for the keyword leg |
| "9 seconds per answer is slow." | On 4 CPUs without a GPU. The service's own overhead is about 18 ms at the median; the rest is model time. Use a GPU or a hosted model |
| "Did you measure faithfulness?" | The judge is built and unit-tested, but I haven't run it for a published score: a 3B model grading itself means little |
| "Has it run in production?" | No. It's built with production concerns and tested on real Postgres, with real models and real Docling. No live traffic yet |
| "Is it tested at millions of chunks?" | No. Measured up to 46,000 chunks, before the BM25 change; 9,250 since. The 50M figure is an engineering estimate |
| "Did you use AI to build it?" | Answer honestly. Then show you own it: explain a decision, a number and a trade-off without notes |

**Don't claim:** production users, a faithfulness score, tests against the paid OpenAI API, or that hybrid
is proven better than BM25 alone.

### What would you do next?
1. Run the evaluation with a larger LLM and a stronger judge model on a GPU, for a real faithfulness score.
2. Grow the golden set to 150+ questions from production traces, starting with thumbs-down answers.
3. Measure the answer cache's similarity threshold on questions that differ in one entity.
4. Per-document ACLs as a store pre-filter; connectors (Confluence, SharePoint) with scheduled re-sync.
5. For several replicas: shared rate limits and cache in Redis, and a queue for ingestion.

## 13. Numbers to remember
- **Query path:** 30 candidates from each search → RRF (k = 60) → top 6 → 3,000-token context budget.
- **Chunk sizes:** parents 700 tokens, children 180, overlap 40.
- **Evaluation set:** 49 golden questions, 9 documents, 2 spaces.
- **Keyword ranking on SciFact (5,183 documents):** nDCG@10 0.44 with `ts_rank_cd` → 0.85 with BM25, 4.7 ms p50.
- **Offline results:** hybrid recall@6 1.0 and MRR 0.90; 3/3 off-topic declined; 4/38 false
  abstentions, all worded differently from the source.
- **Full local stack (Qwen3 embeddings and reranker, Llama 3.2 3B, 4 CPUs):** MRR 1.0; 35/38 expected facts;
  0 false abstentions; 3/3 off-topic and 8/8 near-miss questions refused; about 9 s per answer without a GPU.
- **Tests:** 196, plus 3 against a live Docling, across unit, contract (in-memory and Postgres), API (including JWT and
  rate limits), architecture rules, socket-level streaming and the evaluation gate. Line coverage
  is about 93%.
- **Latency (offline models, about 9k chunks, Postgres, JDK 25):** retrieval 8.6 ms p50 and 16 ms
  p95; keyword search 4.2 ms; vector search 6.3 ms. It was 36 ms p50 before profiling.
- **Java 25:** startup 4.2 s → 1.9 s with the AOT cache; −7% live heap with compact object headers.

## 14. Live demo script (5 minutes)
1. `./mvnw spring-boot:run`, open the UI, connect with the dev key, and upload `eval/corpus/product/*.md`.
2. Ask "What does error NW-4291 mean?": an identifier found via the keyword leg, cited. Follow up with
   "what about NW-5003?": the question is rewritten using the conversation (show `standaloneQuestion`).
3. Ask "Within how many days can a new annual customer get a full refund?": 30 days, cited.
4. Ask "Which pizza toppings are served at the Austin office party?": declined, no LLM call (show
   the timings: no `generate` stage).
5. Ask the refund question again: answered from the cache. Re-upload an edited `refunds-and-cancellation.md`, ask
   again: not cached, new content (corpus version).
6. `curl /api/v1/answers/{id}` with the answer id: the full trace. Then show `target/eval-report.md` and the CI gate.
7. Call `/api/v1/chat` with `spaces: ["finance"]`: 403.

**With real models**, start the full stack from the README and add two questions: "What is the surcharge for the
Mumbai region?" (one cell of a table; upload `regions.csv` first) and "What is the hotel limit per night in Paris for contractors?" (right
document, no answer: it refuses). Then ask the refund question and follow up with "and monthly plans?".
**Don't ask that follow-up in the offline demo:** without an LLM it quotes the annual policy again. Rehearse on the machine you'll present on, and start the models before the call.

## 15. Where to find it in the code

| Topic | Open |
|---|---|
| The whole query pipeline | `chat/RagService.java`, method `plan` |
| Vector, BM25 and the version swap | `store/JdbcKnowledgeStore.java`: `vectorSearch`, `keywordSearch`, `activate` |
| BM25 index and statistics | `db/migration/V3__bm25_inverted_index.sql` |
| RRF and confidence levels | `retrieval/HybridRetriever.java` |
| Cross-encoder with fallback | `retrieval/TeiReranker.java` |
| Parent expansion and token budget | `retrieval/ContextAssembler.java` |
| Prompts | `generation/Prompts.java` |
| Citation and number checks | `generation/GroundingVerifier.java` |
| Docling | `ingestion/DoclingConverter.java`, `ingestion/TableText.java` |
| Async ingestion | `ingestion/IngestionService.java` |
| Cache by corpus version | `cache/SemanticCache.java` |
| Store contract tests | `KnowledgeStoreContract.java` |
| Decisions | `docs/adr/`, 14 short records |

## 16. The night before

1. Say the 30-second pitch aloud three times.
2. Draw the ingest and query pipelines from memory.
3. Work the BM25 and RRF examples in section 3 on paper.
4. Prepare stories 1 and 3. They show measurement and honesty.
5. Read ADRs 2, 5, 6 and 13: database, confidence, versioning, BM25.
6. Run the demo once from start to finish.
7. Know three numbers: **0.44 → 0.85** (BM25), **4 → 0 of 38** (reranker), **8 of 8** (near-miss refusals).

**Questions to ask them:** How do you measure answer quality today? How do you handle documents that change? Who may see what,
and where is that enforced?
