package com.tripplanner.trip.controller;

import com.tripplanner.common.annotation.RequirePermission;
import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.security.JwtAuthenticationToken;
import com.tripplanner.trip.dto.request.FitChoiceRequest;
import com.tripplanner.trip.dto.request.PlaceChoiceRequest;
import com.tripplanner.trip.dto.request.SuggestionPickRequest;
import com.tripplanner.trip.dto.request.TripChatSendRequest;
import com.tripplanner.trip.dto.response.AssistantMemoryResponse;
import com.tripplanner.trip.entity.TripChatMessage;
import com.tripplanner.trip.service.AssistantMemoryService;
import com.tripplanner.trip.service.TripChatService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 规划后对话改稿控制器（v1.41.0 功能 2）。
 *
 * <p>用户用自然语言改行程（"把故宫换成颐和园"、"第二天下午太赶了"），
 * 这里负责接收与回放；真正的"这句话是什么意思"在 plan-service，
 * "怎么落到行程上"在 {@link TripChatService}。
 */
@Slf4j
@Tag(name = "行程改稿对话", description = "用自然语言修改已生成的行程，并保留对话记录")
@RestController
@RequestMapping("/api/trips")
@RequiredArgsConstructor
public class TripChatController {

    private final TripChatService chatService;
    private final AssistantMemoryService assistantMemoryService;

    /**
     * 发一句改稿指令。
     *
     * <p>HTTP 恒为 200：听不懂、找不到景点都是正常业务结果（{@code applied=false} + 原因），
     * 不是服务端错误 —— 前端据此提示用户换个说法，而不是弹一个 500。
     */
    @Operation(summary = "发送改稿指令", description = "用自然语言修改行程，返回本轮的解析意图与落地结果")
    @PostMapping("/{tripId}/chat")
    @RequirePermission(value = "trip:write", resourceId = "#tripId")
    public ResponseEntity<ApiResponse<TripChatMessage>> send(
            @AuthenticationPrincipal JwtAuthenticationToken auth,
            @PathVariable String tripId,
            @RequestBody TripChatSendRequest request
    ) {
        log.info("收到改稿指令: tripId={}, message={}", tripId, request.getMessage());
        TripChatMessage reply = chatService.send(tripId, auth.getUserId(), request.getMessage());
        return ResponseEntity.ok(ApiResponse.success(reply));
    }

    /**
     * 从候选里挑一个地点完成改稿（v1.42.0 功能 2A）。
     *
     * <p>用户说「加个咖啡馆」这类需求时，上一轮助手回复会带一批候选；
     * 点一张卡片就带着真实地名来落地。{@code messageId} 就是那条待选择的助手回复。
     */
    @Operation(summary = "选择候选地点", description = "从候选卡片里挑一个具体地点，完成这次改稿")
    @PostMapping("/{tripId}/chat/{messageId}/choose")
    @RequirePermission(value = "trip:write", resourceId = "#tripId")
    public ResponseEntity<ApiResponse<TripChatMessage>> choose(
            @AuthenticationPrincipal JwtAuthenticationToken auth,
            @PathVariable String tripId,
            @PathVariable String messageId,
            @RequestBody PlaceChoiceRequest request
    ) {
        log.info("收到候选选择: tripId={}, messageId={}, name={}", tripId, messageId, request.getName());
        TripChatMessage reply = chatService.choose(tripId, auth.getUserId(), messageId, request);
        return ResponseEntity.ok(ApiResponse.success(reply));
    }

    /**
     * 挑一条诊断建议执行改稿（v1.43.0 功能 2B）。
     *
     * <p>用户说「太赶了」，系统算出负荷后给几条可执行建议；点一张卡片就带着
     * {@code suggestionId} 来落地。{@code messageId} 就是那条诊断结论的助手回复。
     */
    @Operation(summary = "执行诊断建议", description = "从诊断结论里挑一条建议（删景点/缩时长）并落地")
    @PostMapping("/{tripId}/chat/{messageId}/apply-suggestion")
    @RequirePermission(value = "trip:write", resourceId = "#tripId")
    public ResponseEntity<ApiResponse<TripChatMessage>> applySuggestion(
            @AuthenticationPrincipal JwtAuthenticationToken auth,
            @PathVariable String tripId,
            @PathVariable String messageId,
            @RequestBody SuggestionPickRequest request
    ) {
        log.info("收到诊断建议选择: tripId={}, messageId={}, suggestionId={}",
                tripId, messageId, request.getSuggestionId());
        TripChatMessage reply = chatService.applySuggestion(tripId, auth.getUserId(), messageId, request);
        return ResponseEntity.ok(ApiResponse.success(reply));
    }

