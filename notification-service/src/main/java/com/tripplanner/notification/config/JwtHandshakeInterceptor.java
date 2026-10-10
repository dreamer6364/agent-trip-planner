package com.tripplanner.notification.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import java.security.Principal;
import java.util.Map;
import java.util.Set;

/**
 * JWT 握手拦截器 + STOMP 入站鉴权拦截器
 *
 * <p><b>认证</b>：身份一律在 HTTP 握手阶段绑定 —— 从 Query Parameter {@code /ws/notify?token=xxx}
 * 或 {@code Authorization: Bearer xxx} 头取得令牌，交给 {@link JwtDecoder} 做 RSA 验签
 * （ISSUE-003 之前是手写 base64 解 payload、完全不验签，可自造令牌冒充任意用户）。
 * 验签通过后 userId 写入 WebSocket 会话属性，供后续 STOMP 帧鉴权使用。</p>
 *
 * <p><b>授权</b>：本拦截器已注册到 SIMP 入站通道（ISSUE-003 之前 {@code registration.interceptors()}
 * 是无参取值器调用，等于没有任何拦截器），对 CONNECT / SUBSCRIBE / SEND 做鉴权：</p>
 * <ul>
 *   <li>CONNECT：必须有握手绑定的已验签身份，否则拒绝；</li>
 *   <li>SUBSCRIBE：仅放行 {@code /user/queue/**}、{@code /user/topic/**}、
 *       与本会话 sessionId 一致的 {@code /user/{sessionId}/**}，以及公共广播频道；
 *       跨用户私有队列 {@code /user/{他人sessionId}/**} 与任意 {@code /queue/**} 一律拒绝；</li>
 *   <li>SEND：本服务当前不存在任何客户端到服务端的消息处理端点，fail-closed 直接拒绝。</li>
 * </ul>
 *
 * <p>令牌一律在握手阶段校验且不再接受 STOMP CONNECT 帧内的令牌，避免同一会话在连接建立后切换身份。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class JwtHandshakeInterceptor implements HandshakeInterceptor, ChannelInterceptor {

    /** 握手绑定的用户身份 attribute key */
    public static final String SESSION_ATTR_USER_ID = "userId";

    /** 私有目的地前缀 */
    private static final String USER_DESTINATION_PREFIX = "/user/";

    /**
     * 允许已认证用户订阅的公共广播频道（系统公告等，不含任何用户私有数据）
     */
    static final Set<String> PUBLIC_BROADCAST_DESTINATIONS = Set.of("/topic/system");

    private final JwtDecoder jwtDecoder;

    /**
     * ISSUE-026：验签通过 ≠ 会话还在。登出 / 改密之后令牌在密码学上依旧有效，
     * 必须查一次吊销名单，否则 HTTP 侧封了、WebSocket 侧照样能收推送。
     */
    private final TokenRevocationChecker revocationChecker;

    // ===== HandshakeInterceptor (HTTP 握手阶段) =====

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        // 从 Query Parameter 获取 token
        String token = extractTokenFromQuery(request.getURI().getRawQuery());

        if (!StringUtils.hasText(token)) {
            // 尝试从 Header 获取 (某些客户端支持)
            String authHeader = request.getHeaders().getFirst("Authorization");
            token = extractTokenFromHeader(authHeader);
        }

        if (!StringUtils.hasText(token)) {
            log.warn("WebSocket 握手失败: 缺少 JWT Token");
            response.setStatusCode(org.springframework.http.HttpStatus.UNAUTHORIZED);
            return false;
        }

        String userId = verifyAndExtractUserId(token);
        if (userId == null) {
            log.warn("WebSocket 握手失败: Token 未通过验签或缺少 sub / exp");
            response.setStatusCode(org.springframework.http.HttpStatus.UNAUTHORIZED);
            return false;
        }

        // 将 userId 存入会话属性，后续 STOMP 帧据此鉴权（不放令牌本体，避免会话属性泄露凭据）
        attributes.put(SESSION_ATTR_USER_ID, userId);

        log.debug("WebSocket 握手成功: userId={}", userId);
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
        // 握手后清理
    }

    // ===== ChannelInterceptor (STOMP 消息阶段) =====

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);

        if (accessor == null) {
            return message;
        }

        String userId = resolveUserId(accessor);

        StompCommand command = accessor.getCommand();
        if (command == null) {
            return message;
        }

        // 注意：Spring 6.0/6.1 在没有注册 ImmutableMessageChannelInterceptor 的情况下，
        // StompSubProtocolHandler 会在入站消息进入拦截器链之前调用 setImmutable()，
        // 此处若执行 accessor.setUser(...) 会抛 IllegalStateException("Already immutable")。
        // 因此身份一律取自握手阶段写入的会话属性（会话私有，不可被客户端伪造），不再改写消息头。
        switch (command) {
            case CONNECT -> {
                if (!StringUtils.hasText(userId)) {
                    log.warn("STOMP CONNECT 被拒绝: 缺少已验签身份, sessionId={}", accessor.getSessionId());
                    throw new AccessDeniedException("STOMP CONNECT 缺少已验签身份");
                }
                log.debug("STOMP CONNECT 鉴权通过: userId={}, sessionId={}", userId, accessor.getSessionId());
            }
            case SUBSCRIBE -> authorizeSubscribe(accessor, userId);
            case SEND -> {
                // 本服务未提供任何 @MessageMapping 入口，fail-closed：拒绝客户端到服务端的消息
                log.warn("STOMP SEND 被拒绝: userId={}, destination={}", userId, accessor.getDestination());
                throw new AccessDeniedException("服务端未开放 STOMP 发送通道");
            }
            default -> {
                // 其余命令 (DISCONNECT / ACK / 心跳等) 无需授权判断
            }
        }

        return message;
    }

    @Override
    public void postSend(Message<?> message, MessageChannel channel, boolean sent) {
        // 发送后处理
    }

    @Override
    public void afterSendCompletion(Message<?> message, MessageChannel channel, boolean sent, Exception ex) {
        // 完成回调
    }

    // ===== 鉴权辅助 =====

    /**
     * 取出当前会话的身份：优先握手阶段写入的会话属性（已验签），回退 Principal。
     *
     * <p>会话属性只能由 {@link #beforeHandshake} 写入，客户端无法通过任何 STOMP 帧篡改，
     * 因此以它为准；Principal 仅作为「握手经网关身份头认证、但请求未带 JWT」场景的补充来源。</p>
     */
    private String resolveUserId(StompHeaderAccessor accessor) {
        Map<String, Object> sessionAttributes = accessor.getSessionAttributes();
        Object bound = sessionAttributes != null ? sessionAttributes.get(SESSION_ATTR_USER_ID) : null;
        if (bound != null && StringUtils.hasText(bound.toString())) {
            return bound.toString();
        }
        Principal principal = accessor.getUser();
        return principal != null ? principal.getName() : null;
    }

    /**
     * SUBSCRIBE 授权：未认证一律拒绝；目的地按白名单放行。
     */
    private void authorizeSubscribe(StompHeaderAccessor accessor, String userId) {
        String destination = accessor.getDestination();

        if (!StringUtils.hasText(userId)) {
            log.warn("订阅被拒绝: 未认证会话, destination={}", destination);
            throw new AccessDeniedException("未认证的会话禁止订阅");
        }

        if (!isDestinationAllowed(destination, accessor.getSessionId())) {
            log.warn("订阅被拒绝: userId={}, sessionId={}, destination={}", userId, accessor.getSessionId(), destination);
            throw new AccessDeniedException("不允许订阅目标: " + destination);
        }

        log.debug("订阅放行: userId={}, sessionId={}, destination={}", userId, accessor.getSessionId(), destination);
    }

    /**
     * 目的地放行规则：
     * <ol>
     *   <li>公共广播频道白名单（当前仅 {@code /topic/system}）；</li>
     *   <li>{@code /user/queue/**} 与 {@code /user/topic/**}：Spring 会按会话路由，天然私有，放行；</li>
     *   <li>{@code /user/{sessionId}/**}：仅当 sessionId 与当前会话一致时放行，
     *       防止直接订阅他人已解析的私有队列 {@code /user/{他人sessionId}/queue/progress}；</li>
     *   <li>其余目的地（含裸 {@code /queue/**}、任意 {@code /topic/**}）一律拒绝。</li>
     * </ol>
     * 任务维度 {@code /topic/tasks/{taskId}} 这类目的地当前不存在；若将来引入，
     * 必须在此方法中加入「按 plan-service 校验 taskId 归属」的分支，不得直接放行。
     */
    static boolean isDestinationAllowed(String destination, String sessionId) {
        if (!StringUtils.hasText(destination)) {
            return false;
        }
        if (PUBLIC_BROADCAST_DESTINATIONS.contains(destination)) {
            return true;
        }
        if (!destination.startsWith(USER_DESTINATION_PREFIX)) {
            return false;
        }

        String tail = destination.substring(USER_DESTINATION_PREFIX.length());
        if (tail.startsWith("queue/") || tail.startsWith("topic/")) {
            return true;
        }

        // /user/{sessionId}/... 直连形式：只允许本会话
        int slash = tail.indexOf('/');
        String head = slash > 0 ? tail.substring(0, slash) : tail;
        return StringUtils.hasText(sessionId) && head.equals(sessionId);
    }

    // ===== 令牌解析 =====

    private String extractTokenFromQuery(String rawQuery) {
        if (!StringUtils.hasText(rawQuery)) {
            return null;
        }
        String token = UriComponentsBuilder.newInstance()
                .query(rawQuery)
                .build()
                .getQueryParams()
                .getFirst("token");
        return StringUtils.hasText(token) ? token : null;
    }

    private String extractTokenFromHeader(String authHeader) {
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            return authHeader.substring(7);
        }
        return null;
    }

    /**
     * 验签并提取 userId：任何异常一律返回 null（fail-closed），日志不输出令牌内容。
     */
    private String verifyAndExtractUserId(String token) {
        if (!StringUtils.hasText(token)) {
            return null;
        }
        try {
            Jwt jwt = jwtDecoder.decode(token);
            String subject = jwt.getSubject();
            if (!StringUtils.hasText(subject)) {
                log.warn("WebSocket JWT 缺少 sub 声明");
                return null;
            }
            // ISSUE-026：令牌没过期也不能说明用户还在线 —— 他可能已经登出了
            if (revocationChecker != null && revocationChecker.isRevoked(jwt)) {
                log.warn("WebSocket 握手失败: 令牌已被吊销（用户已登出或改密），userId={}", subject);
                return null;
            }
            // ISSUE-028：改密之后用户此前签发的整批令牌都要作废。这里不查的话，
            // HTTP 侧已经把攻击者挡住了，WS 推送通道还在继续给他推数据
            if (revocationChecker != null && revocationChecker.isStaleGeneration(jwt)) {
                log.warn("WebSocket 握手失败: 令牌代次已落后（用户已改密或退出所有设备），userId={}", subject);
                return null;
            }
            return subject;
        } catch (Exception e) {
            log.debug("WebSocket JWT 验签失败: {}", e.getMessage());
            return null;
        }
    }

    /**
     * STOMP Principal 适配
     */
    public static class StompPrincipal implements Principal {
        private final String name;

        public StompPrincipal(String name) {
            this.name = name;
        }

        @Override
        public String getName() {
            return name;
        }
    }
}
