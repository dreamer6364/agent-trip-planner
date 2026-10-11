package com.tripplanner.common.messaging;

/**
 * Kafka 消费失败后"要不要重试"的判定口径。
 *
 * <p>ISSUE-029（1.38.29）：修复前两侧各写了一份 {@code isRetryable}，靠
 * {@code e.getMessage()} 里有没有 timeout / connection / unavailable 三个关键字来猜。
 * 猜错的代价是双向的 —— 反序列化失败这类永久性错误被当成"网络抖动"无限重投，
 * 而"Read timed out"（写的是 timed out，不含 timeout）之类的真·抖动反而被判成不可重试，
 * 直接 {@code ack} 丢掉。</p>
 *
 * <p>现在改成<b>显式标记优先</b>：谁抛出、谁知道这次失败是不是永久性的，
 * 由它抛 {@link NonRetryableMessageException} 说清楚；判定方只负责沿 cause 链找这个标记。</p>
 *
 * <h3>为什么默认是"可重试"</h3>
 * <p>未标记的异常一律重试。反过来的默认值（默认不重试）意味着任何没被预判到的抖动
 * 都会让消息一步跨进死信，用户任务直接失败；而默认重试的最坏结果只是多跑几次
 * —— 重试次数有上限，跑完照样进死信，不会无限循环。宁可多试几次，不要错杀。</p>
 *
 * <h3>为什么沿 cause 链找</h3>
 * <p>容器拿到的是 {@code ListenerExecutionFailedException} 之类的包装异常，
 * 真正的失败原因在 cause 里；只看最外层必定全部误判为"未知 → 可重试"。</p>
 */
public final class MessageRetryClassifier {

    private MessageRetryClassifier() {
    }

    /**
     * 异常链上是否存在"不可重试"标记。
     *
     * @param t 异常；为 null 视为无标记
     */
    public static boolean hasNonRetryableMarker(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof NonRetryableMessageException) {
                return true;
            }
            // 防御自引用 cause 链（极少数框架会这么构造），避免死循环
            if (c.getCause() == c) {
                break;
            }
        }
        return false;
    }

    /**
     * 是否应该重试（重试次数用完后由容器投递死信）。
     *
     * @param t 异常；null 视为可重试
     */
    public static boolean isRetryable(Throwable t) {
        return !hasNonRetryableMarker(t);
    }
}
