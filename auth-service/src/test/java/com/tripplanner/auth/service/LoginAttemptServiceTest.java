package com.tripplanner.auth.service;

import com.tripplanner.auth.exception.AuthException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ISSUE-024（1.38.24）：登录失败计数 / 退避 / 临时锁定的 Redis 实现。
 *
 * <p>关注点：计数窗口、锁定阈值、跨 IP 聚合、键名与 TTL、以及 Redis 不可用时的 fail-open。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class LoginAttemptServiceTest {

    private static final String EMAIL = "alice@example.com";
    private static final String IP = "10.0.0.7";

    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOps;

    private LoginAttemptService service;

    @BeforeEach
    void setUp() {
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
        service = new LoginAttemptService(redisTemplate);
    }

    @Test
    @DisplayName("首次失败：计数从 1 起并为该组合设置 15 分钟窗口")
    void firstFailure_setsWindowTtl() {
        when(valueOps.increment(anyString())).thenReturn(1L);

        LoginAttemptService.FailureResult result = service.recordFailure(EMAIL, IP);

        assertEquals(1L, result.attempts());
        assertFalse(result.locked(), "未达阈值不应锁定");
        verify(redisTemplate).expire(LoginAttemptService.FAIL_KEY_PREFIX + EMAIL + "|" + IP,
                15L, TimeUnit.MINUTES);
        verify(valueOps, never()).set(anyString(), anyString(), anyLong(), any());
    }

    @Test
    @DisplayName("达到阈值：写入 15 分钟锁定键并清掉计数键")
    void reachingThreshold_locksBucket() {
        when(valueOps.increment(anyString())).thenReturn(5L, 3L); // 邮箱+IP 维度已达阈值，跨 IP 维度未达

        LoginAttemptService.FailureResult result = service.recordFailure(EMAIL, IP);

        assertTrue(result.locked(), "第 5 次失败必须触发锁定");
        assertFalse(result.accountLocked(), "跨 IP 维度未达阈值，不应锁账号");
        verify(valueOps).set(eq(LoginAttemptService.LOCK_KEY_PREFIX + EMAIL + "|" + IP),
                anyString(), eq(15L), eq(TimeUnit.MINUTES));
        verify(redisTemplate).delete(LoginAttemptService.FAIL_KEY_PREFIX + EMAIL + "|" + IP);
    }

    @Test
    @DisplayName("跨 IP 聚合达到 20 次：锁定账号本身，堵住换 IP 轮换爆破")
    void distributedThreshold_locksAccount() {
        when(valueOps.increment(anyString())).thenReturn(1L, 20L);

        LoginAttemptService.FailureResult result = service.recordFailure(EMAIL, "10.0.0.9");

        assertTrue(result.accountLocked(), "跨 IP 聚合达 20 次必须锁账号");
        verify(valueOps).set(eq(LoginAttemptService.DISTRIBUTED_LOCK_KEY_PREFIX + EMAIL),
                anyString(), eq(15L), eq(TimeUnit.MINUTES));
        verify(redisTemplate).delete(LoginAttemptService.DISTRIBUTED_FAIL_KEY_PREFIX + EMAIL);
    }

    @Test
    @DisplayName("被锁定时：前置校验抛 429 且携带剩余秒数")
    void lockedBucket_isRejectedWith429() {
        when(redisTemplate.getExpire(LoginAttemptService.LOCK_KEY_PREFIX + EMAIL + "|" + IP))
                .thenReturn(600L);

        AuthException ex = assertThrows(AuthException.class,
                () -> service.assertNotLocked(EMAIL, IP), "锁定期间必须直接拒绝");

        assertEquals("TOO_MANY_ATTEMPTS", ex.getCode());
        assertEquals(429, ex.getHttpStatus(), "应当是 429 而不是沿用 401");
        assertEquals(600L, ex.getDetails().get("retryAfterSeconds"));
    }

    @Test
    @DisplayName("键不存在（Redis 返回 null / 负数）不得被当成仍在锁定")
    void absentKey_isNotLocked() {
        when(redisTemplate.getExpire(anyString())).thenReturn(null);

        assertDoesNotThrow(() -> service.assertNotLocked(EMAIL, IP));

        when(redisTemplate.getExpire(anyString())).thenReturn(-2L);
        assertDoesNotThrow(() -> service.assertNotLocked(EMAIL, IP));

        when(redisTemplate.getExpire(anyString())).thenReturn(-1L);
        assertDoesNotThrow(() -> service.assertNotLocked(EMAIL, IP));
    }

    @Test
    @DisplayName("登录成功：清除邮箱+IP 与跨 IP 两个维度的全部键")
    void success_clearsEveryDimension() {
        service.resetOnSuccess(EMAIL, IP);

        verify(redisTemplate).delete(LoginAttemptService.FAIL_KEY_PREFIX + EMAIL + "|" + IP);
        verify(redisTemplate).delete(LoginAttemptService.LOCK_KEY_PREFIX + EMAIL + "|" + IP);
        verify(redisTemplate).delete(LoginAttemptService.DISTRIBUTED_FAIL_KEY_PREFIX + EMAIL);
        verify(redisTemplate).delete(LoginAttemptService.DISTRIBUTED_LOCK_KEY_PREFIX + EMAIL);
    }

    @Test
    @DisplayName("邮箱归一化：大小写与空白不影响同一个计数桶")
    void emailIsNormalized() {
        assertEquals(EMAIL, service.accountKey("  Alice@Example.COM "));
        assertEquals(service.bucketKey(EMAIL, IP), service.bucketKey(" ALICE@example.com ", IP));
        assertEquals("unknown", service.bucketKey(EMAIL, "  ").substring(EMAIL.length() + 1),
                "来源 IP 缺失时应落进兜底分桶而不是拼出半截键");
    }

    @Test
    @DisplayName("Redis 不可用：fail-open，不抛异常也不误锁")
    void redisUnavailable_failsOpen() {
        when(valueOps.increment(anyString())).thenThrow(new RedisConnectionFailureException("redis down"));
        when(redisTemplate.getExpire(anyString())).thenThrow(new RedisConnectionFailureException("redis down"));

        LoginAttemptService.FailureResult result = assertDoesNotThrow(() -> service.recordFailure(EMAIL, IP));
        assertEquals(0L, result.attempts());
        assertFalse(result.locked());
        assertFalse(result.accountLocked());
        assertDoesNotThrow(() -> service.assertNotLocked(EMAIL, IP),
                "Redis 抖动不应导致全站登录不可用");

        verify(valueOps, never()).set(anyString(), anyString(), anyLong(), any());
    }

    @Test
    @DisplayName("审计日志里的邮箱做脱敏")
    void emailIsMaskedInAudit() {
        assertEquals("a***e@example.com", LoginAttemptService.maskEmail(EMAIL));
        assertEquals("***", LoginAttemptService.maskEmail("no-at-sign"));
        assertEquals("***", LoginAttemptService.maskEmail(null));
    }
}
