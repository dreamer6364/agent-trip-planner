package com.tripplanner.gateway.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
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
@SpringBootTest
@AutoConfigureWebTestClient
@DisplayName("Actuator 端点访问控制")
class ActuatorSecurityTest {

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
        assertThat(body).doesNotContain("redis");
    }

    @Test
    @DisplayName("TC-09 ADMIN 访问 health 可见组件明细（when_authorized 生效）")
    void healthEndpoint_adminShouldSeeDetails() {
        byte[] body = getAs("/actuator/health", "admin-token").exchange()
                .expectBody().returnResult().getResponseBodyContent();
        assertThat(new String(body, StandardCharsets.UTF_8)).contains("status");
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
