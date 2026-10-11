package com.tripplanner.worker.config;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.support.SendResult;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-029：重试用完仍失败的消息必须真的落到 {@code planning.jobs.DLT}。
 *
 * <p>修复前不存在这个"终点站"：不可重试的异常在消费端被 {@code ack.acknowledge()} 之后
 * 就再也不存在了 —— 没有告警、没有留痕，用户只看到行程一直转圈。</p>
 */
class DeadLetterPublishingRecovererTest {

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    @DisplayName("死信投递器把原消息转发到 planning.jobs.DLT，并保留原始 key/value")
    void publishesToDeadLetterTopic() {
        KafkaTemplate<String, Object> template = mock(KafkaTemplate.class);
        CompletableFuture<SendResult<String, Object>> sent = new CompletableFuture<>();
        sent.complete(null);
        given(template.send(any(ProducerRecord.class))).willReturn((CompletableFuture) sent);
        Consumer<?, ?> consumer = mock(Consumer.class);

        DeadLetterPublishingRecoverer recoverer =
                new DeadLetterPublishingRecoverer(template, new KafkaConsumerConfig().dlqDestinationResolver());

        Map<String, Object> payload = Map.of("taskId", "T1", "tripId", "TR1");
        ConsumerRecord<String, Object> record = new ConsumerRecord<>(
                "planning.jobs", 0, 42L, 0L, org.apache.kafka.common.record.TimestampType.CREATE_TIME,
                0L, 0, 0, "T1", payload, new RecordHeaders(), java.util.Optional.empty());
        recoverer.accept(record, consumer, new IllegalStateException("规划结果为空"));

        ArgumentCaptor<ProducerRecord> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(template).send(captor.capture());
        ProducerRecord<?, ?> dead = captor.getValue();

        assertThat(dead.topic()).isEqualTo("planning.jobs.DLT");
        // 原样保留：重放时需要完整的原始消息，而不是一句"失败"
        assertThat(dead.key()).isEqualTo("T1");
        assertThat(dead.value()).isEqualTo(payload);
    }
}
