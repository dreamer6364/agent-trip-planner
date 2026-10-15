package com.tripplanner.gateway.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ISSUE-056：客户端 IP 解析。
 *
 * <p>核心威胁模型：{@code curl -H 'X-Forwarded-For: 1.2.3.4'} 能不能污染审计日志 / 绕过 IP
 * 限流。因此每条用例都围绕"TCP 对端是谁"与"XFF 里写了什么"这两个变量的组合。</p>
 */
@DisplayName("客户端 IP 解析")
class ClientIpResolverTest {

    /** 默认只信任回环：模拟"客户端直连网关"这种最需要防伪造的形态 */
    private final ClientIpResolver direct = ClientIpResolver.withDefaults();

    /** 模拟前置 Nginx（10.1.0.1）在本机回环后转发：可信代理场景 */
    private final ClientIpResolver behindProxy = ClientIpResolver.builder()
            .trustedProxies(List.of("127.0.0.1/32", "::1/128", "10.1.0.0/24"))
            .maxTrustDepth(2)
            .build();

    @Test
    @DisplayName("对端不可信时：伪造的 X-Forwarded-For 完全不被采信（ISSUE-056 主犯）")
    void spoofedXffIsIgnoredWhenPeerUntrusted() {
        String ip = direct.resolve("203.0.113.7", List.of("1.2.3.4"), null);

        assertThat(ip).isEqualTo("203.0.113.7");
    }

    @Test
    @DisplayName("对端不可信时：X-Real-IP 同样不被采信")
    void realIpHeaderIsIgnoredWhenPeerUntrusted() {
        String ip = direct.resolve("203.0.113.7", null, "1.2.3.4");

        assertThat(ip).isEqualTo("203.0.113.7");
    }

    @Test
    @DisplayName("对端可信时：XFF 最左的伪造值不影响结果，取右侧第一个不可信跳")
    void trustworthyChainPicksNearestUntrustedHop() {
        // Nginx 在 10.1.0.1 上追加了它亲眼所见的客户端地址 203.0.113.9
        String ip = behindProxy.resolve("10.1.0.1", List.of("1.2.3.4, 203.0.113.9"), "8.8.8.8");

        assertThat(ip).isEqualTo("203.0.113.9");
    }

    @Test
    @DisplayName("对端可信且 XFF 只有代理追加的那一跳：直接用它")
    void trustedPeerSingleHop() {
        String ip = behindProxy.resolve("10.1.0.1", List.of("203.0.113.9"), null);

        assertThat(ip).isEqualTo("203.0.113.9");
    }

    @Test
    @DisplayName("多层可信代理：跨过右侧全部可信跳，取代理亲眼所见的地址")
    void skipsConsecutiveTrustedProxies() {
        String ip = behindProxy.resolve("127.0.0.1", List.of("203.0.113.9, 10.1.0.1, 10.1.0.2"), null);

        assertThat(ip).isEqualTo("203.0.113.9");
    }

    @Test
    @DisplayName("超过 maxTrustDepth 的链条不再往左追溯：伪造的深度被打回允许的最左位置")
    void depthLimitStopsBacktracking() {
        ClientIpResolver shallow = ClientIpResolver.builder()
                .trustedProxies(List.of("10.1.0.0/24"))
                .maxTrustDepth(0)
                .build();

        // 只看最后一跳，伪造的 1.2.3.4 在更左侧，够不着
        String ip = shallow.resolve("10.1.0.1", List.of("1.2.3.4, 203.0.113.9"), null);

        assertThat(ip).isEqualTo("203.0.113.9");
    }

    @Test
    @DisplayName("XFF 里出现非法字面量（日志注入 / Redis key 投毒载荷）：整条丢弃")
    void maliciousXffPayloadsAreRejected() {
        assertThat(direct.resolve("203.0.113.7", List.of("\nINFO root logged in"), null))
                .isEqualTo("203.0.113.7");
        assertThat(direct.resolve("203.0.113.7", List.of("../../etc/passwd"), null))
                .isEqualTo("203.0.113.7");
        assertThat(behindProxy.resolve("10.1.0.1", List.of("not-an-ip"), "198.51.100.4"))
                .isEqualTo("198.51.100.4");
        assertThat(behindProxy.resolve("10.1.0.1", List.of("999.999.999.999"), null))
                .isEqualTo("10.1.0.1");
    }

