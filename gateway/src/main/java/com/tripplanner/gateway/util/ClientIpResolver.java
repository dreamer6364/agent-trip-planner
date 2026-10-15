package com.tripplanner.gateway.util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 客户端 IP 解析（ISSUE-056）。
 *
 * <p>此前网关三处各自手抄一份 {@code getClientIp()}：先取 {@code X-Forwarded-For} 的
 * <b>第一跳</b>、再取 {@code X-Real-IP}、最后才回落 TCP 对端地址。问题是每次代理都会把
 * 上一跳<b>追加</b>到 XFF 的<b>右端</b>，所以最左那一跳恰恰是客户端可以任意填写的值 ——
 * 攻击者只要 {@code curl -H 'X-Forwarded-For: 1.2.3.4'} 就能：
 * <ol>
 *   <li>让审计/访问日志记录任意 IP，污染取证；</li>
 *   <li>换一个 XFF 就是新的令牌桶，IP 维度限流形同虚设。</li>
 * </ol>
 * 更糟的是 {@code JwtAuthenticationFilter} 还会把这个值<b>原样写回</b> XFF 传给下游，
 * 于是污染沿着调用链扩散到所有服务。</p>
 *
 * <h3>本类的规则</h3>
 * <ol>
 *   <li><b>只有 TCP 对端可信时才看转发头</b>：对端不在 {@code trustedProxies} 里（典型场景：
 *       客户端直连网关），XFF / X-Real-IP 一律忽略，直接返回 TCP 对端地址。</li>
 *   <li><b>即使可信，也从右往左找第一个不可信的跳</b>（同 {@code RemoteIpValve}）：
 *       右侧那些条目是可信代理逐个追加的，越过它们拿到的才是代理亲眼所见的客户端地址。
 *       最多往左看 {@code maxTrustDepth} 跳，再往左的链条已不可考，不再信任。</li>
 *   <li><b>一切入参都按 IP 字面量校验</b>：不是合法 IPv4/IPv6 的条目直接丢弃。
 *       这条既是防日志注入（XFF 会进 INFO 日志），也是防 Redis key 投毒（IP 是限流 key
 *       与登录失败计数 key 的一部分）。<b>刻意不调用 {@code InetAddress.getByName}</b> ——
 *       它会对非字面量做 DNS 查询，可能阻塞 reactor 线程、也把网关变成查询放大器。</li>
 *   <li><b>多个同名 XFF 头视为可疑</b>：RFC 允许多个头，但正常链路里几乎不出现，
 *       出现往往是为了绕过解析，因此整条 XFF 都不采信。</li>
 * </ol>
 *
 * <p>不可变、无框架依赖，可直接在纯单测里构造 —— 守卫测试不需要起 Spring 上下文。</p>
 */
public final class ClientIpResolver {

    /** 解析不出来源 IP 时的兜底值，保证限流 key / 日志字段始终可构造 */
    public static final String UNKNOWN = "unknown";

    private final List<Cidr> trustedProxies;
    private final int maxTrustDepth;
    private final boolean trustForwardedHeaders;

    private ClientIpResolver(List<Cidr> trustedProxies, int maxTrustDepth, boolean trustForwardedHeaders) {
        this.trustedProxies = List.copyOf(trustedProxies);
        this.maxTrustDepth = Math.max(0, maxTrustDepth);
        this.trustForwardedHeaders = trustForwardedHeaders;
    }

