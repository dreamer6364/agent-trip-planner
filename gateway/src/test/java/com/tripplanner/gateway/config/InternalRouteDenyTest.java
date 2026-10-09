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
 * ISSUE-010：网关不得把 {@code /api/internal/**} 转发给下游
 *
 * <p>{@code /api/internal/**} 是服务间专用接口（planning-worker 直连 trip-service 调用），
 * 此前与 {@code /api/trips/**} 放在同一条路由上对外暴露 —— 任何带合法 JWT 的用户
 * 都能从公网打进来。修复后由 {@code internal-deny} 路由显式返回 404。</p>
 */
@SpringBootTest
@AutoConfigureWebTestClient
@DisplayName("内部接口路由拒绝")
class InternalRouteDenyTest {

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
        given(authRedisRateLimiter.isAllowed(anyString(), anyString())).willReturn(allowed());
        given(apiRedisRateLimiter.isAllowed(anyString(), anyString())).willReturn(allowed());
        given(defaultRedisRateLimiter.isAllowed(anyString(), anyString())).willReturn(allowed());
    }

    private static Mono<RateLimiter.Response> allowed() {
        return Mono.just(new RateLimiter.Response(true, Map.of()));
    }

    private EntityExchangeResult<byte[]> call(String path) {
        return client.get().uri(path)
                .headers(headers -> headers.setBearerAuth(TOKEN))
                .exchange()
                .expectBody().returnResult();
    }

    @Test
    @DisplayName("TC-01 带合法 JWT 访问 /api/internal/trips/{id}：404（修复前会被转发到 trip-service）")
    void internalTripGet_shouldBeNotFound() {
        assertThat(call("/api/internal/trips/ANY").getStatus().value())
                .isEqualTo(HttpStatus.NOT_FOUND.value());
    }

    @Test
    @DisplayName("TC-02 内部版本接口同样 404")
    void internalVersionPath_shouldBeNotFound() {
        assertThat(call("/api/internal/trips/ANY/versions/latest").getStatus().value())
                .isEqualTo(HttpStatus.NOT_FOUND.value());
    }

    @Test
    @DisplayName("TC-03 同路由的普通业务接口不受影响（/api/trips/** 仍然可达）")
    void normalTripRoute_shouldStillWork() {
        assertThat(call("/api/trips/ANY").getStatus().value())
                .isNotEqualTo(HttpStatus.NOT_FOUND.value());
    }
}
