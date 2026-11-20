package com.tripplanner.plan.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.plan.dto.response.GeocodeResponse;
import com.tripplanner.plan.dto.response.RouteResponse;
import com.tripplanner.plan.service.GeocodeService;
import com.tripplanner.plan.service.RouteService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 两点距离工具：先地理编码，再按交通方式查询路线。
 */
@Component
@RequiredArgsConstructor
public class DistanceAgentTool implements AgentTool {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> MODES = Set.of("walk", "transit", "drive", "bike");

    private final GeocodeService geocodeService;
    private final RouteService routeService;

    @Override
    public AgentToolSpec spec() {
        return new AgentToolSpec(
                "distance",
                "查询两地之间的距离与耗时，支持 walk/transit/drive/bike",
                List.of("origin_query", "dest_query", "city", "mode"),
                List.of("origin_query", "dest_query"),
                true,
                ToolSource.BUILTIN,
                Set.of(ToolScope.REACT_PLAN, ToolScope.CHAT),
                3);
    }

    @Override
    public AgentToolResult execute(AgentToolContext context, Map<String, Object> arguments) {
        String origin = ToolArguments.text(arguments, "origin_query");
        String destination = ToolArguments.text(arguments, "dest_query");
        if (ToolArguments.blank(origin) || ToolArguments.blank(destination)) {
            return AgentToolResult.failure("INVALID_ARGUMENT",
                    "distance 需要参数 origin_query 与 dest_query");
        }
        String city = ToolArguments.textOrDefault(arguments, "city", context.city());
        String mode = ToolArguments.textOrDefault(arguments, "mode", "drive").toLowerCase(Locale.ROOT);
        if (!MODES.contains(mode)) {
            return AgentToolResult.failure("INVALID_ARGUMENT",
                    "不支持的交通方式：" + mode + "，可选 walk/transit/drive/bike");
        }

        GeocodeResponse originGeo = geocodeService.geocode(origin, city, "amap");
        GeocodeResponse destGeo = geocodeService.geocode(destination, city, "amap");
        if (originGeo == null || !originGeo.isSuccess()) {
            return AgentToolResult.failure("GEOCODE_FAILED",
                    "起点「" + origin + "」无法定位");
        }
        if (destGeo == null || !destGeo.isSuccess()) {
            return AgentToolResult.failure("GEOCODE_FAILED",
                    "终点「" + destination + "」无法定位");
        }

        RouteResponse route = routeService.route(
                originGeo.getLat(), originGeo.getLng(),
                destGeo.getLat(), destGeo.getLng(),
                mode, city);
        if (route == null || !route.isSuccess()) {
            String error = route == null ? "路线服务无响应" : route.getErrorMessage();
            return AgentToolResult.failure("ROUTE_FAILED",
                    "路线查询失败：" + (error == null ? "未知错误" : error));
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("origin", origin);
        result.put("destination", destination);
        result.put("mode", mode);
        result.put("success", true);
        result.put("distanceMeters", route.getDistance());
        result.put("durationSeconds", route.getDuration());
        result.put("cost", route.getCost());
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
