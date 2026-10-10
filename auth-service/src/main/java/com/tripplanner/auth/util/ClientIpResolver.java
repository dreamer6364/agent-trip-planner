package com.tripplanner.auth.util;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;

/**
 * 解析登录请求来源 IP（ISSUE-024, 1.38.24）。
 *
 * <p>网关 {@code JwtAuthenticationFilter} 会把最外层客户端 IP 写进 {@code X-Forwarded-For}
 * （多跳时形如 {@code "clientIp, proxy1, proxy2"}），这里只取第一跳。
 * 取不到时依次回落 {@code X-Real-IP} → {@code remoteAddr} → {@code "unknown"}。</p>
 *
 * <p>注意：该值只用于<b>失败计数分桶</b>，不做鉴权决策，
 * 因此伪造头只能让攻击者把自己的计数挪到别的桶里（等于自己承担更严的锁定），
 * 不会放过别人的。</p>
 */
@Slf4j
public final class ClientIpResolver {

    /** 取不到来源 IP 时的兜底值，保证 Redis key 始终可构造 */
    public static final String UNKNOWN = "unknown";

    private ClientIpResolver() {
    }

    public static String resolve(HttpServletRequest request) {
        if (request == null) {
            return UNKNOWN;
        }
        String ip = firstForwardedHop(request.getHeader("X-Forwarded-For"));
        if (ip != null) {
            return ip;
        }
        String realIp = trimToNull(request.getHeader("X-Real-IP"));
        if (realIp != null) {
            return normalizeIpLiteral(realIp);
        }
        String remote = trimToNull(request.getRemoteAddr());
        if (remote != null) {
            return normalizeIpLiteral(remote);
        }
        return UNKNOWN;
    }

    /**
     * {@code "client, proxy1, proxy2"} → {@code "client"}；单值即自身。
     * 空串、纯空白、以及形如 {@code ","} 的脏值一律视为未取到。
     */
    private static String firstForwardedHop(String header) {
        String raw = trimToNull(header);
        if (raw == null) {
            return null;
        }
        for (String hop : raw.split(",")) {
            String candidate = normalizeIpLiteral(trimToNull(hop));
            if (candidate != null) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 归一化 IP 字面量：去掉 IPv6 的方括号与（常见于 IPv4-mapped IPv6 的）"0:0:0:0:0:ffff:" 前缀，
     * 顺带截断过长的脏值，避免不可控字符串被拼进 Redis key。
     */
    private static String normalizeIpLiteral(String value) {
        if (value == null) {
            return null;
        }
        String cleaned = value.trim();
        if (cleaned.startsWith("[") && cleaned.endsWith("]")) {
            cleaned = cleaned.substring(1, cleaned.length() - 1);
        }
        int lastColon = cleaned.lastIndexOf(':');
        if (lastColon >= 0 && cleaned.indexOf(':') != lastColon && cleaned.contains(".")) {
            // IPv4-mapped IPv6，例如 0:0:0:0:0:ffff:127.0.0.1 → 127.0.0.1
            cleaned = cleaned.substring(lastColon + 1);
        }
        if (cleaned.isEmpty() || UNKNOWN.equalsIgnoreCase(cleaned)) {
            return null;
        }
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
