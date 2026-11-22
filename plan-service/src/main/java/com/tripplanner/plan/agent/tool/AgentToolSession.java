package com.tripplanner.plan.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.tripplanner.plan.agent.AgentObservability;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 单次 Agent 运行的工具会话。
 *
 * <p>同一会话内共享调用预算、去重缓存与 trace；跨请求不共享状态。
 */
@Slf4j
public final class AgentToolSession {

    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    private static final int ARGUMENT_SUMMARY_CHARS = 180;
    private static final int ERROR_CHARS = 300;

    private final AgentToolRegistry registry;
    private final ToolScope scope;
    private final AgentToolContext context;
    private final ToolPolicy policy;
    private final ExecutorService pool;

    private final Map<String, Integer> callsPerTool = new LinkedHashMap<>();
    private final Map<String, AgentToolResult> dedupeCache = new LinkedHashMap<>();
    private final List<AgentToolTrace> traces = new ArrayList<>();
    private int totalCalls;
    private int mcpCalls;

    AgentToolSession(AgentToolRegistry registry, ToolScope scope, String runId, String city,
                     ToolPolicy policy, ExecutorService pool) {
        this.registry = registry;
        this.scope = scope;
        this.context = new AgentToolContext(scope, runId == null ? "unknown" : runId, city);
        this.policy = policy;
        this.pool = pool;
    }

    /**
     * 执行一次工具调用，所有约束在这一层强制执行。
     */
    public AgentToolResult execute(String toolName, Map<String, Object> arguments) {
        Map<String, Object> args = arguments == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(arguments));
        String name = toolName == null ? "" : toolName.trim();
        String argumentSummary = summarize(args);

        if (!policy.allows(scope)) {
            return reject(name, argumentSummary, "TOOL_DISABLED", "当前场景不允许调用工具");
        }
        if (name.isBlank()) {
            return reject(name, argumentSummary, "INVALID_ARGUMENT", "工具名不能为空");
        }
        if (!policy.allowsTool(name)) {
            return reject(name, argumentSummary, "TOOL_NOT_ALLOWED",
                    "当前场景不允许调用工具 " + name);
        }

        Optional<AgentTool> found;
        try {
            found = registry.find(scope, name);
        } catch (RuntimeException e) {
            return reject(name, argumentSummary, "TOOL_LOOKUP_FAILED",
                    "工具查找失败：" + safeError(e));
        }
        if (found.isEmpty()) {
            String available = String.join(", ", safeAvailableNames());
            return reject(name, argumentSummary, "TOOL_NOT_FOUND",
                    "未知工具 " + name + "；可用工具：" + available);
        }

        AgentTool tool = found.get();
        AgentToolSpec spec = tool.spec();
        if (policy.readOnlyOnly() && !spec.readOnly()) {
            return reject(name, argumentSummary, "WRITE_BLOCKED",
                    "当前场景只允许只读工具，禁止调用 " + name);
        }
        for (String required : spec.requiredParameters()) {
            Object value = args.get(required);
            if (value == null || String.valueOf(value).isBlank()) {
                return reject(name, argumentSummary, "INVALID_ARGUMENT",
                        "工具 " + name + " 缺少必填参数 " + required);
            }
        }

        String dedupeKey = name + "|" + canonical(args);
        AgentToolResult cached = dedupeCache.get(dedupeKey);
        if (cached != null) {
            traces.add(new AgentToolTrace(name, argumentSummary, cached.success(),
                    true, 0L, cached.errorCode()));
            return cached;
        }

        int perToolLimit = spec.maxCallsPerRun() > 0
                ? Math.min(policy.maxCallsPerTool(), spec.maxCallsPerRun())
                : policy.maxCallsPerTool();
        int used = callsPerTool.getOrDefault(name, 0);
        if (totalCalls >= policy.maxTotalCalls()) {
            return reject(name, argumentSummary, "TOOL_BUDGET",
                    "本次会话工具调用已达上限 " + policy.maxTotalCalls() + " 次，请基于已有信息继续");
        }
        if (spec.source() == ToolSource.MCP && mcpCalls >= policy.maxMcpCalls()) {
            return reject(name, argumentSummary, "MCP_BUDGET",
                    "本次会话 MCP 调用已达上限 " + policy.maxMcpCalls() + " 次，请基于已有信息继续");
        }
        if (used >= perToolLimit) {
            return reject(name, argumentSummary, "TOOL_BUDGET",
                    "工具 " + name + " 已达调用上限 " + perToolLimit + " 次，请基于已有信息继续");
        }

