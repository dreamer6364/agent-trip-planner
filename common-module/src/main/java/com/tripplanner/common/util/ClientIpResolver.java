package com.tripplanner.common.util;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;

/**
 * 解析请求来源 IP（ISSUE-024, 1.38.24；ISSUE-056 加固）。
 *
 * <p>原先只有 auth-service 有这份实现（{@code com.tripplanner.auth.util.ClientIpResolver}），
 * trip-service 要给「分享密码暴力尝试」做分桶时又需要同样的口径 ——
 * 两边各抄一份必然漂移（取第一跳还是最后一跳、是否归一化 IPv4-mapped IPv6），
 * 所以统一收敛到这里，auth-service 与 trip-service 共用同一份。</p>
 *
 * <p>取值顺序：</p>
 * <ol>
 *   <li>{@code X-Client-IP}：网关新增的"认定结果"头，由 {@code JwtAuthenticationFilter}
 *       按可信代理链解析后写入，客户端伪造的同名头已在网关被剥离；</li>
 *   <li>{@code X-Forwarded-For} 的<b>最后一跳</b>（ISSUE-056：此前取第一跳）——
 *       每次代理追加到<b>右端</b>，最左那一跳是客户端可以任意填写的值。网关现在会把
 *       XFF 覆写成单值，但绕过网关直连本服务时仍可能收到多跳链条，因此这里同步改为
 *       取最右：那是最近的代理亲眼所见，伪造空间最小；</li>
 *   <li>{@code X-Real-IP} → {@code remoteAddr} → {@code "unknown"}。</li>
 * </ol>
 *
 * <p>注意：该值只用于<b>失败计数分桶</b>，不做鉴权决策，
 * 因此伪造头至多让攻击者把计数挪到别的桶里；本类的作用是让这种挪动尽可能困难，
 * 并且不让非法字符串被拼进 Redis key。</p>
 */
@Slf4j
public final class ClientIpResolver {

    /** 取不到来源 IP 时的兜底值，保证 Redis key 始终可构造 */
    public static final String UNKNOWN = "unknown";

    /** 网关认定的客户端 IP（ISSUE-056 新增，{@code JwtAuthenticationFilter} 写入） */
    public static final String CLIENT_IP_HEADER = "X-Client-IP";
    private static final String XFF_HEADER = "X-Forwarded-For";
    private static final String REAL_IP_HEADER = "X-Real-IP";

    private ClientIpResolver() {
    }

    public static String resolve(HttpServletRequest request) {
        if (request == null) {
            return UNKNOWN;
        }
        // 1) 网关认定结果优先（该头由网关写入，客户端传来的已在网关被剥离）
        String gatewayClientIp = normalizeIpLiteral(request.getHeader(CLIENT_IP_HEADER));
        if (gatewayClientIp != null) {
            return gatewayClientIp;
        }
        // 2) XFF 取最后一跳：最右才是最近的代理亲眼所见
        String ip = lastForwardedHop(request.getHeader(XFF_HEADER));
        if (ip != null) {
            return ip;
        }
        String realIp = trimToNull(request.getHeader(REAL_IP_HEADER));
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
     * {@code "client, proxy1, proxy2"} → {@code "proxy2"}；单值即自身。
     *
     * <p>ISSUE-056 之前取第一跳，而第一跳正是客户端能任意填写的位置。取最右一跳是
     * 追加语义下唯一可考的部分。空串、纯空白、以及形如 {@code ","} 的脏值一律视为未取到。</p>
     */
    private static String lastForwardedHop(String header) {
        String raw = trimToNull(header);
        if (raw == null) {
            return null;
        }
        String[] hops = raw.split(",");
        for (int i = hops.length - 1; i >= 0; i--) {
            String candidate = normalizeIpLiteral(trimToNull(hops[i]));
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
