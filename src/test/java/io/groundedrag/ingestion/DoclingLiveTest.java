package io.groundedrag.ingestion;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Set;

import io.groundedrag.Fixtures;
import io.groundedrag.domain.DocumentStatus;
import io.groundedrag.domain.SpaceId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * The same documents through a real Docling Serve, from bytes to a cited answer:
 * {@code docker compose --profile docling up -d docling && DOCLING_URL=http://localhost:5001 ./mvnw test -Dtest=DoclingLiveTest}.
 * CI runs it in its own job, because the image is large.
 */
@EnabledIfEnvironmentVariable(named = "DOCLING_URL", matches = "http.*")
class DoclingLiveTest {

    private final Fixtures f = new Fixtures();
    private final IngestionService ingestion = new IngestionService(f.store,
            new DocumentParser(Set.of("pdf", "docx"), new DoclingConverter(System.getenv("DOCLING_URL"), Duration.ofMinutes(5), true)),
            new PiiRedactor(true), new ParentChildChunker(Fixtures.TOKENS, 700, 180, 40), f.embedder, Runnable::run, f.meters);

    private String ask(String file, String question) throws Exception {
        byte[] bytes;
        try (var in = DoclingLiveTest.class.getResourceAsStream("/docling/" + file)) {
            bytes = in.readAllBytes();
        }
        SpaceId space = SpaceId.of("live");
        var doc = ingestion.submit(space, file, null, bytes).document();
        assertThat(f.store.findDocument(space, doc.id()).orElseThrow())
                .satisfies(d -> assertThat(d.status()).as(d.error()).isEqualTo(DocumentStatus.ACTIVE));
        var answer = f.rag().ask(new io.groundedrag.chat.RagService.Question("t", Set.of(space), question, null));
        assertThat(answer.verification().grounded()).isTrue();
        return answer.answer() + " p." + answer.sources().get(0).page();
    }

    @Test
    void answersFromATableInAPdf() throws Exception {
        assertThat(ask("travel.pdf", "What is the hotel limit in Berlin for the Gold tier?")).contains("240").contains("p.2");
    }

    @Test
    void answersFromAScan() throws Exception {
        assertThat(ask("scanned.pdf", "How long does the standard warranty last?")).contains("27 months").contains("p.1");
    }

    @Test
    void answersFromAWordTable() throws Exception {
        assertThat(ask("onboarding.docx", "Who is the mentor for an Analyst?")).contains("Omar");
    }
}
