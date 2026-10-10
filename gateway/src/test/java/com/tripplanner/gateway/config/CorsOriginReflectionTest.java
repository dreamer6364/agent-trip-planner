package com.tripplanner.gateway.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ISSUE-027：网关端到端不再反射任意 Origin。
 *
 * <p>走完整 Spring 上下文（含 Security 链）：修复前预检一律 200 且
 * {@code Access-Control-Allow-Origin} 原样回写请求里的 Origin，还带着
 * {@code Allow-Credentials: true} 和 {@code Allow-Headers: *} ——
 * 任意站点都能带着受害者凭证读取本域响应。</p>
 */
@SpringBootTest
@AutoConfigureWebTestClient
@TestPropertySource(properties = {
        "gateway.cors.allowed-origins=http://localhost:3000,https://app.trip-planner.local"
})
@DisplayName("网关 CORS 不再反射任意 Origin")
class CorsOriginReflectionTest {

    @Autowired
    private WebTestClient client;

    @MockBean
    private ReactiveJwtDecoder jwtDecoder;

    private static final String ALLOWED = "http://localhost:3000";
    private static final String EVIL = "http://evil.com";

    @Test
    @DisplayName("修复后：evil.com 的预检 403，且拿不到任何 CORS 头")
    void preflightFromEvilOriginIsForbidden() {
        EntityExchangeResult<byte[]> result = client.options()
                .uri("http://localhost:8086/api/trips")
                .header(HttpHeaders.ORIGIN, EVIL)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                .exchange()
                .expectBody().returnResult();

        assertThat(result.getStatus().value()).isEqualTo(HttpStatus.FORBIDDEN.value());
        assertThat(result.getResponseHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isNull();
        assertThat(result.getResponseHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)).isNull();
    }

    @Test
    @DisplayName("修复后：白名单来源的预检 200，回写的是白名单里的精确值")
    void preflightFromAllowedOriginIsOk() {
        EntityExchangeResult<byte[]> result = client.options()
                .uri("http://localhost:8086/api/trips")
                .header(HttpHeaders.ORIGIN, ALLOWED)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "authorization,content-type")
                .exchange()
                .expectBody().returnResult();

        assertThat(result.getStatus().value()).isEqualTo(HttpStatus.OK.value());
        assertThat(result.getResponseHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isEqualTo(ALLOWED);
        assertThat(result.getResponseHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)).isEqualTo("true");
        assertThat(String.join(",", result.getResponseHeaders().get(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS)))
                .contains("authorization").contains("content-type").doesNotContain("*");
    }

    @Test
    @DisplayName("修复后：受保护端点（/actuator 需 ROLE_ADMIN）的预检不再无条件放行")
    void preflightOnProtectedEndpointFollowsWhitelist() {
        EntityExchangeResult<byte[]> evil = client.options()
                .uri("http://localhost:8086/actuator/metrics")
                .header(HttpHeaders.ORIGIN, EVIL)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                .exchange()
                .expectBody().returnResult();

        assertThat(evil.getStatus().value()).isEqualTo(HttpStatus.FORBIDDEN.value());
        assertThat(evil.getResponseHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isNull();
    }

    @Test
    @DisplayName("修复后：evil.com 的普通请求（匿名路径）403，不再是 200 + 反射 Origin")
    void actualRequestFromEvilOriginIsForbidden() {
        EntityExchangeResult<byte[]> result = client.get()
                .uri("http://localhost:8086/index.html")
                .header(HttpHeaders.ORIGIN, EVIL)
                .exchange()
                .expectBody().returnResult();

        assertThat(result.getStatus().value()).isEqualTo(HttpStatus.FORBIDDEN.value());
        assertThat(result.getResponseHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isNull();
    }

    @Test
    @DisplayName("修复后：白名单来源的普通请求正常放行并回写白名单值")
    void actualRequestFromAllowedOriginIsEchoed() {
        EntityExchangeResult<byte[]> result = client.get()
                .uri("http://localhost:8086/index.html")
                .header(HttpHeaders.ORIGIN, ALLOWED)
                .exchange()
                .expectBody().returnResult();

        assertThat(result.getResponseHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isEqualTo(ALLOWED);
    }

    @Test
    @DisplayName("修复后：不带 Origin 的请求没有 ACAO（修复前会回写字符串 null）")
    void sameSiteRequestHasNoAllowOriginHeader() {
        EntityExchangeResult<byte[]> result = client.get()
                .uri("http://localhost:8086/index.html")
                .exchange()
                .expectBody().returnResult();

        assertThat(result.getResponseHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isNull();
    }

    @Test
    @DisplayName("修复后：白名单命中不限来源写法（https 与 http 区分Scheme）")
    void schemeAndHostMustMatchExactly() {
        EntityExchangeResult<byte[]> result = client.get()
                .uri("http://localhost:8086/index.html")
                .header(HttpHeaders.ORIGIN, "https://localhost:3000")
                .exchange()
                .expectBody().returnResult();

        // 白名单里只有 http://localhost:3000，https 版本不算命中
        assertThat(result.getResponseHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isNull();
    }
}
