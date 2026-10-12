package com.tripplanner.worker.service;

import com.tripplanner.common.messaging.PlanningTaskKeys;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.kafka.core.KafkaTemplate;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-030：进度 / 事件消息必须携带归属用户 userId。
 *
 * <p>取证（修复前）：{@code publishProgress} 的发布体是
 * {@code Map.of("taskId","tripId","percent","stage","message","timestamp")} —— 没有 userId；
 * 完成 / 失败事件同样没有。notification-service 的 {@code ProgressEventListener} 取
 * {@code progress.getData().get("userId")}，而 data 本身就是 null，于是 100% 命中
 * {@code userId == null} 分支丢弃 —— 用户永远收不到任何进度推送。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ProgressPublisherUserIdTest {

    @Mock
    private RedisTemplate<String, Object> redisTemplate;

    @Mock
    private ValueOperations<String, Object> valueOperations;

    @Mock
    private KafkaTemplate<String, Object> kafkaTemplate;

    @InjectMocks
    private ProgressPublisher publisher;

    @org.junit.jupiter.api.BeforeEach
    void stubRedis() {
        given(redisTemplate.opsForValue()).willReturn(valueOperations);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> capturedProgress() {
        ArgumentCaptor<Object> body = ArgumentCaptor.forClass(Object.class);
        verify(redisTemplate).convertAndSend(anyString(), body.capture());
        return (Map<String, Object>) body.getValue();
    }

    @Test
    @DisplayName("进度消息体必须带 userId（修复前完全没有这个字段，下游 100% 丢弃）")
    void progressPayloadCarriesUserId() {
        publisher.publishProgress("T1", "TR1", "U1", 40, "LLM_PLAN", "AI生成完整行程");

        Map<String, Object> progress = capturedProgress();
        assertThat(progress)
                .containsEntry(PlanningTaskKeys.USER_ID_FIELD, "U1")
                .containsEntry("taskId", "T1")
                .containsEntry("percent", 40);
    }

    @Test
    @DisplayName("发布到 PlanningTaskKeys.PROGRESS_CHANNEL：订阅端按同一个常量订阅，字面值不能各写一份")
    void progressIsPublishedToAgreedChannel() {
        publisher.publishProgress("T1", "TR1", "U1", 5, "PARSE_INPUT", "解析输入数据");

        verify(redisTemplate).convertAndSend(eq(PlanningTaskKeys.PROGRESS_CHANNEL), any());
    }

    @Test
    @DisplayName("userId 为 null 时消息体写空串而不是 NPE（Map.of 不接受 null）")
    void nullUserIdIsTolerated() {
        publisher.publishProgress("T1", "TR1", null, 5, "PARSE_INPUT", "解析输入数据");

        assertThat(capturedProgress()).containsEntry(PlanningTaskKeys.USER_ID_FIELD, "");
    }

    @Test
    @DisplayName("完成事件必须带 userId（否则 notification-service 无法确定推送目标，整批进死信）")
    void completedEventCarriesUserId() {
        publisher.publishCompletedEvent("T1", "TRIP1", "V1", "U1", "V2", Map.of("algorithm", "LLM"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> event = ArgumentCaptor.forClass(Map.class);
        verify(kafkaTemplate).send(eq("planning.events"), eq("TRIP1"), event.capture());
        assertThat(event.getValue()).containsEntry(PlanningTaskKeys.USER_ID_FIELD, "U1");
    }

    @Test
    @DisplayName("失败事件必须带 userId")
    void failedEventCarriesUserId() {
        publisher.publishFailedEvent("T1", "TRIP1", "V1", "U1", "LLM 超时", true);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> event = ArgumentCaptor.forClass(Map.class);
        verify(kafkaTemplate).send(eq("planning.events"), eq("TRIP1"), event.capture());
        assertThat(event.getValue())
                .containsEntry(PlanningTaskKeys.USER_ID_FIELD, "U1")
                .containsEntry("retryable", true);
    }

    @Test
    @DisplayName("Kafka 发送前先落 Redis：进度键与 trip→task 映射照旧写入")
    void redisSideEffectsAreUnchanged() {
        given(redisTemplate.opsForValue()).willReturn(valueOperations);

        publisher.publishProgress("T1", "TR1", "U1", 90, "PERSIST", "保存规划结果");

        verify(valueOperations).set(eq("planning:progress:T1"), any(), eq(2L), any());
        verify(valueOperations).set(eq("planning:trip:TR1:taskId"), eq("T1"), eq(2L), any());
    }
}
