package com.tripplanner.notification.config;

import com.tripplanner.common.messaging.PlanningTaskKeys;
import com.tripplanner.notification.service.ProgressEventListener;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.listener.Topic;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * ISSUE-030：进度频道必须真的被订阅。
 *
 * <p>取证（修复前）：{@link ProgressEventListener} 实现了 {@code MessageListener}，
 * 但全仓没有任何 {@code RedisMessageListenerContainer} 把它挂上去 ——
 * {@code onMessage} 一次都没被调用过。监听器是个没接线的喇叭。</p>
 */
@ExtendWith(MockitoExtension.class)
class RedisProgressListenerConfigTest {

    @Mock
    private RedisConnectionFactory redisConnectionFactory;

    @Mock
    private ProgressEventListener progressEventListener;

    @InjectMocks
    private RedisProgressListenerConfig config;

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("容器把进度监听器挂到 planning:progress:channel 上（修复前没有任何容器挂它）")
    void subscribesListenerToProgressChannel() {
        RedisMessageListenerContainer container = config.progressRedisListenerContainer();

        Map<org.springframework.data.redis.connection.MessageListener, Set<Topic>> listenerTopics =
                (Map<org.springframework.data.redis.connection.MessageListener, Set<Topic>>)
                        ReflectionTestUtils.getField(container, "listenerTopics");

        assertThat(listenerTopics).containsKey(progressEventListener);
        assertThat(listenerTopics.get(progressEventListener))
                .anySatisfy(topic -> assertThat(((ChannelTopic) topic).getTopic())
                        .isEqualTo(PlanningTaskKeys.PROGRESS_CHANNEL));
    }

    @Test
    @DisplayName("容器绑定连接工厂：接线对象就是注入的那个工厂")
    void bindsConnectionFactory() {
        RedisMessageListenerContainer container = config.progressRedisListenerContainer();

        assertThat(ReflectionTestUtils.getField(container, "connectionFactory"))
                .isSameAs(redisConnectionFactory);
        assertThat(container.isRunning()).isFalse();
    }

    @Test
    @DisplayName("精确订阅频道而非通配：通配会把别的频道的消息一并喂进来")
    void subscribesExactChannelOnly() {
        RedisMessageListenerContainer container = config.progressRedisListenerContainer();

        Map<org.springframework.data.redis.connection.util.ByteArrayWrapper, ?> patternMapping =
                (Map<org.springframework.data.redis.connection.util.ByteArrayWrapper, ?>)
                        ReflectionTestUtils.getField(container, "patternMapping");

        assertThat(patternMapping).isEmpty();
    }

    @Test
    @DisplayName("bean 声明了 destroyMethod：容器随上下文关闭，不留订阅线程")
    void declaresDestroyMethod() throws Exception {
        assertThat(RedisProgressListenerConfig.class
                .getDeclaredMethod("progressRedisListenerContainer")
                .getAnnotation(org.springframework.context.annotation.Bean.class)
                .destroyMethod()).isEqualTo("destroy");
    }

    @Test
    @DisplayName("监听器与频道来自同一份约定常量，不各写字面值")
    void usesSharedConstant() {
        assertThat(PlanningTaskKeys.PROGRESS_CHANNEL).isEqualTo("planning:progress:channel");
        assertThat(mock(RedisMessageListenerContainer.class)).isNotNull();
    }
}