    /**
     * 对"当天放不下"的询问做出选择（v1.48.0）。
     *
     * <p>加景点时当天没有空档、末尾也接不上，助手回复会带 {@code dayFit}
     * （可替换候选 + 仍要放入的落点预告）。用户在这里二选一：
     * 替换某个安排，或仍要放入并接受顺延。{@code messageId} 就是那条询问回复。
     */
    @Operation(summary = "处理放不下的选择", description = "替换一个已有安排，或仍要放入当天末尾（如实告知顺延）")
    @PostMapping("/{tripId}/chat/{messageId}/fit-choice")
    @RequirePermission(value = "trip:write", resourceId = "#tripId")
    public ResponseEntity<ApiResponse<TripChatMessage>> fitChoice(
            @AuthenticationPrincipal JwtAuthenticationToken auth,
            @PathVariable String tripId,
            @PathVariable String messageId,
            @RequestBody FitChoiceRequest request
    ) {
        log.info("收到放不下的选择: tripId={}, messageId={}, choice={}, target={}",
                tripId, messageId, request.getChoice(), request.getTargetName());
        TripChatMessage reply = chatService.fitChoice(tripId, auth.getUserId(), messageId, request);
        return ResponseEntity.ok(ApiResponse.success(reply));
    }

    /** 回放一段行程的改稿对话（时间正序） */
    @Operation(summary = "获取改稿对话记录", description = "按时间正序返回该行程的改稿对话")
    @GetMapping("/{tripId}/chat")
    @RequirePermission(value = "trip:read", resourceId = "#tripId")
    public ResponseEntity<ApiResponse<List<TripChatMessage>>> history(
            @AuthenticationPrincipal JwtAuthenticationToken auth,
            @PathVariable String tripId
    ) {
        return ResponseEntity.ok(ApiResponse.success(chatService.history(tripId)));
    }

    /**
     * 记忆列表（v1.55.0）。
     *
     * <p>只返回已成功落地的改稿动作摘要，不暴露内部 intent/result JSON。
     */
    @Operation(summary = "获取助手记忆", description = "按时间倒序返回该行程已记住的改稿动作")
    @GetMapping("/{tripId}/chat/memories")
    @RequirePermission(value = "trip:read", resourceId = "#tripId")
    public ResponseEntity<ApiResponse<List<AssistantMemoryResponse>>> memories(
            @AuthenticationPrincipal JwtAuthenticationToken auth,
            @PathVariable String tripId
    ) {
        List<AssistantMemoryResponse> list = assistantMemoryService.list(auth.getUserId(), tripId)
                .stream()
                .map(AssistantMemoryResponse::from)
                .toList();
        return ResponseEntity.ok(ApiResponse.success(list));
    }

    /** 清除一段行程的助手记忆（软删除），返回实际清除条数 */
    @Operation(summary = "清除助手记忆", description = "清除该行程已记住的改稿动作，之后助手不再引用")
    @DeleteMapping("/{tripId}/chat/memories")
    @RequirePermission(value = "trip:write", resourceId = "#tripId")
    public ResponseEntity<ApiResponse<Map<String, Object>>> clearMemories(
            @AuthenticationPrincipal JwtAuthenticationToken auth,
            @PathVariable String tripId
    ) {
        int cleared = assistantMemoryService.clear(auth.getUserId(), tripId);
        log.info("清除助手记忆: tripId={}, userId={}, cleared={}", tripId, auth.getUserId(), cleared);
        return ResponseEntity.ok(ApiResponse.success(Map.of("cleared", cleared)));
    }
}
