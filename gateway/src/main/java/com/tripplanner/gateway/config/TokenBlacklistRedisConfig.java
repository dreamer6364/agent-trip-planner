package com.tripplanner.gateway.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.util.StringUtils;

/**
 * 网关侧读取"access token 吊销名单"的专用 Redis 连接（ISSUE-026）。
 *
 * <p>与 auth-service 的 {@code TokenBlacklistRedisConfig} 必须指向<b>同一个 Redis database</b>：
 * auth-service 写名单、网关读名单，落在不同 database 上就是"登出了却查不到"的假修复。
 * 网关自己的 {@code spring.data.redis.database} 是 5（限流在用），auth-service 是 0，
 * 因此这里单独开一条 database 可配（默认 0）的连接，不打扰既有用途。</p>
 *
 * <p>bean 声明为父类型 {@code ReactiveRedisTemplate<String, String>}：避免与自动配置的
 * {@code ReactiveStringRedisTemplate}（限流器在用）构成同类型歧义注入；
 * 名单侧统一用 {@code @Qualifier("blacklistRedisTemplate")} 取用。</p>
 */
@Configuration
public class TokenBlacklistRedisConfig {

    /** 名单专用模板的 bean 名，注入处一律用 {@code @Qualifier} 引用 */
    public static final String BLACKLIST_REDIS_TEMPLATE = "blacklistRedisTemplate";

    @Value("${spring.data.redis.host:localhost}")
    private String host;

    @Value("${spring.data.redis.port:6379}")
    private int port;

    @Value("${spring.data.redis.password:}")
    private String password;

    /** 必须与 auth-service / notification-service 的取值一致，默认值也一致 */
    @Value("${auth.token-blacklist.redis-database:0}")
    private int database;

    @Bean(name = BLACKLIST_REDIS_TEMPLATE)
    public ReactiveRedisTemplate<String, String> blacklistRedisTemplate() {
        // 不用 ReactiveStringRedisTemplate：它是自动配置那个 bean 的具体类型，
        // 再注册一个同类 bean 会让 Spring Cloud Gateway 的 RedisRateLimiter
        // （按 ReactiveStringRedisTemplate 注入）变成歧义注入，网关直接起不来。
        return new ReactiveRedisTemplate<>(blacklistConnectionFactory(), RedisSerializationContext.string());
    }

    @Bean(destroyMethod = "destroy")
    public LettuceConnectionFactory blacklistConnectionFactory() {
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration(host, port);
        config.setDatabase(database);
        if (StringUtils.hasText(password)) {
            config.setPassword(password);
        }
        LettuceConnectionFactory factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        return factory;
    }
}
