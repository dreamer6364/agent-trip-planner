package com.tripplanner.worker.config;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.BackOffExecution;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * ISSUE-029：容器必须装错误处理器，重试必须有上限，失败消息必须有死信归宿。
 *
 * <p>修复前 {@code kafkaListenerContainerFactory} 没有 {@code setCommonErrorHandler}：
 * 可重试异常被无限重投（一条毒丸消息堵死整个分区），不可重试异常被消费端 ack 后彻底消失。</p>
 */
class KafkaConsumerConfigRetryTest {

    private final KafkaConsumerConfig config = new KafkaConsumerConfig();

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
    @DisplayName("默认重试 3 次后停止：修复前是无限重投")
    void retryBackOffIsBounded() {
        assertThat(drain(config.retryBackOff())).hasSize(3);
    }

    @Test
    @DisplayName("容器错误处理器是 DefaultErrorHandler（带死信投递器）")
    void commonErrorHandlerIsConfigured() {
        CommonErrorHandler handler =
                config.kafkaCommonErrorHandler(mock(DeadLetterPublishingRecoverer.class));

        assertThat(handler).isInstanceOf(DefaultErrorHandler.class);
    }

    @Test
    @DisplayName("死信主题 = 原主题 + .DLT，分区沿用原分区")
    void dlqDestinationKeepsTopicAndPartition() {
        ConsumerRecord<String, Object> record =
                new ConsumerRecord<>("planning.jobs", 2, 100L, "k", java.util.Map.of("taskId", "T1"));

        TopicPartition destination = config.dlqDestinationResolver().apply(record, new RuntimeException("boom"));

        assertThat(destination.topic()).isEqualTo("planning.jobs.DLT");
        assertThat(destination.partition()).isEqualTo(2);
    }
}
