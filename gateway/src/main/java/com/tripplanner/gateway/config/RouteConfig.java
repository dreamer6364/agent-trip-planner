package com.tripplanner.gateway.config;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.cloud.gateway.filter.ratelimit.RateLimiter;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;

/**
 * 网关路由配置
 * 定义所有微服务的路由规则、谓词、过滤器
 *
 * 每条路由注入 X-Internal-Token（来源 ${GATEWAY_INTERNAL_TOKEN}，禁止硬编码），
 * 供下游 GatewayHeaderAuthFilter 校验请求确实来自网关（ISSUE-001）。
 *
 * <p>ISSUE-005：每条路由同时挂载 requestRateLimiter —— 此前 {@link RateLimiterConfig}
 * 定义的限流器与 KeyResolver 全是死代码，application.yml 里配好的 auth 10/s 从未生效。
 * 选用规则：</p>
 * <ul>
 *   <li>{@code auth-service}：auth 限流器（10/s）+ authKeyResolver（auth:{ip}:{path}），
 *       直指密码爆破面（与 ISSUE-024 的失败计数互补）；</li>
 *   <li>{@code trip-service} / {@code plan-service}（含 /api/agent/**）：api 限流器（50/s）
 *       + userKeyResolver —— 登录用户走 user 维度，未登录回退 IP 维度，抑制 AI 规划接口的成本放大；</li>
 *   <li>{@code notification-service} / {@code ws-planning}：默认限流器（100/s）+ ipKeyResolver。</li>
 * </ul>
 *
 * <p>注意：default-filters 只对 YAML 路由生效，Java DSL 路由（本文件）必须逐条挂载。</p>
 *
 * 路由目标使用直接 URI (非 lb://)，适用于无服务发现的单机/少量节点部署；
 * 各下游地址通过 {@code gateway.downstream.*.url} 注入，默认值保持原有 localhost 端口，
 * 测试可覆盖为本地 stub，避免依赖真实下游。生产环境如需服务发现，改为 lb://service-name 即可。
 * 响应超时通过 application.yml 中 spring.cloud.gateway.httpclient.response-timeout 配置
 */
@Configuration
public class RouteConfig {

    @Bean
    public RouteLocator customRouteLocator(RouteLocatorBuilder builder,
                                           @Value("${gateway.internal-token:}") String internalToken,
                                           @Value("${gateway.downstream.trip.url:http://localhost:8082}") String tripUrl,
                                           @Value("${gateway.downstream.auth.url:http://localhost:8081}") String authUrl,
                                           @Value("${gateway.downstream.plan.url:http://localhost:8083}") String planUrl,
                                           @Value("${gateway.downstream.notification.url:http://localhost:8085}") String notificationUrl,
                                           @Value("${gateway.downstream.ws.url:http://localhost:8085}") String wsUrl,
                                           @Qualifier("authRateLimiter") RateLimiter authRateLimiter,
                                           @Qualifier("authKeyResolver") KeyResolver authKeyResolver,
                                           @Qualifier("apiRateLimiter") RateLimiter apiRateLimiter,
                                           @Qualifier("userKeyResolver") KeyResolver userKeyResolver,
                                           @Qualifier("defaultRateLimiter") RateLimiter defaultRateLimiter,
                                           @Qualifier("ipKeyResolver") KeyResolver ipKeyResolver) {
        return builder.routes()
                // ISSUE-010：/api/internal/** 是服务间专用接口（worker 直连 trip-service 调用），
                // 此前与 /api/trips/** 同路由对外暴露 —— 任何带合法 JWT 的用户都能打进来。
                // 这里显式拒绝，且必须排在 trip-service 路由之前（路由按定义顺序匹配）
                .route("internal-deny", r -> r
                        .path("/api/internal/**")
                        .filters(f -> f.setStatus(HttpStatus.NOT_FOUND))
                        .uri("no://op")
                )
                .route("trip-service", r -> r
                        .path("/api/trips/**")
                        .filters(f -> f.addRequestHeader("X-Gateway-Service", "trip")
                                .addRequestHeader("X-Internal-Token", internalToken)
                                .requestRateLimiter(c -> c.setRateLimiter(apiRateLimiter)
                                        .setKeyResolver(userKeyResolver)
                                        .setStatusCode(HttpStatus.TOO_MANY_REQUESTS)))
                        .uri(tripUrl)
                )
                .route("auth-service", r -> r
                        .path("/api/auth/**")
                        .filters(f -> f.addRequestHeader("X-Gateway-Service", "auth")
                                .addRequestHeader("X-Internal-Token", internalToken)
                                .requestRateLimiter(c -> c.setRateLimiter(authRateLimiter)
                                        .setKeyResolver(authKeyResolver)
                                        .setStatusCode(HttpStatus.TOO_MANY_REQUESTS)))
                        .uri(authUrl)
                )
                .route("plan-service", r -> r
                        .path("/api/plan/**", "/api/agent/**")
                        .filters(f -> f.addRequestHeader("X-Gateway-Service", "plan")
                                .addRequestHeader("X-Internal-Token", internalToken)
                                .requestRateLimiter(c -> c.setRateLimiter(apiRateLimiter)
                                        .setKeyResolver(userKeyResolver)
                                        .setStatusCode(HttpStatus.TOO_MANY_REQUESTS)))
                        .uri(planUrl)
                )
                .route("notification-service", r -> r
                        .path("/api/notifications/**", "/api/ws-test/**")
                        .filters(f -> f.addRequestHeader("X-Gateway-Service", "notification")
                                .addRequestHeader("X-Internal-Token", internalToken)
                                .requestRateLimiter(c -> c.setRateLimiter(defaultRateLimiter)
                                        .setKeyResolver(ipKeyResolver)
                                        .setStatusCode(HttpStatus.TOO_MANY_REQUESTS)))
                        .uri(notificationUrl)
                )
                .route("ws-planning", r -> r
                        .path("/ws/**")
                        .filters(f -> f.addRequestHeader("X-Gateway-Service", "notification")
                                .addRequestHeader("X-Internal-Token", internalToken)
                                .requestRateLimiter(c -> c.setRateLimiter(defaultRateLimiter)
                                        .setKeyResolver(ipKeyResolver)
                                        .setStatusCode(HttpStatus.TOO_MANY_REQUESTS)))
                        .uri(wsUrl)
                )
                .build();
    }
}
