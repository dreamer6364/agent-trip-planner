package com.tripplanner.worker.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;

/**
 * ISSUE-011：规划完成/失败事件必须真的投递到 Kafka
 *
 * <p>修复前 PlanningJobConsumer / ReplanJobConsumer 各有一份"构造完 event Map 只打日志"
 * 的私有实现（注释写着"这里简化"），planning.events 永远为空。</p>
 */
@ExtendWith(MockitoExtension.class)
class ProgressPublisherEventTest {

    private static final String TOPIC = "planning.events";

    @Mock
    private RedisTemplate<String, Object> redisTemplate;

    @Mock
    private KafkaTemplate<String, Object> kafkaTemplate;

    @Mock
    private ValueOperations<String, Object> valueOperations;

    @InjectMocks
    private ProgressPublisher publisher;

    /** Kafka 发送成功： CompletableFuture 携带真实的 SendResult（whenComplete 会读 recordMetadata） */
    private void stubKafkaSuccess() {
        org.apache.kafka.clients.producer.RecordMetadata metadata =
                org.mockito.Mockito.mock(org.apache.kafka.clients.producer.RecordMetadata.class);
        given(metadata.partition()).willReturn(0);
        given(metadata.offset()).willReturn(1L);

        @SuppressWarnings("unchecked")
        SendResult<String, Object> sendResult = org.mockito.Mockito.mock(SendResult.class);
        given(sendResult.getRecordMetadata()).willReturn(metadata);

        given(kafkaTemplate.send(anyString(), anyString(), org.mockito.ArgumentMatchers.any()))
                .willReturn(java.util.concurrent.CompletableFuture.completedFuture(sendResult));
    }

    @Test
    @DisplayName("TC-01 完成事件必须发到 planning.events（修复前只打日志）")
    void publishCompletedEvent_shouldSendToKafka() {
        stubKafkaSuccess();

        publisher.publishCompletedEvent("T1", "TRIP1", "V1", "U1", "V2", Map.of("algorithm", "LLM"));

        ArgumentCaptor<Map<String, Object>> event = ArgumentCaptor.forClass(Map.class);
        org.mockito.Mockito.verify(kafkaTemplate).send(eq(TOPIC), eq("TRIP1"), event.capture());
        assertThat(event.getValue())
                .containsEntry("eventType", "PLANNING_COMPLETED")
                .containsEntry("taskId", "T1")
                .containsEntry("tripId", "TRIP1")
                .containsEntry("resultVersionId", "V2");
    }

    @Test
    @DisplayName("TC-02 失败事件必须发到 planning.events")
    void publishFailedEvent_shouldSendToKafka() {
        stubKafkaSuccess();

        publisher.publishFailedEvent("T1", "TRIP1", "V1", "U1", "LLM 超时", true);

        ArgumentCaptor<Map<String, Object>> event = ArgumentCaptor.forClass(Map.class);
        org.mockito.Mockito.verify(kafkaTemplate).send(eq(TOPIC), eq("TRIP1"), event.capture());
        assertThat(event.getValue())
                .containsEntry("eventType", "PLANNING_FAILED")
                .containsEntry("errorMessage", "LLM 超时")
                .containsEntry("retryable", true);
    }

    @Test
    @DisplayName("TC-03 重规划必须保留 REPLAN_COMPLETED 事件类型（消费方按类型分支）")
    void replanCompleted_shouldUseReplanEventType() {
        stubKafkaSuccess();

        publisher.publishCompletedEvent(ProgressPublisher.REPLAN_COMPLETED,
                "T2", "TRIP2", "V1", "U2", "V2", Map.of());

        ArgumentCaptor<Map<String, Object>> event = ArgumentCaptor.forClass(Map.class);
        org.mockito.Mockito.verify(kafkaTemplate).send(eq(TOPIC), eq("TRIP2"), event.capture());
        assertThat(event.getValue()).containsEntry("eventType", "REPLAN_COMPLETED");
    }

    @Test
    @DisplayName("TC-04 重规划失败使用 REPLAN_FAILED")
    void replanFailed_shouldUseReplanEventType() {
        stubKafkaSuccess();

        publisher.publishFailedEvent(ProgressPublisher.REPLAN_FAILED,
                "T2", "TRIP2", "V1", "U2", "求解失败", false);

        ArgumentCaptor<Map<String, Object>> event = ArgumentCaptor.forClass(Map.class);
        org.mockito.Mockito.verify(kafkaTemplate).send(eq(TOPIC), eq("TRIP2"), event.capture());
        assertThat(event.getValue())
                .containsEntry("eventType", "REPLAN_FAILED")
                .containsEntry("retryable", false);
    }

    @Test
    @DisplayName("TC-05 stats / error 为 null 时不得抛异常（Map.of 不接受 null）")
    void nullArguments_shouldNotThrow() {
        stubKafkaSuccess();

        publisher.publishCompletedEvent("T3", "TRIP3", "V1", "U3", "V2", null);
        publisher.publishFailedEvent("T3", "TRIP3", "V1", "U3", null, false);

        org.mockito.Mockito.verify(kafkaTemplate, org.mockito.Mockito.times(2))
                .send(eq(TOPIC), eq("TRIP3"), org.mockito.ArgumentMatchers.any(Map.class));
    }

    @Test
    @DisplayName("TC-06 Kafka 抛异常时不得中断规划主流程（结果已落库，只记录）")
    void kafkaFailure_shouldNotPropagate() {
        given(kafkaTemplate.send(anyString(), anyString(), org.mockito.ArgumentMatchers.any()))
                .willThrow(new IllegalStateException("Kafka 不可用"));

        publisher.publishCompletedEvent("T4", "TRIP4", "V1", "U4", "V2", Map.of());

        // 未抛出即为通过：事件发送失败不应让已落库的结果回滚
    }
}
