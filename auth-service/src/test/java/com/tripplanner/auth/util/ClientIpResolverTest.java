package com.tripplanner.auth.util;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ISSUE-024（1.38.24）：登录来源 IP 解析。
 * 网关 {@code JwtAuthenticationFilter} 会把最外层客户端 IP 写进 X-Forwarded-For（多跳逗号分隔），
 * 这里必须取第一跳；伪造该头只能把计数挪到别的桶，不会放过攻击者自己。
 */
class ClientIpResolverTest {

    @Test
    @DisplayName("多跳 X-Forwarded-For 取第一跳")
    void takesFirstForwardedHop() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getHeader("X-Forwarded-For")).thenReturn("203.0.113.9, 10.1.1.1, 10.1.1.2");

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
