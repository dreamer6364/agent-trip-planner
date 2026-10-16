package com.tripplanner.trip.controller;

import com.tripplanner.common.annotation.RequirePermission;
import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.security.JwtAuthenticationToken;
import com.tripplanner.trip.dto.request.TripChatSendRequest;
import com.tripplanner.trip.entity.TripChatMessage;
import com.tripplanner.trip.service.TripChatService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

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
}
