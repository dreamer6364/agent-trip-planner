package com.tripplanner.plan.config;

import com.tripplanner.common.messaging.KafkaDlqTopics;
import com.tripplanner.common.messaging.KafkaRetryBackOff;
import com.tripplanner.common.messaging.MessageRetryClassifier;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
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
 * Kafka Consumer 配置
 *
 * <p>ISSUE-057（1.38.57）：本服务此前<b>没有任何容器错误处理器</b>。
 * ISSUE-029 给 planning-worker 与 notification-service 都装了“重试上限 + 死信”，
 * 唯独 plan-service 这条链路没接上 —— 而它恰恰是掌管 {@code planning_tasks}
 * 状态机的那一环：事件处理失败 = 任务永远卡在 RUNNING。</p>
 *
 * <h3>为什么必须显式 setCommonErrorHandler</h3>
 * <p>两个工厂都是本类自己 {@code new} 出来的（名字与 Boot 自动配置的
 * {@code kafkaListenerContainerFactory} 同名，因此自动配置会退让）。
 * Boot 只会把 {@link CommonErrorHandler} bean 装到<b>它自己造的</b>工厂上，
 * 自定义工厂必须手动装配 —— 这正是“定义了 bean 却没生效”的典型坑：
 * 死信配置看起来齐了，容器依旧走默认的“记一行日志然后跳过”。</p>
 */
@Configuration
@EnableKafka
public class KafkaConsumerConfig {

    /**
     * ISSUE-057：yml 里实际配的是 {@code spring.kafka.bootstrap-servers}，
     * 而消费端此前读的是 {@code kafka.bootstrap-servers}（该 key 从未被配置过），
     * 于是本地永远解析成兜底值 localhost:9092。消费端碰巧还能跑（多数部署里 broker
     * 就在本机），但死信生产者一旦连到错误的集群，失败消息就真的查无此人了。
     * 这里让两个口径统一，且优先取 yml 里那份。
     */
    @Value("${spring.kafka.bootstrap-servers:${kafka.bootstrap-servers:localhost:9092}}")
    private String bootstrapServers = "localhost:9092";

    // 下面三个同样给字段初始值（与 @Value 兜底值一致）：一是便于单测里直接 new，
    // 二是“yml 里漏了这一行”不会静默变成 null 消费者组。
    @Value("${kafka.consumer.group.planning:planning-worker-group}")
    private String planningGroup = "planning-worker-group";

    @Value("${kafka.consumer.group.notification:notification-service-group}")
    private String notificationGroup = "notification-service-group";

    @Value("${kafka.consumer.group.geo:geo-worker-group}")
    private String geoGroup = "geo-worker-group";

