package com.tripplanner.notification.config;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.SendResult;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.BackOffExecution;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-029：规划事件消费同样要有重试上限与死信归宿。
 */
class KafkaConsumerConfigTest {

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
    @DisplayName("默认重试 3 次后停止：修复前消费端 catch 后既无上限也无死信")
    void retryBackOffIsBounded() {
        assertThat(drain(config.retryBackOff())).hasSize(3);
    }

    @Test
    @DisplayName("容器错误处理器是 DefaultErrorHandler（Boot 会自动装到容器工厂上）")
    void commonErrorHandlerIsCreated() {
        CommonErrorHandler handler =
                config.kafkaCommonErrorHandler(mock(DeadLetterPublishingRecoverer.class));

        assertThat(handler).isInstanceOf(DefaultErrorHandler.class);
    }

    @Test
    @DisplayName("死信主题 = 原主题 + .DLT，分区沿用原分区")
    void dlqDestinationKeepsTopicAndPartition() {
        ConsumerRecord<String, Object> record =
                new ConsumerRecord<>("planning.events", 1, 100L, "k", Map.of("eventType", "PLANNING_COMPLETED"));

        TopicPartition destination = config.dlqDestinationResolver().apply(record, new RuntimeException("boom"));

        assertThat(destination.topic()).isEqualTo("planning.events.DLT");
        assertThat(destination.partition()).isEqualTo(1);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    @DisplayName("失败事件真的被转发到 planning.events.DLT（修复前消息就此消失）")
    void publishesToDeadLetterTopic() {
        KafkaTemplate<Object, Object> template = mock(KafkaTemplate.class);
        CompletableFuture<SendResult<Object, Object>> sent = new CompletableFuture<>();
        sent.complete(null);
        given(template.send(any(ProducerRecord.class))).willReturn((CompletableFuture) sent);
        Consumer<?, ?> consumer = mock(Consumer.class);

        DeadLetterPublishingRecoverer recoverer =
                new DeadLetterPublishingRecoverer(template, config.dlqDestinationResolver());

        Map<String, Object> payload = Map.of("eventType", "PLANNING_COMPLETED", "taskId", "T1");
        ConsumerRecord<String, Object> record = new ConsumerRecord<>(
                "planning.events", 0, 42L, 0L, org.apache.kafka.common.record.TimestampType.CREATE_TIME,
                0L, 0, 0, "T1", payload, new RecordHeaders(), Optional.empty());
        recoverer.accept(record, consumer, new IllegalStateException("Redis 不可用"));

        ArgumentCaptor<ProducerRecord> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(template).send(captor.capture());

        assertThat(captor.getValue().topic()).isEqualTo("planning.events.DLT");
        assertThat(captor.getValue().value()).isEqualTo(payload);
    }
}
