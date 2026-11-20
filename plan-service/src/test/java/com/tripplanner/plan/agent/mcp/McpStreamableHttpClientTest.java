package com.tripplanner.plan.agent.mcp;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MCP Streamable HTTP 客户端协议测试（v1.54.0）。
 */
class McpStreamableHttpClientTest {

    private static final String SECRET_KEY = "test-secret-key";

    private FakeMcpServer server;
    private McpStreamableHttpClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = new FakeMcpServer();
        client = new McpStreamableHttpClient(server.url() + "?key=" + SECRET_KEY,
                Duration.ofSeconds(2), Duration.ofSeconds(2));
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    @Test
    @DisplayName("initialize 后能解析 SSE 形式的 tools/list，并带上会话与协议版本头")
    void listTools_shouldHandshakeAndParseSse() {
        List<McpTool> tools = client.listTools();

        assertThat(tools).extracting(McpTool::name).containsExactly("maps_weather", "maps_geo");
        assertThat(tools.get(0).description()).contains("查询天气");
        assertThat(tools.get(0).inputSchema().path("required").get(0).asText()).isEqualTo("city");
        assertThat(server.initializeCount()).isEqualTo(1);
        assertThat(server.initializedNotificationCount()).isEqualTo(1);

        FakeMcpServer.Call listCall = server.calls("tools/list").get(0);
        assertThat(listCall.sessionHeader()).isEqualTo("fake-session");
        assertThat(listCall.protocolHeader()).isEqualTo(McpStreamableHttpClient.DEFAULT_PROTOCOL_VERSION);
        assertThat(listCall.acceptHeader()).contains("application/json").contains("text/event-stream");
        assertThat(listCall.query()).isEqualTo("key=" + SECRET_KEY);
    }

    @Test
    @DisplayName("tools/list 返回 application/json 时同样能解析（有 Server 不走 SSE）")
    void listTools_shouldParsePlainJson() {
        server.setToolsListAsSse(false);

        List<McpTool> tools = client.listTools();

        assertThat(tools).hasSize(2);
    }

    @Test
    @DisplayName("tools/call 透传 arguments 并拼接 text 内容")
    void callTool_shouldSendArgumentsAndReadTextContent() {
        McpToolResult result = client.callTool("maps_weather", Map.of("city", "杭州"));

        assertThat(result.error()).isFalse();
        assertThat(result.text()).contains("26").contains("杭州");
        assertThat(server.lastToolCallParams().path("name").asText()).isEqualTo("maps_weather");
        assertThat(server.lastToolCallParams().path("arguments").path("city").asText()).isEqualTo("杭州");
    }

    @Test
    @DisplayName("HTTP 非 2xx 时异常含状态码，但绝不泄露带 key 的 URL")
    void httpError_shouldNotLeakEndpointKey() {
        server.setToolsListStatus(401);
        server.setToolsListErrorBody("{\"error\":\"invalid key\"}");

        assertThatThrownBy(() -> client.listTools())
                .isInstanceOf(McpException.class)
                .hasMessageContaining("401")
                .hasMessageNotContaining(SECRET_KEY);
    }

    @Test
    @DisplayName("HTTP 404 视为会话失效：重新 initialize 后自动重试一次")
    void sessionLost_shouldReinitializeAndRetry() {
        server.setExpireFirstToolCall(true);

        McpToolResult result = client.callTool("maps_weather", Map.of("city", "杭州"));

        assertThat(result.text()).contains("26");
        assertThat(server.initializeCount()).isEqualTo(2);
    }
}
