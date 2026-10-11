package com.tripplanner.worker.config;

import com.tripplanner.common.messaging.KafkaDlqTopics;
import com.tripplanner.common.messaging.KafkaRetryBackOff;
import com.tripplanner.worker.consumer.JobRetryClassifier;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.*;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.support.serializer.JsonSerializer;
import org.springframework.util.backoff.BackOff;

import java.util.HashMap;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * Planning Worker Kafka 配置
 */
@Configuration
@EnableKafka
public class KafkaConsumerConfig {

    @Value("${kafka.bootstrap-servers:localhost:9092}")
    private String bootstrapServers;

    @Value("${kafka.consumer.group.planning:planning-worker-group}")
    private String planningGroup;

    @Value("${kafka.consumer.concurrency:4}")
    private int concurrency;

    // ---- ISSUE-029：重试与死信 ----
    // 默认值与 @Value 的兜底值保持一致：便于在单测里直接 new 出来校验退避策略，
    // 也避免"配置漏了就变成 0 次重试（等于没有重试）"这种静默降级。
    /** 最大重试次数（不含首次执行）；用完后投递死信主题 */
    @Value("${kafka.retry.max-retries:3}")
    private int maxRetries = 3;

    /** 首次重试前的等待 */
    @Value("${kafka.retry.initial-interval-ms:1000}")
    private long retryInitialIntervalMs = 1000L;

    /** 每次重试的间隔倍数 */
    @Value("${kafka.retry.multiplier:2.0}")
    private double retryMultiplier = 2.0;

    /** 单次等待上限 */
    @Value("${kafka.retry.max-interval-ms:30000}")
    private long retryMaxIntervalMs = 30_000L;

    @Bean
    public ProducerFactory<String, Object> producerFactory() {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, JsonSerializer.class);
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        return new DefaultKafkaProducerFactory<>(props);
    }

    @Bean
    public KafkaTemplate<String, Object> kafkaTemplate() {
        return new KafkaTemplate<>(producerFactory());
    }

    @Bean
    public ConsumerFactory<String, Object> planningConsumerFactory() {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, planningGroup);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ErrorHandlingDeserializer.class);
        props.put(ErrorHandlingDeserializer.VALUE_DESERIALIZER_CLASS, JsonDeserializer.class);
        props.put(JsonDeserializer.TRUSTED_PACKAGES, "com.tripplanner.*");
        props.put(JsonDeserializer.USE_TYPE_INFO_HEADERS, false);
        props.put(JsonDeserializer.VALUE_DEFAULT_TYPE, "java.util.Map");
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 5);
        props.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, 600000);
        props.put(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, 60000);
        props.put(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, 20000);
        return new DefaultKafkaConsumerFactory<>(props);
    }

    /**
     * 死信投递器：把重试用完仍失败的消息原样转发到 {@code <原主题>.DLT}。
     *
     * <p>ISSUE-029：修复前失败消息只有两种下场 —— 无限重投（毒丸消息把分区堵死），
     * 或 {@code ack.acknowledge()} 后彻底消失（无告警、无留痕）。死信主题是它们的终点站：
     * 消息本体 + 异常信息都留着，可查、可重放。</p>
     *
     * <p>分区沿用原分区：换个分区会让同一分区内的消息乱序，排查时也对不上 offset。</p>
     */
    @Bean
    public DeadLetterPublishingRecoverer deadLetterPublishingRecoverer(KafkaTemplate<String, Object> template) {
        return new DeadLetterPublishingRecoverer(template, dlqDestinationResolver());
    }

    /** 原主题/分区 → 死信主题/分区（与 notification-service 共用 {@link KafkaDlqTopics} 口径） */
    public BiFunction<org.apache.kafka.clients.consumer.ConsumerRecord<?, ?>, Exception, TopicPartition>
            dlqDestinationResolver() {
        return (record, ex) -> new TopicPartition(KafkaDlqTopics.dlqTopic(record.topic()), record.partition());
    }

    /**
     * 容器级错误处理器：重试有上限 + 用完进死信。
     *
     * <p>可重试（网络抖动、LLM 超时）→ 指数退避重投，最多 {@code kafka.retry.max-retries} 次；
     * 不可重试（消息本身有问题）→ 一次都不等，直接死信。
     * 两种路径都不会再出现"无限重投"或"静默 ack 丢弃"。</p>
     *
     * <p>{@code setCommitRecovered(true)}（默认）保证进入死信后 offset 会被提交 ——
     * 否则消息会在下次重平衡时又被捞出来再死一次。</p>
     */
    @Bean
    public CommonErrorHandler kafkaCommonErrorHandler(DeadLetterPublishingRecoverer recoverer) {
        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, retryBackOff());
        handler.setBackOffFunction((record, ex) ->
                JobRetryClassifier.isRetryable(ex) ? retryBackOff() : KafkaRetryBackOff.NO_RETRY);
        handler.setCommitRecovered(true);
        return handler;
    }

    /** 当前配置对应的指数退避策略 */
    public BackOff retryBackOff() {
        return KafkaRetryBackOff.exponential(retryInitialIntervalMs, retryMultiplier,
                retryMaxIntervalMs, maxRetries);
    }

    @Bean
    @Primary
    public ConcurrentKafkaListenerContainerFactory<String, Object> kafkaListenerContainerFactory(
            CommonErrorHandler kafkaCommonErrorHandler) {
        ConcurrentKafkaListenerContainerFactory<String, Object> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(planningConsumerFactory());
        factory.setConcurrency(concurrency);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        // ISSUE-029：不设错误处理器时，失败要么无限重投、要么被消费端 ack 丢弃
        factory.setCommonErrorHandler(kafkaCommonErrorHandler);
        return factory;
    }
}