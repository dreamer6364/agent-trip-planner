package com.tripplanner.plan.agent.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 测试用的最小 MCP Streamable HTTP Server（不联网）。
 */
class FakeMcpServer implements AutoCloseable {

    record Call(String method, JsonNode params, String sessionHeader, String protocolHeader,
                String acceptHeader, String query) {
    }

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpServer server;
    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private final AtomicInteger initializeCount = new AtomicInteger();
    private final AtomicInteger initializedNotificationCount = new AtomicInteger();
    private final AtomicInteger toolsListCount = new AtomicInteger();
    private final AtomicInteger toolCallCount = new AtomicInteger();

    private volatile boolean toolsListAsSse = true;
    private volatile int toolsListStatus = 200;
    private volatile String toolsListErrorBody = "{\"error\":\"server error\"}";
    private volatile boolean expireFirstToolCall = false;
    private volatile int toolCallStatus = 200;
    private volatile String toolCallErrorBody = "{\"error\":\"tool failed\"}";
    private volatile String toolText = "{\"city\":\"杭州\",\"temperature\":\"26\"}";
    private volatile boolean toolIsError;
    private volatile JsonNode lastToolCallParams;

    FakeMcpServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", this::handle);
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
    }

    List<Call> calls() {
        return calls;
    }

    List<Call> calls(String method) {
        return calls.stream().filter(call -> call.method().equals(method)).toList();
    }

    int initializeCount() {
        return initializeCount.get();
    }

    int initializedNotificationCount() {
        return initializedNotificationCount.get();
    }

    int toolsListCount() {
        return toolsListCount.get();
    }

    int toolCallCount() {
        return toolCallCount.get();
    }

    JsonNode lastToolCallParams() {
        return lastToolCallParams;
    }

    void setToolsListAsSse(boolean value) {
        this.toolsListAsSse = value;
    }

    void setToolsListStatus(int status) {
        this.toolsListStatus = status;
    }

    void setToolsListErrorBody(String body) {
        this.toolsListErrorBody = body;
    }

    void setExpireFirstToolCall(boolean value) {
        this.expireFirstToolCall = value;
    }

    void setToolCallStatus(int status) {
        this.toolCallStatus = status;
    }

    void setToolCallErrorBody(String body) {
        this.toolCallErrorBody = body;
    }

    void setToolText(String text) {
        this.toolText = text;
    }

    void setToolIsError(boolean value) {
        this.toolIsError = value;
    }

    private void handle(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            respond(exchange, 405, "text/plain", "POST only", Map.of());
            return;
        }
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonNode request;
        try {
            request = objectMapper.readTree(body);
        } catch (IOException e) {
            respond(exchange, 400, "application/json", "{\"error\":\"invalid json\"}", Map.of());
            return;
        }

        String method = request.path("method").asText("");
        JsonNode params = request.path("params");
        JsonNode id = request.get("id");
        calls.add(new Call(method, params,
                exchange.getRequestHeaders().getFirst("Mcp-Session-Id"),
                exchange.getRequestHeaders().getFirst("MCP-Protocol-Version"),
                exchange.getRequestHeaders().getFirst("Accept"),
                exchange.getRequestURI().getQuery()));

        switch (method) {
            case "initialize" -> {
                initializeCount.incrementAndGet();
                ObjectNode result = objectMapper.createObjectNode();
                result.put("protocolVersion", params.path("protocolVersion").asText("2025-03-26"));
                result.set("capabilities", objectMapper.createObjectNode());
                ObjectNode serverInfo = objectMapper.createObjectNode();
                serverInfo.put("name", "fake-amap-mcp");
                serverInfo.put("version", "1.0.0");
                result.set("serverInfo", serverInfo);
                respond(exchange, 200, "application/json", rpcResult(id, result), Map.of("Mcp-Session-Id", "fake-session"));
            }
            case "notifications/initialized" -> {
                initializedNotificationCount.incrementAndGet();
                respond(exchange, 202, null, null, Map.of());
            }
            case "tools/list" -> {
                toolsListCount.incrementAndGet();
                if (toolsListStatus != 200) {
                    respond(exchange, toolsListStatus, "application/json", toolsListErrorBody, Map.of());
                    return;
                }
                String result = toolsListJson(id);
                if (toolsListAsSse) {
                    respond(exchange, 200, "text/event-stream", "event: message\ndata: " + result + "\n\n", Map.of());
                } else {
                    respond(exchange, 200, "application/json", result, Map.of());
                }
            }
            case "tools/call" -> {
                int sequence = toolCallCount.getAndIncrement();
                if (expireFirstToolCall && sequence == 0) {
                    respond(exchange, 404, "application/json", rpcError(id, -32001, "session not found"), Map.of());
                    return;
                }
                if (toolCallStatus != 200) {
                    respond(exchange, toolCallStatus, "application/json", toolCallErrorBody, Map.of());
                    return;
                }
                lastToolCallParams = params;
                ObjectNode content = objectMapper.createObjectNode();
                content.put("type", "text");
                content.put("text", toolText);
                ArrayNode array = objectMapper.createArrayNode();
                array.add(content);
                ObjectNode result = objectMapper.createObjectNode();
                result.set("content", array);
                result.put("isError", toolIsError);
                respond(exchange, 200, "application/json", rpcResult(id, result), Map.of());
            }
            default -> respond(exchange, 200, "application/json", rpcError(id, -32601, "Method not found"), Map.of());
        }
    }

    private String toolsListJson(JsonNode id) {
        ObjectNode weatherSchema = objectMapper.createObjectNode();
        weatherSchema.put("type", "object");
        ObjectNode weatherProps = objectMapper.createObjectNode();
        weatherProps.set("city", objectMapper.createObjectNode().put("type", "string"));
        weatherSchema.set("properties", weatherProps);
        weatherSchema.set("required", objectMapper.createArrayNode().add("city"));

        ObjectNode weather = objectMapper.createObjectNode();
        weather.put("name", "maps_weather");
        weather.put("description", "根据城市名称查询天气\n返回实况与预报");
        weather.set("inputSchema", weatherSchema);

        ObjectNode geoSchema = objectMapper.createObjectNode();
        geoSchema.put("type", "object");
        ObjectNode geoProps = objectMapper.createObjectNode();
        geoProps.set("address", objectMapper.createObjectNode().put("type", "string"));
        geoProps.set("city", objectMapper.createObjectNode().put("type", "string"));
        geoSchema.set("properties", geoProps);

        ObjectNode geo = objectMapper.createObjectNode();
        geo.put("name", "maps_geo");
        geo.put("description", "地理编码");
        geo.set("inputSchema", geoSchema);

        ArrayNode tools = objectMapper.createArrayNode();
        tools.add(weather);
        tools.add(geo);

        ObjectNode result = objectMapper.createObjectNode();
        result.set("tools", tools);
        return rpcResult(id, result);
    }

    private String rpcResult(JsonNode id, JsonNode result) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("jsonrpc", "2.0");
        if (id != null) {
            node.set("id", id);
        }
        node.set("result", result);
        return node.toString();
    }

    private String rpcError(JsonNode id, int code, String message) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("jsonrpc", "2.0");
        if (id != null) {
            node.set("id", id);
        }
        ObjectNode error = objectMapper.createObjectNode();
        error.put("code", code);
        error.put("message", message);
        node.set("error", error);
        return node.toString();
    }

    private void respond(HttpExchange exchange, int status, String contentType, String body,
                         Map<String, String> headers) throws IOException {
        headers.forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
        if (contentType != null) {
            exchange.getResponseHeaders().add("Content-Type", contentType);
        }
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0) {
            exchange.sendResponseHeaders(status, -1);
        } else {
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        }
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
