package io.groundedrag.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import io.groundedrag.ingestion.PiiRedactor;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** A database that already holds documents is upgraded without uploading them again. */
@Testcontainers(disabledWithoutDocker = true)
class PostgresUpgradeTest {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres"));

    @Test
    void existingChunksAreIndexedWithRedactedHeadings() {
        var dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var jdbc = new JdbcTemplate(dataSource);
        FluentConfiguration flyway = Flyway.configure().dataSource(dataSource)
                .placeholders(Map.of("embedding_dimensions", "3"))
                .javaMigrations(new V2_1__Redact_chunk_metadata(new PiiRedactor(true)::redact));

        flyway.target("2").load().migrate();
        jdbc.update("""
                INSERT INTO documents (id, space_id, source_name, content_hash, version, status, created_at, updated_at)
                VALUES ('00000000-0000-0000-0000-000000000001', 's', 'contacts.md', repeat('0', 64), 1, 'ACTIVE', now(), now())""");
        jdbc.update("""
                INSERT INTO chunks (id, document_id, space_id, ordinal, content, source_name, section, active, embedding)
                VALUES ('00000000-0000-0000-0000-000000000002', '00000000-0000-0000-0000-000000000001', 's', 0,
                        'Error NW-4291 means wait.', 'jane.doe@example.com.md', 'Ask jane.doe@example.com', TRUE, '[1,0,0]')""");
        flyway.target("latest").load().migrate();

        assertThat(jdbc.queryForObject("SELECT section FROM chunks", String.class)).isEqualTo("Ask [REDACTED_EMAIL]");
        assertThat(jdbc.queryForObject("SELECT source_name FROM chunks", String.class)).doesNotContain("jane");
        assertThat(jdbc.queryForList("SELECT term FROM chunk_terms", String.class))
                .contains("4291", "ask").noneMatch(t -> t.contains("jane") || t.contains("example"));
        assertThat(jdbc.queryForMap("SELECT chunk_count, term_count FROM corpus_versions WHERE space_id = 's'"))
                .containsEntry("chunk_count", 1L)
                .containsEntry("term_count", jdbc.queryForObject("SELECT sum(tf) FROM chunk_terms", Long.class));
    }
}
