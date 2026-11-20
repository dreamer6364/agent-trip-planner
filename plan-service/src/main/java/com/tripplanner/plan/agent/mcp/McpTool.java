package com.tripplanner.plan.agent.mcp;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * MCP Server 暴露的一个工具。
 *
 * @param name        工具名（调用时原样传给 tools/call）
 * @param description 工具说明，可能为空
 * @param inputSchema JSON Schema，描述 arguments 的字段
 */
public record McpTool(String name, String description, JsonNode inputSchema) {
}
