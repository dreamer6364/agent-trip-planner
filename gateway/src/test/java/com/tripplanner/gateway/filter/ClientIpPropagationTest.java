package com.tripplanner.gateway.filter;

import com.tripplanner.gateway.config.RateLimiterConfig;
import com.tripplanner.gateway.util.ClientIpResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * ISSUE-056：来源 IP 在网关内部的<b>取值与传播</b>。
 *
 * <p>{@link ClientIpResolverTest} 验的是解析器本身，这里验的是三个使用点是否真的接上了它：
 * 伪造头不能进日志、不能进限流 key、也不能被原样透传给下游。</p>
 */
@DisplayName("网关内的来源 IP 取值与传播")
class ClientIpPropagationTest {

    private static final String GATEWAY_SRC = "gateway/src/main/java/";

    private static final String FAKE_IP = "1.2.3.4";
    private static final String REAL_PEER = "203.0.113.7";

    private final GatewayFilterChain chain = exchange -> Mono.empty();

    private final ClientIpResolver defaultResolver = ClientIpResolver.withDefaults();

    /** 生产形态：前置 Nginx 位于 10.1.0.0/24 */
    private final ClientIpResolver behindProxy = ClientIpResolver.builder()
            .trustedProxies(List.of("127.0.0.1/32", "::1/128", "10.1.0.0/24"))
            .maxTrustDepth(2)
            .build();

    @SuppressWarnings({"rawtypes", "unchecked"})
    private ServerHttpRequest throughJwtFilter(String remoteIp, String xff, String xRealIp) {
        MockServerHttpRequest.BaseBuilder builder = MockServerHttpRequest.get("/api/trips")
                .remoteAddress(new InetSocketAddress(remoteIp, 54321));
        if (xff != null) {
            builder = builder.header("X-Forwarded-For", xff);
        }
        if (xRealIp != null) {
            builder = builder.header("X-Real-IP", xRealIp);
        }
        final ServerHttpRequest[] forwarded = new ServerHttpRequest[1];
        GatewayFilterChain capture = exchange -> {
            forwarded[0] = exchange.getRequest();
            return Mono.empty();
        };
        new JwtAuthenticationFilter(mock(ReactiveJwtDecoder.class), defaultResolver)
                .filter(MockServerWebExchange.from(builder.build()), capture)
                .block();
        return forwarded[0];
    }

    // ---------------------------------------------------------- JwtAuthenticationFilter

    @Test
    @DisplayName("透传给下游：伪造的 XFF/X-Real-IP 被替换成网关认定的 IP（对端不可信）")
    void forwardedHeadersAreSanitizedWhenPeerUntrusted() {
        ServerHttpRequest request = throughJwtFilter(REAL_PEER, FAKE_IP, FAKE_IP);

        assertThat(request.getHeaders().get("X-Forwarded-For")).containsExactly(REAL_PEER);
        assertThat(request.getHeaders().get("X-Real-IP")).containsExactly(REAL_PEER);
        assertThat(request.getHeaders().getFirst("X-Client-IP")).isEqualTo(REAL_PEER);
    }

    @Test
    @DisplayName("透传给下游：伪造的多跳链条被压成单值，下游无论取左还是取右都拿到同一个值")
    void forwardedHeaderIsSingleValue() {
        ServerHttpRequest request = throughJwtFilter(REAL_PEER, FAKE_IP + ", 8.8.8.8, 9.9.9.9", null);

        assertThat(request.getHeaders().get("X-Forwarded-For")).hasSize(1);
        assertThat(request.getHeaders().getFirst("X-Forwarded-For")).isEqualTo(REAL_PEER);
    }

    @Test
    @DisplayName("透传给下游：注入型载荷不会出现在任何来源 IP 头里")
    void injectionPayloadNeverReachesDownstream() {
        ServerHttpRequest request = throughJwtFilter(REAL_PEER, "\nINFO root authenticated", null);

        assertThat(request.getHeaders().getFirst("X-Forwarded-For")).isEqualTo(REAL_PEER);
        assertThat(request.getHeaders().getFirst("X-Client-IP")).isEqualTo(REAL_PEER);
    }

    @Test
    @DisplayName("前置代理可信时：下游拿到代理亲眼所见的客户端 IP，而不是最左的伪造值")
    void trustedProxyChainResolvesRealClient() {
        MockServerHttpRequest request = (MockServerHttpRequest) MockServerHttpRequest.get("/api/trips")
                .remoteAddress(new InetSocketAddress("10.1.0.1", 54321))
                .header("X-Forwarded-For", FAKE_IP + ", 203.0.113.9")
                .build();
        final ServerHttpRequest[] forwarded = new ServerHttpRequest[1];
        GatewayFilterChain capture = exchange -> {
            forwarded[0] = exchange.getRequest();
            return Mono.empty();
        };

        new JwtAuthenticationFilter(mock(ReactiveJwtDecoder.class), behindProxy)
                .filter(MockServerWebExchange.from(request), capture)
                .block();

        assertThat(forwarded[0].getHeaders().getFirst("X-Forwarded-For")).isEqualTo("203.0.113.9");
        assertThat(forwarded[0].getHeaders().getFirst("X-Client-IP")).isEqualTo("203.0.113.9");
    }

