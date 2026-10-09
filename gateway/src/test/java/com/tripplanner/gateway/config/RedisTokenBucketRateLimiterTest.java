package com.tripplanner.gateway.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.cloud.gateway.filter.ratelimit.RateLimiter;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-005：自实现令牌桶限流器的行为
 *
 * <p>重点覆盖两处"静默失效"的根因：</p>
 * <ul>
 *   <li>脚本不含 Redis 3.2+ 才有的 {@code replicate_commands()}；</li>
 *   <li>{@code now} 由应用侧传入（非空），脚本内因此不会调用 Redis 3.0 禁止的 TIME。</li>
 * </ul>
 */
@SuppressWarnings("unchecked")
@DisplayName("Redis 令牌桶限流器")
class RedisTokenBucketRateLimiterTest {

    private final ReactiveStringRedisTemplate redisTemplate = mock(ReactiveStringRedisTemplate.class);
    private final RedisScript<List<Long>> script = new RateLimiterConfig().tokenBucketScript();

    private RedisTokenBucketRateLimiter limiter() {
        return new RedisTokenBucketRateLimiter(redisTemplate, script, 10, 20, 1);
    }

    private void stubResult(List<Long> result) {
        given(redisTemplate.execute(ArgumentMatchers.<RedisScript<List<Long>>>any(),
                ArgumentMatchers.<String>anyList(),
                ArgumentMatchers.anyList()))
                .willReturn(Flux.just(result));
    }

    @Test
    @DisplayName("TC-01 令牌充足 - 放行，并返回标准 X-RateLimit-* 响应头")
    void allowed_shouldReturnHeaders() {
        stubResult(List.of(1L, 19L));

        RateLimiter.Response response = limiter().isAllowed("auth-service", "auth:127.0.0.1:/api/auth/login").block();

        assertThat(response).isNotNull();
        assertThat(response.isAllowed()).isTrue();
        assertThat(response.getHeaders())
                .containsEntry(RedisTokenBucketRateLimiter.REMAINING_HEADER, "19")
                .containsEntry(RedisTokenBucketRateLimiter.REPLENISH_RATE_HEADER, "10")
                .containsEntry(RedisTokenBucketRateLimiter.BURST_CAPACITY_HEADER, "20")
                .containsEntry(RedisTokenBucketRateLimiter.REQUESTED_TOKENS_HEADER, "1");
    }

    @Test
    @DisplayName("TC-02 令牌耗尽 - 拒绝")
    void denied_shouldNotAllow() {
        stubResult(List.of(0L, 0L));

        RateLimiter.Response response = limiter().isAllowed("auth-service", "auth:127.0.0.1:/api/auth/login").block();

        assertThat(response).isNotNull();
        assertThat(response.isAllowed()).isFalse();
        assertThat(response.getHeaders()).containsEntry(RedisTokenBucketRateLimiter.REMAINING_HEADER, "0");
    }

    @Test
    @DisplayName("TC-03 now 必须由应用侧传入非空值（否则脚本会在 Redis 3.x 上回退调用 TIME 而失败）")
    void nowArg_shouldBeNonEmpty() {
        stubResult(List.of(1L, 19L));

        limiter().isAllowed("auth-service", "auth:127.0.0.1:/api/auth/login").block();

        ArgumentCaptor<List> args = ArgumentCaptor.forClass(List.class);
        verify(redisTemplate).execute(ArgumentMatchers.<RedisScript<List<Long>>>any(),
                ArgumentMatchers.<String>anyList(), args.capture());

        List<?> captured = args.getValue();
        assertThat(captured).hasSize(4);
        assertThat(captured.get(0)).isEqualTo("10");
        assertThat(captured.get(1)).isEqualTo("20");
        assertThat(captured.get(2))
                .as("now 不能为空串 —— 空串会让脚本回退到 Redis 3.0 禁止调用的 TIME")
                .isInstanceOf(String.class)
                .isNotEqualTo("");
        assertThat(Long.parseLong((String) captured.get(2))).isGreaterThan(1_700_000_000L);
        assertThat(captured.get(3)).isEqualTo("1");
    }

    @Test
    @DisplayName("TC-04 脚本异常不得被吞掉 - 向上抛给 ResilientRateLimiter 做 fail-open 告警")
    void scriptError_shouldPropagateAndFailOpen() {
        given(redisTemplate.execute(ArgumentMatchers.<RedisScript<List<Long>>>any(),
                ArgumentMatchers.<String>anyList(),
                ArgumentMatchers.anyList()))
                .willReturn(Flux.error(new IllegalStateException("Redis 脚本执行失败")));

        ResilientRateLimiter resilient = new ResilientRateLimiter("auth", limiter());
        RateLimiter.Response response = resilient.isAllowed("auth-service", "key").block();

        assertThat(response).isNotNull();
        assertThat(response.isAllowed()).as("fail-open：Redis 故障不应把业务流量全部拒绝").isTrue();
    }

    @Test
    @DisplayName("TC-05 键名带路由与身份维度，避免不同路由共用同一个桶")
    void keys_shouldBeRouteAndIdentityScoped() {
        stubResult(List.of(1L, 19L));

        limiter().isAllowed("trip-service", "user:42:/api/trips/1").block();

        ArgumentCaptor<List> keys = ArgumentCaptor.forClass(List.class);
        verify(redisTemplate).execute(ArgumentMatchers.<RedisScript<List<Long>>>any(),
                keys.capture(), ArgumentMatchers.anyList());

        assertThat(keys.getValue()).hasSize(2);
        assertThat(keys.getValue().get(0))
                .isEqualTo("request_rate_limiter.{user:42:/api/trips/1:trip-service}.tokens");
        assertThat(keys.getValue().get(1).toString()).endsWith(".timestamp");
    }

    @Test
    @DisplayName("TC-06 配置能力与阈值对外可见")
    void config_shouldBeExposed() {
        RedisTokenBucketRateLimiter limiter = limiter();

        assertThat(limiter.getConfigClass()).isEqualTo(RedisRateLimiter.Config.class);
        assertThat(limiter.newConfig()).isNotNull();
        assertThat(limiter.getConfig()).containsKey("defaultFilters");
        assertThat(limiter.getReplenishRate()).isEqualTo(10);
        assertThat(limiter.getBurstCapacity()).isEqualTo(20);
        assertThat(limiter.toString()).contains("replenishRate=10");
    }

    @Test
    @DisplayName("TC-07 入参校验：requestedTokens >= 1，routeId / id 不得为空")
    void invalidArguments_shouldBeRejected() {
        assertThat(catchThrowable(() -> new RedisTokenBucketRateLimiter(redisTemplate, script, 10, 20, 0)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(catchThrowable(() -> limiter().isAllowed("trip-service", null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(catchThrowable(() -> limiter().isAllowed(null, "key")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
