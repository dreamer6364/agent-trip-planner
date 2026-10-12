package com.tripplanner.notification.config;

import com.tripplanner.common.messaging.PlanningTaskKeys;
import com.tripplanner.notification.service.ProgressEventListener;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * 订阅 planning-worker 的实时进度频道（ISSUE-030）。
 *
 * <p>{@link ProgressEventListener} 实现了 {@code MessageListener}，但全仓从未把它挂到
 * 任何 {@link RedisMessageListenerContainer} 上 —— 也就是说 {@code onMessage} 从来没有被
 * 调用过一次。就算消息里带了 userId、会话也注册了，进度依然推不出去：监听器是个没人接线的喇叭。</p>
 *
 * <p>这里补上这根线。用 {@code ChannelTopic} 精确订阅 {@link PlanningTaskKeys#PROGRESS_CHANNEL}，
 * 不用 {@code PatternTopic} 通配 —— 通配会把本库里其它频道的消息一并喂进来，
 * 而监听器只认识进度这一种格式。</p>
 *
 * <p>注意：Redis 的 Pub/Sub 是<b>服务器级</b>的，与 {@code SELECT} 的 database 无关，
 * 因此本服务与 planning-worker 连的 database 不同也能正常收到消息（映射键的读写才是另一回事）。</p>
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class RedisProgressListenerConfig {

    private final RedisConnectionFactory redisConnectionFactory;
    private final ProgressEventListener progressEventListener;

    @Bean(destroyMethod = "destroy")
    public RedisMessageListenerContainer progressRedisListenerContainer() {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(redisConnectionFactory);
        container.addMessageListener(progressEventListener,
                new ChannelTopic(PlanningTaskKeys.PROGRESS_CHANNEL));
        log.info("已订阅进度频道: {}", PlanningTaskKeys.PROGRESS_CHANNEL);
        return container;
    }
}
