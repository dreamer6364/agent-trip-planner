package com.tripplanner.common.messaging;

import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.util.backoff.FixedBackOff;

/**
 * Kafka 消费失败后的重试退避策略。
 *
 * <p>ISSUE-029（1.38.29）：修复前"可重试"的异常是原样抛回容器让 Kafka 重投的 ——
 * 没有次数上限、没有退避。一条永远失败的消息会以一个极短的循环被反复重投，
 * 既把分区堵死（该分区后续所有任务一起卡住），又把下游（LLM、地理编码）按在地板上摩擦。
 * 现在重试次数与间隔都显式可配，用完就交给死信队列。</p>
 *
 * <h3>为什么用「累计耗时上限」来卡住次数</h3>
 * <p>{@link ExponentialBackOff} 没有"最多重试几次"这个参数，只有
 * {@code maxElapsedTime}（累计退避时长）。所以这里按目标次数把前 N 段间隔加总，
 * 反推成一个耗时上限：第 N+1 段的累计时长必然超过上限，退避返回
 * {@link org.springframework.util.backoff.BackOffExecution#STOP}，容器随即转死信。</p>
 *
 * <p>放在 common-module 是为了让 planning-worker 与 notification-service 的重试口径一致：
 * 一边重试 3 次、另一边无限重试，运维看到的"服务在重试"就仍然是个谎。</p>
 */
public final class KafkaRetryBackOff {

    /** 初次重试前的等待（毫秒） */
    public static final long DEFAULT_INITIAL_INTERVAL_MS = 1_000L;

    /** 每次重试的间隔倍数 */
    public static final double DEFAULT_MULTIPLIER = 2.0;

    /** 单次等待上限，避免第 N 次重试把线程睡死 */
    public static final long DEFAULT_MAX_INTERVAL_MS = 30_000L;

    /** 默认重试次数（不含首次执行）；用完即转死信 */
    public static final int DEFAULT_MAX_RETRIES = 3;

    /**
     * 不退避、不重试：第一次调用就返回 STOP，容器立即转死信。
     *
     * <p>{@link FixedBackOff} 的语义是"尝试次数 ≤ maxAttempts 才返回间隔"，
     * 因此 {@code (0, 0)} 等价于"一次都不等"。</p>
     */
    public static final BackOff NO_RETRY = new FixedBackOff(0L, 0L);

    private KafkaRetryBackOff() {
    }

    /** 默认策略：1s、2s、4s 共三次重试，之后转死信 */
    public static BackOff defaults() {
        return exponential(DEFAULT_INITIAL_INTERVAL_MS, DEFAULT_MULTIPLIER,
                DEFAULT_MAX_INTERVAL_MS, DEFAULT_MAX_RETRIES);
    }

    /**
     * 指数退避，最多重试 {@code maxRetries} 次。
     *
     * @param initialIntervalMs 首次等待
     * @param multiplier        间隔倍数（&gt;1）
     * @param maxIntervalMs     单次等待上限
     * @param maxRetries        最大重试次数；≤0 表示不重试，直接转死信
     */
    public static BackOff exponential(long initialIntervalMs, double multiplier,
                                      long maxIntervalMs, int maxRetries) {
        if (maxRetries <= 0) {
            return NO_RETRY;
        }
        ExponentialBackOff backOff = new ExponentialBackOff(Math.max(1L, initialIntervalMs), multiplier);
        backOff.setMaxInterval(maxIntervalMs);
        backOff.setMaxElapsedTime(maxElapsedTimeFor(initialIntervalMs, multiplier, maxIntervalMs, maxRetries));
        return backOff;
    }

    /**
     * 按目标重试次数反推 {@code maxElapsedTime}：前 {@code maxRetries} 段间隔之和。
     *
     * <p>与 {@link ExponentialBackOff} 的取值口径保持一致（首段取 initial，
     * 之后每段 = 上一段 × multiplier，且不超过 maxIntervalMs）。</p>
     */
    public static long maxElapsedTimeFor(long initialIntervalMs, double multiplier,
                                         long maxIntervalMs, int maxRetries) {
        long interval = Math.min(Math.max(1L, initialIntervalMs), maxIntervalMs);
        long total = 0L;
        for (int i = 0; i < maxRetries; i++) {
            total += interval;
            interval = Math.min((long) (interval * multiplier), maxIntervalMs);
        }
        return total;
    }
}
