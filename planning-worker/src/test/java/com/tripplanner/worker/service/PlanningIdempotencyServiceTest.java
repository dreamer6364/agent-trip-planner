package com.tripplanner.worker.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-016：规划任务幂等守卫
 *
 * <p>{@code AckMode.MANUAL_IMMEDIATE} + 崩溃/重平衡会重投同一条消息；
 * 守卫要确保"同一 taskId 只真正规划一次"。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PlanningIdempotencyServiceTest {

    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOps;

    private PlanningIdempotencyService service() {
        given(redisTemplate.opsForValue()).willReturn(valueOps);
        return new PlanningIdempotencyService(redisTemplate, 15, 24);
    }

    @Test
    @DisplayName("首次投递：SET NX 成功 -> ACQUIRED")
    void shouldAcquireOnFirstDelivery() {
        given(valueOps.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class))).willReturn(true);

        PlanningIdempotencyService.Claim claim = service().tryClaim("T1");

        assertThat(claim.status()).isEqualTo(PlanningIdempotencyService.Status.ACQUIRED);
        assertThat(claim.token()).isNotBlank();
        verify(valueOps).setIfAbsent("planning:idem:T1",
                "RUNNING:" + claim.token(), 15, TimeUnit.MINUTES);
    }

    @Test
    @DisplayName("重投且已完成：读到 DONE:<versionId> -> DUPLICATE，并带回上次的版本 ID")
    void shouldDetectDuplicateDelivery() {
        given(valueOps.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class))).willReturn(false);
        given(valueOps.get("planning:idem:T1")).willReturn("DONE:V7");

        PlanningIdempotencyService.Claim claim = service().tryClaim("T1");

        assertThat(claim.status()).isEqualTo(PlanningIdempotencyService.Status.DUPLICATE);
        assertThat(claim.versionId()).isEqualTo("V7");
    }

    @Test
    @DisplayName("重投但另一个实例正在跑：读到 RUNNING -> IN_FLIGHT")
    void shouldDetectInFlight() {
        given(valueOps.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class))).willReturn(false);
        given(valueOps.get("planning:idem:T1")).willReturn("RUNNING:other-token");

        assertThat(service().tryClaim("T1").status())
                .isEqualTo(PlanningIdempotencyService.Status.IN_FLIGHT);
    }

    @Test
    @DisplayName("完成后写入 DONE 标记，TTL 用小时级（覆盖重投窗口）")
    void shouldMarkDone() {
        service().markDone("T1", "V9");

        verify(valueOps).set("planning:idem:T1", "DONE:V9", 24, TimeUnit.HOURS);
    }

    @Test
    @DisplayName("失败时只释放与自己 token 匹配的租约")
    void shouldReleaseOnlyOwnLease() {
        given(valueOps.get("planning:idem:T1")).willReturn("RUNNING:mine");
        service().release("T1", "mine");
        verify(redisTemplate).delete("planning:idem:T1");

        given(valueOps.get("planning:idem:T2")).willReturn("RUNNING:someone-else");
        service().release("T2", "mine");
        verify(redisTemplate, never()).delete("planning:idem:T2");
    }

    @Test
    @DisplayName("Redis 不可用：fail-open 放行，不因幂等组件故障停摆规划链路")
    void shouldFailOpenWhenRedisIsDown() {
        // 注意：构造器里不碰 Redis，拿到 ops 时才炸 —— 这里不能走 service() 辅助方法
        // （它自己会先 stub 一次 opsForValue 并真正调用到它）
        PlanningIdempotencyService svc = new PlanningIdempotencyService(redisTemplate, 15, 24);
        willThrow(new IllegalStateException("redis down")).given(redisTemplate).opsForValue();

        PlanningIdempotencyService.Claim claim = svc.tryClaim("T1");

        assertThat(claim.status()).isEqualTo(PlanningIdempotencyService.Status.ACQUIRED);
    }

    @Test
    @DisplayName("taskId 为空（脏消息）时不做去重，直接放行")
    void shouldPassThroughWithoutTaskId() {
        assertThat(service().tryClaim(null).status())
                .isEqualTo(PlanningIdempotencyService.Status.ACQUIRED);
        verify(valueOps, never()).setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class));
    }

    @Test
    @DisplayName("markDone 遇 Redis 异常只告警，不影响主流程")
    void shouldSwallowErrorsOnMarkDone() {
        // set(...) 返回 void，只能用 willThrow(...).given(...)
        willThrow(new IllegalStateException("redis down")).given(valueOps)
                .set(anyString(), anyString(), anyLong(), any(TimeUnit.class));

        service().markDone("T1", "V1");   // 不抛异常即为通过
    }

    @Test
    @DisplayName("release 遇 Redis 异常只告警")
    void shouldSwallowErrorsOnRelease() {
        given(valueOps.get(anyString())).willThrow(new IllegalStateException("redis down"));

        service().release("T1", "tok");   // 不抛异常即为通过
        verify(redisTemplate, never()).delete(anyString());
    }
}
