package com.tripplanner.notification.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.util.StringUtils;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.server.support.DefaultHandshakeHandler;

import java.security.Principal;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * WebSocket STOMP 配置
 * 启用消息代理、配置端点、拦截器
 *
 * <p>ISSUE-003：{@code setAllowedOriginPatterns} 由硬编码 {@code "*"} 改为从
 * {@code websocket.allowed-origins} 读取白名单（通配符一律忽略），并把
 * {@link JwtHandshakeInterceptor} 真正注册到 SIMP 入站通道做订阅鉴权
 * （此前 {@code registration.interceptors()} 是无参取值器调用，拦截器从未生效）。</p>
 */
@Slf4j
@Configuration
@EnableWebSocketMessageBroker
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    private final JwtHandshakeInterceptor jwtHandshakeInterceptor;

    /** 允许的浏览器来源白名单，逗号分隔；留空则仅放行同源 */
    @Value("${websocket.allowed-origins:}")
    private String allowedOrigins;

    /**
     * 注意：{@code /user} 绝不能出现在 {@code enableSimpleBroker} 里（ISSUE-030）。
     *
     * <p>{@code /user} 是<b>用户目标前缀</b}，由 {@code UserDestinationMessageHandler} 负责解析：
     * 客户端订阅 {@code /user/queue/progress} 会被改写成 {@code /queue/progress-user{sessionId}}，
     * 服务端 {@code convertAndSendToUser} 同样按这个规则找目标。把它同时注册成 broker 目标前缀，
     * broker 就会先把 {@code /user/**} 认领走，两套目的地从此对不上 —— 结果是订阅注册在
     * {@code /user/queue/progress}、推送发往 {@code /queue/progress-user{...}}，消息落进空订阅。</p>
     *
     * <p>这类故障没有任何报错：broker 只是"没有订阅者"，日志干净、连接正常、用户在线，
     * 客户端就是一条消息都收不到。端到端冒烟
     * {@code WebSocketPushEndToEndSmokeTest} 专门盯住这一点。</p>
     */
    @Override
    public void configureMessageBroker(MessageBrokerRegistry registry) {
        // 启用简单消息代理 (内存)
        // 生产环境建议使用 RabbitMQ/Redis 作为外部代理
        registry.enableSimpleBroker("/queue", "/topic");

        // 应用目标前缀
        registry.setApplicationDestinationPrefixes("/app");

        // 用户目标前缀 (私有队列)
        registry.setUserDestinationPrefix("/user");
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        // 主端点 (WebSocket)
        registry.addEndpoint("/ws/notify")
                .setAllowedOriginPatterns(parseAllowedOrigins(allowedOrigins))
                .addInterceptors(jwtHandshakeInterceptor)
                .setHandshakeHandler(authenticatedUserHandshakeHandler())
                .withSockJS(); // SockJS 降级支持
    }

    /**
     * 以握手阶段验签通过的 userId 作为会话 Principal（ISSUE-030）。
     *
     * <p>{@code /user/**} 是这么路由的：{@code convertAndSendToUser(userId, "/queue/progress", ...)}
     * 被解析成 {@code /user/{principalName}/queue/progress}，再按会话的 Principal 名字匹配。
     * <b>Principal 为空或名字对不上，消息就被静默丢弃</b> —— 没有异常、没有日志，
     * 客户端只是永远收不到。</p>
     *
     * <p>此前 Principal 只能靠 Spring Security 恰好给握手请求设好（网关转发 X-User-Id，
     * GatewayHeaderAuthFilter 再转成 Authentication）。这条链路上任一环节没设上
     * （绕过网关直连、网关漏转发、/ws 被改成 permitAll），所有推送都会无声消失 ——
     * 与本 issue 是同一类"静默归零"故障。这里改为直接采用握手阶段已验签的 userId，
     * 不再依赖外部是否恰好设置了 Principal；取不到时回退到框架默认行为。</p>
     */
    @Bean
    public DefaultHandshakeHandler authenticatedUserHandshakeHandler() {
        return new DefaultHandshakeHandler() {
            @Override
            protected Principal determineUser(ServerHttpRequest request, WebSocketHandler wsHandler,
                                              Map<String, Object> attributes) {
                Object userId = attributes.get(JwtHandshakeInterceptor.SESSION_ATTR_USER_ID);
                if (userId == null || !StringUtils.hasText(userId.toString())) {
                    return super.determineUser(request, wsHandler, attributes);
                }
                return new JwtHandshakeInterceptor.StompPrincipal(userId.toString());
            }
        };
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        // 入站鉴权：CONNECT / SUBSCRIBE / SEND 的身份验证与订阅授权
        registration.interceptors(jwtHandshakeInterceptor);
    }

    @Override
    public void configureClientOutboundChannel(ChannelRegistration registration) {
        // 出站拦截器 (如日志、监控)
        registration.interceptors();
    }

    /**
     * 解析来源白名单：trim、去尾部斜杠、去重；显式拒绝 {@code "*"} 通配，避免跨站 WebSocket 劫持。
     * 结果为空时返回空数组 —— Spring 退化为「仅同源」放行。
     */
    static String[] parseAllowedOrigins(String configuredOrigins) {
        Set<String> origins = new LinkedHashSet<>();
        if (StringUtils.hasText(configuredOrigins)) {
            for (String candidate : configuredOrigins.split(",")) {
                String origin = candidate.trim();
                if (!StringUtils.hasText(origin)) {
                    continue;
                }
                if ("*".equals(origin)) {
                    log.error("配置 websocket.allowed-origins 含通配符 '*'，已忽略该条目（禁止通配放行，防止跨站 WebSocket 劫持）");
                    continue;
                }
                while (origin.endsWith("/")) {
                    origin = origin.substring(0, origin.length() - 1);
                }
                origins.add(origin);
            }
        }
        if (origins.isEmpty()) {
            log.warn("未配置 websocket.allowed-origins，WebSocket 仅放行同源请求");
        }
        return origins.toArray(new String[0]);
    }
}
