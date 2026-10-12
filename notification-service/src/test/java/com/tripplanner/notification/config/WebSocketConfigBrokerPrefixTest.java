package com.tripplanner.notification.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.messaging.support.ExecutorSubscribableChannel;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * ISSUE-030 回归防线：{@code /user} 绝不能被注册成 broker 目标前缀。
 *
 * <p>{@code /user} 是<b>用户目标前缀</b}，由 {@code UserDestinationMessageHandler} 负责解析。
 * 一旦把它同时写进 {@code enableSimpleBroker}，broker 就会认领 {@code /user/**}：
 * 客户端订阅落在 {@code /user/queue/progress}，而 {@code convertAndSendToUser} 发出的是
 * {@code /queue/progress-user{sessionId}} —— 两套目的地从此对不上，消息全部进空订阅。</p>
 *
 * <p>这类故障<b>没有任何信号</b>：不抛异常、不写日志，服务端 DEBUG 日志反而一路显示
 * "Processing MESSAGE ... /queue/progress-user{...}"，看上去完全正常；连接健康、用户在线，
 * 客户端就是一条消息都收不到。端到端冒烟能在真 Redis + 真 STOMP 客户端下抓到它，
 * 但那样一条用例绑死了外部依赖，CI 上跑不了 —— 这里用不依赖任何中间件的方式盯住同一件事。</p>
 */
class WebSocketConfigBrokerPrefixTest {

    @Test
    @DisplayName("broker 目标前缀不得包含 /user（否则 /user/** 推送全部落进空订阅）")
    void userMustNotBeABrokerDestinationPrefix() {
        SimpleBrokerMessageHandler broker = simpleBrokerOf(config());

        assertThat(broker.getDestinationPrefixes())
                .as("broker 目标前缀")
                .doesNotContain("/user")
                .contains("/queue", "/topic");
    }

    @Test
    @DisplayName("/user 仍须是用户目标前缀，否则 convertAndSendToUser 无法按会话路由")
    void userRemainsTheUserDestinationPrefix() {
        MessageBrokerRegistry registry = new MessageBrokerRegistry(
                new ExecutorSubscribableChannel(), new ExecutorSubscribableChannel());
        config().configureMessageBroker(registry);

        assertThat(ReflectionTestUtils.getField(registry, "userDestinationPrefix"))
                .as("用户目标前缀")
                .isEqualTo("/user");
    }

    private static SimpleBrokerMessageHandler simpleBrokerOf(WebSocketConfig config) {
        MessageBrokerRegistry registry = new MessageBrokerRegistry(
                new ExecutorSubscribableChannel(), new ExecutorSubscribableChannel());
        config.configureMessageBroker(registry);
        // getSimpleBroker 是 protected，反射取出来直接断言前缀集合
        return ReflectionTestUtils.invokeMethod(registry, "getSimpleBroker",
                new ExecutorSubscribableChannel());
    }

    private static WebSocketConfig config() {
        WebSocketConfig config = new WebSocketConfig(mock(JwtHandshakeInterceptor.class));
        // @Value 字段在纯单元测试里不会被注入，显式置空即可（解析逻辑另有单测覆盖）
        ReflectionTestUtils.setField(config, "allowedOrigins", "");
        return config;
    }
}
