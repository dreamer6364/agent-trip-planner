package com.tripplanner.gateway.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.reactive.server.WebTestClientBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

/**
 * ISSUE-004：网关 Actuator 端点访问控制
 *
 * <p>修复前 {@code /actuator/**} 整体 {@code permitAll()}：任何人都能 GET /actuator/gateway/routes
 * 枚举内部微服务拓扑（localhost:8081~8085），并能 POST /actuator/gateway/routes/{id} 注入
 * 把流量转发到攻击者服务器的路由。修复后仅 {@code /actuator/health} 保持匿名
 * （start-all.ps1 探活依赖），其余全部要求 ROLE_ADMIN，且 gateway 端点本身已禁用。</p>
 */
@SpringBootTest(properties = {
        // ISSUE-058：本类验证的是 actuator 的权限语义（谁能看到什么），可请求一旦跑出 JVM 去碰
        // 真实基础设施，测试结果就取决于本机装没装 Redis、下游起没起 —— 而 WebTestClient 默认
        // 只给 5 秒，全仓负载一高就抛 Timeout on blocking read（连续两次全仓红线都是它）。
        // 这里把所有外溢路径就地截断，让请求全部在进程内闭环。

        // 1) health 端点默认会把 Redis、服务发现、磁盘、SSL 全探一遍；依赖不可达时要等连接
        //    失败才返回（本机实测一次连接尝试 ~0.5s，localhost 还要先试 ::1）。整体关掉默认
        //    指示器，只留下面那个瞬间返回的替身组件 —— 权限语义照样测得到。
        "management.health.defaults.enabled=false",
        //    服务发现的两个合成指示器不吃 management.health.* 开关，得从发现能力本身关掉
        "spring.cloud.discovery.enabled=false",

        // 2) /api/trips 会真的转发到下游，主配置连接超时 10s、响应超时 300s —— 光这一条就能
        //    撞穿 5s。测试里让它快速失败：下游起没起与本用例无关，只要证明没被安全链拦下。
        "spring.cloud.gateway.httpclient.connect-timeout=500",
        "spring.cloud.gateway.httpclient.response-timeout=1s",
})
@AutoConfigureWebTestClient
@DisplayName("Actuator 端点访问控制")
class ActuatorSecurityTest {

    /** 下游路由指向进程内替身，避免测试结果受本机 8081~8085 是否启动影响。 */
    @DynamicPropertySource
    static void stubDownstreamUrls(DynamicPropertyRegistry registry) {
        StubDownstreamServers.register(registry);
    }

    /** 替身 health 组件在注册表与 JSON 里出现的名字：断言与守卫测试共用这一份，避免两边各写一遍 */
    public static final String HEALTH_PROBE_NAME = "healthIsolationProbe";

    /** 单次请求允许的最长时间：显式放宽到远超 WebTestClient 默认的 5 秒 */
    public static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(30);

    @Autowired
    private WebTestClient client;

    /** 用 mock 替换真实 decoder，测试只关心权限判断，不关心签名算法 */
    @MockBean
    private ReactiveJwtDecoder jwtDecoder;

