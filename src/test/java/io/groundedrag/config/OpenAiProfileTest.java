package io.groundedrag.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the openai profile really sends. Spring AI 2 adds only the resource path to the base URL, so
 * the default without /v1 used to give a 404 on every call.
 */
@SpringBootTest
@ActiveProfiles("openai")
class OpenAiProfileTest {

    private static final Map<String, String> REQUESTS = new ConcurrentHashMap<>();
    private static HttpServer server;

    @DynamicPropertySource
    static void stub(DynamicPropertyRegistry properties) throws Exception {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            REQUESTS.put(path, new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = (path.endsWith("/embeddings")
                    ? """
                      {"object":"list","model":"m","data":[{"object":"embedding","index":0,"embedding":[1,0,0,0]}],
                       "usage":{"prompt_tokens":1,"total_tokens":1}}"""
                    : """
                      {"id":"1","object":"chat.completion","created":1,"model":"m","choices":[{"index":0,
                       "finish_reason":"stop","message":{"role":"assistant","content":"hello"}}]}""")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        String url = "http://localhost:" + server.getAddress().getPort() + "/v1";
        properties.add("OPENAI_API_KEY", () -> "test");
        properties.add("OPENAI_BASE_URL", () -> url);
        properties.add("OPENAI_EMBEDDING_BASE_URL", () -> url);
        properties.add("CHAT_MODEL", () -> "chat-x");
        properties.add("EMBEDDING_MODEL", () -> "embed-x");
        properties.add("EMBEDDING_DIMENSIONS", () -> "4");
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    @Autowired
    private ChatModel chat;

    @Autowired
    private EmbeddingModel embeddings;

    @Test
    void chatReachesTheVersionedEndpointWithTheConfiguredModel() {
        assertThat(chat.call("hi")).isEqualTo("hello");
        JsonNode sent = sent("/v1/chat/completions");
        assertThat(sent.path("model").asString()).isEqualTo("chat-x");
        assertThat(sent.path("temperature").asDouble()).isEqualTo(0.1);
    }

    @Test
    void embeddingsReachTheVersionedEndpointWithTheConfiguredModel() {
        assertThat(embeddings.embed("hi")).hasSize(4);
        JsonNode sent = sent("/v1/embeddings");
        assertThat(sent.path("model").asString()).isEqualTo("embed-x");
        assertThat(sent.path("dimensions").asInt()).isEqualTo(4);
    }

    private static JsonNode sent(String path) {
        assertThat(REQUESTS).containsKey(path);
        return JsonMapper.shared().readTree(REQUESTS.get(path));
    }
}