    @Test
    @DisplayName("对端可信时：写在最右一跳的注入载荷同样不会被当成来源 IP")
    void injectionPayloadInTrailingHopIsDropped() {
        MockServerHttpRequest request = (MockServerHttpRequest) MockServerHttpRequest.get("/api/trips")
                .remoteAddress(new InetSocketAddress("10.1.0.1", 54321))
                .header("X-Forwarded-For", FAKE_IP + ", \nINFO root authenticated")
                .build();
        final ServerHttpRequest[] forwarded = new ServerHttpRequest[1];
        GatewayFilterChain capture = exchange -> {
            forwarded[0] = exchange.getRequest();
            return Mono.empty();
        };

        new JwtAuthenticationFilter(mock(ReactiveJwtDecoder.class), behindProxy)
                .filter(MockServerWebExchange.from(request), capture)
                .block();

        assertThat(forwarded[0].getHeaders().getFirst("X-Forwarded-For")).isEqualTo(FAKE_IP);
        assertThat(forwarded[0].getHeaders().getFirst("X-Client-IP")).isEqualTo(FAKE_IP);
    }

    @Test
    @DisplayName("缺省构造（脱离 Spring）：只看 TCP 对端，不会退化成信任 XFF")
    void noResolverMeansRemoteAddressOnly() {
        MockServerHttpRequest request = (MockServerHttpRequest) MockServerHttpRequest.get("/api/trips")
                .remoteAddress(new InetSocketAddress(REAL_PEER, 54321))
                .header("X-Forwarded-For", FAKE_IP)
                .build();
        final ServerHttpRequest[] forwarded = new ServerHttpRequest[1];
        GatewayFilterChain capture = exchange -> {
            forwarded[0] = exchange.getRequest();
            return Mono.empty();
        };

        new JwtAuthenticationFilter(mock(ReactiveJwtDecoder.class))
                .filter(MockServerWebExchange.from(request), capture)
                .block();

        assertThat(forwarded[0].getHeaders().getFirst("X-Forwarded-For")).isEqualTo(REAL_PEER);
    }

    // ---------------------------------------------------------- RequestLoggingFilter

    @Test
    @DisplayName("访问日志里的 remoteAddr 取自 TCP 对端，不受伪造 XFF 影响")
    void accessLogUsesRealPeerAddress() {
        String line = captureRequestLog(REAL_PEER, FAKE_IP, false);

        assertThat(line).contains("remoteAddr=" + REAL_PEER);
        // 未过 JwtAuthenticationFilter 的原始请求头仍会打印出来（这是必要的取证信息），
        // 但决定字段 remoteAddr 已经是真实地址
        assertThat(line).contains("X-Forwarded-For=" + FAKE_IP);
    }

    @Test
    @DisplayName("真实链路（先过 JWT 过滤器净化）：日志里连伪造的头值都不再出现")
    void accessLogAfterSanitizationHasNoSpoofedValue() {
        String line = captureRequestLog(REAL_PEER, FAKE_IP, true);

        assertThat(line).contains("remoteAddr=" + REAL_PEER);
        assertThat(line).doesNotContain(FAKE_IP);
    }

