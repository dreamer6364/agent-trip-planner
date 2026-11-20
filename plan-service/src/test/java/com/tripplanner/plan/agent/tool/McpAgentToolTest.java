package com.tripplanner.plan.agent.tool;

import com.tripplanner.plan.agent.mcp.AmapMcpService;
import com.tripplanner.plan.agent.mcp.McpTool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpAgentToolTest {

    @Test
    @DisplayName("MCP 错误文本应映射为失败结果，不能当成功 observation")
    void errorText_shouldMapToFailure() {
        AmapMcpService mcp = mock(AmapMcpService.class);
        when(mcp.callTool(eq("maps_weather"), anyMap()))
                .thenReturn("错误：工具返回错误: quota exceeded");
        McpAgentTool tool = new McpAgentTool(mcp,
                new McpTool("maps_weather", "天气", null));

        AgentToolResult result = tool.execute(
                new AgentToolContext(ToolScope.CHAT, "run-1", "杭州"),
                Map.of("city", "杭州"));

        assertThat(result.success()).isFalse();
        assertThat(result.errorCode()).isEqualTo("MCP_ERROR");
        assertThat(result.observation()).contains("quota exceeded");
    }

    @Test
    @DisplayName("MCP 空文本应映射为失败结果")
    void emptyText_shouldMapToFailure() {
        AmapMcpService mcp = mock(AmapMcpService.class);
        when(mcp.callTool(eq("maps_weather"), anyMap())).thenReturn("");
        McpAgentTool tool = new McpAgentTool(mcp,
                new McpTool("maps_weather", "天气", null));

        AgentToolResult result = tool.execute(
                new AgentToolContext(ToolScope.CHAT, "run-2", "杭州"),
                Map.of("city", "杭州"));

        assertThat(result.success()).isFalse();
        assertThat(result.errorCode()).isEqualTo("MCP_EMPTY");
    }
}
