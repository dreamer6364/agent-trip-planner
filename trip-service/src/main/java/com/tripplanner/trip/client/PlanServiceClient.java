package com.tripplanner.trip.client;

import com.tripplanner.common.response.ApiResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;

import java.util.List;
import java.util.Map;

/**
 * Plan Service Feign Client
 * 调用 plan-service 的 Agent 规划接口
 */
@FeignClient(name = "plan-service", url = "${plan.service.url:http://localhost:8083}", path = "/api/agent")
public interface PlanServiceClient {

    @PostMapping("/plan")
    ApiResponse<Map<String, Object>> planTrip(
            @RequestHeader("Authorization") String authHeader,
            @RequestBody Map<String, String> request
    );

    @PostMapping("/parse")
    ApiResponse<Map<String, Object>> parseInput(
            @RequestHeader("Authorization") String authHeader,
            @RequestBody Map<String, String> request
    );

    @PostMapping("/plan-itinerary")
    ApiResponse<Map<String, Object>> planItinerary(
            @RequestHeader("Authorization") String authHeader,
            @RequestBody Map<String, Object> request
    );

    /**
     * 对话改稿：把自然语言收敛成结构化编辑意图。
     *
     * <p>这里<b>不修改任何行程</b>，plan-service 只负责"这句话是什么意思"；
     * 真正的落地由 trip-service 拿着返回的意图去执行。
     */
    @PostMapping("/parse-edit-intent")
    ApiResponse<Map<String, Object>> parseEditIntent(
            @RequestHeader("Authorization") String authHeader,
            @RequestBody Map<String, Object> request
    );

    /**
     * 按"类别/需求"推荐真实地点（v1.42.0 功能 2A）。
     *
     * <p>用户说「加个咖啡馆」时 plan-service 会标 {@code needChoice}，trip-service
     * 落地侧硬闸门拦住之后，用这个接口拿一批真实候选给用户挑。
     * 候选可能来自高德检索，也可能是内置地标兜底（{@code source} 如实标注）。
     */
    @PostMapping("/recommend-places")
    ApiResponse<Map<String, Object>> recommendPlaces(
            @RequestHeader("Authorization") String authHeader,
            @RequestBody Map<String, Object> request
    );

    @GetMapping("/health")
    ApiResponse<Map<String, Object>> health();
}