package com.tripplanner.plan.agent.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.tripplanner.plan.agent.AgentObservability;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 高德地图 MCP Server 接入（v1.54.0）。
 *
 * <p>只读地图能力（天气、POI、地理编码、路线等）由高德官方 MCP Server 提供，
 * key 复用 {@code amap.api-key}。没有 key 或拉取工具失败时整体降级：
 * agent 仍能按原有 geocode/distance 工具工作，不影响主流程。
 *
 * <p>工具清单按 TTL 缓存；失败后 60 秒内不再重试，避免高德不可用时
 * 每次规划都白等连接超时。
 */
@Slf4j
@Service
public class AmapMcpService {

    private static final String DEFAULT_URL = "https://mcp.amap.com/mcp";
    private static final long FAILURE_BACKOFF_MS = 60_000L;

    private final String apiKey;
    private final boolean enabled;
    private final String endpointUrl;
    private final int connectTimeoutMs;
    private final int requestTimeoutMs;
    private final long toolsTtlSeconds;
    private final int maxObservationChars;

    private final Object toolsLock = new Object();

    private volatile McpStreamableHttpClient client;
    private volatile List<McpTool> cachedTools = List.of();
    private volatile long toolsFetchedAt;
    private volatile long retryAfterAt;
    private volatile String lastError;
    private volatile String lastToolError;

    public AmapMcpService(
            @Value("${amap.api-key:}") String apiKey,
            @Value("${amap.mcp.enabled:true}") boolean enabled,
            @Value("${amap.mcp.url:https://mcp.amap.com/mcp}") String endpointUrl,
            @Value("${amap.mcp.connect-timeout-ms:5000}") int connectTimeoutMs,
            @Value("${amap.mcp.request-timeout-ms:15000}") int requestTimeoutMs,
            @Value("${amap.mcp.tools-ttl-seconds:600}") long toolsTtlSeconds,
            @Value("${amap.mcp.max-observation-chars:6000}") int maxObservationChars) {
        this.apiKey = apiKey;
        this.enabled = enabled;
        this.endpointUrl = endpointUrl;
        this.connectTimeoutMs = connectTimeoutMs;
        this.requestTimeoutMs = requestTimeoutMs;
        this.toolsTtlSeconds = toolsTtlSeconds;
        this.maxObservationChars = maxObservationChars;
    }

    public boolean isEnabled() {
        return enabled && apiKey != null && !apiKey.isBlank();
    }

