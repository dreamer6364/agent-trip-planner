package com.tripplanner.plan.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.tripplanner.plan.agent.mcp.AmapMcpService;
import com.tripplanner.plan.agent.mcp.McpTool;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 高德 MCP 工具适配器。
 */
final class McpAgentTool implements AgentTool {

    private final AmapMcpService mcpService;
    private final McpTool tool;
    private final AgentToolSpec spec;

    McpAgentTool(AmapMcpService mcpService, McpTool tool) {
        this.mcpService = mcpService;
        this.tool = tool;
        this.spec = new AgentToolSpec(
                tool.name(),
                description(tool),
                parameters(tool.inputSchema()),
                requiredParameters(tool.inputSchema()),
                true,
                ToolSource.MCP,
                Set.of(ToolScope.REACT_PLAN, ToolScope.CHAT),
                2);
    }

    @Override
    public AgentToolSpec spec() {
        return spec;
    }

    @Override
    public AgentToolResult execute(AgentToolContext context, Map<String, Object> arguments) {
        String text = mcpService.callTool(tool.name(), arguments);
        if (text == null || text.isBlank()) {
            return AgentToolResult.failure("MCP_EMPTY", "MCP 工具没有返回内容");
        }
        if (text.startsWith("错误") || text.startsWith("Error")) {
            return AgentToolResult.failure("MCP_ERROR", text);
        }
        return AgentToolResult.ok(text);
    }

    private static String description(McpTool tool) {
        String description = tool.description();
        return description == null || description.isBlank()
                ? "高德 MCP 工具 " + tool.name()
                : description;
    }

    private static List<String> parameters(JsonNode schema) {
        List<String> names = new ArrayList<>();
        if (schema == null || !schema.isObject()) {
            return names;
        }
        JsonNode properties = schema.get("properties");
        if (properties != null && properties.isObject()) {
            properties.fieldNames().forEachRemaining(names::add);
        }
        return names;
    }

    private static List<String> requiredParameters(JsonNode schema) {
        List<String> names = new ArrayList<>();
        if (schema == null || !schema.isObject()) {
            return names;
        }
        JsonNode required = schema.get("required");
        if (required != null && required.isArray()) {
            for (JsonNode item : required) {
                if (item.isTextual() && !item.asText().isBlank()) {
                    names.add(item.asText());
                }
            }
        }
        return names;
    }
}
