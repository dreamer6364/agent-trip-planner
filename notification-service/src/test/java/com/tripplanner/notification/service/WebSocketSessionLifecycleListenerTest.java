package com.tripplanner.notification.service;

import com.tripplanner.notification.config.JwtHandshakeInterceptor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.messaging.Message;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.web.socket.messaging.SessionConnectEvent;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

import java.util.HashMap;
import java.util.Map;

import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-030：会话连接 / 断开必须登记进在线表。
 *
 * <p>取证（修复前）：{@code WebSocketSessionManager.registerSession} 全仓 grep 无调用点 ——
 * 没有任何 {@code SessionConnectEvent} / {@code SessionDisconnectEvent} 监听器。
 * 在线表 {@code userSessions} 恒空 → {@code isUserOnline()} 恒 false →
 * 「用户在线才推送」的分支永远走不到。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WebSocketSessionLifecycleListenerTest {

    private static final String USER_ID = "U1";
    private static final String SESSION_ID = "sess-1";

    @Mock
    private WebSocketSessionManager sessionManager;

    @InjectMocks
    private WebSocketSessionLifecycleListener listener;

    private static Message<byte[]> stompMessage(StompCommand command, String sessionId, Map<String, Object> attrs) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(command);
        accessor.setSessionId(sessionId);
        if (attrs != null) {
            accessor.setSessionAttributes(new HashMap<>(attrs));
        }
        accessor.setLeaveMutable(true);
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    private static Map<String, Object> boundIdentity() {
        return Map.of(JwtHandshakeInterceptor.SESSION_ATTR_USER_ID, USER_ID);
    }

    @Test
    @DisplayName("连接建立：握手阶段绑定的已验签身份登记进在线表（修复前无人登记）")
    void connectedRegistersSession() {
        listener.onSessionConnect(new SessionConnectEvent(this,
                stompMessage(StompCommand.CONNECT, SESSION_ID, boundIdentity())));

        verify(sessionManager).registerSession(USER_ID, SESSION_ID);
    }

    @Test
    @DisplayName("断开连接：注销会话，避免在线数只增不减")
    void disconnectedUnregistersSession() {
        listener.onSessionDisconnected(new SessionDisconnectEvent(this,
                stompMessage(StompCommand.DISCONNECT, SESSION_ID, boundIdentity()), SESSION_ID,
                org.springframework.web.socket.CloseStatus.NORMAL));

        verify(sessionManager).unregisterSession(USER_ID, SESSION_ID);
    }

    @Test
    @DisplayName("多设备：两个会话各自登记，互不覆盖")
    void multipleSessionsAreRegisteredIndependently() {
        listener.onSessionConnect(new SessionConnectEvent(this,
                stompMessage(StompCommand.CONNECT, "sess-a", boundIdentity())));
        listener.onSessionConnect(new SessionConnectEvent(this,
                stompMessage(StompCommand.CONNECT, "sess-b", boundIdentity())));

        verify(sessionManager).registerSession(USER_ID, "sess-a");
        verify(sessionManager).registerSession(USER_ID, "sess-b");
    }

    @Test
    @DisplayName("会话属性里没有已验签身份：fail-closed 不登记（握手阶段就该被拒的会话）")
    void unauthenticatedSessionIsNotRegistered() {
        listener.onSessionConnect(new SessionConnectEvent(this,
                stompMessage(StompCommand.CONNECT, SESSION_ID, new HashMap<>())));

        verify(sessionManager, never()).registerSession(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    @DisplayName("断连帧拿不到会话属性时：按 sessionId 反查 Redis，仍然要注销（否则留下幽灵会话）")
    void disconnectFallsBackToSessionLookup() {
        org.mockito.BDDMockito.given(sessionManager.getUserIdBySession(SESSION_ID)).willReturn(USER_ID);

        listener.onSessionDisconnected(new SessionDisconnectEvent(this,
                stompMessage(StompCommand.DISCONNECT, SESSION_ID, new HashMap<>()), SESSION_ID,
                org.springframework.web.socket.CloseStatus.NORMAL));

        verify(sessionManager).unregisterSession(USER_ID, SESSION_ID);
    }
}
