package com.tripplanner.gateway.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.ratelimit.RateLimiter;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 限流器容错包装：底层限流器（Redis）不可用时 fail-open 放行
 *
 * <p>ISSUE-005 把限流真正挂到路由上之后，Redis 故障会直接沿 {@code isAllowed()} 抛出错误，
 * 在默认链路下会变成整站 5xx —— 用一个可用性组件把「可用性问题」放大成「全站不可用」是不可接受的。
 * 限流属于「尽力而为」的防护：Redis 挂掉时应放行并记录告警，而不是拒绝全部流量。</p>
 *
 * <p>放行是有意为之（fail-open），与认证类 fail-closed 组件（{@code GatewayHeaderAuthFilter}、
 * JWT 验签）的取向相反，原因见上：限流失效只降低防护强度，认证失效等于失守。</p>
 */
@Slf4j
public class ResilientRateLimiter implements RateLimiter<RedisRateLimiter.Config> {

    /** 同一异常源的告警输出间隔，避免 Redis 故障期间每条请求都打一条日志 */
    private static final long WARN_INTERVAL_MILLIS = 30_000L;

    private final String name;
    private final RateLimiter<RedisRateLimiter.Config> delegate;
    private final AtomicLong lastWarnAtMillis = new AtomicLong(0);

    public ResilientRateLimiter(String name, RateLimiter<RedisRateLimiter.Config> delegate) {
        this.name = name;
        this.delegate = delegate;
    }

    @Override
    public Mono<Response> isAllowed(String routeId, String id) {
        return delegate.isAllowed(routeId, id)
                .onErrorResume(error -> {
                    warnThrottled(routeId, error);
                    return Mono.just(new Response(true, Map.of()));
                });
    }

    @Override
    public Class<RedisRateLimiter.Config> getConfigClass() {
        return delegate.getConfigClass();
    }

    @Override
    public RedisRateLimiter.Config newConfig() {
        return delegate.newConfig();
    }

    @Override
    public Map<String, RedisRateLimiter.Config> getConfig() {
        return delegate.getConfig();
    }

    @Override
    public String toString() {
        return "ResilientRateLimiter{name='" + name + "', delegate=" + delegate + '}';
    }

    /**
     * 告警节流：Redis 不可用时每秒可能成百上千条请求，日志必须降频（只打异常类型与消息，不含请求内容）。
     */
    private void warnThrottled(String routeId, Throwable error) {
        long now = System.currentTimeMillis();
        long last = lastWarnAtMillis.get();
        if (now - last < WARN_INTERVAL_MILLIS || !lastWarnAtMillis.compareAndSet(last, now)) {
            return;
        }
        log.warn("限流器不可用，本次请求放行（fail-open）：name={}, routeId={}, 原因={}",
                name, routeId, error.toString());
    }
}
