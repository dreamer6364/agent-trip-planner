package com.tripplanner.notification.controller;

import com.tripplanner.common.exception.BizException;
import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.security.JwtAuthenticationToken;
import com.tripplanner.notification.dto.ProgressMessage;
import com.tripplanner.notification.service.WebSocketSessionManager;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.Map;

import static com.tripplanner.common.service.PermissionEvaluationService.ADMIN_AUTHORITY;

/**
 * WebSocket 测试控制器
 * 仅用于开发调试
 *
 * <p>ISSUE-031：这里每一个端点都是“有实际杀伤力”的调试入口 —— {@code /broadcast} 能向
 * {@code /topic/system} 推送系统公告，也就是向全体在线用户推送伪造公告；
 * {@code /kickout} 能踢掉任意用户的全部会话。此前它们只要求“登录”，
 * 任何普通用户都能调用。</p>
 *
 * <p>两道闸，缺一不可：</p>
 * <ol>
 *     <li>{@code SecurityConfig} 对 {@code /api/ws-test/**} 收口到 {@code hasRole("ADMIN")}；</li>
 *     <li>本类在方法入口再判一次权限 —— URL 规则会被路由配置、路径重写、
 *         新增端点等方式绕过，权限判断不应该只活在一处。</li>
 * </ol>
 *
 * <p>另外整类默认不注册：{@code @ConditionalOnProperty} 要求显式
 * {@code ws.test.enabled=true}。调试端点不该在生产环境存在，
 * “默认关闭、需要时打开”比“默认打开、记得关”可靠得多。</p>
 */
@Tag(name = "WebSocket 测试", description = "手动触发推送测试（仅管理员，默认关闭）")
@RestController
@RequestMapping("/api/ws-test")
@ConditionalOnProperty(name = "ws.test.enabled", havingValue = "true", matchIfMissing = false)
@RequiredArgsConstructor
public class WebSocketTestController {

    private final WebSocketSessionManager sessionManager;
    private final SimpMessagingTemplate messagingTemplate;

    @Operation(summary = "测试发送进度消息给当前用户")
    @PostMapping("/progress")
    public ResponseEntity<ApiResponse<Map<String, Object>>> testProgress(
            @AuthenticationPrincipal JwtAuthenticationToken auth,
            @RequestParam(defaultValue = "50") int percent,
            @RequestParam(defaultValue = "SOLVE") String stage
    ) {
        String userId = requireAdmin(auth);
        ProgressMessage msg = ProgressMessage.builder()
                .type("PROGRESS")
                .taskId("test-" + System.currentTimeMillis())
                .tripId("trip-test")
                .versionId("ver-test")
                .percent(percent)
                .stage(stage)
                .message("测试进度推送: " + stage + " " + percent + "%")
                .timestamp(LocalDateTime.now())
                .build();

        sessionManager.sendToUser(userId, "/queue/progress", msg);
        return ResponseEntity.ok(ApiResponse.success(Map.of("sent", true, "message", msg)));
    }

    @Operation(summary = "测试发送完成消息")
    @PostMapping("/completed")
    public ResponseEntity<ApiResponse<Map<String, Object>>> testCompleted(
            @AuthenticationPrincipal JwtAuthenticationToken auth
    ) {
        String userId = requireAdmin(auth);
        ProgressMessage msg = ProgressMessage.builder()
                .type("COMPLETED")
                .taskId("test-" + System.currentTimeMillis())
                .tripId("trip-test")
                .versionId("ver-test")
                .percent(100)
                .stage("COMPLETED")
                .message("测试规划完成")
                .resultVersionId("ver-result-123")
                .resultUrl("/api/trips/trip-test/versions/ver-result-123")
                .timestamp(LocalDateTime.now())
                .build();

        sessionManager.sendToUser(userId, "/queue/progress", msg);
        return ResponseEntity.ok(ApiResponse.success(Map.of("sent", true, "message", msg)));
    }

    @Operation(summary = "测试发送失败消息")
    @PostMapping("/failed")
    public ResponseEntity<ApiResponse<Map<String, Object>>> testFailed(
            @AuthenticationPrincipal JwtAuthenticationToken auth
    ) {
        String userId = requireAdmin(auth);
        ProgressMessage msg = ProgressMessage.builder()
                .type("FAILED")
                .taskId("test-" + System.currentTimeMillis())
                .tripId("trip-test")
                .versionId("ver-test")
                .percent(0)
                .stage("FAILED")
                .message("测试规划失败")
                .error("测试错误: 求解器超时")
                .retryable(true)
                .timestamp(LocalDateTime.now())
                .build();

        sessionManager.sendToUser(userId, "/queue/progress", msg);
        return ResponseEntity.ok(ApiResponse.success(Map.of("sent", true, "message", msg)));
    }

    @Operation(summary = "测试广播系统通知")
    @PostMapping("/broadcast")
    public ResponseEntity<ApiResponse<Map<String, Object>>> testBroadcast(
            @AuthenticationPrincipal JwtAuthenticationToken auth,
            @RequestParam String message
    ) {
        requireAdmin(auth);
        sessionManager.broadcast("/topic/system", Map.of(
                "type", "SYSTEM",
                "title", "系统公告",
                "content", message,
                "timestamp", LocalDateTime.now()
        ));
        return ResponseEntity.ok(ApiResponse.success(Map.of("sent", true)));
    }

    @Operation(summary = "获取当前用户在线会话数")
    @GetMapping("/sessions")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getSessions(
            @AuthenticationPrincipal JwtAuthenticationToken auth
    ) {
        String userId = requireAdmin(auth);
        int count = sessionManager.getUserSessionCount(userId);
        return ResponseEntity.ok(ApiResponse.success(Map.of("userId", userId, "sessionCount", count)));
    }

    @Operation(summary = "踢出当前用户所有会话 (测试)")
    @PostMapping("/kickout")
    public ResponseEntity<ApiResponse<Map<String, Object>>> testKickout(
            @AuthenticationPrincipal JwtAuthenticationToken auth
    ) {
        String userId = requireAdmin(auth);
        sessionManager.kickoutUser(userId);
        return ResponseEntity.ok(ApiResponse.success(Map.of("kickedOut", true)));
    }

    /**
     * 管理员校验（第二道闸）。
     *
     * <p>顺带修掉类型不匹配：此前这里的参数是 {@code UserDetails}，而网关透传的
     * 认证对象是 {@link JwtAuthenticationToken}（其 {@code getPrincipal()} 返回自身），
     * 类型对不上时 Spring 会注入 {@code null}，紧接着 {@code userDetails.getUsername()}
     * 就是 NPE —— 这些调试端点其实一直是 500。</p>
     */
    private String requireAdmin(JwtAuthenticationToken auth) {
        if (auth == null || auth.getUserId() == null || auth.getUserId().isBlank()) {
            throw BizException.unauthorized("未认证");
        }
        boolean admin = auth.getAuthorities().stream()
                .anyMatch(a -> ADMIN_AUTHORITY.equals(a.getAuthority()));
        if (!admin) {
            throw BizException.forbidden("仅管理员可使用 WebSocket 调试端点");
        }
        return auth.getUserId();
    }
}
