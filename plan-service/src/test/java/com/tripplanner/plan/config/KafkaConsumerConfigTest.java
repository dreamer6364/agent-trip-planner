package com.tripplanner.plan.config;

import com.tripplanner.common.messaging.MessageRetryClassifier;
import com.tripplanner.common.messaging.NonRetryableMessageException;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.KafkaListenerEndpoint;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.BackOffExecution;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-057：plan-service 的事件/任务消费必须有重试上限与死信归宿。
 *
 * <p>修复前本服务没有配任何容器错误处理器：消费端 catch 住异常只打一行日志，
 * 消息就此消失，{@code planning_tasks} 状态机永远停在 RUNNING。
 * ISSUE-029 修好了 planning-worker 与 notification-service，这里补上同一套口径。</p>
 */
class KafkaConsumerConfigTest {

    private final KafkaConsumerConfig config = new KafkaConsumerConfig();

    @BeforeEach
    void injectBootstrapServers() {
        // 单测里不走 Spring，@Value 字段为 null；给个占位值即可（不会真正建连）。
        // 不注入的话 DefaultKafkaConsumerFactory 会因为 props 里有 null 值直接 NPE，
        // 而这跟被测逻辑无关 —— 别让环境噪声掩盖真正的失败。
        ReflectionTestUtils.setField(config, "bootstrapServers", "localhost:9092");
        assertThat(ReflectionTestUtils.getField(config, "bootstrapServers")).isNotNull();
    }

