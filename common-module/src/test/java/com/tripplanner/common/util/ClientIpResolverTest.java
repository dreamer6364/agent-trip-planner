package com.tripplanner.common.util;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ISSUE-024（1.38.24）：请求来源 IP 解析。
 *
 * <p>ISSUE-056 加固：XFF 由"取第一跳"改为"取最后一跳" —— 每次代理把上一跳追加到右端，
 * 最左那一跳正是客户端可以任意填写的位置；同时新增对网关写入的 {@code X-Client-IP}
 * 的优先读取。伪造该头至多把计数挪到别的桶，不应挪到别的<b>用户</b>头上。</p>
 *
 * <p>ISSUE-059（1.53.0）：本类从 auth-service 上移到 common-module，
 * 供 trip-service 的「分享密码暴力尝试计数」共用同一份口径。</p>
 */
class ClientIpResolverTest {

    @Test
    @DisplayName("网关写入的 X-Client-IP 优先于其它一切转发头")
    void prefersGatewayClientIpHeader() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getHeader(ClientIpResolver.CLIENT_IP_HEADER)).thenReturn("198.51.100.77");
        when(request.getHeader("X-Forwarded-For")).thenReturn("203.0.113.9, 10.1.1.1");
        when(request.getRemoteAddr()).thenReturn("10.9.9.9");

        assertEquals("198.51.100.77", ClientIpResolver.resolve(request));
    }

    @Test
    @DisplayName("多跳 X-Forwarded-For 取最后一跳（第一跳是客户端可伪造的位置）")
    void takesLastForwardedHop() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getHeader("X-Forwarded-For")).thenReturn("203.0.113.9, 10.1.1.1, 10.1.1.2");

        assertEquals("10.1.1.2", ClientIpResolver.resolve(request));
    }

    @Test
    @DisplayName("伪造多跳链条：最左的伪造值不会被采信")
    void spoofedLeadingHopIsIgnored() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        // 攻击者伪造两跳，真实的最后一跳由最近的代理追加
        when(request.getHeader("X-Forwarded-For")).thenReturn("1.2.3.4, 5.6.7.8, 203.0.113.9");

        assertEquals("203.0.113.9", ClientIpResolver.resolve(request));
    }

    @Test
    @DisplayName("没有 XFF 时回落 X-Real-IP")
    void fallsBackToRealIp() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getHeader("X-Real-IP")).thenReturn("198.51.100.4");

        assertEquals("198.51.100.4", ClientIpResolver.resolve(request));
    }

    @Test
    @DisplayName("再回落 remoteAddr；IPv4-mapped IPv6 归一化成 IPv4")
    void fallsBackToRemoteAddrAndNormalizesMappedIpv6() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn("0:0:0:0:0:ffff:192.0.2.10");

        assertEquals("192.0.2.10", ClientIpResolver.resolve(request));
    }

    @Test
    @DisplayName("脏头（空串 / 只有逗号）不会被当成有效 IP")
    void dirtyHeadersAreIgnored() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getHeader("X-Forwarded-For")).thenReturn(" , , ");
        when(request.getHeader("X-Real-IP")).thenReturn("   ");
        when(request.getRemoteAddr()).thenReturn("127.0.0.1");

        assertEquals("127.0.0.1", ClientIpResolver.resolve(request));
    }

    @Test
    @DisplayName("未知来源（含请求为 null）：回落到 unknown 而不是抛异常")
    void unknownSourceNeverThrows() {
        assertEquals("unknown", ClientIpResolver.resolve(null));

        HttpServletRequest request = mock(HttpServletRequest.class);
        assertEquals("unknown", ClientIpResolver.resolve(request));
    }

    @Test
    @DisplayName("超长脏值被截断，避免不可控字符串拼进 Redis key")
    void tooLongValueIsTruncated() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        String longIp = "a".repeat(200);
        when(request.getRemoteAddr()).thenReturn(longIp);

        String resolved = ClientIpResolver.resolve(request);

        assertEquals(64, resolved.length());
    }
}
