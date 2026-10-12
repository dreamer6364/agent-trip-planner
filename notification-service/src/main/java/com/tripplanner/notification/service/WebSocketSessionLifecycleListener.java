package com.tripplanner.notification.service;

import com.tripplanner.notification.config.JwtHandshakeInterceptor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.Message;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.messaging.SessionConnectEvent;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

import java.security.Principal;
import java.util.Map;

/**
 * WebSocket 会话生命周期 → 在线表（ISSUE-030）。
 *
 * <p>{@link WebSocketSessionManager#registerSession} 此前<b>全仓没有任何调用点</b>：
 * 在线表 {@code userSessions} 恒空 → {@code isUserOnline()} 恒 false →
 * 所有"用户在线才推送"的分支永远走不到，WebSocket 实时推送功能等于从未上线。</p>
 *
 * <p>身份一律取自握手阶段写入的会话属性（{@link JwtHandshakeInterceptor#SESSION_ATTR_USER_ID}）——
 * 那是经过 RSA 验签 + 吊销/代次检查之后才写进去的，客户端无法通过任何 STOMP 帧篡改。
 * 这里不再重复验签（握手已经做过了），只做"取不到就拒绝登记"的 fail-closed。</p>
 *
 * <h3>为什么连的是 SessionConnectEvent（而不是 SessionConnectedEvent）</h3>
 * <p>身份写在<b>入站</b>消息的会话属性上：{@code SessionConnectEvent} 携带的是客户端发来的
 * CONNECT 帧，属性齐全；而 {@code SessionConnectedEvent} 携带的是服务端回出去的 CONNECTED 帧，
 * Spring 不会把 {@code simpSessionAttributes} 复制到出站消息上 —— 用它登记会永远取不到身份
 * （实测：握手成功、CONNECT 鉴权通过、订阅放行，但 Connected 事件里属性为空）。</p>
 *
 * <p>{@code SessionConnectEvent} 是 Spring 官方 presence 示例使用的配对：
 * 它与 {@code SessionDisconnectEvent} 严格一一对应，不会漏掉注销。
 * 未通过鉴权的 CONNECT 会先被 {@link JwtHandshakeInterceptor} 在入站通道上拦下，
 * 根本走不到这里，因此不会产生"登记了却没连上"的幽灵会话。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WebSocketSessionLifecycleListener {

    private final WebSocketSessionManager sessionManager;

    @EventListener
    public void onSessionConnect(SessionConnectEvent event) {
        register(event.getMessage());
    }

    @EventListener
    public void onSessionDisconnected(SessionDisconnectEvent event) {
        unregister(event.getMessage());
    }

    private void register(Message<byte[]> message) {
        StompHeaderAccessor accessor = accessorOf(message);
        String sessionId = accessor != null ? accessor.getSessionId() : null;
        String userId = resolveUserId(accessor, sessionId);

        if (sessionId == null || userId == null) {
            log.warn("会话未登记：握手阶段没有绑定已验签身份, sessionId={}", sessionId);
            return;
        }

        sessionManager.registerSession(userId, sessionId);
        log.info("WebSocket 会话已登记: userId={}, sessionId={}, 当前连接数={}",
                userId, sessionId, sessionManager.getUserSessionCount(userId));
    }

    private void unregister(Message<byte[]> message) {
        StompHeaderAccessor accessor = accessorOf(message);
        String sessionId = accessor != null ? accessor.getSessionId() : null;
        if (sessionId == null) {
            return;
        }
        String userId = resolveUserId(accessor, sessionId);
        if (userId == null) {
            log.warn("会话注销时无法确定用户（会话可能本就未登记）: sessionId={}", sessionId);
            return;
        }

        sessionManager.unregisterSession(userId, sessionId);
        log.info("WebSocket 会话已注销: userId={}, sessionId={}, 剩余连接数={}",
                userId, sessionId, sessionManager.getUserSessionCount(userId));
    }

    private StompHeaderAccessor accessorOf(Message<byte[]> message) {
        return message == null ? null : StompHeaderAccessor.wrap(message);
    }

    /**
     * 取身份：会话属性（握手写入，已验签）→ Principal → Redis 里的 sessionId 反查。
     *
     * <p>前两者在断连帧上有时取不到（会话属性可能已被清理），此时靠反查兜底，
     * 避免"连上了没登记"或"断开了没注销"留下的幽灵会话把在线数越堆越高。</p>
     */
    private String resolveUserId(StompHeaderAccessor accessor, String sessionId) {
        Map<String, Object> attributes = accessor != null ? accessor.getSessionAttributes() : null;
        if (attributes != null) {
            Object bound = attributes.get(JwtHandshakeInterceptor.SESSION_ATTR_USER_ID);
            if (bound != null && !bound.toString().isBlank()) {
                return bound.toString().trim();
            }
        }
        Principal principal = accessor != null ? accessor.getUser() : null;
        if (principal != null && principal.getName() != null && !principal.getName().isBlank()) {
            return principal.getName();
        }
        return sessionId == null ? null : sessionManager.getUserIdBySession(sessionId);
    }
}
