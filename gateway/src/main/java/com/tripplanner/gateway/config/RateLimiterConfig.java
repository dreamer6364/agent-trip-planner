package com.tripplanner.gateway.config;

import com.tripplanner.gateway.util.ClientIpResolver;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.cloud.gateway.filter.ratelimit.RateLimiter;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;

/**
 * 限流配置
 * Redis Token Bucket + KeyResolver (IP/User/Endpoint)
 */
@Configuration
public class RateLimiterConfig {

    @Value("${rate-limit.default.replenish-rate:100}")
    private int defaultReplenishRate;

    @Value("${rate-limit.default.burst-capacity:200}")
    private int defaultBurstCapacity;

    @Value("${rate-limit.auth.replenish-rate:10}")
    private int authReplenishRate;

    @Value("${rate-limit.auth.burst-capacity:20}")
    private int authBurstCapacity;

    @Value("${rate-limit.api.replenish-rate:50}")
    private int apiReplenishRate;

    @Value("${rate-limit.api.burst-capacity:100}")
    private int apiBurstCapacity;

    /**
     * 令牌桶 Lua 脚本
     *
     * <p>ISSUE-005：不使用 Spring Cloud Gateway 内置的 {@code META-INF/scripts/request_rate_limiter.lua}。
     * 该脚本首行调用 {@code redis.replicate_commands()}（Redis 3.2+ 才有），在 Redis 3.0.x 上执行即报错；
     * 而 {@link RedisRateLimiter} 对脚本异常是 {@code onErrorResume} 静默放行（allowed=1、remaining=-1），
     * 于是限流"配置齐全、路由已挂载、但永远不生效"，且日志里没有任何告警。
     * 这里换成 {@code scripts/token_bucket.lua}（同一算法，去掉版本受限调用），Redis 3.0 与 7.x 均可执行。</p>
     */
    @Bean
    @SuppressWarnings({"unchecked", "rawtypes"})
    public RedisScript<List<Long>> tokenBucketScript() {
        DefaultRedisScript<List<Long>> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("scripts/token_bucket.lua"));
        // RedisScript 的泛型擦除后只有 List.class 可用（Spring Cloud Gateway 内置脚本同理）
        script.setResultType((Class<List<Long>>) (Class) List.class);
        return script;
    }

    /**
     * 默认限流器 (IP 维度)
     *
     * <p>ISSUE-005：此前这些 bean 定义了却无人消费（路由上没有任何 requestRateLimiter 过滤器），
     * 现在由 {@link RouteConfig} 按路由挂载。对外暴露的是 {@link ResilientRateLimiter} 包装，
     * Redis 不可用时 fail-open，避免把限流组件的故障放大成整站 5xx。</p>
     */
    @Bean(name = "defaultRedisRateLimiter")
    public RedisTokenBucketRateLimiter defaultRedisRateLimiter(ReactiveStringRedisTemplate redisTemplate,
                                                              @Qualifier("tokenBucketScript") RedisScript<List<Long>> script) {
        return new RedisTokenBucketRateLimiter(redisTemplate, script, defaultReplenishRate, defaultBurstCapacity, 1);
    }

    @Bean
    @Primary
    public RateLimiter defaultRateLimiter(@Qualifier("defaultRedisRateLimiter") RedisTokenBucketRateLimiter delegate) {
        return new ResilientRateLimiter("default", delegate);
    }

    /**
     * 认证接口限流器 (更严格)
     */
    @Bean(name = "authRedisRateLimiter")
    public RedisTokenBucketRateLimiter authRedisRateLimiter(ReactiveStringRedisTemplate redisTemplate,
                                                           @Qualifier("tokenBucketScript") RedisScript<List<Long>> script) {
        return new RedisTokenBucketRateLimiter(redisTemplate, script, authReplenishRate, authBurstCapacity, 1);
    }

    @Bean
    public RateLimiter authRateLimiter(@Qualifier("authRedisRateLimiter") RedisTokenBucketRateLimiter delegate) {
        return new ResilientRateLimiter("auth", delegate);
    }

    /**
     * API 接口限流器 (用户维度)
     */
    @Bean(name = "apiRedisRateLimiter")
    public RedisTokenBucketRateLimiter apiRedisRateLimiter(ReactiveStringRedisTemplate redisTemplate,
                                                          @Qualifier("tokenBucketScript") RedisScript<List<Long>> script) {
        return new RedisTokenBucketRateLimiter(redisTemplate, script, apiReplenishRate, apiBurstCapacity, 1);
    }

    @Bean
    public RateLimiter apiRateLimiter(@Qualifier("apiRedisRateLimiter") RedisTokenBucketRateLimiter delegate) {
        return new ResilientRateLimiter("api", delegate);
    }

    /**
     * KeyResolver: IP 维度
     * Key: ratelimit:ip:{ip}:{path}
     */
    @Bean
    @Primary
    public KeyResolver ipKeyResolver() {
        return exchange -> {
            String ip = getClientIp(exchange.getRequest());
            String path = exchange.getRequest().getPath().value();
            return Mono.just("ip:" + ip + ":" + path);
        };
    }

    /**
     * KeyResolver: 用户维度
     * Key: ratelimit:user:{userId}:{path}
     */
    @Bean
    public KeyResolver userKeyResolver() {
        return exchange -> {
            String userId = exchange.getRequest().getHeaders().getFirst("X-User-Id");
            if (userId == null) {
                String ip = getClientIp(exchange.getRequest());
                String path = exchange.getRequest().getPath().value();
                return Mono.just("ip:" + ip + ":" + path);
            }
            String path = exchange.getRequest().getPath().value();
            return Mono.just("user:" + userId + ":" + path);
        };
    }

    /**
     * KeyResolver: 认证接口 (IP + 端点)
     */
    @Bean
    public KeyResolver authKeyResolver() {
        return exchange -> {
            String ip = getClientIp(exchange.getRequest());
            String path = exchange.getRequest().getPath().value();
            return Mono.just("auth:" + ip + ":" + path);
        };
    }

    /**
     * Resilience4j RateLimiter 注册表 (用于编程式限流)
     */
    @Bean
    public RateLimiterRegistry rateLimiterRegistry() {
        io.github.resilience4j.ratelimiter.RateLimiterConfig defaultConfig = io.github.resilience4j.ratelimiter.RateLimiterConfig.custom()
                .limitRefreshPeriod(Duration.ofSeconds(1))
                .limitForPeriod(defaultReplenishRate)
                .timeoutDuration(Duration.ofMillis(500))
                .build();

        return RateLimiterRegistry.of(defaultConfig);
    }

    /**
     * ISSUE-056：此前这里手抄了一份"取 XFF 第一跳"的解析 —— 第一跳恰恰是客户端能任意
     * 填写的值，换一个头就是新的令牌桶，IP 维度限流形同虚设。
     * 现在统一走 {@link ClientIpResolver}：只有 TCP 对端落在可信代理网段时才看转发头。
     *
     * <p>Setter 注入而非构造注入：本类在单测里被直接 {@code new RateLimiterConfig()}，
     * 字段不能是 null —— 因此给一个最保守的默认值（只认 TCP 对端），由 Spring 覆盖。</p>
     */
    private ClientIpResolver clientIpResolver = ClientIpResolver.builder().trustForwardedHeaders(false).build();

    @Autowired(required = false)
    public void setClientIpResolver(ClientIpResolver clientIpResolver) {
        if (clientIpResolver != null) {
            this.clientIpResolver = clientIpResolver;
        }
    }

    private String getClientIp(org.springframework.http.server.reactive.ServerHttpRequest request) {
        String remoteAddress = request.getRemoteAddress() != null
                ? request.getRemoteAddress().getAddress().getHostAddress()
                : null;
        return clientIpResolver.resolve(remoteAddress,
                request.getHeaders().get("X-Forwarded-For"),
                request.getHeaders().getFirst("X-Real-IP"));
    }
}
