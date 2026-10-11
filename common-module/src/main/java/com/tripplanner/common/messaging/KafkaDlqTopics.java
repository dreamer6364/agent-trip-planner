package com.tripplanner.common.messaging;

/**
 * Kafka 死信队列（DLQ）主题命名约定。
 *
 * <p>ISSUE-029（1.38.29）：此前消费端失败只有两种下场 —— 判定为"可重试"就原样抛回容器，
 * 容器无限重投，一条毒丸消息能把整个分区永久堵死；判定为"不可重试"就
 * {@code ack.acknowledge()}，消息<b>彻底消失</b>，既没有告警也没有留痕，
 * 用户只看到"行程一直转圈"。两种下场都不可接受。</p>
 *
 * <p>正确做法是给每条失败的消息一个"终点站"：重试有上限，用完就投递到死信主题，
 * 消息本体 + 异常信息都留在那儿，可查、可重放。于是三个服务（planning-worker、
 * notification-service 以及后续接入的服务）必须用同一套命名口径，
 * 否则运维按 {@code *.DLT} 去找死信时只会找到一部分，等于没建。所以约定放在这里。</p>
 *
 * <h3>为什么用 {@code .DLT} 后缀</h3>
 * <p>这是 spring-kafka 社区与 Spring Cloud Stream 的既有惯例（Dead Letter Topic），
 * 运维侧一眼能认出来；同时保留原主题名，便于反查"这条死信当初是哪个业务的"。
 * 分区沿用原分区，避免同一分区的消息被重排到别的分区造成顺序错乱。</p>
 */
public final class KafkaDlqTopics {

    /** 死信主题后缀：{@code planning.jobs} → {@code planning.jobs.DLT} */
    public static final String DLQ_SUFFIX = ".DLT";

    private KafkaDlqTopics() {
    }

    /**
     * 原主题 → 死信主题。
     *
     * @param sourceTopic 原主题名
     * @return 死信主题名
     * @throws IllegalArgumentException 主题名为空（说明是代码写错了 topic 常量，越早炸越好）
     */
    public static String dlqTopic(String sourceTopic) {
        if (sourceTopic == null || sourceTopic.isBlank()) {
            throw new IllegalArgumentException("sourceTopic 不能为空：无法推导死信主题");
        }
        return sourceTopic + DLQ_SUFFIX;
    }

    /**
     * 判断是否已是死信主题。
     *
     * <p>用途：死信消费端（人工重放工具）不应再把失败的消息投回死信主题自身，
     * 否则会形成自我循环。目前只有重放脚本会用到。</p>
     */
    public static boolean isDeadLetter(String topic) {
        return topic != null && topic.endsWith(DLQ_SUFFIX);
    }
}