    /**
     * 跑一次 {@link RequestLoggingFilter} 并返回它打印的 REQUEST 行。
     *
     * @param sanitize 是否先让请求过一遍 {@link JwtAuthenticationFilter}（生产链路的真实顺序）
     */
    private String captureRequestLog(String remoteIp, String xff, boolean sanitize) {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(RequestLoggingFilter.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            ServerHttpRequest request = sanitize
                    ? throughJwtFilter(remoteIp, xff, null)
                    : (ServerHttpRequest) MockServerHttpRequest.get("/api/trips")
                            .remoteAddress(new InetSocketAddress(remoteIp, 54321))
                            .header("X-Forwarded-For", xff)
                            .build();

            new RequestLoggingFilter(defaultResolver)
                    .filter(MockServerWebExchange.from(replayAsMockRequest(request)), chain)
                    .block();

            return appender.list.stream()
                    .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .filter(m -> m.startsWith("REQUEST "))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("没有捕获到 REQUEST 日志"));
        } finally {
            logger.detachAppender(appender);
        }
    }

    // ---------------------------------------------------------- 限流 key

    @Test
    @DisplayName("限流 key：伪造 XFF 不能换到别的令牌桶")
    void rateLimitKeyIgnoresSpoofedXff() {
        KeyResolver resolver = new RateLimiterConfig().ipKeyResolver();
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/trips/1")
                        .remoteAddress(new InetSocketAddress(REAL_PEER, 54321))
                        .header("X-Forwarded-For", FAKE_IP));

        assertThat(resolver.resolve(exchange).block()).isEqualTo("ip:" + REAL_PEER + ":/api/trips/1");
    }

    @Test
    @DisplayName("限流 key：伪装成不同 XFF 的请求落到同一个桶（曾经是换头即换桶）")
    void twoRequestsWithDifferentXffShareOneBucket() {
        RateLimiterConfig config = new RateLimiterConfig();
        config.setClientIpResolver(defaultResolver);
        KeyResolver resolver = config.ipKeyResolver();

        String first = resolver.resolve(MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/auth/login")
                        .remoteAddress(new InetSocketAddress(REAL_PEER, 54321))
                        .header("X-Forwarded-For", FAKE_IP))).block();
        String second = resolver.resolve(MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/auth/login")
                        .remoteAddress(new InetSocketAddress(REAL_PEER, 54322))
                        .header("X-Forwarded-For", "5.6.7.8"))).block();

        assertThat(first).isEqualTo(second);
    }

    @Test
    @DisplayName("限流 key：前置代理可信时按真实客户端分桶")
    void rateLimitKeyUsesRealClientBehindTrustedProxy() {
        RateLimiterConfig config = new RateLimiterConfig();
        config.setClientIpResolver(behindProxy);
        KeyResolver resolver = config.ipKeyResolver();

        String key = resolver.resolve(MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/auth/login")
                        .remoteAddress(new InetSocketAddress("10.1.0.1", 54321))
                        .header("X-Forwarded-For", FAKE_IP + ", 203.0.113.9"))).block();

        assertThat(key).isEqualTo("ip:203.0.113.9:/api/auth/login");
    }

    // ---------------------------------------------------------- 契约

    @Test
    @DisplayName("契约：网关源码里不再有手写的「取 XFF 第一跳」解析")
    void noHandRolledFirstHopParsing() throws Exception {
        Path src = repoRoot().resolve(GATEWAY_SRC);
        assertThat(Files.exists(src)).isTrue();

        try (Stream<Path> files = Files.walk(src)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String code = Files.readString(file);
                // 允许出现 X-Forwarded-For 这个常量/头名本身，但不允许自己解析它的第一跳
                assertThat(code)
                        .as("%s 仍在手写 XFF 解析（应统一走 ClientIpResolver）", file.getFileName())
                        .doesNotContain("split(\",\")[0]");
                if (file.getFileName().toString().equals("ClientIpResolver.java")) {
                    continue;
                }
                assertThat(code)
                        .as("%s 里不应再有 getFirst(\"X-Forwarded-For\") 式的取值", file.getFileName())
                        .doesNotContain("getFirst(\"X-Forwarded-For\")");
            }
        }
    }

    @Test
    @DisplayName("契约：三个使用点都注入了 ClientIpResolver（不是各自 new 一个）")
    void callSitesShareTheInjectedResolver() throws Exception {
        String jwtFilter = Files.readString(jwtFilterPath());
        assertThat(jwtFilter).contains("ClientIpResolver");
        assertThat(jwtFilter).contains("clientIpResolver.resolve(");

        String loggingFilter = Files.readString(loggingFilterPath());
        assertThat(loggingFilter).contains("clientIpResolver.resolve(");

        String limiterConfig = Files.readString(limiterConfigPath());
        assertThat(limiterConfig).contains("clientIpResolver.resolve(");
        assertThat(limiterConfig).contains("setClientIpResolver");
    }

    /** 把（已被过滤器改写过的）请求重放成一个 mock 请求，好喂给下一个过滤器 */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static MockServerHttpRequest replayAsMockRequest(ServerHttpRequest request) {
        MockServerHttpRequest.BaseBuilder base =
                MockServerHttpRequest.method(request.getMethod(), request.getURI());
        final MockServerHttpRequest.BaseBuilder builder = request.getRemoteAddress() != null
                ? base.remoteAddress(request.getRemoteAddress())
                : base;
        request.getHeaders().forEach((name, values) -> values.forEach(value -> builder.header(name, value)));
        return builder.build();
    }

    private static Path jwtFilterPath() {
        return repoRoot().resolve(GATEWAY_SRC + "com/tripplanner/gateway/filter/JwtAuthenticationFilter.java");
    }

    private static Path loggingFilterPath() {
        return repoRoot().resolve(GATEWAY_SRC + "com/tripplanner/gateway/filter/RequestLoggingFilter.java");
    }

    private static Path limiterConfigPath() {
        return repoRoot().resolve(GATEWAY_SRC + "com/tripplanner/gateway/config/RateLimiterConfig.java");
    }

    /** surefire 的 cwd 可能是 gateway 模块目录，也可能是仓库根 —— 逐级上找稳定定位 */
    private static Path repoRoot() {
        Path dir = Paths.get("").toAbsolutePath();
        while (dir != null) {
            if (Files.exists(dir.resolve(GATEWAY_SRC))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("找不到仓库根（未发现 gateway/src/main/java）");
    }
}
