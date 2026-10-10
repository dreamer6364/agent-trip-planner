package com.tripplanner.auth.service;

import com.tripplanner.common.security.TokenBlacklistKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Access Token 吊销名单测试（ISSUE-026）。
 *
 * <p>重点验证三件事：名单 TTL 是否覆盖到令牌自然过期、已过期的令牌是否白占空间、
 * 以及 Redis 抖动时是否按预期 fail-open（放行）而不是把全站打 401。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TokenBlacklistServiceTest {

    @Mock
    private RedisTemplate<String, String> redis;

    @Mock
    private ValueOperations<String, String> valueOps;

    private TokenBlacklistService service;

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(valueOps);
        service = new TokenBlacklistService(redis);
    }

    private static Jwt jwt(String jti, Instant expiresAt) {
        return Jwt.withTokenValue("t")
                .header("alg", "RS256")
                .claim("sub", "u-1")
                .claim("jti", jti)
                .expiresAt(expiresAt)
                .build();
    }

    @Test
    @DisplayName("吊销：写入 jti 键，TTL = 令牌剩余有效期 + clock skew")
    void revoke_writesKeyWithRemainingTtl() {
        Instant expiresAt = Instant.now().plusSeconds(15 * 60);

        String jti = service.revoke(jwt("jti-1", expiresAt));

        assertThat(jti).isEqualTo("jti-1");
        ArgumentCaptor<Long> ttl = ArgumentCaptor.forClass(Long.class);
        verify(valueOps).set(eq(TokenBlacklistKeys.jtiKey("jti-1")), anyString(), ttl.capture(), eq(TimeUnit.SECONDS));
        assertThat(ttl.getValue())
                .isGreaterThanOrEqualTo(15L * 60)
                .isLessThanOrEqualTo(15L * 60 + TokenBlacklistKeys.CLOCK_SKEW_BUFFER_SECONDS + 5);
    }

    @Test
    @DisplayName("已过期的令牌不再占用名单：JWT 自己的时间戳校验就会拒绝它")
    void revoke_expiredToken_skipsWrite() {
        String jti = service.revoke(jwt("jti-expired", Instant.now().minusSeconds(1)));

        assertThat(jti).isNull();
        verify(valueOps, never()).set(any(), any(), any(Long.class), any());
    }

    @Test
    @DisplayName("没有 jti 的令牌（非本系统签发）跳过吊销")
    void revoke_missingJti_skipsWrite() {
        Jwt noJti = Jwt.withTokenValue("t").header("alg", "RS256").claim("sub", "u-1").build();

        assertThat(service.revoke(noJti)).isNull();
        verify(valueOps, never()).set(any(), any(), any(Long.class), any());
    }

    @Test
    @DisplayName("isRevoked：名单命中返回 true，未命中返回 false")
    void isRevoked_hitAndMiss() {
        when(redis.hasKey(TokenBlacklistKeys.jtiKey("jti-hit"))).thenReturn(true);
        when(redis.hasKey(TokenBlacklistKeys.jtiKey("jti-miss"))).thenReturn(false);

        assertThat(service.isRevoked("jti-hit")).isTrue();
        assertThat(service.isRevoked("jti-miss")).isFalse();
    }

    @Test
    @DisplayName("isRevoked：Redis 抛异常时 fail-open（放行），不把基础设施故障放大成全站 401")
    void isRevoked_redisFailure_failsOpen() {
        when(redis.hasKey(anyString())).thenThrow(new IllegalStateException("Redis down"));

        assertThat(service.isRevoked("jti-1"))
                .as("Redis 抖动时宁可短暂放过，也不能让已登录用户集体掉线")
                .isFalse();
    }

    @Test
    @DisplayName("吊销写失败必须抛错：让登出接口能返回失败，而不是假装成功")
    void revoke_redisFailure_propagates() {
        // ValueOperations#set 返回 void，抛错也要用 doThrow 形式
        doThrow(new IllegalStateException("Redis down"))
                .when(valueOps).set(any(), any(), any(Long.class), any());

        assertThatThrownBy(() -> service.revoke("jti-1", Instant.now().plusSeconds(600)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("TTL 口径与 common-module 契约一致（剩余 + skew，且不低于最小值）")
    void ttl_matchesSharedContract() {
        Instant now = Instant.parse("2026-10-10T00:00:00Z");
        Duration ttl = TokenBlacklistKeys.ttlFor(now.plusSeconds(30), now);

        assertThat(ttl.getSeconds()).isEqualTo(30 + TokenBlacklistKeys.CLOCK_SKEW_BUFFER_SECONDS);
    }

    @Test
    @DisplayName("空白 jti 不查 Redis")
    void isRevoked_blankJti_shortCircuits() {
        assertThat(service.isRevoked("  ")).isFalse();
        verify(redis, never()).hasKey(anyString());
    }

    @Test
    @DisplayName("并发无关的健全性：不同 jti 落到不同键")
    void distinctJti_distinctKeys() {
        service.revoke(jwt("a", Instant.now().plusSeconds(60)));
        service.revoke(jwt("b", Instant.now().plusSeconds(60)));

        verify(valueOps).set(eq("auth:jti:blacklist:a"), anyString(), any(Long.class), eq(TimeUnit.SECONDS));
        verify(valueOps).set(eq("auth:jti:blacklist:b"), anyString(), any(Long.class), eq(TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("jti 为 null 时不查 Redis（未携带 jti 的令牌交给声明校验去拒绝）")
    void isRevoked_nullJti_shortCircuits() {
        assertThat(service.isRevoked(null)).isFalse();
        verify(redis, never()).hasKey(anyString());
    }
}
