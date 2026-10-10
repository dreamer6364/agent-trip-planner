package com.tripplanner.gateway.config;

import com.tripplanner.common.security.TokenBlacklistKeys;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import reactor.core.publisher.Mono;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 网关侧吊销名单校验测试（ISSUE-026）。
 *
 * <p>gateway 是<b>所有 API 流量</b>的入口：auth-service 把令牌记进名单之后，
 * 只有网关也查同一份名单，"登出"才真的对所有接口生效。这里验证的正是这一层。</p>
 */
class RevocationAwareReactiveJwtDecoderTest {

    private static Jwt jwt(String jti) {
        var builder = Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .claim("sub", "u-1")
                .expiresAt(Instant.now().plusSeconds(600));
        if (jti != null) {
            builder.claim("jti", jti);
        }
        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private static ReactiveRedisTemplate<String, String> redisReturning(Boolean value) {
        ReactiveRedisTemplate<String, String> redis = mock(ReactiveRedisTemplate.class);
        when(redis.hasKey(anyString())).thenReturn(Mono.just(value));
        return redis;
    }

    @Test
    @DisplayName("名单未命中：正常放行（不能把正常流量挡在门外）")
    void decode_notRevoked_passesThrough() {
        Jwt expected = jwt("jti-1");
        ReactiveJwtDecoder delegate = token -> Mono.just(expected);

        Jwt decoded = new RevocationAwareReactiveJwtDecoder(delegate, redisReturning(false)).decode("t").block();

        assertNotNull(decoded);
        assertEquals("u-1", decoded.getSubject());
    }

    @Test
    @DisplayName("ISSUE-026 核心：名单命中的令牌必须被拒绝，哪怕签名与有效期都没问题")
    void decode_revoked_isRejected() {
        ReactiveJwtDecoder delegate = token -> Mono.just(jwt("jti-revoked"));

        ReactiveJwtDecoder decoder = new RevocationAwareReactiveJwtDecoder(delegate, redisReturning(true));

        assertThrows(JwtException.class, () -> decoder.decode("t").block(),
                "登出后的令牌在网关必须被拒 —— 否则 HTTP 接口侧完全没有失效机制");
    }

    @Test
    @DisplayName("Redis 抖动时 fail-open 放行：不能把基础设施故障放大成全站 401")
    @SuppressWarnings("unchecked")
    void decode_redisFailure_failsOpen() {
        ReactiveRedisTemplate<String, String> redis = mock(ReactiveRedisTemplate.class);
        when(redis.hasKey(anyString())).thenReturn(Mono.error(new IllegalStateException("Redis down")));
        ReactiveJwtDecoder delegate = token -> Mono.just(jwt("jti-1"));

        Jwt decoded = new RevocationAwareReactiveJwtDecoder(delegate, redis).decode("t").block();

        assertNotNull(decoded, "Redis 不可用时按未吊销放行，宁可短暂回到修复前的状态");
    }

    @Test
    @DisplayName("没有 jti 的令牌不做吊销判断（交给声明校验去拒绝），也不浪费一次 Redis 查询")
    @SuppressWarnings("unchecked")
    void decode_noJti_skipsBlacklistLookup() {
        ReactiveRedisTemplate<String, String> redis = mock(ReactiveRedisTemplate.class);
        ReactiveJwtDecoder delegate = token -> Mono.just(jwt(null));

        Jwt decoded = new RevocationAwareReactiveJwtDecoder(delegate, redis).decode("t").block();

        assertNotNull(decoded);
        verify(redis, never()).hasKey(anyString());
    }

    @Test
    @DisplayName("验签失败的令牌：错误原样传播，不再多查一次名单")
    @SuppressWarnings("unchecked")
    void delegateValidationError_isPropagated() {
        ReactiveRedisTemplate<String, String> redis = mock(ReactiveRedisTemplate.class);
        ReactiveJwtDecoder delegate = token -> Mono.error(new JwtException("bad signature"));

        ReactiveJwtDecoder decoder = new RevocationAwareReactiveJwtDecoder(delegate, redis);

        assertThrows(JwtException.class, () -> decoder.decode("t").block());
        verify(redis, never()).hasKey(anyString());
    }

    @Test
    @DisplayName("查询的是与 auth-service 同一份契约的键")
    void blacklistKey_followsSharedContract() {
        ReactiveJwtDecoder delegate = token -> Mono.just(jwt("jti-x"));
        ReactiveRedisTemplate<String, String> redis = redisReturning(true);

        assertThrows(JwtException.class,
                () -> new RevocationAwareReactiveJwtDecoder(delegate, redis).decode("t").block());

        verify(redis).hasKey(TokenBlacklistKeys.jtiKey("jti-x"));
    }
}
