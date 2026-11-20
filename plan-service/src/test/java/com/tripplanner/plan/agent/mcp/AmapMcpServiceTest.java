package com.tripplanner.plan.agent.mcp;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AmapMcpService 的降级、缓存与脱敏行为（v1.54.0）。
 */
class AmapMcpServiceTest {

    private FakeMcpServer server;

    @BeforeEach
    void setUp() throws Exception {
        server = new FakeMcpServer();
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    private AmapMcpService service(String key, int maxObservationChars) {
        return new AmapMcpService(key, true, server.url(), 2000, 2000, 600, maxObservationChars);
    }

    @Test
    @DisplayName("没有 AMAP_API_KEY 时整体禁用，不发起任何请求")
    void noKey_shouldBeDisabledWithoutNetwork() {
        AmapMcpService mcp = service("", 6000);

        assertThat(mcp.isEnabled()).isFalse();
        assertThat(mcp.status().enabled()).isFalse();
        assertThat(mcp.status().connected()).isFalse();
        assertThat(mcp.promptCatalog()).isNull();
        assertThat(mcp.callTool("maps_weather", Map.of("city", "杭州"))).contains("未启用");
        assertThat(server.calls()).isEmpty();
    }

    @Test
    @DisplayName("工具清单按 TTL 缓存，status/promptCatalog 共用一次拉取")
    void tools_shouldBeCachedAndExposedToPrompt() {
        AmapMcpService mcp = service("test-key", 6000);

        List<McpTool> first = mcp.tools();
        List<McpTool> second = mcp.tools();
        AmapMcpService.Status status = mcp.status();
        String catalog = mcp.promptCatalog();

        assertThat(first).extracting(McpTool::name).containsExactly("maps_weather", "maps_geo");
        assertThat(second).hasSize(2);
        assertThat(server.toolsListCount()).isEqualTo(1);
        assertThat(status.enabled()).isTrue();
        assertThat(status.connected()).isTrue();
        assertThat(status.toolCount()).isEqualTo(2);
        assertThat(status.tools()).containsExactly("maps_weather", "maps_geo");
        assertThat(status.endpointHost()).isEqualTo("127.0.0.1");
        assertThat(status.lastError()).isNull();
        assertThat(catalog).contains("maps_weather").contains("\"tool\":\"mcp\"").contains("params: city");
        assertThat(server.calls("tools/list").get(0).query()).isEqualTo("key=test-key");
    }

    @Test
    @DisplayName("callTool 返回工具文本，并按 max-observation-chars 截断")
    void callTool_shouldReturnAndTruncateText() {
        server.setToolText("0123456789abcdef");
        AmapMcpService mcp = service("test-key", 10);

        String result = mcp.callTool("maps_weather", Map.of("city", "杭州"));

        assertThat(result).isEqualTo("0123456789…");
        assertThat(server.toolCallCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("MCP isError 结果统一带错误前缀，工具层可直接判定失败")
    void toolErrorResult_shouldBePrefixed() {
        server.setToolIsError(true);
        server.setToolText("quota exceeded");
        AmapMcpService mcp = service("test-key", 6000);

        String result = mcp.callTool("maps_weather", Map.of("city", "杭州"));

        assertThat(result).startsWith("错误：").contains("quota exceeded");
        assertThat(mcp.status().lastToolError()).startsWith("错误：");
    }

    @Test
    @DisplayName("未知工具不发起 tools/call，直接返回可读错误")
    void unknownTool_shouldNotCallServer() {
        AmapMcpService mcp = service("test-key", 6000);

        String result = mcp.callTool("maps_nonexistent", Map.of());

        assertThat(result).contains("没有名为").contains("maps_nonexistent");
        assertThat(server.toolCallCount()).isZero();
    }

    @Test
    @DisplayName("工具拉取失败时 connected=false，lastError 不含 key")
    void failure_shouldBeReportedAndSanitized() {
        server.setToolsListStatus(500);
        server.setToolsListErrorBody("{\"error\":\"bad key test-secret-key key=test-secret-key\"}");
        AmapMcpService mcp = service("test-secret-key", 6000);

        AmapMcpService.Status status = mcp.status();

        assertThat(status.enabled()).isTrue();
        assertThat(status.connected()).isFalse();
        assertThat(status.toolCount()).isZero();
        assertThat(status.lastError()).contains("500").doesNotContain("test-secret-key");
    }

    @Test
    @DisplayName("单次工具调用失败只记 lastToolError，不把连接状态判成断开")
    void toolCallFailure_shouldNotMarkConnectionDown() {
        AmapMcpService mcp = service("test-secret-key", 6000);
        assertThat(mcp.tools()).hasSize(2);

        server.setToolCallStatus(500);
        server.setToolCallErrorBody("{\"error\":\"quota key=test-secret-key\"}");
        String failure = mcp.callTool("maps_weather", Map.of("city", "杭州"));

        AmapMcpService.Status status = mcp.status();
        assertThat(failure).contains("调用失败");
        assertThat(status.connected()).isTrue();
        assertThat(status.lastToolError()).contains("500").doesNotContain("test-secret-key");

        server.setToolCallStatus(200);
        assertThat(mcp.callTool("maps_weather", Map.of("city", "杭州"))).contains("26");
        assertThat(mcp.status().lastToolError()).isNull();
    }
}
