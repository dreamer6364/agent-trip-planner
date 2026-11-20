package com.tripplanner.plan.controller;

import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.plan.agent.ReActAgent;
import com.tripplanner.plan.agent.TripPlanningAgent;
import com.tripplanner.plan.agent.clarify.PoiClarifyService;
import com.tripplanner.plan.agent.edit.IntentParserService;
import com.tripplanner.plan.service.PlaceRecommendService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * ISSUE-020（1.38.20）：plan-service 的 HTTP 响应必须反映真实成败。
 *
 * <p>修复前 {@code plan-itinerary} 无论 {@code TripPlanningAgent} 返回什么，
 * 一律 {@code ApiResponse.success(result)} —— 外层恒 true，
 * 下游「if (!itineraryResult.isSuccess())」的判断形同虚设，
 * 零活动的失败结果照样被当成功消费。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AgentControllerPlanContractTest {

    @Mock
    private TripPlanningAgent tripPlanningAgent;
    @Mock
    private ReActAgent reActAgent;
    @Mock
    private PoiClarifyService poiClarifyService;
    @Mock
    private IntentParserService intentParserService;
    @Mock
    private PlaceRecommendService placeRecommendService;
    @Mock
    private com.tripplanner.plan.agent.chat.AgentChatService agentChatService;
    @Mock
    private com.tripplanner.plan.agent.mcp.AmapMcpService amapMcpService;
    private AgentController controller;

    @BeforeEach
    void setUp() {
        controller = new AgentController(tripPlanningAgent, reActAgent, poiClarifyService,
                intentParserService, placeRecommendService, agentChatService, amapMcpService);
    }

    private ApiResponse<Map<String, Object>> callPlanItinerary(Map<String, Object> agentResult) {
        when(tripPlanningAgent.planDetailedItinerary(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(agentResult);
        ResponseEntity<ApiResponse<Map<String, Object>>> resp =
                controller.planItinerary(Map.of("rawInput", "杭州两日"));
        assertEquals(200, resp.getStatusCode().value());
        return resp.getBody();
    }

    private ApiResponse<Map<String, Object>> callParse(Map<String, Object> agentResult) {
        // parseInput 的 timeStart/pace/city 允许为 null，故统一用 any()（anyString() 不匹配 null）
        when(tripPlanningAgent.parseInput(any(), any(), any(), any(), any(), any()))
                .thenReturn(agentResult);
        ResponseEntity<ApiResponse<Map<String, Object>>> resp =
                controller.parseInput(Map.of("rawInput", "杭州两日"));
        return resp.getBody();
    }

    @Test
    @DisplayName("行程规划 - 有活动 - 返回 success=true")
    void planItinerary_withActivities_shouldSucceed() {
        ApiResponse<Map<String, Object>> resp = callPlanItinerary(Map.of(
                "success", true,
                "activities", List.of(Map.of("name", "西湖"))));

        assertTrue(resp.isSuccess());
        assertEquals(1, ((List<?>) resp.getData().get("activities")).size());
    }

    @Test
    @DisplayName("行程规划 - LLM 与回退均失败（success=false, activities=[]）- 外层必须 success=false")
    void planItinerary_emptyActivities_shouldFail() {
        ApiResponse<Map<String, Object>> resp = callPlanItinerary(Map.of(
                "success", false,
                "fallback", true,
                "activities", List.of()));

        assertFalse(resp.isSuccess());
        assertNotNull(resp.getError());
        assertEquals("PLAN_NO_ACTIVITIES", resp.getError().getCode());
        // 原始结果仍随 data 返回，便于下游诊断
        assertEquals(Boolean.TRUE, resp.getData().get("fallback"));
    }

    @Test
    @DisplayName("行程规划 - success=true 但与 activities 为空自相矛盾 - 仍判失败")
    void planItinerary_inconsistentSuccess_shouldFail() {
        ApiResponse<Map<String, Object>> resp = callPlanItinerary(Map.of(
                "success", true,
                "activities", List.of()));

        assertFalse(resp.isSuccess());
        assertEquals("PLAN_NO_ACTIVITIES", resp.getError().getCode());
    }

    @Test
    @DisplayName("行程规划 - Agent 返回 null - 判为失败")
    void planItinerary_nullResult_shouldFail() {
        ApiResponse<Map<String, Object>> resp = callPlanItinerary(null);

        assertFalse(resp.isSuccess());
        assertEquals("PLAN_FAILED", resp.getError().getCode());
    }

    @Test
    @DisplayName("输入解析 - success=false - 外层必须 success=false")
    void parseInput_failure_shouldFail() {
        ApiResponse<Map<String, Object>> resp = callParse(Map.of(
                "success", false,
                "places", List.of(),
                "meals", List.of()));

        assertFalse(resp.isSuccess());
        assertEquals("PARSE_FAILED", resp.getError().getCode());
    }

    @Test
    @DisplayName("输入解析 - success=true - 返回 success=true")
    void parseInput_success_shouldSucceed() {
        ApiResponse<Map<String, Object>> resp = callParse(Map.of(
                "success", true,
                "city", "杭州",
                "places", List.of(Map.of("name", "西湖")),
                "meals", List.of()));

        assertTrue(resp.isSuccess());
        assertEquals("杭州", resp.getData().get("city"));
    }

    @Test
    @DisplayName("MCP 状态 - 原样返回连接与工具信息，不含 key")
    void mcpStatus_shouldExposeSnapshot() {
        when(amapMcpService.status()).thenReturn(new com.tripplanner.plan.agent.mcp.AmapMcpService.Status(
                true, true, "mcp.amap.com", 12, List.of("maps_weather", "maps_geo"), null, null));

        ResponseEntity<ApiResponse<com.tripplanner.plan.agent.mcp.AmapMcpService.Status>> resp =
                controller.mcpStatus();

        assertEquals(200, resp.getStatusCode().value());
        assertNotNull(resp.getBody());
        assertTrue(resp.getBody().isSuccess());
        assertTrue(resp.getBody().getData().connected());
        assertEquals(12, resp.getBody().getData().toolCount());
        assertEquals("mcp.amap.com", resp.getBody().getData().endpointHost());
    }
}
