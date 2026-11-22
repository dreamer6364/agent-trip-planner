package com.tripplanner.plan.agent;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Agent 侧轻量运行指标（v1.57.0）。
 *
 * <p>只做进程内内存统计，不引入 Micrometer/Prometheus 依赖；指标通过
 * {@code GET /api/agent/observability} 暴露，便于定位「澄清很慢」「MCP 调不动」「工具总失败」
 * 这类问题。进程重启后归零，这是刻意取舍：本类不替代正式监控，只提供零依赖的排障入口。</p>
 */
public final class AgentObservability {

    private static final int MAX_DURATION_SAMPLES = 2000;

    private static final AtomicLong CLARIFY_TOTAL = new AtomicLong();
    private static final AtomicLong CLARIFY_SUCCESS = new AtomicLong();
    private static final AtomicLong CLARIFY_FALLBACK = new AtomicLong();
    private static final AtomicLong CLARIFY_FAILURE = new AtomicLong();
    private static final AtomicLong CLARIFY_SLOW_OVER_30S = new AtomicLong();

    private static final AtomicLong MCP_TOTAL = new AtomicLong();
    private static final AtomicLong MCP_SUCCESS = new AtomicLong();
    private static final AtomicLong MCP_FAILURE = new AtomicLong();

    private static final AtomicLong TOOL_TOTAL = new AtomicLong();
    private static final AtomicLong TOOL_SUCCESS = new AtomicLong();
    private static final AtomicLong TOOL_FAILURE = new AtomicLong();

    private static final List<Long> CLARIFY_DURATIONS =
            Collections.synchronizedList(new ArrayList<>());

    private AgentObservability() {
    }

    public static void recordClarify(long durationMs, boolean success, boolean fallback) {
        CLARIFY_TOTAL.incrementAndGet();
        if (success) {
            CLARIFY_SUCCESS.incrementAndGet();
        } else {
            CLARIFY_FAILURE.incrementAndGet();
        }
        if (fallback) {
            CLARIFY_FALLBACK.incrementAndGet();
        }
        if (durationMs > 30_000L) {
            CLARIFY_SLOW_OVER_30S.incrementAndGet();
        }
        recordDuration(CLARIFY_DURATIONS, durationMs);
    }

    public static void recordMcp(boolean success) {
        MCP_TOTAL.incrementAndGet();
        if (success) {
            MCP_SUCCESS.incrementAndGet();
        } else {
            MCP_FAILURE.incrementAndGet();
        }
    }

    public static void recordTool(boolean success) {
        TOOL_TOTAL.incrementAndGet();
        if (success) {
            TOOL_SUCCESS.incrementAndGet();
        } else {
            TOOL_FAILURE.incrementAndGet();
        }
    }

    /** 仅用于测试隔离，生产代码不要调用。 */
    public static void reset() {
        CLARIFY_TOTAL.set(0);
        CLARIFY_SUCCESS.set(0);
        CLARIFY_FALLBACK.set(0);
        CLARIFY_FAILURE.set(0);
        CLARIFY_SLOW_OVER_30S.set(0);
        MCP_TOTAL.set(0);
        MCP_SUCCESS.set(0);
        MCP_FAILURE.set(0);
        TOOL_TOTAL.set(0);
        TOOL_SUCCESS.set(0);
        TOOL_FAILURE.set(0);
        CLARIFY_DURATIONS.clear();
    }

    public static Map<String, Object> snapshot() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("generatedAt", LocalDateTime.now().toString());

        Map<String, Object> clarify = new LinkedHashMap<>();
        clarify.put("total", CLARIFY_TOTAL.get());
        clarify.put("success", CLARIFY_SUCCESS.get());
        clarify.put("failure", CLARIFY_FAILURE.get());
        clarify.put("fallback", CLARIFY_FALLBACK.get());
        clarify.put("slowOver30s", CLARIFY_SLOW_OVER_30S.get());
        result.put("clarify", clarify);

        List<Long> samples;
        synchronized (CLARIFY_DURATIONS) {
            samples = new ArrayList<>(CLARIFY_DURATIONS);
        }
        Map<String, Object> duration = new LinkedHashMap<>();
        duration.put("samples", samples.size());
        duration.put("avgMs", samples.isEmpty() ? 0L : (long) samples.stream()
                .mapToLong(Long::longValue).average().orElse(0.0));
        duration.put("p95Ms", percentile(samples, 0.95));
        duration.put("maxMs", samples.isEmpty() ? 0L : Collections.max(samples));
        result.put("clarifyDurationMs", duration);

        Map<String, Object> mcp = new LinkedHashMap<>();
        mcp.put("total", MCP_TOTAL.get());
        mcp.put("success", MCP_SUCCESS.get());
        mcp.put("failure", MCP_FAILURE.get());
        result.put("mcp", mcp);

        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("total", TOOL_TOTAL.get());
        tool.put("success", TOOL_SUCCESS.get());
        tool.put("failure", TOOL_FAILURE.get());
        result.put("tool", tool);

        return result;
    }

    private static void recordDuration(List<Long> target, long durationMs) {
        synchronized (target) {
            if (target.size() >= MAX_DURATION_SAMPLES) {
                target.remove(0);
            }
            target.add(durationMs);
        }
    }

    private static long percentile(List<Long> values, double ratio) {
        if (values.isEmpty()) {
            return 0L;
        }
        List<Long> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int index = (int) Math.ceil(sorted.size() * ratio) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }
}
