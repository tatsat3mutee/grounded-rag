# 0013: BM25 as an inverted index in plain SQL

## Context
The in-memory store ranked keywords with BM25, but Postgres, the store that runs in production, used
`ts_rank_cd`. The quality gate ran only on the in-memory store, so nobody saw the difference. On
SciFact (5,183 abstracts, 693 answerable queries, a public benchmark):

| Keyword ranking on Postgres | Recall@10 | MRR@10 | nDCG@10 |
|---|---|---|---|
| `ts_rank_cd`, body only (what the service did) | 0.635 | 0.382 | 0.440 |
| `ts_rank_cd`, title and body | 0.724 | 0.499 | 0.549 |
| `ts_rank`, title and body | 0.728 | 0.555 | 0.590 |
| **BM25 in SQL, title and body (this decision)** | **0.937** | **0.829** | **0.852** |

`ts_rank` and `ts_rank_cd` don't know how rare a term is, and rarity is most of what makes keyword
ranking work. There was also a plain bug: query terms were stripped to letters and digits, so
`NW-4291` was searched as `nw4291`, which the index never contained.

## Decision
A table `chunk_terms(space_id, term, chunk_id, tf, chunk_terms)` holds the inverted index of active
chunks, and `corpus_versions` holds each space's chunk and term counts. Keyword search is one SQL
statement computing BM25 (k1 = 1.2, b = 0.75) over them. Postgres' English text-search configuration
does the stemming on both sides. The index covers the chunk's source name and heading as well as its text,
and activation updates it in the same transaction as the version swap.

## Alternatives
- **pg_textsearch.** A real BM25 index with top-k pruning, under the PostgreSQL license, for
  Postgres 17 and 18. The best next step at scale. Not used now because it is not in the `pgvector`
  image, needs `shared_preload_libraries`, and is not offered by every managed Postgres.
- **ParadeDB `pg_search`.** Mature and fast, but AGPL and its own Postgres image.
- **Lucene, OpenSearch or Elasticsearch.** A second system outside the transaction (ADR 2).

## Consequences
- Works on any Postgres that has pgvector, including managed ones.
- Statistics are per space, so one tenant's documents never change another tenant's ranking.
- Faster as well as better at this size (docs/PERFORMANCE.md). The cost is disk: 474,000 index rows
  and 66 MB for the 5,183 SciFact abstracts, and one row per term to write during ingest.
- No top-k pruning: a query still scores every chunk that contains one of its terms. When that
  dominates, replace the method behind `KnowledgeStore.keywordSearch` with pg_textsearch.
- The retrieval quality gate now runs on real Postgres too, so the two stores can't drift apart again.
- Migration V3 builds the index for documents that are already stored. It needs a stop of all instances, not a
  rolling upgrade (docs/CONFIGURATION.md): a staged migration would keep two keyword indexes in step for one release,
  which is not worth it for a service without live deployments.
