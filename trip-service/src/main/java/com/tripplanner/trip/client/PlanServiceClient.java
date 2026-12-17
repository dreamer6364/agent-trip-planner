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
     * 素材增强兜底规划（兜底策略升级 1.47.0）。
     *
     * <p>主路径 {@link #planItinerary} 失败后的二次尝试：plan-service 侧按目的地取素材
     * （静态城市表命中 → 静态景点；未命中 → 高德在线 POI）再调一次 LLM 生成行程，
     * 并走完整后处理管道。失败时返回失败信封，调用方回落 InlinePlanningService
     * 内联静态兜底。
     */
    @PostMapping("/plan-itinerary/enhanced-fallback")
    ApiResponse<Map<String, Object>> enhancedFallbackItinerary(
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
     * 对话助手：改稿指令之外的话在这里聊（v1.44.0 功能 3）。
     *
     * <p>只有改稿意图解析返回 {@code action=null} 时才调这里 ——
     * 「你好」「给我推荐一个博物馆」这类话不是改稿指令，但也不该吃一句
     * "没能理解"。求推荐的轮次会附一批真实候选（{@code candidates}），
     * 用户点一张卡就走 {@link #chooseChatPlace} 同一条落地链路加进行程。
     *
     * <p>返回值用 Map 而不是 plan-service 的 DTO：trip-service 不依赖 plan-service
     * （模块边界），字段按 {@code reply / candidates / candidateSource / notice / fallback} 读。
     */
    @PostMapping("/chat")
    ApiResponse<Map<String, Object>> chat(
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