package com.tripplanner.gateway.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsConfigurationSource;
import org.springframework.web.cors.reactive.CorsWebFilter;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ISSUE-027：CORS 白名单策略单元验证。
 *
 * <p>用真实的 Spring {@link CorsWebFilter} + {@link CorsConfiguration} 跑，不复制一份
 * "我自己实现的校验逻辑" —— 反射 Origin 那个 bug 的根源就是手写了过滤器，
 * 测试再手写一遍等于什么都没验证。</p>
 */
class CorsPolicyConfigTest {

    private static final String APP = "http://localhost:3000";
    private static final String EVIL = "http://evil.com";

    private CorsConfigurationSource source(String allowedOrigins) {
        CorsPolicyConfig config = new CorsPolicyConfig();
        ReflectionTestUtils.setField(config, "allowedOrigins", allowedOrigins);
        return config.corsConfigurationSource();
    }

    private MockServerWebExchange exchange(HttpMethod method, String origin, boolean preflight) {
        return exchange(method, origin, preflight, null);
    }

    private MockServerWebExchange exchange(HttpMethod method, String origin, boolean preflight,
                                          String requestHeaders) {
        // Spring 的 DefaultCorsProcessor 校验"实际请求的 scheme/host"，相对 URI 会直接抛
        // "Actual request scheme must not be null"，因此这里必须用绝对 URI
        MockServerHttpRequest.BaseBuilder<?> builder =
                MockServerHttpRequest.method(method, java.net.URI.create("http://localhost:8086/api/trips"));
        if (origin != null) {
            builder = builder.header(HttpHeaders.ORIGIN, origin);
        }
        if (preflight) {
            builder = builder.header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST");
        }
        if (requestHeaders != null) {
            builder = builder.header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, requestHeaders);
        }
        return MockServerWebExchange.from(builder.build());
    }

    /** 跑一遍 CorsWebFilter，返回「是否继续向下执行链」 */
    private boolean run(CorsConfigurationSource source, ServerWebExchange exchange) {
        CorsWebFilter filter = new CorsWebFilter(source);
        AtomicBoolean chained = new AtomicBoolean(false);
        filter.filter(exchange, ex -> {
            chained.set(true);
            return Mono.empty();
        }).block();
        return chained.get();
    }

    // ==================== 白名单解析 ====================

    @Test
    @DisplayName("未配置白名单 = 不允许任何跨域来源（fail-closed，而不是退回放行一切）")
    void emptyWhitelistAllowsNothing() {
        CorsConfiguration config = source("").getCorsConfiguration(exchange(HttpMethod.GET, APP, false));

        assertThat(config.getAllowedOrigins()).isEmpty();
    }

    @Test
    @DisplayName("逗号分隔解析，并剥掉结尾斜杠（浏览器发的 Origin 不带路径）")
    void parsesCommaSeparatedListAndStripsTrailingSlash() {
        assertThat(CorsPolicyConfig.parseOrigins(" https://a.com , https://b.com/ ,, "))
                .containsExactly("https://a.com", "https://b.com");
    }

    @Test
    @DisplayName("通配符 '*' 直接拒绝：它与 Allow-Credentials:true 冲突，浏览器会静默拒绝")
    void wildcardOriginIsRejected() {
        assertThatThrownBy(() -> CorsPolicyConfig.parseOrigins("https://a.com,*"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不允许使用通配符");
    }

    @Test
    @DisplayName("响应头收敛：Allow-Headers 只列前端真正会发的头，不再有 '*'")
    void allowedHeadersAreNarrowed() {
        CorsConfiguration config = source(APP).getCorsConfiguration(exchange(HttpMethod.GET, APP, false));

        assertThat(config.getAllowedHeaders()).contains("Authorization", "Content-Type", "X-Device-Id", "X-Refresh-Token");
        assertThat(config.getAllowedHeaders()).doesNotContain("*");
        // 内部身份头不该出现在允许列表里：客户端声明它们没有任何正当用途
        assertThat(config.getAllowedHeaders()).doesNotContain("X-User-Id", "X-User-Roles", "X-Internal-Token");
    }

    @Test
    @DisplayName("ISSUE-034：X-Share-Password 必须在允许列表里，否则跨域部署时分享密码会被预检拦下")
    void sharePasswordHeaderIsAllowed() {
        CorsConfiguration config = source(APP).getCorsConfiguration(exchange(HttpMethod.GET, APP, false));

        assertThat(config.getAllowedHeaders()).contains("X-Share-Password");
    }

    // ==================== 关键：不反射任意 Origin ====================

    @Test
    @DisplayName("白名单来源：回写该来源本身，且请求继续下行")
    void allowedOriginIsEchoed() {
        MockServerWebExchange ex = exchange(HttpMethod.GET, APP, false);

        boolean chained = run(source(APP), ex);

        assertThat(chained).isTrue();
        assertThat(ex.getResponse().getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isEqualTo(APP);
        assertThat(ex.getResponse().getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)).isEqualTo("true");
    }

    @Test
    @DisplayName("非白名单来源（evil.com）：403 且一个 CORS 头都不给，链不再下行")
    void foreignOriginIsRejected() {
        MockServerWebExchange ex = exchange(HttpMethod.GET, EVIL, false);

        boolean chained = run(source(APP), ex);

        assertThat(chained).isFalse();
        assertThat(ex.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ex.getResponse().getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isNull();
        assertThat(ex.getResponse().getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)).isNull();
    }

    @Test
    @DisplayName("空白名单下连 localhost 都拒绝 —— 没有配置就是没有授权")
    void emptyWhitelistRejectsEverything() {
        MockServerWebExchange ex = exchange(HttpMethod.GET, APP, false);

        boolean chained = run(source(""), ex);

        assertThat(chained).isFalse();
        assertThat(ex.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ex.getResponse().getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isNull();
    }

    @Test
    @DisplayName("预检（evil.com）：403，不再像修复前那样一律 200 + 反射 Origin")
    void preflightFromForeignOriginIsRejected() {
        MockServerWebExchange ex = exchange(HttpMethod.OPTIONS, EVIL, true);

        boolean chained = run(source(APP), ex);

        assertThat(chained).isFalse();
        assertThat(ex.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ex.getResponse().getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isNull();
    }

    @Test
    @DisplayName("预检（白名单）：回写该 Origin 且被 CORS 过滤器短路，不会打到业务")
    void preflightFromAllowedOriginIsShortCircuited() {
        MockServerWebExchange ex = exchange(HttpMethod.OPTIONS, APP, true);

        boolean chained = run(source(APP), ex);

        // 预检由 CORS 过滤器直接应答，不会被鉴权放行到业务（既不 401 也不落到 controller）
        assertThat(chained).isFalse();
        assertThat(ex.getResponse().getStatusCode()).isNotEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ex.getResponse().getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isEqualTo(APP);
    }

    @Test
    @DisplayName("预检声明的请求头按白名单逐条回写，绝不会出现 '*'")
    void preflightEchoesOnlyDeclaredAllowedHeaders() {
        MockServerWebExchange ex = exchange(HttpMethod.OPTIONS, APP, true, "authorization,content-type");

        run(source(APP), ex);

        String allowHeaders = String.join(",",
                ex.getResponse().getHeaders().get(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS));
        assertThat(allowHeaders).contains("authorization").contains("content-type").doesNotContain("*");
    }

    @Test
    @DisplayName("预检声明内部身份头（X-User-Id）→ 拒绝：修复前 Allow-Headers:* 是来者不拒")
    void preflightWithInternalIdentityHeaderIsRejected() {
        MockServerWebExchange ex = exchange(HttpMethod.OPTIONS, APP, true, "x-user-id");

        boolean chained = run(source(APP), ex);

        assertThat(chained).isFalse();
        assertThat(ex.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ex.getResponse().getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isNull();
    }

    @Test
    @DisplayName("没有 Origin 的请求（同源 / 服务端调用）不加任何 CORS 头，绝不回写字符串 null")
    void sameSiteRequestGetsNoCorsHeaders() {
        MockServerWebExchange ex = exchange(HttpMethod.GET, null, false);

        boolean chained = run(source(APP), ex);

        assertThat(chained).isTrue();
        assertThat(ex.getResponse().getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isNull();
    }
}
