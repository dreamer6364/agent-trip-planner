package com.tripplanner.common.messaging;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ISSUE-029：死信主题命名必须全局一致 —— 运维按 {@code *.DLT} 捞死信时，
 * 只要有一个服务用了别的后缀，那一部分失败消息就仍然"查无此人"。
 */
class KafkaDlqTopicsTest {

    @Test
    @DisplayName("原主题 + .DLT 后缀")
    void dlqTopicAppendsSuffix() {
        assertThat(KafkaDlqTopics.dlqTopic("planning.jobs")).isEqualTo("planning.jobs.DLT");
        assertThat(KafkaDlqTopics.dlqTopic("planning.events")).isEqualTo("planning.events.DLT");
        assertThat(KafkaDlqTopics.dlqTopic("planning.replan.jobs")).isEqualTo("planning.replan.jobs.DLT");
    }

    @Test
    @DisplayName("主题名为空时直接报错：说明 topic 常量写错，越早炸越好")
    void blankTopicIsRejected() {
        assertThatThrownBy(() -> KafkaDlqTopics.dlqTopic(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KafkaDlqTopics.dlqTopic("  "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("能识别死信主题，避免重放工具把死信再投回死信形成死循环")
    void detectsDeadLetterTopic() {
        assertThat(KafkaDlqTopics.isDeadLetter("planning.jobs.DLT")).isTrue();
        assertThat(KafkaDlqTopics.isDeadLetter("planning.jobs")).isFalse();
        assertThat(KafkaDlqTopics.isDeadLetter(null)).isFalse();
    }
}
