package com.tripplanner.plan.agent.tool;

/**
 * 单次工具调用可使用的上下文。
 *
 * @param scope   调用场景
 * @param runId   本次 Agent 运行的标识，用于日志与 trace 关联
 * @param city    本次行程城市，可空
 */
public record AgentToolContext(ToolScope scope, String runId, String city) {

    public String cityOr(String fallback) {
        return city == null || city.isBlank() ? fallback : city;
    }
}
