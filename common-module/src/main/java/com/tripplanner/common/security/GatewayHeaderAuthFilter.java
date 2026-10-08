package com.tripplanner.common.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 网关 Header 认证过滤器
 *
 * 仅当请求带有与配置一致的内部令牌头（X-Internal-Token，由网关 RouteConfig 注入）时，
 * 才信任 X-User-* 身份头并构建 JwtAuthenticationToken 放入 SecurityContext；
 * 令牌缺失/不匹配/未配置时一律忽略身份头，按匿名处理（fail-closed），
 * 使「绕过网关直连下游 + 伪造 X-User-Id」失效（ISSUE-001）。
 *
 * @author TripForge Team
 * @since 1.38.1
 */
@Slf4j
public class GatewayHeaderAuthFilter extends OncePerRequestFilter {

    private static final String USER_ID_HEADER = "X-User-Id";
    private static final String USER_EMAIL_HEADER = "X-User-Email";
    private static final String USER_NAME_HEADER = "X-User-Name";
    private static final String USER_ROLES_HEADER = "X-User-Roles";
    private static final String INTERNAL_TOKEN_HEADER = "X-Internal-Token";

    /** 与网关共享的内部令牌（配置项 gateway.internal-token / 环境变量 GATEWAY_INTERNAL_TOKEN） */
    private final String internalToken;

    /**
     * @param internalToken 网关注入的内部令牌；为空表示未配置，
     *                      此时本过滤器拒绝信任任何身份头（fail-closed），
     *                      以保证密钥缺失只造成「功能不可用（401）」而非「越权」
     */
    public GatewayHeaderAuthFilter(String internalToken) {
        this.internalToken = internalToken;
        if (!StringUtils.hasText(internalToken)) {
            log.warn("未配置 gateway.internal-token (GATEWAY_INTERNAL_TOKEN)，X-User-* 身份头将被忽略，所有接口按匿名处理");
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        // 已有认证则跳过
        if (SecurityContextHolder.getContext().getAuthentication() != null) {
            filterChain.doFilter(request, response);
            return;
        }

        // 来源可信校验：内部令牌缺失/不匹配/未配置 → 忽略全部身份头
        if (!isTrustedGatewaySource(request)) {
            if (StringUtils.hasText(request.getHeader(USER_ID_HEADER))) {
                log.debug("来源不可信（X-Internal-Token 缺失或不匹配），忽略 X-User-* 身份头");
            }
            filterChain.doFilter(request, response);
            return;
        }

        String userId = request.getHeader(USER_ID_HEADER);
        if (StringUtils.hasText(userId)) {
            String email = request.getHeader(USER_EMAIL_HEADER);
            String name = request.getHeader(USER_NAME_HEADER);
            String rolesStr = request.getHeader(USER_ROLES_HEADER);

            List<SimpleGrantedAuthority> authorities = List.of();
            if (StringUtils.hasText(rolesStr)) {
                authorities = Arrays.stream(rolesStr.split(","))
                        .map(r -> new SimpleGrantedAuthority("ROLE_" + r.trim()))
                        .collect(Collectors.toList());
            }

            JwtAuthenticationToken authToken = new JwtAuthenticationToken(
                    userId,
                    email != null ? email : "",
                    name != null ? name : "",
                    authorities
            );

            SecurityContextHolder.getContext().setAuthentication(authToken);
            log.debug("GatewayHeaderAuth: 设置用户认证 userId={}", userId);
        }

        filterChain.doFilter(request, response);
    }

    /**
     * 校验请求带有与配置一致的内部令牌（定长比较，避免时序侧信道；不打印令牌明文）
     */
    private boolean isTrustedGatewaySource(HttpServletRequest request) {
        if (!StringUtils.hasText(internalToken)) {
            return false;
        }
        String provided = request.getHeader(INTERNAL_TOKEN_HEADER);
        if (!StringUtils.hasText(provided)) {
            return false;
        }
        return MessageDigest.isEqual(
                internalToken.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8));
    }
}
