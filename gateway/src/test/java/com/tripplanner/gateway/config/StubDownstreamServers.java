package com.tripplanner.gateway.config;

import com.sun.net.httpserver.HttpServer;
import org.springframework.test.context.DynamicPropertyRegistry;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * 测试用下游替身：在随机端口起一个只会返回 200 的极简 HTTP Server。
 *
 * <p>网关键测试（ActuatorSecurityTest / RateLimiterMountTest）原本会真实转发到
 * localhost:8081~8085。若开发机上这些服务正好启动，下游返回的 401/403 会覆盖测试断言，
 * 导致「必须停服才能跑全量测试」的环境耦合。现在把 {@code gateway.downstream.*.url}
 * 指向本替身，请求在进程内闭环，测试结果不再取决于下游是否启动。</p>
 */
public final class StubDownstreamServers {

    private static HttpServer server;
    private static String baseUri;

    private StubDownstreamServers() {
    }

    /** 注册测试路由目标属性；每个测试类的 {@code @DynamicPropertySource} 调用本方法。 */
    public static void register(DynamicPropertyRegistry registry) {
        ensureStarted();
        registry.add("gateway.downstream.trip.url", () -> baseUri + "/trip");
        registry.add("gateway.downstream.auth.url", () -> baseUri + "/auth");
        registry.add("gateway.downstream.plan.url", () -> baseUri + "/plan");
        registry.add("gateway.downstream.notification.url", () -> baseUri + "/notification");
        registry.add("gateway.downstream.ws.url", () -> baseUri + "/ws");
    }

    private static synchronized void ensureStarted() {
        if (server != null) {
            return;
        }
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                byte[] body = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.setExecutor(null);
            server.start();
            baseUri = "http://127.0.0.1:" + server.getAddress().getPort();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
        } catch (IOException e) {
            throw new IllegalStateException("无法启动测试用下游替身", e);
        }
    }
}
