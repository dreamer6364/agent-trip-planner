package com.tripplanner.worker.consumer;

import com.tripplanner.common.messaging.MessageRetryClassifier;
import com.tripplanner.worker.exception.LlmPlanningException;

/**
 * 规划任务消费失败后"要不要重试"的判定。
 *
 * <p>ISSUE-029（1.38.29）：修复前的 {@code isRetryable} 只看 {@code e.getMessage()} 里
 * 有没有 timeout / connection / unavailable —— 靠猜。猜错的两种代价都已发生过：</p>
 * <ul>
 *   <li>把永久性错误（JSON 解析失败、消息体为 null）当成抖动 → 无限重投，分区被毒丸消息堵死；</li>
 *   <li>把真·抖动（"Read timed out"，写的是 timed out 不含 timeout）判成不可重试
 *       → {@code ack.acknowledge()} 后消息彻底消失，用户只看到行程一直转圈。</li>
 * </ul>
 *
 * <p>现在：{@link LlmPlanningException#isRetryable()} 与
 * {@link com.tripplanner.common.messaging.NonRetryableMessageException} 是显式信号，
 * 其余一律按"可重试"处理 —— 重试有上限、用完进死信，多试几次的代价远小于错杀一条真任务。</p>
 */
public final class JobRetryClassifier {

    private JobRetryClassifier() {
    }

    /**
     * @param t 异常；null 视为可重试
     * @return true 表示退避重投；false 表示跳过重试直接进死信
     */
    public static boolean isRetryable(Throwable t) {
        // 1) LLM 失败自带重试语义（超时可重试、结果非法不可重试），优先于默认值
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof LlmPlanningException lpe) {
                return lpe.isRetryable();
            }
            if (c.getCause() == c) {
                break;
            }
        }
        // 2) 其余交给通用标记判定（默认可重试）
        return MessageRetryClassifier.isRetryable(t);
    }
}
