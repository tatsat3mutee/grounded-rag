# Evaluation

## What is measured

The golden set (`eval/golden-set.json`) has 49 questions over 9 fictional documents in two spaces
(`eval/corpus/`, written for this repo, with no real data):

| Type | Count | What it tests |
|---|---|---|
| factual | 22 | Plain lookups |
| paraphrase | 8 | Different wording from the source ("new dad" vs "secondary caregiver") |
| identifier | 2 | Exact codes (`NW-4291`), where embeddings are weak |
| cross-space | 2 | Searching two spaces at once (the "any of" filter) |
| table | 4 | One cell of a CSV table with six similar rows |
| unanswerable | 3 | Off-topic: the system must decline before calling the LLM |
| near-miss | 8 | The right document, but not the answer ("What is the hotel limit in Paris for contractors?" when only employees are covered). Retrieval finds good evidence, so only the generator can refuse |

Each question lists its expected source document(s) and facts the answer must contain.

**Retrieval metrics** are measured at document level for each mode (hybrid, vector, keyword), at k = 6:
- **Recall@k:** an expected document appears in the top k.
- **MRR:** the reciprocal rank of the first expected document.
- **nDCG@k:** a rank-discounted gain with binary relevance.

**End-to-end metrics:**
- **Fact accuracy:** the share of answers that contain every expected fact.
- **Faithfulness (LLM judge, real-model runs only):** `FaithfulnessJudge` splits each answer into
  atomic claims and asks the judge model whether the sources support each one. It returns a typed
  verdict through Spring AI structured output. The score is supported claims divided by all claims,
  and unsupported claims are listed in the report. It catches what the deterministic verifier
  can't: unsupported statements that contain no number. Point it at a stronger model than the
  generator, because a judge has its own error rate.
- **Grounded rate:** the share of answers that pass the verifier.
- **False abstention rate:** answerable questions that were declined.
- **Correct abstention rate:** unanswerable questions that were declined.
- **Near-miss declined:** near-miss questions that the generator refused to answer.

## Results (offline CI configuration)

The CI configuration uses the hashing-v1 embedding, no reranker, and the extractive generator. The gate runs on
the in-memory store and on real Postgres.

| Mode | Recall@6 | MRR | nDCG@6 | Misses |
|---|---|---|---|---|
| Hybrid | 1.000 | 0.901 | 0.927 | none |
| Vector | 0.921 | 0.740 | 0.781 | h05 (paraphrase), x02 (identifier), t04 (table) |
| Keyword | 1.000 | 0.974 | 0.981 | none |

| End to end | Value |
|---|---|
| Fact accuracy | 0.842 (32/38) |
| Grounded | 1.000 |
| False abstentions | 0.105 (4/38) |
| Correctly declined | 1.000 (3/3) |
| Near-miss declined | 0.125 (1/8) |

On the original 37 questions, the BM25 and heading changes moved hybrid MRR from 0.890 to 0.941 and keyword
MRR from 0.951 to 0.985; false abstentions went from 3 to 4 of 34. The new questions are harder, so
the table above is not comparable with older versions of this page.

### Reading these honestly
- **Keyword-only scores highest here.** hashing-v1 is a feature-hashing embedding (word unigrams,
  bigrams and character trigrams). It is lexical, not semantic, so it adds little that BM25 doesn't
  already have, and RRF lets its noise push some right answers from rank 1 to rank 2. The harness
  exists so this claim is re-checked with a real model rather than assumed. Expect the vector and
  hybrid rows to move most once semantic embeddings are used.
- **The vector misses are the expected ones.** Hybrid recovers all three through the keyword leg.
- **The extractive generator can't refuse.** It quotes the best sentence, so near-miss questions get
  a confident wrong answer. That needs an LLM.
- **Every wrongly declined question is worded differently from its source.** No lexical signal can tell "new dad"
  from an off-topic question. This is the measured case for the cross-encoder profile.

## How the confidence thresholds were chosen

We first used the top hit's cosine similarity as confidence. It did not separate the classes: the
unanswerable u01 scored 0.10, higher than 15 answerable questions, and with thresholds at
0.18/0.30/0.45, 50% of answerable questions were declined. RRF scores were useless as well (~0.03
regardless of relevance).

We switched to evidence coverage (ADR 5) and looked at the distribution:

| Coverage band | Questions |
|---|---|
| 0.33 | u01, u03 (unanswerable) |
| 0.38-0.40 | h05, p06, p04 (answerable paraphrases), u02 (unanswerable) |
| 0.43-0.50 | h16, h07, h06, h11 (answerable) |
| ≥ 0.63 | all other answerable questions |

The LOW threshold of 0.42 sits between the two groups. Three paraphrases fall below it alongside
the unanswerable questions, and that overlap is exactly why a semantic signal is needed. MEDIUM
(0.6) and HIGH (0.8) set how much caveat the answer carries, not whether it is given.

This analysis was made on the first 37 questions; h16 has since dropped below the threshold as well.

**With the cross-encoder** the groups separate cleanly (Qwen3-Reranker-0.6B, full golden set):

| Group | Top reranker score |
|---|---|
| Off-topic (3) | 0.000, 0.002, 0.013 |
| Answerable (38) | lowest 0.169, 0.499, then 0.908 and above |
| Near-miss (8) | 0.106, 0.327, 0.626, then 0.934 and above |

LOW is 0.08, inside the gap between 0.013 and 0.169. No threshold separates near-miss questions from answerable ones,
because the passage really is about the subject. The generator has to handle those.

