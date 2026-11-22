package com.tripplanner.plan.agent;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentObservabilityTest {

    @BeforeEach
    void resetMetrics() {
        AgentObservability.reset();
    }

    @Test
    @DisplayName("澄清指标：记录总量、成功/降级/失败与耗时分布")
    void recordClarify_shouldExposeCountersAndDurations() {
        AgentObservability.recordClarify(1_000L, true, false);
        AgentObservability.recordClarify(31_000L, true, true);
        AgentObservability.recordClarify(2_000L, false, false);

        Map<String, Object> snapshot = AgentObservability.snapshot();
        Map<String, Object> clarify = asMap(snapshot.get("clarify"));

        assertEquals(3L, clarify.get("total"));
        assertEquals(2L, clarify.get("success"));
        assertEquals(1L, clarify.get("failure"));
        assertEquals(1L, clarify.get("fallback"));
        assertEquals(1L, clarify.get("slowOver30s"));

        Map<String, Object> duration = asMap(snapshot.get("clarifyDurationMs"));
        assertEquals(3, duration.get("samples"));
        assertEquals(31_000L, duration.get("maxMs"));
        assertEquals(31_000L, duration.get("p95Ms"));
    }

    @Test
    @DisplayName("MCP 与工具指标：成功率分别统计")
    void recordMcpAndTool_shouldSeparateCounters() {
        AgentObservability.recordMcp(true);
        AgentObservability.recordMcp(false);
        AgentObservability.recordTool(true);
        AgentObservability.recordTool(true);
        AgentObservability.recordTool(false);

        Map<String, Object> snapshot = AgentObservability.snapshot();
        Map<String, Object> mcp = asMap(snapshot.get("mcp"));
        Map<String, Object> tool = asMap(snapshot.get("tool"));

        assertEquals(2L, mcp.get("total"));
        assertEquals(1L, mcp.get("success"));
        assertEquals(1L, mcp.get("failure"));
        assertEquals(3L, tool.get("total"));
        assertEquals(2L, tool.get("success"));
        assertEquals(1L, tool.get("failure"));
        assertTrue(snapshot.containsKey("generatedAt"));
    }

    private static Map<String, Object> asMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            throw new AssertionError("expected map but got " + value);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, val) -> result.put(String.valueOf(key), val));
        return result;
    }
}
