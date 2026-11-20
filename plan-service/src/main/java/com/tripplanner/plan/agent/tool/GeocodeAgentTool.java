package com.tripplanner.plan.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.plan.dto.response.GeocodeResponse;
import com.tripplanner.plan.service.GeocodeService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 地理编码工具：地点名转换为坐标。
 */
@Component
@RequiredArgsConstructor
public class GeocodeAgentTool implements AgentTool {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final GeocodeService geocodeService;

    @Override
    public AgentToolSpec spec() {
        return new AgentToolSpec(
                "geocode",
                "查询地点坐标，返回 lat/lng、标准地址与所属城市",
                List.of("query", "city"),
                List.of("query"),
                true,
                ToolSource.BUILTIN,
                Set.of(ToolScope.REACT_PLAN, ToolScope.CHAT),
                4);
    }

    @Override
    public AgentToolResult execute(AgentToolContext context, Map<String, Object> arguments) {
        String query = ToolArguments.text(arguments, "query");
        if (ToolArguments.blank(query)) {
            return AgentToolResult.failure("INVALID_ARGUMENT", "geocode 需要参数 query");
        }
        String city = ToolArguments.textOrDefault(arguments, "city", context.city());
        GeocodeResponse response = geocodeService.geocode(query, city, "amap");
        if (response == null || !response.isSuccess()) {
            String error = response == null ? "地理编码服务无响应" : response.getErrorMessage();
            return AgentToolResult.failure("GEOCODE_FAILED",
                    "地点「" + query + "」地理编码失败：" + (error == null ? "未知错误" : error));
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("query", query);
        result.put("success", true);
        result.put("lat", response.getLat());
        result.put("lng", response.getLng());
        result.put("formattedAddress", response.getFormattedAddress());
        result.put("city", response.getCity());
        result.put("district", response.getDistrict());
        return AgentToolResult.ok(serialize(result));
    }

    private static String serialize(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            return "{\"error\":\"serialize failed\"}";
        }
    }
}