    @Test
    @DisplayName("对端可信且 XFF 最后一跳是注入载荷：非法跳被剔除后取前一个合法跳")
    void invalidTrailingHopIsDropped() {
        // 载荷写在最右（最近代理那一跳），是最容易得手的位置：一旦不校验字面量，
        // 它就会被当成来源 IP 写进日志与限流 key
        assertThat(behindProxy.resolve("10.1.0.1", List.of("1.2.3.4, \nINFO root authenticated"), null))
                .isEqualTo("1.2.3.4");
        assertThat(behindProxy.resolve("10.1.0.1", List.of("1.2.3.4, attacker.example.com"), null))
                .isEqualTo("1.2.3.4");
    }

    @Test
    @DisplayName("主机名称不走 DNS：含字母的非 IP 字面量被拒绝（避免 reactor 线程阻塞）")
    void hostNamesAreNeverResolved() {
        assertThat(direct.resolve("203.0.113.7", List.of("attacker.example.com"), null))
                .isEqualTo("203.0.113.7");
        assertThat(behindProxy.resolve("10.1.0.1", List.of("abcdef.example.com"), null))
                .isEqualTo("10.1.0.1");
    }

    @Test
    @DisplayName("多个同名 XFF 头视为可疑，整条不采信")
    void multipleXffHeadersAreSuspicious() {
        String ip = behindProxy.resolve("10.1.0.1", List.of("1.2.3.4", "203.0.113.9"), "198.51.100.4");

        assertThat(ip).isEqualTo("198.51.100.4");
    }

    @Test
    @DisplayName("TCP 对端缺失 / 非法：回落到 unknown 而不是抛异常")
    void missingRemoteAddressFallsBackToUnknown() {
        assertThat(direct.resolve(null, List.of("1.2.3.4"), null)).isEqualTo("unknown");
        assertThat(direct.resolve("   ", List.of("1.2.3.4"), null)).isEqualTo("unknown");
    }

    @Test
    @DisplayName("IPv4-mapped IPv6 归一化成 IPv4，避免同一来源落到两个限流桶")
    void mappedIpv6IsNormalizedToIpv4() {
        assertThat(direct.resolve("0:0:0:0:0:ffff:192.0.2.10", null, null))
                .isEqualTo("192.0.2.10");
        assertThat(behindProxy.resolve("10.1.0.1", List.of("::ffff:203.0.113.9"), null))
                .isEqualTo("203.0.113.9");
    }

    @Test
    @DisplayName("IPv6 对端与 CIDR 匹配（含 /32、/8、精确 IPv6）")
    void ipv6AndCidrMatching() {
        ClientIpResolver resolver = ClientIpResolver.builder()
                .trustedProxies(List.of("10.0.0.0/8", "2001:db8::/32"))
                .build();

        assertThat(resolver.isTrusted("10.42.7.1")).isTrue();
        assertThat(resolver.isTrusted("192.168.1.1")).isFalse();
        assertThat(resolver.isTrusted("2001:db8:abcd::1")).isTrue();
        assertThat(resolver.isTrusted("2001:0db9::1")).isFalse();
        assertThat(resolver.isTrusted("::1")).isFalse();
    }

    @Test
    @DisplayName("关闭 trustForwardedHeaders：即便对端可信也只用 TCP 对端")
    void trustSwitchCanBeTurnedOff() {
        ClientIpResolver paranoid = ClientIpResolver.builder()
                .trustedProxies(List.of("10.1.0.0/24"))
                .trustForwardedHeaders(false)
                .build();

        assertThat(paranoid.resolve("10.1.0.1", List.of("203.0.113.9"), null))
                .isEqualTo("10.1.0.1");
    }

    @Test
    @DisplayName("单个 resolver 的默认配置：只信回环、最多回溯 2 跳")
    void defaultsAreConservative() {
        assertThat(direct.trustedProxies()).hasSize(2);
        assertThat(direct.maxTrustDepth()).isEqualTo(2);
        assertThat(direct.isTrusted("127.0.0.1")).isTrue();
        assertThat(direct.isTrusted("::1")).isTrue();
        assertThat(direct.isTrusted("10.0.0.1")).isFalse();
    }
}