    private static List<Long> drain(BackOff backOff) {
        BackOffExecution execution = backOff.start();
        List<Long> intervals = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            long next = execution.nextBackOff();
            if (next == BackOffExecution.STOP) {
                return intervals;
            }
            intervals.add(next);
        }
        throw new AssertionError("退避没有在 20 次内停止 —— 重试上限失效");
    }

    private static ConsumerRecord<String, Object> record(String topic, int partition, Object payload) {
        return new ConsumerRecord<>(topic, partition, 100L, 0L,
                org.apache.kafka.common.record.TimestampType.CREATE_TIME,
                0L, 0, 0, "k", payload, new RecordHeaders(), Optional.empty());
    }

    // ---------------- 重试上限 ----------------

    @Test
    @DisplayName("TC-01 默认重试 3 次后停止：修复前既无上限也无死信")
    void retryBackOffIsBounded() {
        assertThat(drain(config.retryBackOff())).hasSize(3);
    }

    @Test
    @DisplayName("TC-02 退避间隔按 1s / 2s / 4s 递增（与另两个服务同口径）")
    void retryBackOffIsExponential() {
        assertThat(drain(config.retryBackOff())).containsExactly(1_000L, 2_000L, 4_000L);
    }

    @Test
    @DisplayName("TC-03 不可重试的异常一次都不等：直接投死信")
    void nonRetryableGoesStraightToDlq() {
        BackOff backOff = config.retryBackOffFunction()
                .apply(record("planning.events", 0, Map.of()), new NonRetryableMessageException("坏消息"));

        assertThat(backOff.start().nextBackOff()).isEqualTo(BackOffExecution.STOP);
    }

    @Test
    @DisplayName("TC-04 普通异常按 3 次退避重投：不会无限重投把分区堵死")
    void retryableUsesBoundedBackOff() {
        IllegalStateException jitter = new IllegalStateException("Redis 抖动");

        assertThat(MessageRetryClassifier.isRetryable(jitter)).isTrue();
        assertThat(drain(config.retryBackOffFunction().apply(record("planning.events", 0, Map.of()), jitter)))
                .hasSize(3);
    }

    @Test
    @DisplayName("TC-11 判定函数真的挂到了错误处理器上（否则上面两条测的是空气）")
    void handlerUsesOurBackOffFunction() {
        CommonErrorHandler handler =
                config.kafkaCommonErrorHandler(mock(DeadLetterPublishingRecoverer.class));

        // DefaultErrorHandler 不暴露 getter，只能取内部字段。断言不走“是不是同一个对象”
        // （那只是自我比较），而是拿装上去的函数重新判一遍同样的消息，看结果是否一致。
        Object installed = ReflectionTestUtils.getField(handler, "userBackOffFunction");
        assertThat(installed)
                .as("错误处理器上没有退避函数：spring-kafka 字段名变了，或 setBackOffFunction 漏了")
                .isNotNull();

        @SuppressWarnings("unchecked")
        BiFunction<ConsumerRecord<?, ?>, Exception, BackOff> fn =
                (BiFunction<ConsumerRecord<?, ?>, Exception, BackOff>) installed;

        assertThat(fn.apply(record("planning.events", 0, Map.of()),
                new NonRetryableMessageException("坏消息")).start().nextBackOff())
                .isEqualTo(BackOffExecution.STOP);
        assertThat(drain(fn.apply(record("planning.events", 0, Map.of()),
                new IllegalStateException("抖动")))).hasSize(3);
    }

    // ---------------- 死信 ----------------

    @Test
    @DisplayName("TC-05 容器错误处理器是 DefaultErrorHandler")
    void commonErrorHandlerIsCreated() {
        CommonErrorHandler handler =
                config.kafkaCommonErrorHandler(mock(DeadLetterPublishingRecoverer.class));

        assertThat(handler).isInstanceOf(DefaultErrorHandler.class);
    }

    @Test
    @DisplayName("TC-06 死信主题 = 原主题 + .DLT，分区沿用原分区")
    void dlqDestinationKeepsTopicAndPartition() {
        TopicPartition destination = config.dlqDestinationResolver()
                .apply(record("planning.events", 1, Map.of("eventType", "PLANNING_COMPLETED")),
                        new RuntimeException("boom"));

        assertThat(destination.topic()).isEqualTo("planning.events.DLT");
        assertThat(destination.partition()).isEqualTo(1);
    }

    @Test
    @DisplayName("TC-07 planning.jobs 的坏消息同样有归宿（修复前 job=null 时 NPE 后无声无息）")
    void jobTopicAlsoHasDlq() {
        TopicPartition destination = config.dlqDestinationResolver()
                .apply(record("planning.jobs", 0, null), new RuntimeException("boom"));

        assertThat(destination.topic()).isEqualTo("planning.jobs.DLT");
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    @DisplayName("TC-08 失败事件真的被转发到 planning.events.DLT（修复前消息就此消失）")
    void publishesToDeadLetterTopic() {
        KafkaTemplate<String, Object> template = mock(KafkaTemplate.class);
        CompletableFuture<SendResult<String, Object>> sent = new CompletableFuture<>();
        sent.complete(null);
        given(template.send(any(ProducerRecord.class))).willReturn((CompletableFuture) sent);
        Consumer<?, ?> consumer = mock(Consumer.class);

        DeadLetterPublishingRecoverer recoverer =
                new DeadLetterPublishingRecoverer(template, config.dlqDestinationResolver());

        Map<String, Object> payload = Map.of("eventType", "PLANNING_COMPLETED", "taskId", "T1");
        ConsumerRecord<String, Object> rec = record("planning.events", 0, payload);
        recoverer.accept(rec, consumer, new IllegalStateException("数据库不可用"));

        ArgumentCaptor<ProducerRecord> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(template).send(captor.capture());

        assertThat(captor.getValue().topic()).isEqualTo("planning.events.DLT");
        assertThat(captor.getValue().value()).isEqualTo(payload);
    }

    // ---------------- 工厂真的装上了错误处理器 ----------------

    @Test
    @DisplayName("TC-09 主容器工厂装了错误处理器：Boot 不会替自定义工厂装配，漏了就是白配")
    void mainFactoryCarriesErrorHandler() {
        CommonErrorHandler handler =
                config.kafkaCommonErrorHandler(mock(DeadLetterPublishingRecoverer.class));

        ConcurrentMessageListenerContainer<String, Object> container =
                containerOf(config.kafkaListenerContainerFactory(handler), "planning.events");

        assertThat(container.getCommonErrorHandler()).isSameAs(handler);
    }

    @Test
    @DisplayName("TC-10 geo 容器工厂同样装了错误处理器（同一写法漏第二遍的典型位置）")
    void geoFactoryCarriesErrorHandler() {
        CommonErrorHandler handler =
                config.kafkaCommonErrorHandler(mock(DeadLetterPublishingRecoverer.class));

        ConcurrentMessageListenerContainer<String, Object> container =
                containerOf(config.geoKafkaListenerContainerFactory(handler), "geo.tasks");

        assertThat(container.getCommonErrorHandler()).isSameAs(handler);
    }

    /**
     * 由工厂创建一个真实容器（不启动，不连 Kafka），用来确认错误处理器真的被装上了。
     *
     * <p>断言要落在容器上而不是工厂上：工厂没有 {@code getCommonErrorHandler}，
     * 只看“有没有调用过 setter”证明不了容器会带着它去消费 —— 而 ISSUE-057 的病根
     * 恰恰是“配了一整套死信，容器却没接上”。</p>
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ConcurrentMessageListenerContainer<String, Object> containerOf(
            ConcurrentKafkaListenerContainerFactory<String, Object> factory, String topic) {
        KafkaListenerEndpoint endpoint = mock(KafkaListenerEndpoint.class);
        // 容器构造时会校验 topics/topicPattern/topicPartitions 三选一；
        // 并发度同理取一个正整数（endpoint 未指定时容器会用工厂自己的值）
        given(endpoint.getTopics()).willReturn(List.of(topic));
        given(endpoint.getConcurrency()).willReturn(3);
        return (ConcurrentMessageListenerContainer<String, Object>)
                factory.createListenerContainer(endpoint);
    }
}
