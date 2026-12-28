package io.groundedrag.store;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Same contract against real Postgres + pgvector, booting the application with the postgres
 * profile so the Flyway migration (tables, HNSW and BM25 indexes) is exercised too.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest
@ActiveProfiles("postgres")
class PostgresKnowledgeStoreTest extends KnowledgeStoreContract {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres"));

    @Autowired
    KnowledgeStore store;

    @Autowired
    io.groundedrag.observability.TraceStore traces;

    @Override
    protected KnowledgeStore store() {
        return store;
    }

    @Autowired
    org.springframework.ai.chat.memory.ChatMemoryRepository chatMemoryRepository;

    /** Conversation memory on Spring AI's JdbcChatMemoryRepository over the Flyway-created table. */
    @org.junit.jupiter.api.Nested
    class ChatMemory extends io.groundedrag.chat.ConversationMemoryContract {
        @Override
        protected org.springframework.ai.chat.memory.ChatMemoryRepository repository() {
            return chatMemoryRepository;
        }

        @org.junit.jupiter.api.Test
        void isTheJdbcRepository() {
            org.assertj.core.api.Assertions.assertThat(chatMemoryRepository)
                    .isInstanceOf(org.springframework.ai.chat.memory.repository.jdbc.JdbcChatMemoryRepository.class);
        }
    }

    /** The trace contract against JSONB storage, sharing this container and context. */
    @org.junit.jupiter.api.Nested
    class Traces extends io.groundedrag.observability.TraceStoreContract {
        @Override
        protected io.groundedrag.observability.TraceStore store() {
            return traces;
        }
    }

    /**
     * The golden set on the production store. The in-memory store has its own BM25, so a gate that
     * only runs there says nothing about Postgres: it stayed green while ts_rank_cd scored less
     * than half of BM25 on a public benchmark (docs/EVALUATION.md).
     */
    @org.junit.jupiter.api.Nested
    class RetrievalQuality {

        @org.junit.jupiter.api.Test
        void meetsTheSameBaselineAsTheInMemoryStore() {
            var f = new io.groundedrag.Fixtures(store, Runnable::run);
            var evaluator = new io.groundedrag.eval.Evaluator(store, f.ingestion, f.embedder, f.retriever);
            evaluator.ingestCorpus(java.nio.file.Path.of("eval/corpus"));
            var cases = io.groundedrag.eval.Evaluator.loadGoldenSet(java.nio.file.Path.of("eval/golden-set.json"));

            var keyword = evaluator.retrieval(cases, io.groundedrag.retrieval.RetrievalMode.KEYWORD, 6);
            var hybrid = evaluator.retrieval(cases, io.groundedrag.retrieval.RetrievalMode.HYBRID, 6);

            org.assertj.core.api.Assertions.assertThat(keyword.recallAtK()).as("keyword recall@6").isGreaterThanOrEqualTo(0.97);
            org.assertj.core.api.Assertions.assertThat(keyword.mrr()).as("keyword MRR").isGreaterThanOrEqualTo(0.95);
            org.assertj.core.api.Assertions.assertThat(hybrid.recallAtK()).as("hybrid recall@6").isGreaterThanOrEqualTo(0.97);
            org.assertj.core.api.Assertions.assertThat(hybrid.mrr()).as("hybrid MRR").isGreaterThanOrEqualTo(0.85);
        }
    }
}
