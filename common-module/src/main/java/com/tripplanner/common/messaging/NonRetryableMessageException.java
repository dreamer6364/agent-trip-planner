package com.tripplanner.common.messaging;

/**
 * 标记"这条消息本身有问题，重试多少次都不会成功"，应跳过重试直接进入死信队列。
 *
 * <p>ISSUE-029（1.38.29）：修复前消费端判定"不可重试"的做法是 {@code ack.acknowledge()}
 * 后直接 return —— 消息连个尸体都没留下。判定依据也不可靠：只看异常消息里有没有
 * timeout / connection / unavailable 三个关键字，于是"JSON 解析失败""消息体为 null"
 * 这类永久性错误和"对端暂时不可用"被混为一谈，前者白白重投到天荒地老，后者反而被丢掉。</p>
 *
 * <p>与其让消费端猜，不如让抛出的一方说清楚：这是一条<b>结构性</b>的坏消息
 * （反序列化失败、必填字段缺失、事件类型为空……），重投一万次还是同一句报错。
 * 容器错误处理器看到这个标记就不再退避，直接投递死信。</p>
 *
 * <p>没有标记任何异常的默认值是"可重试" —— 宁可多试几次再进死信，也不要把一条
 * 只是碰巧抖了一下就失败的任务当成垃圾扔掉。</p>
 */
public class NonRetryableMessageException extends RuntimeException {

    public NonRetryableMessageException(String message) {
        super(message);
    }

    public NonRetryableMessageException(String message, Throwable cause) {
        super(message, cause);
    }
}
