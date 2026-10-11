package com.tripplanner.notification.config;

import com.tripplanner.common.messaging.KafkaDlqTopics;
import com.tripplanner.common.messaging.KafkaRetryBackOff;
import com.tripplanner.common.messaging.MessageRetryClassifier;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.serializer.JsonSerializer;
import org.springframework.util.backoff.BackOff;

import java.util.HashMap;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * 规划事件消费的重试与死信配置。
 *
 * <p>ISSUE-029（1.38.29）：{@code PlanningEventConsumer} 此前把异常整个吞掉 ——
 * {@code catch} 里只打一行日志、不 ack，注释写着"让 Kafka 重试"。实际上既没有重试次数上限
 * 也没有死信：失败的消息要么被无限重投（容器默认行为），要么因为异常被吞、offset 悬空
 * 而在重平衡后又被捞出来一次，用户永远收不到通知，运维也看不到任何痕迹。</p>
 *
 * <p>这里定义唯一的 {@link CommonErrorHandler} bean —— Spring Boot 的
 * {@code KafkaAnnotationDrivenConfiguration} 会自动把它装到自动配置的容器工厂上，
 * 因此不必自己重建 {@code kafkaListenerContainerFactory}，yml 里的
 * {@code spring.kafka.listener.*}（ack 模式、并发度）继续生效。</p>
 */
@Configuration
public class KafkaConsumerConfig {

    @Value("${spring.kafka.bootstrap-servers:localhost:9092}")
    private String bootstrapServers;

    // 默认值与 @Value 的兜底值保持一致：单测里直接 new 出来就能校验退避策略，
    // 也避免"配置漏了就变成 0 次重试（等于没有重试）"这种静默降级。
    /** 最大重试次数（不含首次执行）；用完后投递死信主题 */
    @Value("${kafka.retry.max-retries:3}")
    private int maxRetries = 3;

    @Value("${kafka.retry.initial-interval-ms:1000}")
    private long retryInitialIntervalMs = 1000L;

    @Value("${kafka.retry.multiplier:2.0}")
    private double retryMultiplier = 2.0;

    @Value("${kafka.retry.max-interval-ms:30000}")
    private long retryMaxIntervalMs = 30_000L;

    /**
     * 死信投递用的生产者。
     *
     * <p>{@code acks=all} + 重试：死信是失败消息唯一的留痕，自己再丢一次就真的查无此人了。
     * 本服务此前没有任何生产者配置（只消费不生产），这里补上。</p>
     */
    @Bean
    public ProducerFactory<Object, Object> producerFactory() {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, JsonSerializer.class);
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.RETRIES_CONFIG, 3);
        return new org.springframework.kafka.core.DefaultKafkaProducerFactory<>(props);
    }

    @Bean
    public KafkaTemplate<Object, Object> kafkaTemplate(ProducerFactory<Object, Object> producerFactory) {
        return new KafkaTemplate<>(producerFactory);
    }

    /**
     * 死信投递器：把重试用完仍失败的事件原样转发到 {@code <原主题>.DLT}。
     */
    @Bean
    public DeadLetterPublishingRecoverer deadLetterPublishingRecoverer(KafkaTemplate<Object, Object> template) {
        return new DeadLetterPublishingRecoverer(template, dlqDestinationResolver());
    }

    /** 原主题/分区 → 死信主题/分区（与 planning-worker 共用 {@link KafkaDlqTopics} 口径） */
    public BiFunction<ConsumerRecord<?, ?>, Exception, TopicPartition> dlqDestinationResolver() {
        return (record, ex) -> new TopicPartition(KafkaDlqTopics.dlqTopic(record.topic()), record.partition());
    }

    /**
     * 容器级错误处理器：重试有上限，不可重试的立即转死信。
     */
    @Bean
    public CommonErrorHandler kafkaCommonErrorHandler(DeadLetterPublishingRecoverer recoverer) {
        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, retryBackOff());
        handler.setBackOffFunction((record, ex) ->
                MessageRetryClassifier.isRetryable(ex) ? retryBackOff() : KafkaRetryBackOff.NO_RETRY);
        handler.setCommitRecovered(true);
        return handler;
    }

    /** 当前配置对应的指数退避策略 */
    public BackOff retryBackOff() {
        return KafkaRetryBackOff.exponential(retryInitialIntervalMs, retryMultiplier,
                retryMaxIntervalMs, maxRetries);
    }
}
