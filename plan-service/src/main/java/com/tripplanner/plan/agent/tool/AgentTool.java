package com.tripplanner.plan.agent.tool;

import java.util.Map;

/**
 * 统一 Agent 工具接口。
 */
public interface AgentTool {

    AgentToolSpec spec();

    AgentToolResult execute(AgentToolContext context, Map<String, Object> arguments);
}
