package com.tripplanner.plan.agent.tool;

import com.tripplanner.plan.agent.mcp.AmapMcpService;
import com.tripplanner.plan.agent.mcp.McpTool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 工具注册表：内置与 MCP 工具目录合并，内置工具优先。
 */
class AgentToolRegistryTest {

    private static AgentTool builtIn() {
        AgentTool tool = mock(AgentTool.class);
        when(tool.spec()).thenReturn(new AgentToolSpec(
                "geocode", "查坐标", List.of("query"), List.of("query"),
                true, ToolSource.BUILTIN, Set.of(ToolScope.REACT_PLAN), 3));
        return tool;
    }

    @Test
    @DisplayName("目录同时包含内置与 MCP 工具，并标注只读")
    void catalog_shouldContainBuiltInAndMcpTools() {
        AmapMcpService mcp = mock(AmapMcpService.class);
        when(mcp.isEnabled()).thenReturn(true);
        when(mcp.tools()).thenReturn(List.of(new McpTool("maps_weather", "天气", null)));
        when(mcp.hasTool("maps_weather")).thenReturn(true);

        AgentToolRegistry registry = new AgentToolRegistry(List.of(builtIn()), mcp);

        String catalog = registry.catalog(ToolScope.REACT_PLAN);

        assertThat(catalog).contains("geocode");
        assertThat(catalog).contains("maps_weather");
        assertThat(catalog).contains("read-only");
        assertThat(registry.find(ToolScope.REACT_PLAN, "maps_weather")).isPresent();
    }

    @Test
    @DisplayName("MCP 禁用时目录只含内置工具")
    void catalog_shouldExcludeMcpWhenDisabled() {
        AmapMcpService mcp = mock(AmapMcpService.class);
        when(mcp.isEnabled()).thenReturn(false);

        AgentToolRegistry registry = new AgentToolRegistry(List.of(builtIn()), mcp);

        assertThat(registry.catalog(ToolScope.REACT_PLAN))
                .contains("geocode")
                .doesNotContain("maps_weather");
        assertThat(registry.find(ToolScope.REACT_PLAN, "maps_weather")).isEmpty();
    }

    @Test
    @DisplayName("内置工具优先于同名 MCP 工具")
    void builtIn_shouldWinNameCollision() {
        AmapMcpService mcp = mock(AmapMcpService.class);
        when(mcp.isEnabled()).thenReturn(true);
        when(mcp.hasTool("geocode")).thenReturn(true);
        when(mcp.tools()).thenReturn(List.of(new McpTool("geocode", "MCP geocode", null)));

        AgentToolRegistry registry = new AgentToolRegistry(List.of(builtIn()), mcp);

        AgentTool found = registry.find(ToolScope.REACT_PLAN, "geocode").orElseThrow();
        assertThat(found.spec().source()).isEqualTo(ToolSource.BUILTIN);
        assertThat(registry.catalog(ToolScope.REACT_PLAN)).doesNotContain("MCP geocode");
    }
}
