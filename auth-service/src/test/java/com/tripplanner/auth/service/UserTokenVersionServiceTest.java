package com.tripplanner.auth.service;

import com.tripplanner.common.security.TokenBlacklistKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;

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
 * 用户级「令牌代次」（ISSUE-028）。
 *
 * <p>jti 名单只能吊销已知的那张令牌；改密时服务端并不知道攻击者手里那张是谁。
 * 代次号解决的就是"整批作废"这件事：自增一次，该用户此前签发的全部令牌在
 * auth / gateway / notification 三处同时失效。</p>
 */
class UserTokenVersionServiceTest {

    @SuppressWarnings("unchecked")
    private final RedisTemplate<String, String> redis = mock(RedisTemplate.class);

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);

    private UserTokenVersionService service;

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(valueOps);
        service = new UserTokenVersionService(redis);
    }

    private static Jwt jwtWithVersion(long version) {
        return Jwt.withTokenValue("t")
                .header("alg", "RS256")
                .claim("sub", "u-1")
                .claim(TokenBlacklistKeys.TOKEN_VERSION_CLAIM, version)
                .expiresAt(Instant.now().plusSeconds(600))
                .build();
    }

    @Test
    @DisplayName("新用户（Redis 无记录）视为第 0 代")
    void current_missingKey_isInitialVersion() {
        when(valueOps.get(anyString())).thenReturn(null);

        assertThat(service.current("u-new")).isEqualTo(TokenBlacklistKeys.INITIAL_TOKEN_VERSION);
    }

    @Test
    @DisplayName("读的是与 gateway / notification 共享的键")
    void current_readsSharedKey() {
        when(valueOps.get(anyString())).thenReturn("7");

        assertThat(service.current("u-1")).isEqualTo(7L);
        verify(valueOps).get(TokenBlacklistKeys.userTokenVersionKey("u-1"));
    }

    @Test
    @DisplayName("读取失败 fail-open：Redis 抖动不能放大成全站 401")
    void current_redisFailure_failsOpen() {
        when(valueOps.get(anyString())).thenThrow(new IllegalStateException("Redis down"));

        assertThat(service.current("u-1")).isEqualTo(TokenBlacklistKeys.INITIAL_TOKEN_VERSION);
    }

    @Test
    @DisplayName("自增 = 改密 / 退出所有设备：此后签发的旧令牌一律作废")
    void bump_incrementsVersion() {
        when(valueOps.increment(anyString())).thenReturn(3L);

        assertThat(service.bump("u-1")).isEqualTo(3L);
        verify(valueOps).increment(TokenBlacklistKeys.userTokenVersionKey("u-1"));
        // 不设 TTL：代次是长期状态，键一旦过期旧令牌就会复活
        verify(valueOps, never()).set(anyString(), any(), any(Long.class), any());
    }

    @Test
    @DisplayName("自增失败 fail-closed：改密却没踢掉其它会话必须暴露出来")
    @SuppressWarnings("unchecked")
    void bump_redisFailure_throws() {
        doThrow(new IllegalStateException("Redis down")).when(valueOps).increment(anyString());

        assertThatThrownBy(() -> service.bump("u-1"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("空 userId 不该去 Redis 乱写一个键")
    void bump_blankUserId_isRejected() {
        assertThatThrownBy(() -> service.bump(" ")).isInstanceOf(IllegalArgumentException.class);
        verify(valueOps, never()).increment(anyString());
    }

    @Test
    @DisplayName("代次落后 → 失效；一致 → 有效")
    void isStale_comparesWithCurrent() {
        when(valueOps.get(anyString())).thenReturn("2");

        assertThat(service.isStale(jwtWithVersion(1))).isTrue().as("改密之前签的令牌应当作废");
        assertThat(service.isStale(jwtWithVersion(2))).isFalse().as("当次代次的令牌照常有效");
        assertThat(service.isStale(jwtWithVersion(3))).isFalse()
                .as("超前不判失效：Redis 数据回退时最多回到改密前的状态，不能让全体用户永久登不进");
    }

    @Test
    @DisplayName("升级前签发的令牌（无代次声明）在改密后同样作废")
    void isStale_missingClaimTreatedAsInitial() {
        when(valueOps.get(anyString())).thenReturn("1");

        Jwt legacy = Jwt.withTokenValue("t")
                .header("alg", "RS256")
                .claim("sub", "u-1")
                .expiresAt(Instant.now().plusSeconds(600))
                .build();

        assertThat(service.isStale(legacy)).isTrue();
    }

    @Test
    @DisplayName("用户从未改过密码时，旧令牌不能因为缺声明就被误杀")
    void isStale_missingClaimWithNoBump_isNotStale() {
        when(valueOps.get(anyString())).thenReturn(null);

        Jwt legacy = Jwt.withTokenValue("t")
                .header("alg", "RS256")
                .claim("sub", "u-1")
                .expiresAt(Instant.now().plusSeconds(600))
                .build();

        assertThat(service.isStale(legacy)).isFalse();
    }

    @Test
    @DisplayName("空白键名防御：userId 为空时不查 Redis")
    void current_blankUserId_skipsLookup() {
        assertThat(service.current(null)).isEqualTo(TokenBlacklistKeys.INITIAL_TOKEN_VERSION);
        verify(valueOps, never()).get(anyString());
    }
}
