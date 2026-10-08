package com.tripplanner.gateway.filter;

import com.tripplanner.common.util.RequestIdUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.stream.Collectors;

/**
 * JWT 认证过滤器
 *
 * 职责（ISSUE-001 修复）：
 * <ol>
 *   <li>无条件剥离客户端传入的身份头（X-User-*）与内部令牌头（X-Internal-Token），
 *       伪造头一律不允许透传到下游；</li>
 *   <li>用 {@link ReactiveJwtDecoder} 验签后按 JWT claims 注入 X-User-*；
 *       验签失败/过期/无令牌时不注入任何身份头，按匿名继续（由 Security 决定是否 401）。</li>
 * </ol>
 *
 * 执行顺序：本过滤器（HIGHEST_PRECEDENCE+10）先于所有路由过滤器（index ≥ 0）执行，
 * 因此 RouteConfig 中 addRequestHeader 注入的 X-Internal-Token 不会被本过滤器剥离。
 *
 * @author TripForge Team
 * @since 1.38.1
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class JwtAuthenticationFilter implements GlobalFilter, Ordered {

    private final ReactiveJwtDecoder jwtDecoder;

    private static final String AUTH_HEADER = HttpHeaders.AUTHORIZATION;
    private static final String BEARER_PREFIX = "Bearer ";

    // 下游服务读取的 Header
    public static final String USER_ID_HEADER = "X-User-Id";
    public static final String USER_ROLES_HEADER = "X-User-Roles";
    public static final String USER_EMAIL_HEADER = "X-User-Email";
    public static final String USER_NAME_HEADER = "X-User-Name";
    /** 网关 → 下游的内部令牌头（真实值由 RouteConfig 各路由注入） */
    public static final String INTERNAL_TOKEN_HEADER = "X-Internal-Token";

    /** 客户端可伪造、必须在注入前剥离的头 */
    private static final List<String> CLIENT_SPOOFABLE_HEADERS = List.of(
            USER_ID_HEADER, USER_ROLES_HEADER, USER_EMAIL_HEADER, USER_NAME_HEADER, INTERNAL_TOKEN_HEADER);

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();

        // 1. 生成/透传 Request ID
        String requestId = request.getHeaders().getFirst(RequestIdUtils.HEADER_NAME);
        if (!StringUtils.hasText(requestId)) {
            requestId = RequestIdUtils.generateRequestId();
        }
        final String effectiveRequestId = requestId;

        // 2. 无条件剥离客户端身份头/内部令牌，再补齐公共头（RequestId / XFF / Authorization 透传）
        ServerHttpRequest.Builder builder = request.mutate().headers(headers -> {
            CLIENT_SPOOFABLE_HEADERS.forEach(headers::remove);
            headers.set(RequestIdUtils.HEADER_NAME, effectiveRequestId);
        });
        applyCommonHeaders(builder, request);
        ServerHttpRequest strippedRequest = builder.build();

        // 3. 无 Bearer 令牌：以匿名继续
        String authHeader = request.getHeaders().getFirst(AUTH_HEADER);
        if (!StringUtils.hasText(authHeader) || !authHeader.startsWith(BEARER_PREFIX)) {
            return chain.filter(exchange.mutate().request(strippedRequest).build());
        }
        String token = authHeader.substring(BEARER_PREFIX.length());

        // 4. 验签后注入身份头；失败/过期时只记 debug 日志，不注入任何身份头
        return jwtDecoder.decode(token)
                .flatMap(jwt -> chain.filter(exchange.mutate()
                        .request(applyUserHeaders(strippedRequest, jwt)).build()))
                .onErrorResume(e -> {
                    log.debug("JWT 验签失败，不注入身份头: {}", e.getMessage());
                    return chain.filter(exchange.mutate().request(strippedRequest).build());
                });
    }

    /**
     * 补齐透传头：X-Forwarded-For / X-Gateway-Time / Authorization
     */
    private void applyCommonHeaders(ServerHttpRequest.Builder builder, ServerHttpRequest request) {
        builder.header("X-Forwarded-For", getClientIp(request));
        builder.header("X-Gateway-Time", String.valueOf(System.currentTimeMillis()));
        String authHeader = request.getHeaders().getFirst(AUTH_HEADER);
        if (StringUtils.hasText(authHeader)) {
            builder.header(AUTH_HEADER, authHeader);
        }
    }

    /**
     * 用验签后的 JWT claims 注入下游身份头
     */
    private ServerHttpRequest applyUserHeaders(ServerHttpRequest request, Jwt jwt) {
        String userId = jwt.getSubject();
        if (!StringUtils.hasText(userId)) {
            return request;
        }

        ServerHttpRequest.Builder builder = request.mutate().header(USER_ID_HEADER, userId);
        String email = stringClaim(jwt, "email");
        if (email != null) {
            builder.header(USER_EMAIL_HEADER, email);
        }
        String name = stringClaim(jwt, "name");
        if (name != null) {
            builder.header(USER_NAME_HEADER, name);
        }

        Object roles = jwt.getClaim("roles");
        String rolesCsv = null;
        if (roles instanceof List<?> list) {
            rolesCsv = list.stream()
                    .filter(String.class::isInstance)
                    .map(String.class::cast)
                    .filter(StringUtils::hasText)
                    .collect(Collectors.joining(","));
        } else if (roles instanceof String s) {
            rolesCsv = s;
        }
        if (StringUtils.hasText(rolesCsv)) {
            builder.header(USER_ROLES_HEADER, rolesCsv);
        }
        return builder.build();
    }

    private String stringClaim(Jwt jwt, String claim) {
        Object value = jwt.getClaim(claim);
        return (value instanceof String s && StringUtils.hasText(s)) ? s : null;
    }

    private String getClientIp(ServerHttpRequest request) {
        String xff = request.getHeaders().getFirst("X-Forwarded-For");
        if (StringUtils.hasText(xff)) {
            return xff.split(",")[0].trim();
        }
        String realIp = request.getHeaders().getFirst("X-Real-IP");
        if (StringUtils.hasText(realIp)) {
            return realIp;
        }
        return request.getRemoteAddress() != null ? request.getRemoteAddress().getAddress().getHostAddress() : "unknown";
    }

    @Override
    public int getOrder() {
        // 早于所有路由过滤器（index ≥ 0）与 RouteToRequestUrlFilter(10000)：
        // 先剥离伪造身份头，再由 RouteConfig 注入 X-Internal-Token
        return Ordered.HIGHEST_PRECEDENCE + 10;
    }
}
