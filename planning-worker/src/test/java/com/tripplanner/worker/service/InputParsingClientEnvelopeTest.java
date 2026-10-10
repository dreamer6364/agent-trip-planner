package com.tripplanner.worker.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ISSUE-020（1.38.20）：plan-service 返回的是 {@code ApiResponse} 信封
 * {@code {success, data:{...}}}，业务字段在 {@code data} 里。
 *
 * <p>修复前 {@code InputParsingClient} 把外层 JSON 直接当业务体读：
 * 外层 success 恒 true（plan-service 侧更是连失败也包成 success），
 * activities 根本不在外层 —— {@code PlanningJobConsumer} 拿到的永远是空列表，
 * LLM 结果从来没有被真正使用过，每次都静默降级到启发式求解。
 */
class InputParsingClientEnvelopeTest {

    @SuppressWarnings("unchecked")
    private InputParsingClient clientReturning(Map<String, Object> envelope) {
        WebClient webClient = mock(WebClient.class, RETURNS_DEEP_STUBS);
        when(webClient.post()
                .uri(anyString())
                .contentType(any(MediaType.class))
                .bodyValue(any(Object.class))
                .retrieve()
                .bodyToMono(Map.class)
                .timeout(any(Duration.class))
                .block())
                .thenReturn(envelope);
        return new InputParsingClient(webClient);
    }

    private Map<String, Object> activity(String name) {
        return Map.of("name", name, "day", 1, "startTime", "09:00");
    }

    @Test
    @DisplayName("行程规划 - 信封内 data 有活动 - 应解出真实活动列表")
    void planItinerary_envelopeWithActivities_shouldUnwrapActivities() {
        InputParsingClient client = clientReturning(Map.of(
                "success", true,
                "data", Map.of("success", true, "activities", List.of(activity("西湖"), activity("灵隐寺")))));

        Map<String, Object> result = client.planItinerary(Map.of("rawInput", "杭州两日"));

        assertTrue(Boolean.TRUE.equals(result.get("success")));
        assertEquals(2, ((List<?>) result.get("activities")).size());
    }

    @Test
    @DisplayName("行程规划 - 外层 success=true 但 data.success=false - 应判为失败而非成功")
    void planItinerary_innerFailure_shouldReportFailure() {
        InputParsingClient client = clientReturning(Map.of(
                "success", true,
                "data", Map.of("success", false, "activities", List.of(), "fallback", true)));

        Map<String, Object> result = client.planItinerary(Map.of("rawInput", "杭州两日"));

        assertFalse(Boolean.TRUE.equals(result.get("success")));
        assertEquals(List.of(), result.get("activities"));
    }

    @Test
    @DisplayName("行程规划 - 扁平响应（无 data 信封）- 保持向后兼容")
    void planItinerary_flatResponse_shouldStillWork() {
        InputParsingClient client = clientReturning(Map.of(
                "success", true, "activities", List.of(activity("雷峰塔"))));

        Map<String, Object> result = client.planItinerary(Map.of("rawInput", "杭州"));

        assertTrue(Boolean.TRUE.equals(result.get("success")));
        assertEquals(1, ((List<?>) result.get("activities")).size());
    }

    @Test
    @DisplayName("输入解析 - 信封内的 places/meals 应被解出")
    void parseInput_envelope_shouldUnwrapPlaces() {
        InputParsingClient client = clientReturning(Map.of(
                "success", true,
                "data", Map.of(
                        "success", true,
                        "city", "杭州",
                        "places", List.of(Map.of("name", "西湖")),
                        "meals", List.of(Map.of("type", "lunch")))));

        Map<String, Object> result = client.parseInput("杭州两日", "2026-10-10", "2026-10-11", "transit");

        assertTrue(Boolean.TRUE.equals(result.get("success")));
        assertEquals("杭州", result.get("city"));
        assertEquals(1, ((List<?>) result.get("places")).size());
    }

    @Test
    @DisplayName("输入解析 - 解析失败 - 应回退到内置兜底结构")
    void parseInput_failure_shouldFallback() {
        InputParsingClient client = clientReturning(Map.of(
                "success", true,
                "data", Map.of("success", false, "places", List.of())));

        Map<String, Object> result = client.parseInput("周末去杭州", "2026-10-10", "2026-10-11", "transit");

        assertFalse(Boolean.TRUE.equals(result.get("success")));
        assertEquals("杭州", result.get("city"));
        assertEquals(2, ((List<?>) result.get("meals")).size());
    }
}
