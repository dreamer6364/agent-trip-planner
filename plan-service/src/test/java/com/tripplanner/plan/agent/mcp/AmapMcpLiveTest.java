package com.tripplanner.plan.agent.mcp;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实高德 MCP Server 联通测试（v1.54.0）。
 *
 * <p>默认跳过：只有显式设置 {@code AMAP_MCP_LIVE=true} 且提供 {@code AMAP_API_KEY}
 * 时才访问外网，避免 CI/日常全量测试依赖高德配额与网络。
 *
 * <p>本机验证命令（key 从 .env 装载，不落命令行）：
 * <pre>
 * $env:AMAP_MCP_LIVE='true'; $env:AMAP_API_KEY=(...); mvn -o test -Dtest=AmapMcpLiveTest
 * </pre>
 */
@EnabledIfEnvironmentVariable(named = "AMAP_MCP_LIVE", matches = "true")
class AmapMcpLiveTest {

    @Test
    @DisplayName("真实高德 MCP：工具清单可用且天气工具能返回数据")
    void realServer_shouldListToolsAndAnswerWeather() {
        String key = System.getenv("AMAP_API_KEY");
        assertThat(key).as("AMAP_MCP_LIVE=true 时必须同时提供 AMAP_API_KEY").isNotBlank();

        AmapMcpService mcp = new AmapMcpService(key, true,
                "https://mcp.amap.com/mcp", 5000, 20000, 600, 4000);

        AmapMcpService.Status status = mcp.status();
        assertThat(status.connected())
                .as("高德 MCP 连接失败: %s", status.lastError())
                .isTrue();
        assertThat(status.toolCount()).isGreaterThan(5);
        assertThat(status.tools()).contains("maps_weather");

        String weather = mcp.callTool("maps_weather", Map.of("city", "杭州"));
        assertThat(weather).isNotBlank().doesNotStartWith("错误");
    }
}