        totalCalls++;
        callsPerTool.put(name, used + 1);
        if (spec.source() == ToolSource.MCP) {
            mcpCalls++;
        }

        long started = System.nanoTime();
        AgentToolResult result;
        Future<AgentToolResult> future = null;
        try {
            future = pool.submit(() -> tool.execute(context, args));
            result = future.get(policy.timeoutMs(), TimeUnit.MILLISECONDS);
            if (result == null) {
                result = AgentToolResult.failure("TOOL_EMPTY", "工具没有返回结果");
            }
        } catch (TimeoutException e) {
            if (future != null) {
                future.cancel(true);
            }
            result = AgentToolResult.failure("TOOL_TIMEOUT",
                    "工具 " + name + " 超时（" + policy.timeoutMs() + "ms）");
        } catch (InterruptedException e) {
            if (future != null) {
                future.cancel(true);
            }
            Thread.currentThread().interrupt();
            result = AgentToolResult.failure("TOOL_INTERRUPTED", "工具调用被中断");
        } catch (ExecutionException e) {
            result = AgentToolResult.failure("TOOL_ERROR", safeError(e.getCause()));
        } catch (RejectedExecutionException e) {
            result = AgentToolResult.failure("TOOL_REJECTED", "工具执行队列已满");
        } catch (RuntimeException e) {
            result = AgentToolResult.failure("TOOL_ERROR", safeError(e));
        }

        long durationMs = (System.nanoTime() - started) / 1_000_000L;
        if (result.success()) {
            String content = truncate(result.content(), policy.maxResultChars());
            result = AgentToolResult.ok(content);
            dedupeCache.put(dedupeKey, result);
        } else {
            result = AgentToolResult.failure(result.errorCode(),
                    truncate(result.content(), ERROR_CHARS));
            log.warn("工具调用失败: scope={}, tool={}, code={}, durationMs={}, error={}",
                    scope, name, result.errorCode(), durationMs, result.content());
        }
        traces.add(new AgentToolTrace(name, argumentSummary, result.success(), false,
                durationMs, result.errorCode()));
        AgentObservability.recordTool(result.success());
        return result;
    }

    public List<AgentToolTrace> trace() {
        return List.copyOf(traces);
    }

    public int totalCalls() {
        return totalCalls;
    }

    public int mcpCalls() {
        return mcpCalls;
    }

    public String summary() {
        long failures = traces.stream().filter(item -> !item.success()).count();
        long deduplicated = traces.stream().filter(AgentToolTrace::deduplicated).count();
        return "scope=" + scope + ", runId=" + context.runId()
                + ", calls=" + totalCalls + ", mcpCalls=" + mcpCalls
                + ", failures=" + failures + ", deduplicated=" + deduplicated
                + ", tools=" + callsPerTool.keySet();
    }

    private AgentToolResult reject(String tool, String arguments, String code, String message) {
        AgentToolResult result = AgentToolResult.failure(code, message);
        traces.add(new AgentToolTrace(tool, arguments, false, false, 0L, code));
        return result;
    }

    private List<String> safeAvailableNames() {
        try {
            return registry.availableNames(scope);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static String summarize(Map<String, Object> args) {
        return truncate(mask(canonical(args)), ARGUMENT_SUMMARY_CHARS);
    }

    private static String canonical(Map<String, Object> args) {
        if (args == null || args.isEmpty()) {
            return "{}";
        }
        try {
            return CANONICAL_MAPPER.writeValueAsString(new TreeMap<>(args));
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String mask(String value) {
        if (value == null) {
            return "";
        }
        String masked = value.replaceAll(
                "(?i)(\"(?:key|apiKey|api_key|token|secret|password|authorization)\""
                        + "\\s*:\\s*\")[^\"]*(\")",
                "$1***$2");
        return masked.replaceAll("(?i)(key=)[^&\\s]+", "$1***");
    }

    private static String safeError(Throwable error) {
        if (error == null) {
            return "未知错误";
        }
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            message = error.getClass().getSimpleName();
        }
        return truncate(mask(message), ERROR_CHARS);
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        if (max <= 0 || value.length() <= max) {
            return value;
        }
        return value.substring(0, max) + "…";
    }
}
