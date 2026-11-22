package com.tripplanner.plan.agent;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ZhipuChatModelRetryTest {

    private HttpServer server;
    private final AtomicInteger requests = new AtomicInteger();

    @BeforeEach
    void startServer() throws IOException {
        requests.set(0);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            requests.incrementAndGet();
            byte[] body = "{\"error\":\"boom\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    @DisplayName("maxAttempts=1 时瞬时故障不重试，保证交互链路端到端预算")
    void singleAttempt_shouldNotRetry() {
        ZhipuChatModel model = new ZhipuChatModel(
                "http://127.0.0.1:" + server.getAddress().getPort(),
                "test-key", "glm-4.5-flash", 0.1, 64, Duration.ofSeconds(2), 1);

        assertThrows(RuntimeException.class, () -> model.chat(ChatRequest.builder()
                .messages(List.of(UserMessage.from("hi"))).build()));
        assertEquals(1, requests.get());
    }

    @Test
    @DisplayName("默认构造函数仍保留 2 次尝试")
    void defaultConstructor_shouldRetryTwice() {
        ZhipuChatModel model = new ZhipuChatModel(
                "http://127.0.0.1:" + server.getAddress().getPort(),
                "test-key", "glm-4.5-flash", 0.1, 64, Duration.ofSeconds(2));

        assertThrows(RuntimeException.class, () -> model.chat(ChatRequest.builder()
                .messages(List.of(UserMessage.from("hi"))).build()));
        assertEquals(2, requests.get());
    }
}
