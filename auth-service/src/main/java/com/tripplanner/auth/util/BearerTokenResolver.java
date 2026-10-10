package com.tripplanner.auth.util;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.util.StringUtils;

/**
 * 从 HTTP 请求里取 {@code Authorization: Bearer <token>}（ISSUE-026）。
 *
 * <p>登出要把"当前这张 access token"吊销，就得先拿到它。此前 logout 只认
 * {@code X-Refresh-Token}，access token 完全不碰 —— 登出之后它照样有效。</p>
 */
public final class BearerTokenResolver {

    private static final String AUTHORIZATION = "Authorization";
    private static final String BEARER_PREFIX = "Bearer ";

    private BearerTokenResolver() {
    }

    /**
     * @return 令牌本体；无 Authorization 头 / 非 Bearer / 空白一律返回 null
     */
    public static String resolve(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String header = request.getHeader(AUTHORIZATION);
        if (!StringUtils.hasText(header) || !header.startsWith(BEARER_PREFIX)) {
            return null;
        }
        String token = header.substring(BEARER_PREFIX.length()).trim();
        return token.isEmpty() ? null : token;
    }
}
