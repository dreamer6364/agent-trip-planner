package com.tripplanner.notification.config;

import com.tripplanner.common.security.TokenBlacklistKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WebSocket 侧令牌失效判定（ISSUE-026 名单 + ISSUE-028 代次）。
 *
 * <p>WS 是另一条通道：HTTP 侧把攻击者挡住之后，如果握手这里不查同一份状态，
 * 推送仍会继续把数据送出去。</p>
 */
class TokenRevocationCheckerTest {

    @SuppressWarnings("unchecked")
    private final RedisTemplate<String, String> redis = mock(RedisTemplate.class);

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);

    private TokenRevocationChecker checker;

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(valueOps);
        checker = new TokenRevocationChecker(redis);
    }

    private static Jwt jwt(String jti, Long version) {
        var builder = Jwt.withTokenValue("t")
                .header("alg", "RS256")
                .claim("sub", "u-1")
                .expiresAt(Instant.now().plusSeconds(600));
        if (jti != null) {
            builder.claim("jti", jti);
        }
        if (version != null) {
            builder.claim(TokenBlacklistKeys.TOKEN_VERSION_CLAIM, version);
        }
        return builder.build();
    }

    @Test
    @DisplayName("ISSUE-026：jti 在名单中即视为吊销")
    void isRevoked_hit() {
        when(redis.hasKey(TokenBlacklistKeys.jtiKey("jti-1"))).thenReturn(true);

        assertThat(checker.isRevoked(jwt("jti-1", null))).isTrue();
    }

    @Test
    @DisplayName("ISSUE-028 核心：改密之后其它设备上那张令牌在 WS 握手处也要被判失效")
    void isStaleGeneration_afterPasswordChange() {
        when(valueOps.get(TokenBlacklistKeys.userTokenVersionKey("u-1"))).thenReturn("1");

        assertThat(checker.isStaleGeneration(jwt("jti-old", 0L))).isTrue();
        verify(valueOps).get(TokenBlacklistKeys.userTokenVersionKey("u-1"));
    }

    @Test
    @DisplayName("代次一致：放行（不能把正常连接一起掐了）")
    void isStaleGeneration_currentVersion() {
        when(valueOps.get(anyString())).thenReturn("2");

        assertThat(checker.isStaleGeneration(jwt("jti-new", 2L))).isFalse();
    }

    @Test
    @DisplayName("升级前签发的令牌（无代次声明）：用户没改过密码就不该被误杀")
    void isStaleGeneration_legacyTokenWithoutBump() {
        when(valueOps.get(anyString())).thenReturn(null);

        assertThat(checker.isStaleGeneration(jwt("jti-legacy", null))).isFalse();
    }

    @Test
    @DisplayName("代次查询失败 fail-open：Redis 抖动不能掐掉全部 WS 连接")
    void isStaleGeneration_redisFailure_failsOpen() {
        when(valueOps.get(anyString())).thenThrow(new IllegalStateException("Redis down"));

        assertThat(checker.isStaleGeneration(jwt("jti-1", 0L))).isFalse();
    }

    @Test
    @DisplayName("没有 sub 的令牌不做代次判断")
    void isStaleGeneration_noSubject() {
        Jwt anonymous = Jwt.withTokenValue("t").header("alg", "RS256")
                .expiresAt(Instant.now().plusSeconds(60)).build();

        assertThat(checker.isStaleGeneration(anonymous)).isFalse();
    }
}