    @BeforeEach
    void stubDecoder() {
        given(jwtDecoder.decode(anyString())).willAnswer(invocation -> {
            String token = invocation.getArgument(0);
            List<String> roles = token.startsWith("admin") ? List.of("ADMIN") : List.of("USER");
            String subject = token.startsWith("admin") ? "admin-user" : "normal-user";
            return Mono.just(Jwt.withTokenValue(token)
                    .header("alg", "RS256")
                    .subject(subject)
                    .claim("roles", roles)
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(600))
                    .build());
        });
    }

    /**
     * ISSUE-058：把"探测真实下游"这条依赖从测试里摘掉。
     *
     * <p>关掉默认指示器后 {@code /actuator/health} 只剩一个组件，{@code when_authorized}
     * 的区分度还在 —— 差的是"看不看得到明细"，而不是"明细里有没有 Redis"。</p>
     */
    @TestConfiguration
    static class DeterministicHealthConfiguration {

        /** 不碰任何外部依赖、瞬间返回的替身组件（替掉 Redis / 服务发现等真实探测） */
        @Bean
        HealthIndicator healthIsolationProbe() {
            return () -> Health.up().withDetail("testDouble", true).build();
        }

        /**
         * 显式放宽响应超时。{@code @AutoConfigureWebTestClient(timeout = ...)} 在 Boot 3.5
         * 里没人消费（{@code SpringBootWebTestClientBuilderCustomizer#setTimeout} 没有调用方），
         * 只能自己把 Builder 改出来；业务接口那条用例要真实转发到未启动的下游，实测 4s 量级。
         */
        @Bean
        WebTestClientBuilderCustomizer generousResponseTimeout() {
            return builder -> builder.responseTimeout(RESPONSE_TIMEOUT);
        }
    }

    private WebTestClient.RequestHeadersSpec<?> get(String path) {
        return client.get().uri(path);
    }

    private WebTestClient.RequestHeadersSpec<?> getAs(String path, String token) {
        return client.get().uri(path).headers(headers -> headers.setBearerAuth(token));
    }

    @Test
    @DisplayName("TC-01 匿名访问 /actuator/gateway/routes - 必须 401（修复前为 200 且返回全部拓扑）")
    void anonymousGatewayRoutes_shouldBeUnauthorized() {
        get("/actuator/gateway/routes").exchange().expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("TC-02 普通 USER 访问 /actuator/gateway/routes - 必须 403")
    void userRoleGatewayRoutes_shouldBeForbidden() {
        getAs("/actuator/gateway/routes", "user-token").exchange().expectStatus().isForbidden();
    }

    @Test
    @DisplayName("TC-03 ADMIN 访问 /actuator/gateway/routes - 端点已禁用应为 404（不是 200）")
    void adminRoleGatewayRoutes_shouldBeNotFound() {
        getAs("/actuator/gateway/routes", "admin-token").exchange().expectStatus().isNotFound();
    }

    @Test
    @DisplayName("TC-04 匿名 / USER 注入路由 POST /actuator/gateway/routes/{id} - 必须被拒")
    void routeInjection_shouldBeRejected() {
        client.post().uri("/actuator/gateway/routes/evil-route")
                .bodyValue("{\"uri\":\"http://attacker.example.com\",\"predicates\":[]}")
                .exchange().expectStatus().isUnauthorized();

        client.post().uri("/actuator/gateway/routes/evil-route")
                .headers(headers -> headers.setBearerAuth("user-token"))
                .bodyValue("{\"uri\":\"http://attacker.example.com\",\"predicates\":[]}")
                .exchange().expectStatus().isForbidden();
    }

    @Test
    @DisplayName("TC-05 /actuator/gateway/refresh - 匿名 401、USER 403")
    void gatewayRefresh_shouldRequireAdmin() {
        client.post().uri("/actuator/gateway/refresh").exchange().expectStatus().isUnauthorized();
        client.post().uri("/actuator/gateway/refresh")
                .headers(headers -> headers.setBearerAuth("user-token"))
                .exchange().expectStatus().isForbidden();
    }

    @Test
    @DisplayName("TC-06 /actuator/info - 匿名 401，ADMIN 可访问（证明 roles 声明已映射为 ROLE_*）")
    void infoEndpoint_shouldRequireAdmin() {
        get("/actuator/info").exchange().expectStatus().isUnauthorized();
        getAs("/actuator/info", "admin-token").exchange().expectStatus().isOk();
    }

    @Test
    @DisplayName("TC-07 /actuator/metrics - USER 403，ADMIN 200（默认转换器只认 scope，不配会全 403）")
    void metricsEndpoint_shouldRequireAdmin() {
        getAs("/actuator/metrics", "user-token").exchange().expectStatus().isForbidden();
        getAs("/actuator/metrics", "admin-token").exchange().expectStatus().isOk();
    }

    @Test
    @DisplayName("TC-08 /actuator/health 保持匿名放行，但组件明细（show-details=when_authorized）不得泄露")
    void healthEndpoint_shouldStayAnonymousWithoutDetails() {
        EntityExchangeResult<byte[]> result = get("/actuator/health").exchange().expectBody().returnResult();

        int status = result.getStatus().value();
        assertThat(status).isNotIn(HttpStatus.UNAUTHORIZED.value(), HttpStatus.FORBIDDEN.value());

        String body = new String(result.getResponseBodyContent(), StandardCharsets.UTF_8);
        assertThat(body).doesNotContain("components");
        // 组件本身消失了还不够 —— 得证明"有组件"这件事在匿名响应里被抹掉了
        assertThat(body).doesNotContain(HEALTH_PROBE_NAME);
    }

    @Test
    @DisplayName("TC-09 ADMIN 访问 health 可见组件明细（when_authorized 生效）")
    void healthEndpoint_adminShouldSeeDetails() {
        byte[] body = getAs("/actuator/health", "admin-token").exchange()
                .expectBody().returnResult().getResponseBodyContent();
        String json = new String(body, StandardCharsets.UTF_8);

        assertThat(json).contains("components");
        assertThat(json).contains(HEALTH_PROBE_NAME);
    }

    @Test
    @DisplayName("TC-10 业务接口不受影响：匿名 /api/** 仍 401，带令牌即被放行（下游未启动属路由层问题）")
    void businessEndpoints_shouldBeUnchanged() {
        get("/api/trips").exchange().expectStatus().isUnauthorized();

        EntityExchangeResult<byte[]> result = getAs("/api/trips", "user-token").exchange()
                .expectBody().returnResult();
        assertThat(result.getStatus().value())
                .isNotIn(HttpStatus.UNAUTHORIZED.value(), HttpStatus.FORBIDDEN.value());
    }
}
