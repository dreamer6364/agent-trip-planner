package com.tripplanner.common.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 吊销名单的键名与 TTL 口径测试（ISSUE-026）。
 *
 * <p>键名 / TTL 是 auth-service（写）与 gateway、notification-service（读）之间的契约：
 * 任一侧算错一点，就会变成"登出了却查不到"或"名单比令牌先失效"的假修复，所以单独测。</p>
 */
class TokenBlacklistKeysTest {

    private static Jwt jwtWithJti(String jti) {
        var builder = Jwt.withTokenValue("token").header("alg", "RS256").claim("sub", "u-1");
        if (jti != null) {
            builder.claim("jti", jti);
        }
        return builder.build();
    }

    @Test
    @DisplayName("TTL = 令牌剩余有效期 + 时钟偏移补偿，且不低于下限")
    void ttl_remainingPlusSkew() {
        Instant now = Instant.parse("2026-10-10T00:00:00Z");
        Instant expiresAt = now.plusSeconds(15 * 60);

        Duration ttl = TokenBlacklistKeys.ttlFor(expiresAt, now);

        assertEquals(15 * 60 + TokenBlacklistKeys.CLOCK_SKEW_BUFFER_SECONDS, ttl.getSeconds(),
                "名单必须比令牌多活一个 clock skew，否则登出后的最后一分钟会被放行");
    }

    @Test
    @DisplayName("令牌已过期时不写名单（返回 ZERO）—— JWT 自己的时间戳校验就够了")
    void ttl_expiredToken_returnsZero() {
        Instant now = Instant.parse("2026-10-10T00:00:00Z");

        assertTrue(TokenBlacklistKeys.ttlFor(now.minusSeconds(1), now).isZero());
        assertTrue(TokenBlacklistKeys.ttlFor(now, now).isZero());
    }

    @Test
    @DisplayName("极短寿命令牌也要保留一个 clock skew，避免刚写入就过期")
    void ttl_tinyRemaining_stillKeepsSkew() {
        Instant now = Instant.parse("2026-10-10T00:00:00Z");

        assertEquals(1 + TokenBlacklistKeys.CLOCK_SKEW_BUFFER_SECONDS,
                TokenBlacklistKeys.ttlFor(now.plusSeconds(1), now).getSeconds());
    }

    @Test
    @DisplayName("缺少 exp 时按最短 TTL 处理（签发端强制 exp，这里只是兜底）")
    void ttl_nullExpiry_usesMin() {
        assertEquals(TokenBlacklistKeys.MIN_TTL_SECONDS,
                TokenBlacklistKeys.ttlFor(null, Instant.now()).getSeconds());
    }

    @Test
    @DisplayName("jti 提取：缺失 / 空白 / 非字符串一律视为无法吊销")
    void jtiOf_missingOrBlank() {
        assertNull(TokenBlacklistKeys.jtiOf(jwtWithJti(null)));
        assertNull(TokenBlacklistKeys.jtiOf(jwtWithJti("   ")));
        assertNull(TokenBlacklistKeys.jtiOf(null));
        assertNull(TokenBlacklistKeys.jtiOf(
                Jwt.withTokenValue("t").header("alg", "RS256").claim("jti", 12345).build()));
    }

    @Test
    @DisplayName("键名前缀在三个服务间必须完全一致")
    void keyPrefixes_areSharedContract() {
        assertEquals("auth:jti:blacklist:jti-1", TokenBlacklistKeys.jtiKey("jti-1"));
        assertEquals("auth:refresh:idx:rt-1", TokenBlacklistKeys.refreshIndexKey("rt-1"));
        assertEquals("auth:refresh:consumed:rt-1", TokenBlacklistKeys.refreshConsumedKey("rt-1"));
        // ISSUE-028：代次键同样要三处一致，否则 auth 自增、网关读到另一个键 = 改密不生效
        assertEquals("auth:user:token-ver:u-1", TokenBlacklistKeys.userTokenVersionKey("u-1"));
    }

    // ==================== ISSUE-028：用户令牌代次 ====================

    @Test
    @DisplayName("代次读取：数字 / 数字字符串 / 缺失分别怎么取值")
    void versionOf_variousClaimTypes() {
        assertEquals(3L, TokenBlacklistKeys.versionOf(
                Jwt.withTokenValue("t").header("alg", "RS256").claim("tver", 3).build()));
        assertEquals(3L, TokenBlacklistKeys.versionOf(
                Jwt.withTokenValue("t").header("alg", "RS256").claim("tver", "3").build()));
        // 升级前签发的令牌没有这个声明：按第 0 代处理，用户一改密就整批作废
        assertEquals(TokenBlacklistKeys.INITIAL_TOKEN_VERSION, TokenBlacklistKeys.versionOf(
                Jwt.withTokenValue("t").header("alg", "RS256").claim("sub", "u-1").build()));
        assertEquals(TokenBlacklistKeys.INITIAL_TOKEN_VERSION, TokenBlacklistKeys.versionOf(null));
        assertEquals(TokenBlacklistKeys.INITIAL_TOKEN_VERSION, TokenBlacklistKeys.versionOf(
                Jwt.withTokenValue("t").header("alg", "RS256").claim("tver", "not-a-number").build()));
    }

    @Test
    @DisplayName("只判落后：超前不失效，避免 Redis 数据回退把全体用户永久锁在门外")
    void isStale_onlyLaggingIsStale() {
        assertTrue(TokenBlacklistKeys.isStale(1, 2));
        assertTrue(TokenBlacklistKeys.isStale(0, 1));
        assertFalse(TokenBlacklistKeys.isStale(2, 2));
        assertFalse(TokenBlacklistKeys.isStale(3, 2));
        assertFalse(TokenBlacklistKeys.isStale(0, 0));
    }
}
