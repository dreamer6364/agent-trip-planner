package com.tripplanner.notification.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.common.messaging.NonRetryableMessageException;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.notification.service.NotificationService;
import com.tripplanner.notification.service.WebSocketSessionManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.kafka.support.Acknowledgment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-029：规划事件消费失败不再被 {@code catch} 吞掉，也不再静默 ack 丢弃。
 *
 * <p>修复前的 {@code catch} 里只有一行 {@code log.error} 加一句"不 ack，让 Kafka 重试"的
 * 注释 —— 既没有重试上限也没有死信，失败事件等于消失。
 * {@code switch (eventType)} 遇到 null 还会直接 NPE，同样被这个 catch 吞掉。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PlanningEventConsumerDlqTest {

    @Mock
    private WebSocketSessionManager sessionManager;
    @Mock
    private NotificationService notificationService;
    @Mock
    private Acknowledgment ack;

    private PlanningEventConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new PlanningEventConsumer(sessionManager, notificationService, new JsonUtils(new ObjectMapper()));
    }

    private static Map<String, Object> event(String eventType, String userId) {
        return Map.of(
                "eventType", eventType == null ? "" : eventType,
                "taskId", "T1",
                "tripId", "TR1",
                "versionId", "V1",
                "userId", userId == null ? "" : userId,
                "resultVersionId", "V2",
                "solverStats", Map.of("algorithm", "LLM-ITINERARY"));
    }

    @Test
    @DisplayName("eventType 缺失：不再 switch(null) 抛 NPE，而是明确进死信")
    void missingEventTypeGoesToDlq() {
        Map<String, Object> e = new java.util.HashMap<>(event("PLANNING_COMPLETED", "U1"));
        e.remove("eventType");

        assertThatThrownBy(() -> consumer.handlePlanningEvent(e, ack))
                .isInstanceOf(NonRetryableMessageException.class)
                .hasMessageContaining("eventType");

        verify(ack, never()).acknowledge();
        verify(sessionManager, never()).sendToUser(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("事件体为 null（反序列化失败）：一步进死信")
    void nullEventGoesToDlq() {
        assertThatThrownBy(() -> consumer.handlePlanningEvent(null, ack))
                .isInstanceOf(NonRetryableMessageException.class)
                .hasMessageContaining("planning.events");

        verify(ack, never()).acknowledge();
    }

    @Test
    @DisplayName("缺少 userId：无法确定推送目标，进死信而不是静默丢弃（上游未写 userId 由 ISSUE-030 跟踪）")
    void missingUserIdGoesToDlq() {
        Map<String, Object> e = new java.util.HashMap<>(event("PLANNING_COMPLETED", null));
        e.remove("userId");

        assertThatThrownBy(() -> consumer.handlePlanningEvent(e, ack))
                .isInstanceOf(NonRetryableMessageException.class)
                .hasMessageContaining("userId");

        verify(ack, never()).acknowledge();
    }

    @Test
    @DisplayName("处理过程中的异常不再被 catch 吞掉：原样抛给容器，由它决定重试/死信")
    void processingFailureIsRethrown() {
        willThrow(new IllegalStateException("Redis 不可用"))
                .given(notificationService).createAndPush(anyString(), anyString(), anyString(), anyString(), any(), anyString());

        assertThatThrownBy(() -> consumer.handlePlanningEvent(event("PLANNING_COMPLETED", "U1"), ack))
                .isInstanceOf(IllegalStateException.class);

        verify(ack, never()).acknowledge();
    }

    @Test
    @DisplayName("正常事件照常 ack：错误处理不应影响成功路径")
    void successfulEventIsAcked() {
        given(notificationService.createAndPush(anyString(), anyString(), anyString(), anyString(), any(), anyString()))
                .willReturn(null);

        consumer.handlePlanningEvent(event("PLANNING_COMPLETED", "U1"), ack);

        verify(ack).acknowledge();
    }
}
