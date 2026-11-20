package com.tripplanner.plan.agent.tool;

/**
 * 一次工具调用的可观测记录。
 *
 * @param tool             工具名
 * @param arguments        已脱敏、截断的参数摘要
 * @param success          是否成功
 * @param deduplicated     是否命中同会话去重缓存
 * @param durationMs       耗时毫秒
 * @param errorCode        失败错误码
 */
public record AgentToolTrace(
        String tool,
        String arguments,
        boolean success,
        boolean deduplicated,
        long durationMs,
        String errorCode) {
}
