package com.tripplanner.notification.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.util.StringUtils;

/**
 * 通知服务读取"access token 吊销名单"的专用 Redis 连接（ISSUE-026）。
 *
 * <p>WebSocket 握手用的也是同一张 access token，用户登出之后它同样必须失效 ——
 * 否则 HTTP 接口封了，WS 推送还照发给已经下线的人。
 * 本服务自身的 {@code spring.data.redis.database} 是 4，名单必须与 auth-service（写）
 * 落在同一个 database，因此单独开一条 database 可配（默认 0）的连接。</p>
 *
 * <p>bean 声明为父类型 {@code RedisTemplate<String, String>}，避免与自动配置的
 * {@code stringRedisTemplate} 构成同类型歧义注入；取用处用
 * {@code @Qualifier("blacklistRedisTemplate")}。</p>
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

    /** 必须与 auth-service / gateway 的取值一致，默认值也一致 */
    @Value("${auth.token-blacklist.redis-database:0}")
    private int database;

    @Bean(name = BLACKLIST_REDIS_TEMPLATE)
    public RedisTemplate<String, String> blacklistRedisTemplate() {
        // 不用 StringRedisTemplate：它是自动配置 stringRedisTemplate 的具体类型，
        // 再注册一个同类 bean 会让「按 StringRedisTemplate 注入」的地方变成歧义注入。
        RedisTemplate<String, String> template = new RedisTemplate<>();
        template.setConnectionFactory(blacklistConnectionFactory());
        StringRedisSerializer stringSerializer = new StringRedisSerializer();
        template.setKeySerializer(stringSerializer);
        template.setValueSerializer(stringSerializer);
        template.afterPropertiesSet();
        return template;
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
