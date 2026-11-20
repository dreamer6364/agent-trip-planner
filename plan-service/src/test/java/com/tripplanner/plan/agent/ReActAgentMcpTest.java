package com.tripplanner.plan.agent;

import com.tripplanner.plan.agent.mcp.AmapMcpService;
import com.tripplanner.plan.agent.mcp.McpTool;
import com.tripplanner.plan.agent.tool.AgentToolExecutor;
import com.tripplanner.plan.agent.tool.AgentToolRegistry;
import com.tripplanner.plan.agent.tool.DistanceAgentTool;
import com.tripplanner.plan.agent.tool.GeocodeAgentTool;
import com.tripplanner.plan.service.GeocodeService;
import com.tripplanner.plan.service.RouteService;
import dev.langchain4j.model.chat.ChatLanguageModel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ReActAgent 的统一工具层接线：工具目录进 prompt，MCP 直连与 mcp 动作别名都能路由，
 * 预算与未知工具在执行层拦截。
 */
@ExtendWith(MockitoExtension.class)
class ReActAgentMcpTest {

    private static final String FINAL_ANSWER = """
            {"thought":"done","finalAnswer":{"places":[
              {"name":"西湖","type":"scenic","priority":"must","preferredDurationMin":120,"lat":30.24,"lng":120.15}
            ],"meals":[{"type":"lunch","durationMin":90}]}}
            """;

    @Mock
    private GeocodeService geocodeService;
    @Mock
    private RouteService routeService;
    @Mock
    private AmapMcpService amapMcpService;
    @Mock
    private ChatLanguageModel chatModel;

    private ReActAgent agent;

    @BeforeEach
    void setUp() {
        when(amapMcpService.isEnabled()).thenReturn(true);
        when(amapMcpService.tools()).thenReturn(List.of(
                new McpTool("maps_weather", "查询城市天气", null)));
        when(amapMcpService.hasTool("maps_weather")).thenReturn(true);
        AgentToolRegistry registry = new AgentToolRegistry(List.of(
                new GeocodeAgentTool(geocodeService),
                new DistanceAgentTool(geocodeService, routeService)), amapMcpService);
        agent = new ReActAgent(registry, new AgentToolExecutor(registry));
    }

    @Test
    @DisplayName("mcp 动作别名：目录进 prompt，observation 回填到工具结果")
    void mcpAction_shouldCallCatalogToolAndReturnObservation() {
        when(chatModel.generate(anyString())).thenReturn(
                "{\"thought\":\"查天气\",\"action\":{\"tool\":\"mcp\",\"params\":"
                        + "{\"name\":\"maps_weather\",\"arguments\":{\"city\":\"杭州\"}}}}",
                FINAL_ANSWER);
        when(amapMcpService.callTool(eq("maps_weather"), eq(Map.of("city", "杭州"))))
                .thenReturn("{\"temperature\":\"26\"}");

        Map<String, Object> result = agent.executeReActLoop(
                chatModel, "杭州两日游", "2026-10-30", "2026-10-31", "walk", "杭州");

        verify(chatModel, org.mockito.Mockito.atLeastOnce())
                .generate(contains("maps_weather"));
        verify(amapMcpService).callTool("maps_weather", Map.of("city", "杭州"));
        assertThat(result.get("toolResults").toString()).contains("26");
        assertThat((List<?>) result.get("places")).hasSize(1);
        assertThat((List<?>) result.get("toolTrace")).hasSize(1);
        assertThat(result.get("toolSummary").toString()).contains("calls=1");
    }

    @Test
    @DisplayName("mcp 动作别名的 arguments 是 JSON 字符串时也能路由")
    void mcpActionWithJsonStringArguments_shouldRoute() {
        when(chatModel.generate(anyString())).thenReturn(
                "{\"thought\":\"查天气\",\"action\":{\"tool\":\"mcp\",\"params\":"
                        + "{\"name\":\"maps_weather\",\"arguments\":"
                        + "\"{\\\"city\\\":\\\"杭州\\\"}\"}}}",
                FINAL_ANSWER);
        when(amapMcpService.callTool(eq("maps_weather"), eq(Map.of("city", "杭州"))))
                .thenReturn("sunny");

        Map<String, Object> result = agent.executeReActLoop(
                chatModel, "杭州两日游", "2026-10-30", "2026-10-31", "walk", "杭州");

        verify(amapMcpService).callTool("maps_weather", Map.of("city", "杭州"));
        assertThat((List<?>) result.get("places")).hasSize(1);
    }

    @Test
    @DisplayName("模型直接拿 MCP 工具名作为 action.tool 时也能路由")
    void directToolName_shouldRouteToMcp() {
        when(chatModel.generate(anyString())).thenReturn(
                "{\"thought\":\"查天气\",\"action\":{\"tool\":\"maps_weather\","
                        + "\"params\":{\"city\":\"杭州\"}}}",
                FINAL_ANSWER);
        when(amapMcpService.callTool(eq("maps_weather"), anyMap())).thenReturn("sunny");

        Map<String, Object> result = agent.executeReActLoop(
                chatModel, "杭州两日游", "2026-10-30", "2026-10-31", "walk", "杭州");

        verify(amapMcpService).callTool("maps_weather", Map.of("city", "杭州"));
        assertThat((List<?>) result.get("places")).hasSize(1);
    }

    @Test
    @DisplayName("MCP 预算：第三次调用被拦截，前两次正常执行")
    void mcpBudget_shouldBlockThirdCall() {
        String weatherHangzhou = "{\"thought\":\"查天气\",\"action\":{\"tool\":\"maps_weather\","
                + "\"params\":{\"city\":\"杭州\"}}}";
        String weatherShanghai = "{\"thought\":\"查天气\",\"action\":{\"tool\":\"maps_weather\","
                + "\"params\":{\"city\":\"上海\"}}}";
        String weatherBeijing = "{\"thought\":\"查天气\",\"action\":{\"tool\":\"maps_weather\","
                + "\"params\":{\"city\":\"北京\"}}}";
        when(chatModel.generate(anyString())).thenReturn(
                weatherHangzhou, weatherShanghai, weatherBeijing, FINAL_ANSWER);
        when(amapMcpService.callTool(eq("maps_weather"), anyMap())).thenReturn("sunny");

        Map<String, Object> result = agent.executeReActLoop(
                chatModel, "杭州两日游", "2026-10-30", "2026-10-31", "walk", "杭州");

        verify(amapMcpService, times(2)).callTool(eq("maps_weather"), anyMap());
        assertThat(result.get("toolTrace").toString()).contains("MCP_BUDGET");
        assertThat(result.get("toolResults").toString()).contains("MCP 调用已达上限");
    }

    @Test
    @DisplayName("未知工具：返回可用工具提示，不中断循环")
    void unknownTool_shouldReturnAvailableNamesAndContinue() {
        when(chatModel.generate(anyString())).thenReturn(
                "{\"thought\":\"试一下\",\"action\":{\"tool\":\"not_exists\",\"params\":{}}}",
                FINAL_ANSWER);

        Map<String, Object> result = agent.executeReActLoop(
                chatModel, "杭州两日游", "2026-10-30", "2026-10-31", "walk", "杭州");

        assertThat(result.get("toolResults").toString()).contains("TOOL_NOT_FOUND");
        assertThat(result.get("toolResults").toString()).contains("geocode");
        assertThat((List<?>) result.get("places")).hasSize(1);
    }
}
