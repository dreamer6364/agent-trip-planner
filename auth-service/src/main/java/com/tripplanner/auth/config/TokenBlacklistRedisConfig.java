package com.tripplanner.auth.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.util.StringUtils;

/**
 * Access Token 吊销名单专用的 Redis 连接（ISSUE-026）。
 *
 * <p><b>为什么不复用主 RedisTemplate</b>：吊销名单是<b>跨服务共享</b>的 ——
 * auth-service 写、gateway 与 notification-service 读，三者必须落在同一个 Redis database。
 * 而各服务现有的 {@code spring.data.redis.database} 是分散的（auth=0 / gateway=5 / notification=4），
 * 直接复用主连接会出现"auth 写进 db0、网关去 db5 查，永远查不到"的假修复。
 * 与其改三个服务的既有 database（会顺带清空限流桶等业务缓存），不如给名单一条
 * <b>独立的、database 可配且三处默认一致</b>的连接。</p>
 *
 * <p><b>为什么 bean 声明成 {@code RedisTemplate<String, String>} 而不是
 * {@code StringRedisTemplate}</b>：本服务已有一个自动配置的 {@code stringRedisTemplate}
 * （登录失败计数在用）。再注册一个同类型 bean 会让无 {@code @Qualifier} 的注入点变成歧义注入。
 * 声明成父类型后，按 {@code StringRedisTemplate} 注入的地方候选仍只有一个，
 * 名单侧统一用 {@code @Qualifier("blacklistRedisTemplate")} 精确取用。</p>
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

    /** 名单所在 database —— 三个服务默认值必须一致，否则等于没吊销 */
    @Value("${auth.token-blacklist.redis-database:0}")
    private int database;

    @Bean(name = BLACKLIST_REDIS_TEMPLATE)
    public RedisTemplate<String, String> blacklistRedisTemplate() {
        // 刻意不用 StringRedisTemplate：它是自动配置 stringRedisTemplate 的具体类型，
        // 再注册一个同类 bean 会让所有「按 StringRedisTemplate 注入」的地方变成歧义注入
        // （登录失败计数就是这么注入的，启动即失败）。这里用父类型 + 字符串序列化器，
        // 运行期类型与自动配置那个不重叠，注入点各取所需。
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
