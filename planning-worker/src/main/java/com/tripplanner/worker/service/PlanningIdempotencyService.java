package com.tripplanner.worker.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 规划任务幂等守卫
 *
 * <p>ISSUE-016：Kafka 消费者是 {@code AckMode.MANUAL_IMMEDIATE}，落库后、ack 前进程被 kill
 * 或发生重平衡时，同一条消息会被重新投递。修复前全链路没有任何去重，重投一次就多一个
 * 内容相同、ID 全异的行程版本，用户看到一堆重复版本。</p>
 *
 * <p>做法：以 taskId 为幂等键在 Redis 上打"租约 + 完成标记"。</p>
 * <ul>
 *   <li>首次投递：{@code SET planning:idem:{taskId} RUNNING:{token} NX EX lease} 成功 → 开工</li>
 *   <li>完成后：改写为 {@code DONE:{versionId}}（TTL 更长，覆盖重投窗口）</li>
 *   <li>重投命中 DONE → 直接跳过并 ack，返回上次产生的 versionId</li>
 *   <li>重投命中 RUNNING → 说明另一个实例/线程正在做，跳过并 ack（卡死的任务由
 *       {@code PlanningTaskTimeoutWatchdog} 兜底；租约到期后键自动消失，可再次领取）</li>
 *   <li>失败且可重试 → 释放自己的租约，让 Kafka 重投时能重新领取</li>
 * </ul>
 *
 * <p>Redis 不可用时 <b>fail-open</b>（放行）：幂等降级为"可能重复"，但绝不能因为
 * 幂等组件故障就让整条规划链路停摆。配合 trip-service 侧的按 taskId 查找版本
 * （{@code InternalController.createVersion}）仍可兜住最后一关。</p>
 */
@Slf4j
@Service
public class PlanningIdempotencyService {

    static final String KEY_PREFIX = "planning:idem:";
    private static final String RUNNING_PREFIX = "RUNNING:";
    private static final String DONE_PREFIX = "DONE:";

    private final StringRedisTemplate redisTemplate;
    private final long leaseMinutes;
    private final long doneTtlHours;

    public PlanningIdempotencyService(StringRedisTemplate redisTemplate,
                                      @Value("${planning.idempotency.lease-minutes:15}") long leaseMinutes,
                                      @Value("${planning.idempotency.done-ttl-hours:24}") long doneTtlHours) {
        this.redisTemplate = redisTemplate;
        this.leaseMinutes = leaseMinutes;
        this.doneTtlHours = doneTtlHours;
    }

    /** 领取结果 */
    public enum Status {
        /** 领取成功，本次投递应当真正执行 */
        ACQUIRED,
        /** 该任务已完成过，本次是重复投递 */
        DUPLICATE,
        /** 该任务正在被另一个消费者处理 */
        IN_FLIGHT
    }

    /** 领取结果；{@code token} 仅在 ACQUIRED 时有意义，{@code versionId} 仅在 DUPLICATE 时有意义 */
    public record Claim(Status status, String token, String versionId) {
        public boolean acquired() {
            return status == Status.ACQUIRED;
        }
    }

    /**
     * 尝试领取任务
     */
    public Claim tryClaim(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            // 没有 taskId 就无法去重，放行（不因此丢消息）
            return new Claim(Status.ACQUIRED, UUID.randomUUID().toString(), null);
        }
        String token = UUID.randomUUID().toString();
        String key = KEY_PREFIX + taskId;
        try {
            Boolean fresh = redisTemplate.opsForValue()
                    .setIfAbsent(key, RUNNING_PREFIX + token, leaseMinutes, TimeUnit.MINUTES);
            if (Boolean.TRUE.equals(fresh)) {
                return new Claim(Status.ACQUIRED, token, null);
            }
            String current = redisTemplate.opsForValue().get(key);
            if (current != null && current.startsWith(DONE_PREFIX)) {
                return new Claim(Status.DUPLICATE, token, current.substring(DONE_PREFIX.length()));
            }
            return new Claim(Status.IN_FLIGHT, token, null);
        } catch (Exception e) {
            log.warn("幂等守卫不可用（Redis 异常），本次放行: taskId={}, error={}", taskId, e.getMessage());
            return new Claim(Status.ACQUIRED, token, null);
        }
    }

    /**
     * 标记任务完成；重投时据此直接返回已有版本
     */
    public void markDone(String taskId, String versionId) {
        if (taskId == null || taskId.isBlank()) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(KEY_PREFIX + taskId,
                    DONE_PREFIX + (versionId == null ? "" : versionId),
                    doneTtlHours, TimeUnit.HOURS);
        } catch (Exception e) {
            log.warn("幂等守卫写入完成标记失败: taskId={}, error={}", taskId, e.getMessage());
        }
    }

    /**
     * 释放自己持有的运行租约（失败路径用，保证可重试的错误能被真正重试）
     */
    public void release(String taskId, String token) {
        if (taskId == null || taskId.isBlank() || token == null) {
            return;
        }
        String key = KEY_PREFIX + taskId;
        try {
            String current = redisTemplate.opsForValue().get(key);
            if (current != null && current.equals(RUNNING_PREFIX + token)) {
                redisTemplate.delete(key);
            }
        } catch (Exception e) {
            log.warn("幂等守卫释放租约失败: taskId={}, error={}", taskId, e.getMessage());
        }
    }
}
