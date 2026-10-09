package com.tripplanner.gateway.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.ratelimit.RateLimiter;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.util.Assert;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Redis 令牌桶限流器（自实现）
 *
 * <p>ISSUE-005：本来打算直接用 Spring Cloud Gateway 的 {@link RedisRateLimiter}，但它在
 * Redis 3.x 上有两处硬性不兼容，且失败方式是「静默放行」，压测打不出任何 429：</p>
 * <ol>
 *   <li>内置脚本 {@code META-INF/scripts/request_rate_limiter.lua} 首行调用
 *       {@code redis.replicate_commands()} —— 该函数 Redis 3.2 才有，3.0.x 上直接
 *       {@code attempt to call field 'replicate_commands' (a nil value)}；</li>
 *   <li>{@link RedisRateLimiter#isAllowed} 固定把 {@code now} 传成空串，脚本只能回退到
 *       {@code redis.call('TIME')} —— 而 Redis 3.0 禁止脚本调用非确定性命令，报
 *       {@code Write commands not allowed after non deterministic commands}。</li>
 * </ol>
 * <p>两条叠起来意味着：只要 Redis 是 3.0.x，SCG 的限流器就永远在 fail-open，且日志全无声响。
 * 因此这里自己实现：用 {@code scripts/token_bucket.lua}（去掉版本受限调用），并由应用侧
 * 直接传入 {@code now}，脚本内不再调用 TIME。</p>
 *
 * <p>取舍：时间取应用侧时钟而非 Redis 时钟，多节点部署时若节点间存在明显时钟偏移，
 * 令牌补充速率会有偏差；换来的是每请求只一次 Redis 往返（取 Redis 时间需要额外一次 TIME 调用）。
 * 令牌桶本身是「近似计数」语义，秒级偏差可接受。</p>
 *
 * <p>异常不在这里吞掉，交给 {@link ResilientRateLimiter} 统一 fail-open 并告警 ——
 * 静默放行正是这次故障最难排查的地方。</p>
 */
@Slf4j
public class RedisTokenBucketRateLimiter implements RateLimiter<RedisRateLimiter.Config> {

    public static final String REMAINING_HEADER = "X-RateLimit-Remaining";
    public static final String REPLENISH_RATE_HEADER = "X-RateLimit-Replenish-Rate";
    public static final String BURST_CAPACITY_HEADER = "X-RateLimit-Burst-Capacity";
    public static final String REQUESTED_TOKENS_HEADER = "X-RateLimit-Requested-Tokens";

    private static final String KEY_PREFIX = "request_rate_limiter.{";

    private final ReactiveStringRedisTemplate redisTemplate;
    private final RedisScript<List<Long>> script;
    private final RedisRateLimiter.Config config;

    public RedisTokenBucketRateLimiter(ReactiveStringRedisTemplate redisTemplate,
                                       RedisScript<List<Long>> script,
                                       int replenishRate,
                                       int burstCapacity,
                                       int requestedTokens) {
        Assert.notNull(redisTemplate, "redisTemplate must not be null");
        Assert.notNull(script, "script must not be null");
        Assert.isTrue(requestedTokens >= 1, "requestedTokens must be >= 1");
        this.redisTemplate = redisTemplate;
        this.script = script;
        this.config = new RedisRateLimiter.Config()
                .setReplenishRate(replenishRate)
                .setBurstCapacity(burstCapacity)
                .setRequestedTokens(requestedTokens);
    }

    @Override
    public Mono<RateLimiter.Response> isAllowed(String routeId, String id) {
        Assert.notNull(routeId, "routeId must not be null");
        Assert.notNull(id, "id must not be null");

        String prefix = KEY_PREFIX + id + ":" + routeId + "}";
        List<String> keys = List.of(prefix + ".tokens", prefix + ".timestamp");
        // now 必须由应用侧给出：Redis 3.x 不允许脚本调用 TIME（非确定性命令）
        List<String> args = List.of(String.valueOf(config.getReplenishRate()),
                String.valueOf(config.getBurstCapacity()),
                String.valueOf(Instant.now().getEpochSecond()),
                String.valueOf(config.getRequestedTokens()));

        return redisTemplate.execute(script, keys, args)
                .next()
                .map(results -> new RateLimiter.Response(
                        Long.valueOf(1L).equals(results.get(0)), headers(results.get(1))));
    }

    private Map<String, String> headers(Long tokensLeft) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(REMAINING_HEADER, String.valueOf(tokensLeft));
        headers.put(REPLENISH_RATE_HEADER, String.valueOf(config.getReplenishRate()));
        headers.put(BURST_CAPACITY_HEADER, String.valueOf(config.getBurstCapacity()));
        headers.put(REQUESTED_TOKENS_HEADER, String.valueOf(config.getRequestedTokens()));
        return headers;
    }

    @Override
    public Class<RedisRateLimiter.Config> getConfigClass() {
        return RedisRateLimiter.Config.class;
    }

    @Override
    public RedisRateLimiter.Config newConfig() {
        return new RedisRateLimiter.Config();
    }

    @Override
    public Map<String, RedisRateLimiter.Config> getConfig() {
        return Map.of("defaultFilters", config);
    }

    public int getReplenishRate() {
        return config.getReplenishRate();
    }

    public int getBurstCapacity() {
        return config.getBurstCapacity();
    }

    @Override
    public String toString() {
        return "RedisTokenBucketRateLimiter{replenishRate=" + config.getReplenishRate()
                + ", burstCapacity=" + config.getBurstCapacity()
                + ", requestedTokens=" + config.getRequestedTokens() + '}';
    }
}
