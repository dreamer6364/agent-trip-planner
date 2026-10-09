package com.tripplanner.gateway.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.cloud.gateway.filter.ratelimit.RateLimiter;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

/**
 * ISSUE-005：KeyResolver 与容错限流器的单元行为
 */
@DisplayName("限流器与 KeyResolver 单元行为")
class RateLimiterConfigTest {

    private final RateLimiterConfig config = new RateLimiterConfig();

    private static MockServerWebExchange exchange(String path, String xff, String userId) {
        MockServerHttpRequest.BaseBuilder<?> builder = MockServerHttpRequest.get(path)
                .remoteAddress(new InetSocketAddress("203.0.113.7", 54321));
        if (xff != null) {
            builder = builder.header("X-Forwarded-For", xff);
        }
        if (userId != null) {
            builder = builder.header("X-User-Id", userId);
        }
        return MockServerWebExchange.from(builder.build());
    }

    @Test
    @DisplayName("TC-01 ipKeyResolver：ip:{ip}:{path}")
    void ipKeyResolver_shouldUseIpAndPath() {
        KeyResolver resolver = config.ipKeyResolver();
        String key = resolver.resolve(exchange("/api/trips/1", null, null)).block();
        assertThat(key).startsWith("ip:").contains("/api/trips/1");
    }

    @Test
    @DisplayName("TC-02 authKeyResolver：auth:{ip}:{path}")
    void authKeyResolver_shouldUseAuthPrefix() {
        KeyResolver resolver = config.authKeyResolver();
        String key = resolver.resolve(exchange("/api/auth/login", null, null)).block();
        assertThat(key).startsWith("auth:").contains("/api/auth/login");
    }

    @Test
    @DisplayName("TC-03 userKeyResolver：有 X-User-Id 走 user 维度，无则回退 ip 维度")
    void userKeyResolver_shouldPreferUserId() {
        KeyResolver resolver = config.userKeyResolver();

        assertThat(resolver.resolve(exchange("/api/plan/1", null, "user-42")).block())
                .isEqualTo("user:user-42:/api/plan/1");
        assertThat(resolver.resolve(exchange("/api/plan/1", null, null)).block())
                .startsWith("ip:");
    }

    @Test
    @DisplayName("TC-04 容错限流器：底层拒绝则拒绝")
    void resilientLimiter_shouldDelegateDeny() {
        @SuppressWarnings("unchecked")
        RateLimiter<RedisRateLimiter.Config> delegate = mock(RateLimiter.class);
        given(delegate.isAllowed(anyString(), anyString()))
                .willReturn(Mono.just(new RateLimiter.Response(false, Map.of("X-RateLimit-Remaining", "0"))));

        ResilientRateLimiter limiter = new ResilientRateLimiter("test", delegate);
        RateLimiter.Response response = limiter.isAllowed("route", "key").block();

        assertThat(response).isNotNull();
        assertThat(response.isAllowed()).isFalse();
        assertThat(response.getHeaders()).containsEntry("X-RateLimit-Remaining", "0");
    }

    @Test
    @DisplayName("TC-05 容错限流器：底层抛异常（Redis 不可用）则 fail-open 放行")
    void resilientLimiter_shouldFailOpen() {
        @SuppressWarnings("unchecked")
        RateLimiter<RedisRateLimiter.Config> delegate = mock(RateLimiter.class);
        given(delegate.isAllowed(anyString(), anyString()))
                .willReturn(Mono.error(new IllegalStateException("Redis 不可用")));

        ResilientRateLimiter limiter = new ResilientRateLimiter("test", delegate);
        RateLimiter.Response response = limiter.isAllowed("route", "key").block();

        assertThat(response).isNotNull();
        assertThat(response.isAllowed()).isTrue();
    }

    @Test
    @DisplayName("TC-06 容错限流器：配置能力透传给被包装的限流器")
    void resilientLimiter_shouldDelegateConfig() {
        @SuppressWarnings("unchecked")
        RateLimiter<RedisRateLimiter.Config> delegate = mock(RateLimiter.class);
        RedisRateLimiter.Config delegateConfig = new RedisRateLimiter.Config();
        given(delegate.getConfigClass()).willReturn(RedisRateLimiter.Config.class);
        given(delegate.newConfig()).willReturn(delegateConfig);
        given(delegate.getConfig()).willReturn(Map.of("route", delegateConfig));

        ResilientRateLimiter limiter = new ResilientRateLimiter("test", delegate);

        assertThat(limiter.getConfigClass()).isEqualTo(RedisRateLimiter.Config.class);
        assertThat(limiter.newConfig()).isSameAs(delegateConfig);
        assertThat(limiter.getConfig()).containsEntry("route", delegateConfig);
    }

    @Test
    @DisplayName("TC-07 三个限流器可构造，并被容错包装持有")
    void limiters_shouldBeWrapped() {
        RedisTokenBucketRateLimiter raw = config.defaultRedisRateLimiter(
                mock(ReactiveStringRedisTemplate.class), config.tokenBucketScript());

        assertThat(raw).isNotNull();
        assertThat(config.authRateLimiter(raw)).isInstanceOf(ResilientRateLimiter.class);
        assertThat(config.apiRateLimiter(raw)).isInstanceOf(ResilientRateLimiter.class);
        assertThat(config.defaultRateLimiter(raw)).isInstanceOf(ResilientRateLimiter.class);
    }

    @Test
    @DisplayName("TC-08 令牌桶脚本不得调用 Redis 3.2+ 才有的 replicate_commands（否则 Redis 3.0 上静默失效）")
    void tokenBucketScript_shouldBeRedis3Compatible() {
        // 只看可执行行：注释里会提到这个函数名做说明
        String executable = Arrays.stream(config.tokenBucketScript().getScriptAsString().split("\n"))
                .filter(line -> !line.trim().startsWith("--"))
                .collect(Collectors.joining("\n"));

        assertThat(executable).doesNotContain("replicate_commands");
        assertThat(executable).contains("setex");
        assertThat(executable).contains("filled_tokens");
    }

    @Test
    @DisplayName("TC-09 底层限流器抛异常 - fail-open 放行并输出告警（不得静默）")
    void resilientLimiter_shouldWarnOnFailure() {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ResilientRateLimiter.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            RateLimiter<RedisRateLimiter.Config> delegate = mock(RateLimiter.class);
            given(delegate.isAllowed(anyString(), anyString()))
                    .willReturn(Mono.error(new IllegalStateException("Redis 脚本执行失败")));

            RateLimiter.Response response = new ResilientRateLimiter("test", delegate).isAllowed("route", "key").block();

            assertThat(response).isNotNull();
            assertThat(response.isAllowed()).isTrue();
            assertThat(appender.list).anySatisfy(event ->
                    assertThat(event.getFormattedMessage()).contains("限流器不可用", "fail-open"));
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("TC-10 令牌桶脚本不得调用 Redis 3.2+ 才有的 replicate_commands（否则 Redis 3.0 上静默失效）")
    void tokenBucketScript_shouldNotUseRedisServerTime() {
        String executable = Arrays.stream(config.tokenBucketScript().getScriptAsString().split("\n"))
                .filter(line -> !line.trim().startsWith("--"))
                .collect(Collectors.joining("\n"));

        assertThat(executable).doesNotContain("TIME");
    }
}
