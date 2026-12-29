package io.groundedrag.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** The profile files bind to what the code expects; nothing else starts the model-backed profiles in the build. */
class ProfileConfigurationTest {

    @EnableConfigurationProperties(RagProperties.class)
    static class Config {
    }

    private static RagProperties load(String... settings) {
        RagProperties[] out = new RagProperties[1];
        new ApplicationContextRunner().withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(Config.class).withPropertyValues(settings)
                .run(c -> out[0] = c.getBean(RagProperties.class));
        return out[0];
    }

    @Test
    void ollamaUsesQwenEmbeddingsWithTheirQueryInstruction() {
        RagProperties.Embedding e = load("spring.profiles.active=ollama").embedding();
        assertThat(e.modelName()).isEqualTo("ollama/qwen3-embedding:0.6b");
        assertThat(e.dimensions()).isEqualTo(1024);
        assertThat(e.queryPrefix()).startsWith("Instruct: ").endsWith("\nQuery: ");
        assertThat(e.documentPrefix()).isEmpty();
    }

    @Test
    void doclingAddsTheFormatsOnlyItCanRead() {
        RagProperties p = load("spring.profiles.active=docling");
        assertThat(p.parsing().provider()).isEqualTo("docling");
        assertThat(p.ingestion().allowedExtensions()).contains("pdf", "md", "xlsx", "png");
        assertThat(load().ingestion().allowedExtensions()).doesNotContain("xlsx", "png");
    }

    @Test
    void openAiEmbeddingsNeedNoPrefix() {
        RagProperties.Embedding e = load("spring.profiles.active=openai", "OPENAI_API_KEY=x").embedding();
        assertThat(e.queryPrefix()).isEmpty();
        assertThat(e.dimensions()).isEqualTo(1536);
        assertThat(load("spring.profiles.active=openai", "OPENAI_API_KEY=x", "EMBEDDING_DOCUMENT_PREFIX=passage: ")
                .embedding().documentPrefix()).startsWith("passage:");
    }

    @Test
    void openAiBaseUrlsCarryTheApiVersion() {
        new ApplicationContextRunner().withInitializer(new ConfigDataApplicationContextInitializer())
                .withPropertyValues("spring.profiles.active=openai", "OPENAI_API_KEY=x")
                .run(c -> {
                    assertThat(c.getEnvironment().getProperty("spring.ai.openai.base-url")).endsWith("/v1");
                    assertThat(c.getEnvironment().getProperty("spring.ai.openai.embedding.base-url")).endsWith("/v1");
                });
    }
}