    /**
     * 给 ReAct prompt 用的工具目录；MCP 不可用时返回 null（prompt 不出现 MCP 段）。
     */
    public String promptCatalog() {
        List<McpTool> tools = tools();
        if (tools.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Amap MCP tools (real-time map/weather/route data) are available:\n");
        for (McpTool tool : tools) {
            sb.append("- ").append(tool.name());
            String description = oneLine(tool.description());
            if (!description.isBlank()) {
                sb.append(": ").append(truncate(description, 140));
            }
            List<String> params = parameterNames(tool.inputSchema());
            if (!params.isEmpty()) {
                sb.append(" | params: ").append(String.join(", ", params));
            }
            sb.append('\n');
        }
        sb.append("Call one with: {\"thought\":\"...\",\"action\":{\"tool\":\"mcp\",")
                .append("\"params\":{\"name\":\"<tool>\",\"arguments\":{...}}}}\n");
        sb.append("Use MCP for factual or real-time data instead of guessing. Max 2 MCP calls per plan.\n");
        return sb.toString();
    }

    public boolean hasTool(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        return tools().stream().anyMatch(tool -> tool.name().equals(toolName));
    }

    /**
     * 调用 MCP 工具，失败时返回可直接作为 observation 的中文错误文本。
     */
    public String callTool(String toolName, Map<String, Object> arguments) {
        if (!isEnabled()) {
            AgentObservability.recordMcp(false);
            return "错误：高德 MCP 未启用（未配置 AMAP_API_KEY）";
        }
        if (toolName == null || toolName.isBlank()) {
            AgentObservability.recordMcp(false);
            return "错误：缺少 MCP 工具名";
        }
        if (!hasTool(toolName)) {
            loadTools(true);
            if (!hasTool(toolName)) {
                AgentObservability.recordMcp(false);
                return "错误：高德 MCP 没有名为 " + toolName + " 的工具";
            }
        }
        try {
            McpToolResult result = client().callTool(toolName, arguments);
            String text = result.text();
            if (result.error()) {
                text = "错误：工具返回错误: "
                        + (text == null || text.isBlank() ? "无内容" : text);
            } else if (text == null || text.isBlank()) {
                text = "错误：工具没有返回内容";
            }
            lastToolError = result.error() ? truncate(text, 300) : null;
            AgentObservability.recordMcp(lastToolError == null);
            return truncate(text, maxObservationChars);
        } catch (RuntimeException e) {
            lastToolError = safeError(e);
            AgentObservability.recordMcp(false);
            log.warn("高德 MCP 工具调用失败: tool={}, error={}", toolName, lastToolError);
            return "错误：高德 MCP 调用失败（" + lastToolError + "）";
        }
    }

    public Status status() {
        List<McpTool> tools = tools();
        String error = lastError;
        boolean connected = isEnabled() && error == null && !tools.isEmpty();
        return new Status(
                isEnabled(),
                connected,
                endpointHost(),
                tools.size(),
                tools.stream().map(McpTool::name).toList(),
                lastError,
                lastToolError);
    }

    /**
     * 工具清单（TTL 缓存）。失败时保留旧缓存，不向上抛异常。
     */
    public List<McpTool> tools() {
        return loadTools(false);
    }

    private List<McpTool> loadTools(boolean force) {
        if (!isEnabled()) {
            return List.of();
        }
        long ttlMs = Math.max(0L, toolsTtlSeconds) * 1000L;
        long now = System.currentTimeMillis();
        List<McpTool> snapshot = cachedTools;
        if (!force && !snapshot.isEmpty() && now - toolsFetchedAt < ttlMs) {
            return snapshot;
        }
        if (!force && now < retryAfterAt) {
            return snapshot;
        }
        synchronized (toolsLock) {
            now = System.currentTimeMillis();
            snapshot = cachedTools;
            if (!force && !snapshot.isEmpty() && now - toolsFetchedAt < ttlMs) {
                return snapshot;
            }
            if (!force && now < retryAfterAt) {
                return snapshot;
            }
            try {
                List<McpTool> loaded = client().listTools();
                cachedTools = loaded;
                toolsFetchedAt = System.currentTimeMillis();
                retryAfterAt = 0L;
                lastError = null;
                if (loaded.isEmpty()) {
                    log.warn("高德 MCP 工具列表为空");
                } else {
                    log.info("高德 MCP 工具已加载: count={}, names={}", loaded.size(),
                            loaded.stream().map(McpTool::name).toList());
                }
                return loaded;
            } catch (RuntimeException e) {
                lastError = safeError(e);
                retryAfterAt = System.currentTimeMillis() + FAILURE_BACKOFF_MS;
                log.warn("高德 MCP 工具加载失败: {}", lastError);
                return cachedTools;
            }
        }
    }

    private McpStreamableHttpClient client() {
        McpStreamableHttpClient current = client;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (client == null) {
                client = new McpStreamableHttpClient(
                        buildEndpoint(),
                        Duration.ofMillis(Math.max(1000, connectTimeoutMs)),
                        Duration.ofMillis(Math.max(1000, requestTimeoutMs)));
            }
            return client;
        }
    }

    private String buildEndpoint() {
        String base = endpointUrl == null || endpointUrl.isBlank() ? DEFAULT_URL : endpointUrl.trim();
        if (base.contains("key=")) {
            return base;
        }
        return base + (base.contains("?") ? "&" : "?") + "key="
                + URLEncoder.encode(apiKey, StandardCharsets.UTF_8);
    }

    private String endpointHost() {
        String base = endpointUrl == null || endpointUrl.isBlank() ? DEFAULT_URL : endpointUrl.trim();
        try {
            String host = URI.create(base).getHost();
            return host == null ? "" : host;
        } catch (RuntimeException e) {
            return "";
        }
    }

    private List<String> parameterNames(JsonNode schema) {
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

    private String safeError(Throwable e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            message = e.getClass().getSimpleName();
        }
        if (apiKey != null && !apiKey.isBlank()) {
            message = message.replace(apiKey, "***");
        }
        message = message.replaceAll("(?i)(key=)[^&\\s]+", "$1***");
        return truncate(oneLine(message), 300);
    }

    private static String oneLine(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").trim();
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

    /**
     * 供 /api/agent/mcp/status 与日志使用的只读快照（不含 key、不含完整 URL）。
     */
    public record Status(
            boolean enabled,
            boolean connected,
            String endpointHost,
            int toolCount,
            List<String> tools,
            String lastError,
            String lastToolError) {
    }
}