The set is small (49 questions), so these thresholds are a starting point, not a fit. Grow the set
with real user questions from traces, especially thumbs-down ones, before tuning further.

## The CI gate

`RetrievalQualityGateTest` runs the full evaluation on every build and fails below these baselines:

| Metric | Gate |
|---|---|
| Recall@6 | ≥ 0.97 |
| MRR | ≥ 0.85 |
| Correctly declined | = 1.0 |
| False abstentions | ≤ 0.12 |
| Grounded | ≥ 0.95 |
| Fact accuracy | ≥ 0.75 |

The report is written to `target/eval-report.md` and appended to the GitHub Actions job summary.
A pull request that lowers a baseline has to say why in the diff.

## Running against real models

```bash
docker compose up -d postgres
```

```bash
OPENAI_API_KEY=sk-... ./mvnw spring-boot:run \
  -Dspring-boot.run.profiles=postgres,openai \
  -Dspring-boot.run.arguments=--rag.eval.run=true
```

Add `,rerank` to the profiles, with the reranker container running, to measure the cross-encoder.
The runner ingests `eval/corpus` into the configured store, writes `target/eval-report.md`, and
exits. Use an empty database; the runner is not meant for production data.

## Results with real models

Everything ran locally with open models, on Postgres, on 4 CPUs without a GPU: Qwen3-Embedding-0.6B (Q8), Qwen3-Reranker-0.6B
(Q8, 10 candidates) and Llama 3.2 3B (Q4) served by llama.cpp.

| Configuration | Questions | Hybrid MRR | Fact accuracy | False abstentions | Off-topic declined | Near-miss declined |
|---|---|---|---|---|---|---|
| Offline CI baseline (hashing, no reranker, extractive) | 49 | 0.901 | 0.842 | 0.105 | 3/3 | 1/8 |
| Qwen3 embeddings, no reranker, extractive | 37 (before the harder ones were added) | 1.000 | 0.853 | 0.118 | 3/3 | |
| Qwen3 embeddings + reranker, extractive | 49 | 1.000 | 0.921 | **0.000** | 3/3 | 0/8 |
| **Qwen3 embeddings + reranker + Llama 3.2 3B** | 49 | 1.000 | **0.921** (35/38) | **0.000** | 3/3 | **8/8** |

What each part buys:
- **The reranker removes the false abstentions.** Its score can tell a paraphrase from an off-topic question,
  which word overlap can't.
- **The LLM refuses the near-misses.** Without one, all eight got a confident wrong answer.
- **The query instruction matters for confidence, not for ranking here.** With Qwen3 embeddings, leaving out the
  query prefix gave the same hybrid ranking but declined only 2 of 3 off-topic questions.

What it costs on 4 CPUs: 3.4 s p50 for retrieval with 10 reranked candidates, and 5.4 s p50 for generation. The
reranker is nearly all of the retrieval time. A GPU is the fix; without one, lower `RERANK_MAX_CANDIDATES`.

How far to trust it:
- **Retrieval on this set is saturated.** With real embeddings every mode is at or near 1.0 on nine short documents, so it
  can no longer rank two good configurations. SciFact below does that for the keyword leg.
- **Fact accuracy is a string match.** The same setup gave 35, 36 and 35 of 38 in three runs, so read it as about 93%. One of
  the two stable misses is right but worded differently ("not eligible
  for refunds" instead of "not refunded"). The other says that customer data can't go on a laptop, but for the wrong
  reason: a 3B model's limit. A larger LLM is a configuration change.
- **The model-graded scores were not run.** A 3B model grading itself says little. Set a stronger
  `rag.generation.utility-model` to fill them in. The runs above used `--rag.eval.judge=false`.
- **Two of 38 answers failed verification, correctly.** The small model sometimes writes "source #1" instead of
  `[1]`, so its answer can't be traced to a source.
- **An earlier run found two verifier bugs:** `[1, 2]` was not read as a citation, and a comma after a number was read as
  part of it. Both flagged correct answers as unsupported. Both are fixed and tested.

## Keyword ranking on a public benchmark

The golden set was written for this project, so keyword ranking was also measured on SciFact (BEIR): 5,183 scientific abstracts
and 693 claims that have a relevant abstract.

| Keyword ranking | Recall@10 | MRR@10 | nDCG@10 |
|---|---|---|---|
| Postgres `ts_rank_cd`, body only (before) | 0.635 | 0.382 | 0.440 |
| Postgres `ts_rank_cd`, title and body | 0.724 | 0.499 | 0.549 |
| **BM25 in Postgres, title and body (now)** | **0.937** | **0.829** | **0.852** |

Does hybrid still help with real embeddings? On a subset (600 abstracts, 100 claims, Qwen3-Embedding-0.6B, k = 6; the vector leg was an exact scan outside the service):

| Mode | Recall@6 | MRR@6 |
|---|---|---|
| Vector | 1.000 | 0.907 |
| BM25 | 0.975 | 0.945 |
| **Hybrid (RRF)** | 0.990 | **0.955** |

Hybrid has the best MRR, but on 100 claims these differences are within noise. Read it as "hybrid is not worse than the better leg",
not as proof of a gain. The query instruction made no clear difference on this subset either.

Latency of the BM25 query was 4.7 ms p50 and 9.5 ms p95. The reasoning is in [ADR 13](adr/0013-bm25-in-plain-sql.md).

## Next steps for the evaluation
- **Grow the set** to 150+ questions, mined from production traces.
- **Add answer relevance** next to faithfulness, and run the judged evaluation nightly rather than
  on every pull request.
- **Track metrics per question type,** so a regression on identifiers is not hidden by an
  improvement on paraphrases.
