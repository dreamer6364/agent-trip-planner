package com.tripplanner.notification.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.notification.dto.ProgressMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.connection.DefaultMessage;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-030：进度消息 → WebSocket 推送。
 *
 * <p>取证（修复前）：监听器取 {@code progress.getData().get("userId")}，而 planning-worker
 * 的发布体既没有 data 也没有 userId —— {@code userId == null} 是<b>唯一</b>的出口，
 * 每一条进度消息都被静默丢弃。加上监听器本身从未挂到 Redis 容器上（见
 * {@code RedisProgressListenerConfig}），实时推送功能等于从未上线。</p>
 */
@ExtendWith(MockitoExtension.class)
class ProgressEventListenerTest {

    private static final byte[] PATTERN = "planning:progress:channel".getBytes(StandardCharsets.UTF_8);

    @Mock
    private WebSocketSessionManager sessionManager;

    @Mock
    private NotificationService notificationService;

    @Mock
    private TaskUserResolver taskUserResolver;

    private ProgressEventListener listener;

    @BeforeEach
    void setUp() {
        listener = new ProgressEventListener(sessionManager, notificationService, taskUserResolver,
                new JsonUtils(new ObjectMapper()));
    }

    private DefaultMessage message(String json) {
        return new DefaultMessage("channel".getBytes(StandardCharsets.UTF_8),
                json.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("顶层带 userId：推送给该用户，并记下 taskId→userId 供后续兜底")
    void pushesWhenUserIdIsPresent() {
        listener.onMessage(message("""
                {"taskId":"T1","tripId":"TR1","userId":"U1","percent":40,"stage":"LLM_PLAN","message":"AI生成完整行程"}
                """), PATTERN);

        verify(sessionManager).sendToUser(eq("U1"), eq("/queue/progress"), any(ProgressMessage.class));
        verify(taskUserResolver).remember("T1", "U1");
    }

    @Test
    @DisplayName("老格式 userId 塞在 data 里：仍然能推出去")
    void fallsBackToDataUserId() {
        listener.onMessage(message("""
                {"taskId":"T1","percent":40,"data":{"userId":"U1"}}
                """), PATTERN);

        verify(sessionManager).sendToUser(eq("U1"), eq("/queue/progress"), any(ProgressMessage.class));
    }

    @Test
    @DisplayName("消息里没有 userId：按 taskId 兜底反查，查到就推")
    void fallsBackToTaskUserLookup() {
        given(taskUserResolver.resolve("T1")).willReturn("U1");

        listener.onMessage(message("""
                {"taskId":"T1","percent":40}
                """), PATTERN);

        verify(taskUserResolver).resolve("T1");
        verify(sessionManager).sendToUser(eq("U1"), eq("/queue/progress"), any(ProgressMessage.class));
    }

    @Test
    @DisplayName("三处都取不到 userId：不推送，且不创建通知（修复前这是唯一且必然的出口）")
    void dropsWhenUserCannotBeResolved() {
        listener.onMessage(message("""
                {"taskId":"T1","percent":40}
                """), PATTERN);

        verify(sessionManager, never()).sendToUser(anyString(), anyString(), any());
        verify(notificationService, never()).createAndPush(anyString(), anyString(), anyString(),
                anyString(), any(), anyString());
    }

    @Test
    @DisplayName("缺 taskId：连兜底反查都做不了，直接丢弃")
    void dropsWhenTaskIdMissing() {
        listener.onMessage(message("""
                {"percent":40,"userId":"U1"}
                """), PATTERN);

        verify(taskUserResolver, never()).resolve(anyString());
        verify(sessionManager, never()).sendToUser(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("关键节点（25/50/100）额外落一条持久化通知")
    void createsNotificationAtMilestones() {
        listener.onMessage(message("""
                {"taskId":"T1","userId":"U1","percent":100,"stage":"COMPLETED","message":"规划完成"}
                """), PATTERN);

        verify(notificationService).createAndPush(eq("U1"), eq("PROGRESS"), anyString(),
                anyString(), any(Map.class), eq("low"));
    }

    @Test
    @DisplayName("非关键节点（如 40%）不落通知，避免把通知表刷爆")
    void doesNotCreateNotificationForOrdinaryProgress() {
        listener.onMessage(message("""
                {"taskId":"T1","userId":"U1","percent":40,"stage":"LLM_PLAN","message":"AI生成完整行程"}
                """), PATTERN);

        verify(notificationService, never()).createAndPush(anyString(), anyString(), anyString(),
                anyString(), any(), anyString());
    }

    @Test
    @DisplayName("缺 stage / percent 的进度消息不得因 Map.of 的 null 约束变成 NPE")
    void missingFieldsDoNotBlowUp() {
        listener.onMessage(message("""
                {"taskId":"T1","userId":"U1","percent":50}
                """), PATTERN);

        verify(sessionManager).sendToUser(eq("U1"), eq("/queue/progress"), any(ProgressMessage.class));
        // message 缺失 → content 为 null；这里验证的是"没有 NPE、通知照样落库"
        verify(notificationService).createAndPush(eq("U1"), eq("PROGRESS"), anyString(),
                any(), any(Map.class), eq("low"));
    }
}
