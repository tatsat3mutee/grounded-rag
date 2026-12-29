-- Keyword search with real BM25, in plain SQL, so it runs on any Postgres that has pgvector.
--
-- ts_rank_cd knows nothing about how rare a term is, and rarity is most of what makes keyword
-- ranking work (docs/EVALUATION.md has the comparison). This replaces the tsvector column and its
-- GIN index with an inverted index: one row per (space, term, chunk) of an ACTIVE document.
-- Stop all old instances before upgrading: they search the tsv column dropped here, and do not fill
-- the new index. Headings of stored documents are redacted by migration 2.1 before they are indexed.
-- Statistics are per space, so one tenant's documents never influence another tenant's ranking.

-- One definition of "a term" for documents and queries. Hyphens and slashes become spaces because
-- the parser otherwise reads NW-4291 as the word "nw" and the negative number -4291.
CREATE FUNCTION search_vector(input TEXT) RETURNS TSVECTOR
    LANGUAGE sql IMMUTABLE PARALLEL SAFE
    RETURN to_tsvector('english'::regconfig, translate(input, '-/', '  '));

-- The searchable text of a chunk: file name in words, section heading, content.
CREATE FUNCTION chunk_search_vector(source_name TEXT, section TEXT, content TEXT) RETURNS TSVECTOR
    LANGUAGE sql IMMUTABLE PARALLEL SAFE
    RETURN search_vector(translate(regexp_replace(source_name, '\.[^.]*$', ''), '._', '  ')
        || E'\n' || coalesce(section, '') || E'\n' || content);

CREATE TABLE chunk_terms (
    space_id    VARCHAR(63) NOT NULL,
    term        TEXT        NOT NULL,
    chunk_id    UUID        NOT NULL REFERENCES chunks (id) ON DELETE CASCADE,
    -- Occurrences of the term in the chunk, and the chunk's length in terms.
    tf          INT         NOT NULL,
    chunk_terms INT         NOT NULL,
    PRIMARY KEY (space_id, term, chunk_id) INCLUDE (tf, chunk_terms)
);
CREATE INDEX chunk_terms_chunk ON chunk_terms (chunk_id);

-- Corpus statistics, maintained in the same transaction as every activation and deletion.
ALTER TABLE corpus_versions
    ADD COLUMN chunk_count BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN term_count  BIGINT NOT NULL DEFAULT 0;

-- Fills the index for one document and returns nothing; called when the document is activated.
CREATE FUNCTION index_chunk_terms(doc UUID) RETURNS VOID
    LANGUAGE sql
AS
$$
INSERT INTO chunk_terms (space_id, term, chunk_id, tf, chunk_terms)
SELECT t.space_id, t.lexeme, t.id, t.tf, sum(t.tf) OVER (PARTITION BY t.id)
FROM (SELECT c.space_id, c.id, u.lexeme, cardinality(u.positions) AS tf
      FROM chunks c, unnest(chunk_search_vector(c.source_name, c.section, c.content)) AS u
      WHERE c.document_id = doc) t
$$;

-- Backfill documents indexed before this migration.
SELECT index_chunk_terms(id) FROM documents WHERE status = 'ACTIVE';

INSERT INTO corpus_versions (space_id, version, chunk_count, term_count)
SELECT c.space_id, 0, count(*), coalesce(sum(l.len), 0)
FROM chunks c
LEFT JOIN (SELECT chunk_id, max(chunk_terms) AS len FROM chunk_terms GROUP BY chunk_id) l ON l.chunk_id = c.id
WHERE c.active
GROUP BY c.space_id
ON CONFLICT (space_id) DO UPDATE SET chunk_count = excluded.chunk_count, term_count = excluded.term_count;

ALTER TABLE chunks DROP COLUMN tsv;
