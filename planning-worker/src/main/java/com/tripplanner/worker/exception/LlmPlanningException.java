package com.tripplanner.worker.exception;

/**
 * LLM 行程规划失败（ISSUE-014）
 *
 * <p>与普通的 {@link IllegalStateException} 不同，这类失败大多数是暂时性的
 * （LLM 超时、plan-service 临时不可用），应当交给 Kafka 重投 / 重试链，
 * 而不是直接进死信。用专门的异常类型把"是否可重试"显式表达出来，
 * 避免靠 {@code e.getMessage().contains("timeout")} 这种脆弱的字符串判断。</p>
 */
public class LlmPlanningException extends RuntimeException {

    private final boolean retryable;

    public LlmPlanningException(String message, boolean retryable) {
        super(message);
        this.retryable = retryable;
    }

    public LlmPlanningException(String message, Throwable cause, boolean retryable) {
        super(message, cause);
        this.retryable = retryable;
    }

    public boolean isRetryable() {
        return retryable;
    }
}
