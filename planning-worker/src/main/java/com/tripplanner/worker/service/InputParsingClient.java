package com.tripplanner.worker.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class InputParsingClient {

    @Value("${plan-service.url:http://localhost:8083}")
    private String planServiceUrl;

    private final WebClient webClient;

    @SuppressWarnings("unchecked")
    public Map<String, Object> parseInput(String rawInput, String timeStart, String timeEnd, String transportMode) {
        try {
            Map<String, String> request = Map.of(
                    "rawInput", rawInput != null ? rawInput : "",
                    "timeStart", timeStart != null ? timeStart : "",
                    "timeEnd", timeEnd != null ? timeEnd : "",
                    "transportMode", transportMode != null ? transportMode : "mixed"
            );

            Map<String, Object> response = webClient.post()
                    .uri(planServiceUrl + "/api/agent/parse")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(request)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .timeout(java.time.Duration.ofSeconds(60))
                    .block();

            Map<String, Object> body = unwrap(response);
            if (Boolean.TRUE.equals(body.get("success"))) {
                log.info("输入解析成功: places={}, meals={}",
                        countItems(body, "places"), countItems(body, "meals"));
                return body;
            } else {
                log.warn("输入解析返回失败: {}", body);
                return buildFallbackResponse(rawInput, timeStart, timeEnd, transportMode);
            }
        } catch (Exception e) {
            log.error("调用解析接口失败: {}", e.getMessage());
            return buildFallbackResponse(rawInput, timeStart, timeEnd, transportMode);
        }
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> planItinerary(Map<String, Object> request) {
        try {
            Map<String, Object> response = webClient.post()
                    .uri(planServiceUrl + "/api/agent/plan-itinerary")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(request)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .timeout(java.time.Duration.ofSeconds(120))
                    .block();

            Map<String, Object> body = unwrap(response);
            if (Boolean.TRUE.equals(body.get("success"))) {
                log.info("LLM行程规划成功: activities={}", countItems(body, "activities"));
                return body;
            } else {
                log.warn("LLM行程规划返回失败: {}", body);
                return Map.of("success", false, "activities", (Object) List.of());
            }
        } catch (Exception e) {
            log.error("调用行程规划接口失败: {}", e.getMessage());
            return Map.of("success", false, "activities", (Object) List.of());
        }
    }

    /**
     * 剥掉 plan-service 的 {@code ApiResponse} 信封（ISSUE-020, 1.38.20）。
     *
     * <p>plan-service 返回 {@code {success, data:{success, activities, ...}}}，
     * 此前这里把外层 JSON 直接当业务体读 —— 外层 {@code success} 恒 为 true
     * （ISSUE-020 修复前更是连失败也写 true），而 {@code activities} 根本不在外层，
     * {@code getOrDefault("activities", List.of())} 恒为空，
     * consumer 端 {@code llmSuccess} 永远是 false、LLM 结果从未被真正使用。
     *
     * <p>信封缺失（非 ApiResponse 结构）时原样返回，保持向后兼容。
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> unwrap(Map<String, Object> response) {
        if (response == null) {
            return Map.of();
        }
        if (!response.containsKey("data")) {
            return response;
        }
        Object data = response.get("data");
        if (!(data instanceof Map<?, ?> inner)) {
            return response;
        }
        Map<String, Object> body = new java.util.HashMap<>();
        for (Map.Entry<?, ?> entry : inner.entrySet()) {
            body.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        // 内层没有 success 字段时才回落到外层，避免把内层 false 覆盖成 true
        if (!body.containsKey("success")) {
            body.put("success", response.get("success"));
        }
        return body;
    }

    private int countItems(Map<String, Object> response, String key) {
        Object val = response.get(key);
        if (val instanceof List<?> l) return l.size();
        return 0;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> buildFallbackResponse(String rawInput, String timeStart, String timeEnd, String transportMode) {
        return Map.of(
                "success", false,
                "places", (Object) List.of(),
                "meals", (Object) List.of(
                        Map.of("type", "lunch", "durationMin", 90),
                        Map.of("type", "dinner", "durationMin", 90)
                ),
                "rawInput", rawInput != null ? rawInput : "",
                "timeStart", timeStart != null ? timeStart : "",
                "timeEnd", timeEnd != null ? timeEnd : "",
                "transportMode", transportMode != null ? transportMode : "mixed",
                "city", inferCityFromInput(rawInput)
        );
    }

    private String inferCityFromInput(String rawInput) {
        if (rawInput == null) return "";
        String city = com.tripplanner.common.util.CityOwnershipUtils.extractCity(rawInput);
        return city == null ? "" : city;
    }
}