    /** 默认：只信任本机（回环），最多往左看 2 跳。部署在前置反向代理后需显式配可信网段 */
    public static ClientIpResolver withDefaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * 解析客户端 IP。返回值一定非 null（最差是 {@link #UNKNOWN}）。
     *
     * @param remoteAddress TCP 对端地址（可为 null）
     * @param xffHeaders    {@code X-Forwarded-For} 的全部头值（可为 null；多个值视为可疑）
     * @param xRealIp       {@code X-Real-IP} 头值（可为 null）
     */
    public String resolve(String remoteAddress, List<String> xffHeaders, String xRealIp) {
        byte[] peer = IpLiterals.toBytes(normalizeAddress(remoteAddress));
        if (peer == null) {
            return UNKNOWN;
        }
        String peerText = IpLiterals.toText(peer);

        // 规则 1：对端不可信（或关闭了转发头信任）→ 转发头一律不看
        if (!trustForwardedHeaders || !isTrusted(peerText)) {
            return peerText;
        }

        // 规则 4：多个同名 XFF 头 —— 语义可疑，整条不采信
        boolean multiHeader = xffHeaders != null && xffHeaders.size() > 1;
        List<String> hops = multiHeader ? List.of() : splitHops(xffHeaders);
        if (!hops.isEmpty()) {
            String picked = pickHops(hops);
            if (picked != null) {
                return picked;
            }
        }
        byte[] realIp = IpLiterals.toBytes(xRealIp);
        return realIp != null ? IpLiterals.toText(realIp) : peerText;
    }

    /** 该字面量是否落在可信代理网段内 */
    public boolean isTrusted(String ipLiteral) {
        byte[] addr = IpLiterals.toBytes(ipLiteral);
        if (addr == null) {
            return false;
        }
        for (Cidr cidr : trustedProxies) {
            if (cidr.matches(addr)) {
                return true;
            }
        }
        return false;
    }

    List<Cidr> trustedProxies() {
        return trustedProxies;
    }

    int maxTrustDepth() {
        return maxTrustDepth;
    }

    boolean trustForwardedHeaders() {
        return trustForwardedHeaders;
    }

    /**
     * 从右往左找第一个<b>不可信</b>的跳（规则 2）。
     *
     * @return 选中的 IP 文本；整条链都不可用（非法字面量）时返回 null，由调用方回落
     */
    private String pickHops(List<String> hops) {
        int deepest = Math.max(0, hops.size() - 1 - maxTrustDepth);
        for (int i = hops.size() - 1; i > deepest; i--) {
            byte[] candidate = IpLiterals.toBytes(hops.get(i));
            if (candidate == null) {
                continue;
            }
            if (!isTrusted(IpLiterals.toText(candidate))) {
                return IpLiterals.toText(candidate);
            }
        }
        byte[] fallback = IpLiterals.toBytes(hops.get(deepest));
        return fallback == null ? null : IpLiterals.toText(fallback);
    }

    /** 把 XFF 的（单个）头值摊平成跳列表，非法字面量在此被剔除，保证下游拿不到脏字符串 */
    private static List<String> splitHops(List<String> xffHeaders) {
        if (xffHeaders == null || xffHeaders.isEmpty()) {
            return List.of();
        }
        List<String> hops = new ArrayList<>();
        for (String raw : xffHeaders) {
            if (raw == null) {
                continue;
            }
            for (String hop : raw.split(",")) {
                byte[] parsed = IpLiterals.toBytes(hop);
                if (parsed != null) {
                    hops.add(IpLiterals.toText(parsed));
                }
            }
        }
        return hops;
    }

    /** 去掉方括号与 IPv6 zone index（{@code %eth0} / {@code %25eth0}） */
    private static String normalizeAddress(String remoteAddress) {
        if (remoteAddress == null) {
            return null;
        }
        String trimmed = remoteAddress.trim();
        if (trimmed.length() > 1 && trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        int zone = trimmed.indexOf('%');
        if (zone >= 0) {
            trimmed = trimmed.substring(0, zone);
        }
        return trimmed.isEmpty() ? null : trimmed;
    }

    // ------------------------------------------------------------------ builder

    public static final class Builder {
        private List<Cidr> trustedProxies = List.of(
                Cidr.parse("127.0.0.1/32"), Cidr.parse("::1/128"));
        private int maxTrustDepth = 2;
        private boolean trustForwardedHeaders = true;

        /** 逗号分隔的 CIDR 列表，例如 {@code 10.0.0.0/8,127.0.0.1/32}；非法条目被跳过 */
        public Builder trustedProxies(List<String> cidrs) {
            List<Cidr> parsed = new ArrayList<>();
            for (String cidr : cidrs) {
                Cidr parsedCidr = Cidr.parse(cidr);
                if (parsedCidr != null) {
                    parsed.add(parsedCidr);
                }
            }
            this.trustedProxies = parsed;
            return this;
        }

        /** 最多往左回溯多少跳；超出部分的 XFF 内容不再采信 */
        public Builder maxTrustDepth(int depth) {
            this.maxTrustDepth = depth;
            return this;
        }

        /** 关闭后等价于只用 TCP 对端地址（最保守模式） */
        public Builder trustForwardedHeaders(boolean trust) {
            this.trustForwardedHeaders = trust;
            return this;
        }

        public ClientIpResolver build() {
            return new ClientIpResolver(trustedProxies, maxTrustDepth, trustForwardedHeaders);
        }
    }

    // ------------------------------------------------------------------ CIDR

    /** 一个可信网段；{@code prefixLen} 为位数（IPv4 32 / IPv6 128 表示精确匹配） */
    record Cidr(byte[] network, int prefixLen) {

        static Cidr parse(String cidr) {
            if (cidr == null) {
                return null;
            }
            String text = cidr.trim();
            if (text.isEmpty()) {
                return null;
            }
            int slash = text.indexOf('/');
            byte[] network = IpLiterals.toBytes(slash < 0 ? text : text.substring(0, slash));
            if (network == null) {
                return null;
            }
            int bits = network.length * 8;
            if (slash >= 0) {
                String prefix = text.substring(slash + 1).trim();
                try {
                    bits = Integer.parseInt(prefix);
                } catch (NumberFormatException e) {
                    return null;
                }
                if (bits < 0 || bits > network.length * 8) {
                    return null;
                }
            }
            return new Cidr(network, bits);
        }

        boolean matches(byte[] addr) {
            if (addr.length != network.length) {
                return false;
            }
            int fullBytes = prefixLen / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (addr[i] != network[i]) {
                    return false;
                }
            }
            int remainingBits = prefixLen % 8;
            if (remainingBits == 0) {
                return true;
            }
            int mask = (0xFF << (8 - remainingBits)) & 0xFF;
            return (addr[fullBytes] & mask) == (network[fullBytes] & mask);
        }
    }

    // ------------------------------------------------------------------ IP 字面量

    /**
     * IPv4 / IPv6 字面量的解析与还原。<b>刻意不使用 {@code InetAddress.getByName}</b>：
     * 它遇到非 IP 字面量会去做 DNS 解析（阻塞、可被放大），而这里是每条请求都要走的路径。
     */
    static final class IpLiterals {

        private IpLiterals() {
        }

        /** 合法 IP 字面量 → 字节数组；否则 null */
        static byte[] toBytes(String literal) {
            if (literal == null) {
                return null;
            }
            String text = literal.trim();
            if (text.isEmpty()) {
                return null;
            }
            if (text.startsWith("[") && text.endsWith("]") && text.length() > 1) {
                text = text.substring(1, text.length() - 1);
            }
            int zone = text.indexOf('%');
            if (zone >= 0) {
                text = text.substring(0, zone);
            }
            if (text.isEmpty()) {
                return null;
            }
            return text.indexOf(':') >= 0 ? parseIpv6(text) : parseIpv4(text);
        }

        static byte[] parseIpv4(String text) {
            String[] parts = text.split("\\.", -1);
            if (parts.length != 4) {
                return null;
            }
            byte[] out = new byte[4];
            for (int i = 0; i < 4; i++) {
                String part = parts[i];
                if (part.isEmpty() || part.length() > 3) {
                    return null;
                }
                int value = 0;
                for (int j = 0; j < part.length(); j++) {
                    char c = part.charAt(j);
                    if (c < '0' || c > '9') {
                        return null;
                    }
                    value = value * 10 + (c - '0');
                }
                if (value > 255) {
                    return null;
                }
                out[i] = (byte) value;
            }
            return out;
        }

        static byte[] parseIpv6(String text) {
            String work = text;
            int lastColon = work.lastIndexOf(':');
            if (lastColon >= 0) {
                String last = work.substring(lastColon + 1);
                if (last.indexOf('.') >= 0) {
                    // IPv4 尾部（::ffff:192.0.2.10）先折算成两个十六进制组，后续统一处理，
                    // 否则 ":ffff:" 这种尾冒号会在分组时被切成空组而被判非法
                    byte[] v4 = parseIpv4(last);
                    if (v4 == null) {
                        return null;
                    }
                    int high = ((v4[0] & 0xFF) << 8) | (v4[1] & 0xFF);
                    int low = ((v4[2] & 0xFF) << 8) | (v4[3] & 0xFF);
                    work = work.substring(0, lastColon + 1)
                            + Integer.toHexString(high) + ":" + Integer.toHexString(low);
                }
            }
            int words = 8;
            int doubleColon = work.indexOf("::");
            if (doubleColon >= 0 && doubleColon != work.lastIndexOf("::")) {
                return null; // 多个 :: 非法
            }
            String headText = doubleColon >= 0 ? work.substring(0, doubleColon) : work;
            String tailText = doubleColon >= 0 ? work.substring(doubleColon + 2) : "";
            List<Integer> head = parseHexGroups(headText);
            List<Integer> tail = parseHexGroups(tailText);
            if (head == null || tail == null) {
                return null;
            }
            int known = head.size() + tail.size();
            if (known > words) {
                return null;
            }
            byte[] out = new byte[16];
            int index = 0;
            for (Integer group : head) {
                out[index++] = (byte) (group >> 8);
                out[index++] = (byte) (group & 0xFF);
            }
            index += (words - known) * 2; // :: 展开的零组
            for (Integer group : tail) {
                out[index++] = (byte) (group >> 8);
                out[index++] = (byte) (group & 0xFF);
            }
            return out;
        }

        /** 按 {@code :} 切分十六进制组；非法组返回 null */
        private static List<Integer> parseHexGroups(String text) {
            if (text.isEmpty()) {
                return Collections.emptyList();
            }
            List<Integer> groups = new ArrayList<>();
            for (String part : text.split(":", -1)) {
                if (part.isEmpty() || part.length() > 4) {
                    return null;
                }
                int value = 0;
                for (int i = 0; i < part.length(); i++) {
                    char c = part.charAt(i);
                    int digit = Character.digit(c, 16);
                    if (digit < 0) {
                        return null;
                    }
                    value = value * 16 + digit;
                }
                groups.add(value);
            }
            return groups;
        }

        /** 字节数组 → 规范文本：IPv4 点分十进制，IPv6 保留输入语义的十六进制压缩形式 */
        static String toText(byte[] addr) {
            if (addr.length == 4) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < 4; i++) {
                    if (i > 0) {
                        sb.append('.');
                    }
                    sb.append(addr[i] & 0xFF);
                }
                return sb.toString();
            }
            if (addr.length != 16) {
                return UNKNOWN;
            }
            // IPv4-mapped IPv6（::ffff:a.b.c.d）→ IPv4，避免出现同一地址两种写法两种限流桶
            if (isIpv4Mapped(addr)) {
                StringBuilder sb = new StringBuilder();
                for (int i = 12; i < 16; i++) {
                    if (i > 12) {
                        sb.append('.');
                    }
                    sb.append(addr[i] & 0xFF);
                }
                return sb.toString();
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 16; i += 2) {
                if (i > 0) {
                    sb.append(':');
                }
                sb.append(String.format(Locale.ROOT, "%x", ((addr[i] & 0xFF) << 8) | (addr[i + 1] & 0xFF)));
            }
            return sb.toString();
        }

        private static boolean isIpv4Mapped(byte[] addr) {
            for (int i = 0; i < 10; i++) {
                if (addr[i] != 0) {
                    return false;
                }
            }
            return addr[10] == (byte) 0xFF && addr[11] == (byte) 0xFF;
        }
    }
}
