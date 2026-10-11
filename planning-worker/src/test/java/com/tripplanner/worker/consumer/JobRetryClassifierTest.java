package com.tripplanner.worker.consumer;

import com.tripplanner.common.messaging.NonRetryableMessageException;
import com.tripplanner.worker.exception.LlmPlanningException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ISSUE-029：修复前靠 {@code e.getMessage().contains("timeout")} 猜是否重试 ——
 * 永久性错误被无限重投，真·抖动（"Read timed out"）反而被判成不可重试直接丢弃。
 */
class JobRetryClassifierTest {

    @Test
    @DisplayName("LLM 异常自带重试语义，优先于默认判定")
    void llmExceptionDeclaresItsOwnRetryability() {
        assertThat(JobRetryClassifier.isRetryable(new LlmPlanningException("LLM 超时", true))).isTrue();
        assertThat(JobRetryClassifier.isRetryable(new LlmPlanningException("结果非法", false))).isFalse();
    }

    @Test
    @DisplayName("包装异常里能认出 LLM 语义")
    void llmExceptionIsFoundInCauseChain() {
        Exception wrapped = new IllegalStateException("listener failed",
                new LlmPlanningException("LLM 超时", true));

        assertThat(JobRetryClassifier.isRetryable(wrapped)).isTrue();
    }

    @Test
    @DisplayName("显式标记不可重试的，直接转死信")
    void nonRetryableMarkerWins() {
        assertThat(JobRetryClassifier.isRetryable(
                new NonRetryableMessageException("消息体反序列化失败"))).isFalse();
    }

    @Test
    @DisplayName("未知异常默认重试：宁可多试几次，不要错杀一条真任务")
    void unknownFailureDefaultsToRetryable() {
        assertThat(JobRetryClassifier.isRetryable(new IllegalStateException("未知错误"))).isTrue();
        assertThat(JobRetryClassifier.isRetryable(new RuntimeException("Read timed out"))).isTrue();
        assertThat(JobRetryClassifier.isRetryable(null)).isTrue();
    }
}
