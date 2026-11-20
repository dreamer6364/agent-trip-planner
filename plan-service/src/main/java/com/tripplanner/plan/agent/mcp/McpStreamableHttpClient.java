package com.tripplanner.plan.agent.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 最小可用的 MCP Streamable HTTP 客户端（JSON-RPC 2.0）。
 *
 * <p>高德地图 MCP Server 自 2026-03-17 起只保留 Streamable HTTP
 * （{@code https://mcp.amap.com/mcp?key=…}），旧的 {@code /sse} 已下线。
 * 项目里的 LangChain4j 0.35.0 还没有 MCP 模块，升级又会牵动
 * {@code ZhipuChatModel} 等现有集成，所以这里按协议自己实现一小段：
 * initialize → notifications/initialized → tools/list / tools/call。
 *
 * <p>只依赖 JDK HttpClient，不引入新依赖；响应既可能是
 * {@code application/json}，也可能是单事件的 {@code text/event-stream}。
 *
 * <p>安全：endpoint 里带 key，任何异常/日志都不得拼接 endpoint。
 */
@Slf4j
public class McpStreamableHttpClient {

    static final String DEFAULT_PROTOCOL_VERSION = "2025-03-26";

    private static final int MAX_TOOL_PAGES = 5;

    private final String endpoint;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final Duration requestTimeout;
    private final AtomicLong requestIds = new AtomicLong();
    private final Object initLock = new Object();

    private volatile String sessionId;
    private volatile String protocolVersion;
    private volatile boolean initialized;

    public McpStreamableHttpClient(String endpoint, Duration connectTimeout, Duration requestTimeout) {
        this(endpoint, connectTimeout, requestTimeout, new ObjectMapper());
    }

    McpStreamableHttpClient(
            String endpoint, Duration connectTimeout, Duration requestTimeout, ObjectMapper objectMapper) {
        this.endpoint = endpoint;
        this.requestTimeout = requestTimeout;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    public List<McpTool> listTools() {
        ensureInitialized();
        List<McpTool> tools = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < MAX_TOOL_PAGES; page++) {
            ObjectNode params = objectMapper.createObjectNode();
            if (cursor != null && !cursor.isBlank()) {
                params.put("cursor", cursor);
            }
            JsonNode result = rpc("tools/list", params, false);
            JsonNode array = result.path("tools");
            if (array.isArray()) {
                for (JsonNode node : array) {
                    String name = node.path("name").asText("");
                    if (name.isBlank()) {
                        continue;
                    }
                    tools.add(new McpTool(name, textOrNull(node, "description"), node.get("inputSchema")));
                }
            }
            cursor = textOrNull(result, "nextCursor");
            if (cursor == null || cursor.isBlank()) {
                break;
            }
        }
        return List.copyOf(tools);
    }

    public McpToolResult callTool(String name, Map<String, Object> arguments) {
        ensureInitialized();
        ObjectNode params = objectMapper.createObjectNode();
        params.put("name", name);
        params.set("arguments", objectMapper.valueToTree(arguments == null ? Map.of() : arguments));

        JsonNode result;
        try {
            result = rpc("tools/call", params, false);
        } catch (McpException e) {
            if (!e.sessionLost()) {
                throw e;
            }
            log.info("MCP 会话已失效（HTTP 404），重新握手后重试一次: tool={}", name);
            resetSession();
            ensureInitialized();
            result = rpc("tools/call", params, false);
        }

        boolean error = result.path("isError").asBoolean(false);
        List<String> parts = new ArrayList<>();
        JsonNode content = result.path("content");
        if (content.isArray()) {
            for (JsonNode item : content) {
                String type = item.path("type").asText("");
                if ("text".equals(type)) {
                    String text = item.path("text").asText("");
                    if (!text.isBlank()) {
                        parts.add(text);
                    }
                } else if (!type.isBlank()) {
                    parts.add("[" + type + " content omitted]");
                }
            }
        }
        if (parts.isEmpty() && result.has("structuredContent")) {
            parts.add(result.get("structuredContent").toString());
        }
        return new McpToolResult(error, String.join("\n", parts));
    }

    private void ensureInitialized() {
        if (initialized) {
            return;
        }
        synchronized (initLock) {
            if (initialized) {
                return;
            }
            ObjectNode params = objectMapper.createObjectNode();
            params.put("protocolVersion", DEFAULT_PROTOCOL_VERSION);
            params.set("capabilities", objectMapper.createObjectNode());
            ObjectNode clientInfo = objectMapper.createObjectNode();
            clientInfo.put("name", "tripforge-plan-agent");
            clientInfo.put("version", "1.0.0");
            params.set("clientInfo", clientInfo);

            JsonNode result = rpc("initialize", params, true);
            String negotiated = textOrNull(result, "protocolVersion");
            protocolVersion = negotiated == null || negotiated.isBlank()
                    ? DEFAULT_PROTOCOL_VERSION
                    : negotiated;
            initialized = true;

            try {
                notifyInitialized();
            } catch (RuntimeException e) {
                // 通知失败不推翻已建立的会话：多数 Server 仍会正常响应 tools/list
                log.warn("MCP initialized 通知发送失败: {}", safeMessage(e));
            }
        }
    }

    private void notifyInitialized() {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("jsonrpc", "2.0");
        payload.put("method", "notifications/initialized");
        HttpResponse<String> response = send(payload);
        if (response.statusCode() >= 400) {
            throw new McpException("MCP initialized 通知失败: HTTP " + response.statusCode(),
                    response.statusCode());
        }
    }

    private JsonNode rpc(String method, JsonNode params, boolean duringInitialize) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("jsonrpc", "2.0");
        payload.put("id", requestIds.incrementAndGet());
        payload.put("method", method);
        if (params != null) {
            payload.set("params", params);
        }

        HttpResponse<String> response = send(payload);
        int status = response.statusCode();
        if (status == 404 && !duringInitialize) {
            throw new McpException("MCP 会话已失效", status);
        }
        if (status < 200 || status >= 300) {
            throw new McpException(httpError(method, response), status);
        }

        JsonNode json = parseBody(response);
        JsonNode error = json.get("error");
        if (error != null && !error.isNull()) {
            throw new McpException("MCP " + method + " 返回错误: " + compact(error.toString(), 300));
        }
        JsonNode result = json.get("result");
        return result == null ? objectMapper.createObjectNode() : result;
    }

    private HttpResponse<String> send(JsonNode payload) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(requestTimeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8));

        String currentSession = sessionId;
        if (currentSession != null && !currentSession.isBlank()) {
            builder.header("Mcp-Session-Id", currentSession);
        }
        String currentVersion = protocolVersion;
        if (currentVersion != null && !currentVersion.isBlank()) {
            builder.header("MCP-Protocol-Version", currentVersion);
        }

        try {
            HttpResponse<String> response = httpClient.send(
                    builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            response.headers().firstValue("mcp-session-id")
                    .filter(value -> !value.isBlank())
                    .ifPresent(value -> sessionId = value);
            return response;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new McpException("MCP 请求被中断");
        } catch (IOException e) {
            throw new McpException("MCP 连接失败: " + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : ": " + compact(e.getMessage(), 200)));
        }
    }

    private JsonNode parseBody(HttpResponse<String> response) {
        String body = response.body();
        if (body == null || body.isBlank()) {
            throw new McpException("MCP 返回空响应: HTTP " + response.statusCode(), response.statusCode());
        }
        String contentType = response.headers().firstValue("content-type").orElse("");
        String json = contentType.contains("text/event-stream") ? extractSseJson(body) : body.trim();
        try {
            JsonNode node = objectMapper.readTree(json);
            if (node == null || !node.isObject()) {
                throw new McpException("MCP 响应不是 JSON 对象: HTTP " + response.statusCode(),
                        response.statusCode());
            }
            return node;
        } catch (IOException e) {
            throw new McpException("MCP 响应不是合法 JSON: HTTP " + response.statusCode(),
                    response.statusCode());
        }
    }

    /**
     * 从 SSE 文本里取出第一个 JSON 事件。多行 data: 按规范用换行拼接后仍是合法 JSON。
     */
    private String extractSseJson(String body) {
        List<String> events = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : body.split("\r?\n")) {
            if (line.isBlank()) {
                if (current.length() > 0) {
                    events.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }
            if (line.startsWith("data:")) {
                if (current.length() > 0) {
                    current.append('\n');
                }
                current.append(line.substring(5).stripLeading());
            }
        }
        if (current.length() > 0) {
            events.add(current.toString());
        }
        for (String event : events) {
            String trimmed = event.trim();
            if (trimmed.startsWith("{")) {
                return trimmed;
            }
        }
        throw new McpException("MCP SSE 响应中没有 JSON 事件");
    }

    private String httpError(String method, HttpResponse<String> response) {
        String body = response.body() == null ? "" : response.body().strip();
        return "MCP " + method + " 失败: HTTP " + response.statusCode()
                + (body.isBlank() ? "" : " " + compact(body, 300));
    }

    private void resetSession() {
        synchronized (initLock) {
            initialized = false;
            sessionId = null;
            protocolVersion = null;
        }
    }

    private String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static String compact(String value, int max) {
        String oneLine = value.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= max ? oneLine : oneLine.substring(0, max) + "…";
    }

    private static String safeMessage(Throwable e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : compact(message, 200);
    }
}
