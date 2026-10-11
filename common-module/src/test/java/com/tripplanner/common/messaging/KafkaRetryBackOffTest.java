package com.tripplanner.common.messaging;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.BackOffExecution;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ISSUE-029：重试必须有上限，用完必须停（否则一条毒丸消息能把分区永久堵死）。
 */
class KafkaRetryBackOffTest {

    /** 连续取间隔，直到 STOP 为止（最多取 20 次，防止实现改坏后死循环） */
    private static List<Long> drain(BackOff backOff) {
        BackOffExecution execution = backOff.start();
        List<Long> intervals = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            long next = execution.nextBackOff();
            if (next == BackOffExecution.STOP) {
                return intervals;
            }
            intervals.add(next);
        }
        throw new AssertionError("退避没有在 20 次内停止 —— 重试上限失效");
    }

    @Test
    @DisplayName("默认策略：恰好重试 3 次后停止（修复前是无上限重投）")
    void defaultsRetryThreeTimesThenStop() {
        List<Long> intervals = drain(KafkaRetryBackOff.defaults());

        assertThat(intervals).hasSize(KafkaRetryBackOff.DEFAULT_MAX_RETRIES);
        // 指数退避：间隔单调不减，且首段不小于配置初值
        assertThat(intervals).isSorted();
        assertThat(intervals.get(0)).isGreaterThanOrEqualTo(KafkaRetryBackOff.DEFAULT_INITIAL_INTERVAL_MS);
        // 累计等待有上界，不能把消费者线程睡死
        assertThat(intervals.stream().mapToLong(Long::longValue).sum())
                .isLessThanOrEqualTo(KafkaRetryBackOff.maxElapsedTimeFor(
                        KafkaRetryBackOff.DEFAULT_INITIAL_INTERVAL_MS, KafkaRetryBackOff.DEFAULT_MULTIPLIER,
                        KafkaRetryBackOff.DEFAULT_MAX_INTERVAL_MS, KafkaRetryBackOff.DEFAULT_MAX_RETRIES));
    }

    @Test
    @DisplayName("不可重试的退避：第一次就 STOP，立即转死信而不是再投一次")
    void noRetryStopsImmediately() {
        assertThat(drain(KafkaRetryBackOff.NO_RETRY)).isEmpty();
    }

    @Test
    @DisplayName("maxRetries=0 等价于不重试；maxRetries=1 只重试一次")
    void retryCountIsConfigurable() {
        assertThat(drain(KafkaRetryBackOff.exponential(10L, 2.0, 1000L, 0))).isEmpty();
        assertThat(drain(KafkaRetryBackOff.exponential(10L, 2.0, 1000L, 1))).hasSize(1);
        assertThat(drain(KafkaRetryBackOff.exponential(10L, 2.0, 1000L, 5))).hasSize(5);
    }

    @Test
    @DisplayName("单次等待不超过 maxIntervalMs：第 N 次重试不能把线程睡死")
    void intervalIsCapped() {
        List<Long> intervals = drain(KafkaRetryBackOff.exponential(1000L, 5.0, 2000L, 6));

        assertThat(intervals).hasSize(6);
        assertThat(intervals).allMatch(i -> i <= 2000L);
    }
}
