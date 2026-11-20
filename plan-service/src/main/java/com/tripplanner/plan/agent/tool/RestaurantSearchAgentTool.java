package com.tripplanner.plan.agent.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.plan.dto.response.GeocodeResponse;
import com.tripplanner.plan.service.GeocodeService;
import com.tripplanner.plan.service.RestaurantSearchService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 餐厅检索工具：按关键词与参考地点查询真实餐厅。
 */
@Component
@RequiredArgsConstructor
public class RestaurantSearchAgentTool implements AgentTool {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final GeocodeService geocodeService;
    private final RestaurantSearchService restaurantSearchService;

    @Override
    public AgentToolSpec spec() {
        return new AgentToolSpec(
                "search_restaurants",
                "按菜系或关键词查询真实餐厅，可提供 near_query 优先返回附近结果",
                List.of("keyword", "near_query", "city"),
                List.of(),
                true,
                ToolSource.BUILTIN,
                Set.of(ToolScope.REACT_PLAN),
                2);
    }

    @Override
    public AgentToolResult execute(AgentToolContext context, Map<String, Object> arguments) {
        String keyword = ToolArguments.textOrDefault(arguments, "keyword", "美食");
        String city = ToolArguments.textOrDefault(arguments, "city", context.city());
        if (ToolArguments.blank(city)) {
            return AgentToolResult.failure("INVALID_ARGUMENT", "search_restaurants 需要城市");
        }

        String nearQuery = ToolArguments.text(arguments, "near_query");
        Double nearLat = null;
        Double nearLng = null;
        if (!ToolArguments.blank(nearQuery)) {
            GeocodeResponse near = geocodeService.geocode(nearQuery, city, "amap");
            if (near != null && near.isSuccess()) {
                nearLat = near.getLat();
                nearLng = near.getLng();
            }
        }

        RestaurantSearchService.RestaurantInfo restaurant =
                restaurantSearchService.searchNearby(keyword, city, nearLat, nearLng);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("city", city);
        result.put("keyword", keyword);
        result.put("near", nearQuery);
        result.put("found", restaurant != null);
        if (restaurant != null) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", restaurant.name());
            item.put("rating", restaurant.rating());
            item.put("cost", restaurant.cost());
            item.put("address", restaurant.address());
            item.put("lat", restaurant.lat());
            item.put("lng", restaurant.lng());
            result.put("restaurant", item);
        } else {
            result.put("restaurant", null);
            result.put("note", "没有检索到符合条件的真实餐厅");
        }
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
