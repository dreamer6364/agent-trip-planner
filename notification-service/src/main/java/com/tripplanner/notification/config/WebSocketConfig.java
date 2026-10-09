package com.tripplanner.notification.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.util.StringUtils;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

import java.util.LinkedHashSet;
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

    @Override
    public void configureMessageBroker(MessageBrokerRegistry registry) {
        // 启用简单消息代理 (内存)
        // 生产环境建议使用 RabbitMQ/Redis 作为外部代理
        registry.enableSimpleBroker("/queue", "/topic", "/user");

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
                .withSockJS(); // SockJS 降级支持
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
