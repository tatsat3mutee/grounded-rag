package io.groundedrag.retrieval;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

class EmbedderTest {

    @Test
    void questionsAndPassagesGetTheirOwnPrefix() {
        List<String> seen = new ArrayList<>();
        HashingEmbeddingModel recording = new HashingEmbeddingModel(8) {
            @Override
            public EmbeddingResponse call(EmbeddingRequest request) {
                seen.addAll(request.getInstructions());
                return super.call(request);
            }
        };
        Embedder embedder = new Embedder(recording, "m", 8, 1, "query: ", "passage: ");
        embedder.embed("how long?");
        embedder.embedAll(List.of("30 days", "14 days"));
        assertThat(seen).containsExactly("query: how long?", "passage: 30 days", "passage: 14 days");
    }
}
