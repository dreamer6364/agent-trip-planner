package com.tripplanner.common.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * 内部服务接口（{@code /api/internal/**}）的令牌鉴权过滤器
 *
 * <p>ISSUE-010：trip-service 的 {@code SecurityConfig} 把 {@code /api/internal/**} 整体
 * {@code permitAll()}，而 {@code InternalController} 自身也不校验任何凭据 —— 任何能直达
 * trip-service 的来源（容器内网、端口泄露、网关未拦截的路由）都能按 tripId 读写任意行程，
 * 包括覆盖 {@code current_version_id} 与 {@code status}。</p>
 *
 * <p>本过滤器只作用于内部路径：令牌缺失/不匹配/服务端未配置 → 直接 401，
 * 不进入后续链路；校验通过 → 放入一个带 {@code ROLE_INTERNAL} 的服务身份，
 * 由 {@code SecurityConfig} 用 {@code hasRole("INTERNAL")} 收口。</p>
 *
 * <p>与 {@link GatewayHeaderAuthFilter} 的分工：后者负责"是否信任 X-User-* 身份头"，
 * 本过滤器负责"是否有权调用内部接口"。内部服务调用不带用户身份头，因此这里不能复用它。</p>
 *
 * @author TripForge Team
 * @since 1.38.10
 */
@Slf4j
public class InternalServiceAuthFilter extends OncePerRequestFilter {

    public static final String INTERNAL_TOKEN_HEADER = "X-Internal-Token";
    public static final String INTERNAL_PATH_PREFIX = "/api/internal/";
    public static final String ROLE_INTERNAL = "ROLE_INTERNAL";

    /** 内部服务身份的占位 userId，仅用于审计日志 */
    private static final String INTERNAL_SERVICE_ID = "internal-service";

    private final String internalToken;

    public InternalServiceAuthFilter(String internalToken) {
        this.internalToken = internalToken;
        if (!StringUtils.hasText(internalToken)) {
            log.warn("未配置 gateway.internal-token (GATEWAY_INTERNAL_TOKEN)，/api/internal/** 将一律 401（fail-closed）");
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (!isInternalPath(request)) {
            filterChain.doFilter(request, response);
            return;
        }

        if (!isTrustedInternalCaller(request)) {
            log.warn("拒绝未授权的内部接口调用: method={}, uri={}, remoteAddr={}",
                    request.getMethod(), request.getRequestURI(), request.getRemoteAddr());
            writeUnauthorized(response);
            return;
        }

        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(INTERNAL_SERVICE_ID, "", "",
                        List.of(new SimpleGrantedAuthority(ROLE_INTERNAL))));
        try {
            filterChain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private boolean isInternalPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null) {
            return false;
        }
        String contextPath = request.getContextPath();
        if (StringUtils.hasText(contextPath) && uri.startsWith(contextPath)) {
            uri = uri.substring(contextPath.length());
        }
        return uri.startsWith(INTERNAL_PATH_PREFIX);
    }

    private boolean isTrustedInternalCaller(HttpServletRequest request) {
        if (!StringUtils.hasText(internalToken)) {
            return false;
        }
        String provided = request.getHeader(INTERNAL_TOKEN_HEADER);
        if (!StringUtils.hasText(provided)) {
            return false;
        }
        // 定长比较，避免时序侧信道；不打印令牌明文
        return MessageDigest.isEqual(
                internalToken.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8));
    }

    private void writeUnauthorized(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE + ";charset=UTF-8");
        response.getWriter().write(
                "{\"success\":false,\"error\":{\"code\":\"UNAUTHORIZED\",\"message\":\"内部接口需要有效的 X-Internal-Token\"}}");
    }
}