    // ---- ISSUE-057：重试与死信（口径复用 common-module，与另两个服务一致）----
    // 默认值与 @Value 的兜底值保持一致：便于在单测里直接 new 出来校验退避策略，
    // 也避免“配置漏了就变成 0 次重试（等于没有重试）”这种静默降级。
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
    public ConsumerFactory<String, Object> consumerFactory() {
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
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 10);
        props.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, 300000);
        props.put(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, 30000);
        return new DefaultKafkaConsumerFactory<>(props);
    }

    /**
     * 死信投递用的生产者。
     *
     * <p>ISSUE-057：本服务此前只消费不生产，没有任何生产者配置 —— 而这正是“消息丢了没人知道”
     * 的另一半原因：连投递死信的能力都没有。{@code acks=all} + 重试：死信是失败消息
     * 唯一的留痕，自己再丢一次就真的查无此人了。</p>
     */
    @Bean
    public ProducerFactory<String, Object> producerFactory() {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, JsonSerializer.class);
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.RETRIES_CONFIG, 3);
        return new DefaultKafkaProducerFactory<>(props);
    }

    @Bean
    public KafkaTemplate<String, Object> kafkaTemplate(ProducerFactory<String, Object> producerFactory) {
        return new KafkaTemplate<>(producerFactory);
    }

    /**
     * 死信投递器：把重试用完仍失败的消息原样转发到 {@code <原主题>.DLT}。
     *
     * <p>分区沿用原分区：换个分区会让同一分区内的消息乱序，排查时也对不上 offset。</p>
     */
    @Bean
    public DeadLetterPublishingRecoverer deadLetterPublishingRecoverer(KafkaTemplate<String, Object> template) {
        return new DeadLetterPublishingRecoverer(template, dlqDestinationResolver());
    }

    /** 原主题/分区 → 死信主题/分区（与 planning-worker、notification-service 共用 {@link KafkaDlqTopics} 口径） */
    public BiFunction<ConsumerRecord<?, ?>, Exception, TopicPartition> dlqDestinationResolver() {
        return (record, ex) -> new TopicPartition(KafkaDlqTopics.dlqTopic(record.topic()), record.partition());
    }

    /**
     * 容器级错误处理器：重试有上限，不可重试的立即转死信。
     *
     * <p>可重试（网络抖动、下游超时）→ 指数退避重投，最多 {@code kafka.retry.max-retries} 次；
     * 不可重试（{@link com.tripplanner.common.messaging.NonRetryableMessageException}：
     * 反序列化失败、必填字段缺失）→ 一次都不等，直接死信。
     * 两种路径都不会再出现“无限重投”或“静默丢弃”。</p>
     *
     * <p>{@code setCommitRecovered(true)}（默认）保证进入死信后 offset 会被提交 ——
     * 否则消息会在下次重平衡时又被捞出来再死一次。</p>
     */
    @Bean
    public CommonErrorHandler kafkaCommonErrorHandler(DeadLetterPublishingRecoverer recoverer) {
        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, retryBackOff());
        handler.setBackOffFunction(retryBackOffFunction());
        handler.setCommitRecovered(true);
        return handler;
    }

    /** 当前配置对应的指数退避策略 */
    public BackOff retryBackOff() {
        return KafkaRetryBackOff.exponential(retryInitialIntervalMs, retryMultiplier,
                retryMaxIntervalMs, maxRetries);
    }

    /**
     * 逐条消息判定退避策略：可重试的走指数退避，不可重试的一次都不等（直接进死信）。
     *
     * <p>抽成公开方法是为了让单测能直接验证判定口径 ——
     * “容器错误处理器存在”证明不了“不可重试的消息不会被白白重投三次”。</p>
     */
    public BiFunction<ConsumerRecord<?, ?>, Exception, BackOff> retryBackOffFunction() {
        return (record, ex) ->
                MessageRetryClassifier.isRetryable(ex) ? retryBackOff() : KafkaRetryBackOff.NO_RETRY;
    }

    /**
     * ISSUE-057：工厂是自己 new 的，Boot 不会替我们装错误处理器 —— 必须手动装。
     * 少了这一行，上面那一整套死信配置只是看起来齐了，失败照样无声无息。
     */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, Object> kafkaListenerContainerFactory(
            CommonErrorHandler kafkaCommonErrorHandler) {
        ConcurrentKafkaListenerContainerFactory<String, Object> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(consumerFactory());
        factory.setConcurrency(3);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        factory.setCommonErrorHandler(kafkaCommonErrorHandler);

        return factory;
    }

    /** 同上：geo 工厂也走同一套重试/死信口径，避免“换条链路又漏一遍”。 */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, Object> geoKafkaListenerContainerFactory(
            CommonErrorHandler kafkaCommonErrorHandler) {
        ConcurrentKafkaListenerContainerFactory<String, Object> factory =
                new ConcurrentKafkaListenerContainerFactory<>();

        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, geoGroup);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ErrorHandlingDeserializer.class);
        props.put(ErrorHandlingDeserializer.VALUE_DESERIALIZER_CLASS, JsonDeserializer.class);
        props.put(JsonDeserializer.TRUSTED_PACKAGES, "com.tripplanner.*");
        props.put(JsonDeserializer.USE_TYPE_INFO_HEADERS, false);
        props.put(JsonDeserializer.VALUE_DEFAULT_TYPE, "java.util.Map");

        factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(props));
        factory.setConcurrency(2);
        factory.setCommonErrorHandler(kafkaCommonErrorHandler);

        return factory;
    }
}
