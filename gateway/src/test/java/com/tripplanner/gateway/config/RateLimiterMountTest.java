package com.tripplanner.gateway.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.cloud.gateway.filter.ratelimit.RateLimiter;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

/**
 * ISSUE-005：限流过滤器是否真的挂到了路由上
 *
 * <p>修复前 {@link RateLimiterConfig} 的 RedisRateLimiter / KeyResolver 全部无人消费：
 * 路由上没有任何 requestRateLimiter 过滤器，application.yml 里配好的 auth 10/s 从不生效
 * （对 /api/auth/login 连打 1000 次也不会有 429）。</p>
 *
 * <p>本测试用 mock 替换底层 RedisRateLimiter（不依赖真实 Redis），断言「限流器说拒绝 → 网关返回 429」，
 * 以此证明过滤器确实在请求链路上；再断言「限流器抛异常（Redis 不可用）→ 放行」，即 fail-open。</p>
 */
@SpringBootTest
@AutoConfigureWebTestClient
@DisplayName("路由限流过滤器挂载")
class RateLimiterMountTest {

    /** 下游路由指向进程内替身，限流断言不再依赖真实服务是否启动。 */
    @DynamicPropertySource
    static void stubDownstreamUrls(DynamicPropertyRegistry registry) {
        StubDownstreamServers.register(registry);
    }

    @Autowired
    private WebTestClient client;

    @MockBean
    private ReactiveJwtDecoder jwtDecoder;

    @MockBean(name = "authRedisRateLimiter")
    private RedisTokenBucketRateLimiter authRedisRateLimiter;

    @MockBean(name = "apiRedisRateLimiter")
    private RedisTokenBucketRateLimiter apiRedisRateLimiter;

    @MockBean(name = "defaultRedisRateLimiter")
    private RedisTokenBucketRateLimiter defaultRedisRateLimiter;

    private static final String TOKEN = "user-token";

    @BeforeEach
    void stubDefaults() {
        given(jwtDecoder.decode(anyString())).willAnswer(invocation -> {
            String token = invocation.getArgument(0);
            return Mono.just(Jwt.withTokenValue(token)
                    .header("alg", "RS256")
                    .subject("11111111-1111-1111-1111-111111111111")
                    .claim("roles", List.of("USER"))
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(600))
                    .build());
        });
        allowAll();
    }

    private void allowAll() {
        given(authRedisRateLimiter.isAllowed(anyString(), anyString())).willReturn(allowed());
        given(apiRedisRateLimiter.isAllowed(anyString(), anyString())).willReturn(allowed());
        given(defaultRedisRateLimiter.isAllowed(anyString(), anyString())).willReturn(allowed());
    }

    private static Mono<RateLimiter.Response> allowed() {
        return Mono.just(new RateLimiter.Response(true, Map.of()));
    }

    private static Mono<RateLimiter.Response> denied() {
        return Mono.just(new RateLimiter.Response(false, Map.of()));
    }

    private EntityExchangeResult<byte[]> call(String path) {
        return client.get().uri(path)
                .headers(headers -> headers.setBearerAuth(TOKEN))
                .exchange()
                .expectBody().returnResult();
    }

    @Test
    @DisplayName("TC-01 /api/auth/** 限流器拒绝 - 必须 429（修复前连打千次也无 429）")
    void authRoute_denied_shouldReturn429() {
        given(authRedisRateLimiter.isAllowed(anyString(), anyString())).willReturn(denied());

        assertThat(call("/api/auth/login").getStatus().value()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
    }

    @Test
    @DisplayName("TC-02 /api/auth/** 限流器放行 - 不应 429")
    void authRoute_allowed_shouldPass() {
        assertThat(call("/api/auth/login").getStatus().value())
                .isNotEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
    }

    @Test
    @DisplayName("TC-03 /api/trips/** 与 /api/plan/**、/api/agent/** 使用 api 限流器 - 拒绝即 429")
    void apiRoutes_denied_shouldReturn429() {
        given(apiRedisRateLimiter.isAllowed(anyString(), anyString())).willReturn(denied());

        assertThat(call("/api/trips/123").getStatus().value()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
        assertThat(call("/api/plan/456").getStatus().value()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
        assertThat(call("/api/agent/stream").getStatus().value()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
    }

    @Test
    @DisplayName("TC-04 /api/notifications/** 使用默认限流器 - 拒绝即 429")
    void notificationRoute_denied_shouldReturn429() {
        given(defaultRedisRateLimiter.isAllowed(anyString(), anyString())).willReturn(denied());

        assertThat(call("/api/notifications/unread").getStatus().value())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
    }

    @Test
    @DisplayName("TC-05 /ws/** 使用默认限流器 - 拒绝即 429")
    void websocketRoute_denied_shouldReturn429() {
        given(defaultRedisRateLimiter.isAllowed(anyString(), anyString())).willReturn(denied());

        assertThat(call("/ws/notify").getStatus().value()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
    }

    @Test
    @DisplayName("TC-06 限流器不可用（Redis 故障）- fail-open 放行，不得 429")
    void limiterFailure_shouldFailOpen() {
        given(authRedisRateLimiter.isAllowed(anyString(), anyString()))
                .willReturn(Mono.error(new IllegalStateException("Redis 连接失败")));

        EntityExchangeResult<byte[]> result = call("/api/auth/login");

        assertThat(result.getStatus().value()).isNotEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
        assertThat(result.getStatus().value())
                .isNotIn(HttpStatus.UNAUTHORIZED.value(), HttpStatus.FORBIDDEN.value());
    }

    @Test
    @DisplayName("TC-07 限流器按路由区分：auth 路由走 auth 限流器、业务路由走 api 限流器、默认限流器不参与")
    void rateLimiter_shouldBeRouteSpecific() {
        call("/api/auth/login");
        call("/api/trips/123");

        org.mockito.ArgumentCaptor<String> routeId = org.mockito.ArgumentCaptor.forClass(String.class);

        org.mockito.Mockito.verify(authRedisRateLimiter, org.mockito.Mockito.atLeastOnce())
                .isAllowed(routeId.capture(), anyString());
        assertThat(routeId.getAllValues()).contains("auth-service");

        routeId = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(apiRedisRateLimiter, org.mockito.Mockito.atLeastOnce())
                .isAllowed(routeId.capture(), anyString());
        assertThat(routeId.getAllValues()).contains("trip-service");

        org.mockito.Mockito.verify(defaultRedisRateLimiter, org.mockito.Mockito.never())
                .isAllowed(anyString(), anyString());
    }
}
