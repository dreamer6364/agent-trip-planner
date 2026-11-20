package com.tripplanner.plan.agent.tool;

import java.util.Set;

/**
 * 单个工具调用会话的硬约束。
 *
 * <p>预算、超时、结果大小、只读与白名单都在执行器中强制执行，不依赖提示词约束模型。
 *
 * @param maxTotalCalls   单会话最多工具调用次数
 * @param maxCallsPerTool 单会话同一工具最多调用次数
 * @param maxMcpCalls     单会话最多 MCP 调用次数
 * @param timeoutMs       单次工具调用超时时间
 * @param maxResultChars  回填给模型的最大结果字符数
 * @param readOnlyOnly    是否只允许只读工具
 * @param allowedTools    工具白名单；空集合表示不限制
 */
public record ToolPolicy(
        int maxTotalCalls,
        int maxCallsPerTool,
        int maxMcpCalls,
        int timeoutMs,
        int maxResultChars,
        boolean readOnlyOnly,
        Set<String> allowedTools) {

    public ToolPolicy {
        if (maxTotalCalls < 0 || maxCallsPerTool < 0 || maxMcpCalls < 0
                || timeoutMs <= 0 || maxResultChars < 0) {
            throw new IllegalArgumentException("工具策略数值不合法");
        }
        allowedTools = allowedTools == null ? Set.of() : Set.copyOf(allowedTools);
    }

    /**
     * 各场景的默认策略。
     */
    public static ToolPolicy forScope(ToolScope scope) {
        return switch (scope) {
            case REACT_PLAN -> new ToolPolicy(6, 3, 2, 15_000, 6_000, true, Set.of());
            case CHAT -> new ToolPolicy(2, 1, 2, 8_000, 1_500, true, Set.of("maps_weather"));
            case EDIT -> new ToolPolicy(0, 0, 0, 1_000, 0, true, Set.of());
        };
    }

    public boolean allows(ToolScope scope) {
        return switch (scope) {
            case REACT_PLAN -> maxTotalCalls > 0;
            case CHAT -> maxTotalCalls > 0;
            case EDIT -> false;
        };
    }

    public boolean allowsTool(String toolName) {
        return allowedTools.isEmpty() || allowedTools.contains(toolName);
    }
}
