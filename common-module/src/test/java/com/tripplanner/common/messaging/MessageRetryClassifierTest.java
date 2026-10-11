package com.tripplanner.common.messaging;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ISSUE-029：修复前的判定依据是"异常消息里有没有 timeout/connection/unavailable"，
 * 于是永久性错误被无限重投、真·抖动反被丢掉。现在改为显式标记 + 默认重试。
 */
class MessageRetryClassifierTest {

    @Test
    @DisplayName("显式标记为不可重试 -> 直接转死信")
    void nonRetryableMarkerIsHonoured() {
        assertThat(MessageRetryClassifier.isRetryable(
                new NonRetryableMessageException("消息体反序列化失败"))).isFalse();
        assertThat(MessageRetryClassifier.hasNonRetryableMarker(
                new NonRetryableMessageException("消息体反序列化失败"))).isTrue();
    }

    @Test
    @DisplayName("标记埋在 cause 链深处也要能认出来（容器拿到的是包装异常）")
    void markerIsFoundInCauseChain() {
        Exception wrapped = new IllegalStateException("Listener method threw exception",
                new RuntimeException("转换失败",
                        new NonRetryableMessageException("eventType 为空")));

        assertThat(MessageRetryClassifier.isRetryable(wrapped)).isFalse();
    }

    @Test
    @DisplayName("未标记的异常默认重试：宁可多试几次，不要错杀")
    void unknownFailureDefaultsToRetryable() {
        assertThat(MessageRetryClassifier.isRetryable(new IllegalStateException("未知错误"))).isTrue();
        assertThat(MessageRetryClassifier.isRetryable(new RuntimeException("Read timed out"))).isTrue();
        assertThat(MessageRetryClassifier.isRetryable(null)).isTrue();
    }
}
