package com.tripplanner.notification.service;

import com.tripplanner.common.messaging.PlanningTaskKeys;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.notification.dto.ProgressMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Redis Channel 进度监听器
 * 监听 Planning Worker 发布的实时进度，推给对应用户的 WebSocket
 *
 * <p>ISSUE-030（1.38.30）：修复前这个类是"死代码" —— 它实现了 {@link MessageListener}
 * 却从未被挂到任何 {@code RedisMessageListenerContainer} 上（见
 * {@code RedisProgressListenerConfig}），{@code onMessage} 一次都没被调用过；
 * 而且即便被调用，它取的 {@code progress.getData().get("userId")} 也永远是 null
 * （planning-worker 发布体里压根没有这个字段），100% 走进 null 分支丢弃。
 * 两处断掉任意一处，实时推送就等于没上线。</p>
 *
 * <p>现在：消息体顶层带 userId（主路径），缺失时先回退到老的 {@code data.userId}，
 * 再回退到 {@link TaskUserResolver} 按 taskId 反查；三者都取不到才丢弃，且必须留下
 * 明确的 WARN 日志 —— "推不出去"必须是看得见的事件，不能再是静默归零。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ProgressEventListener implements MessageListener {

    private final WebSocketSessionManager sessionManager;
    private final NotificationService notificationService;
    private final TaskUserResolver taskUserResolver;
    private final JsonUtils jsonUtils;

    @Override
    public void onMessage(Message message, byte[] pattern) {
        try {
            String channel = new String(pattern);
            String body = new String(message.getBody());

            log.debug("收到进度消息: channel={}, body={}", channel, body);

            // 解析进度消息
            ProgressMessage progress = jsonUtils.fromJson(body, ProgressMessage.class);

            if (progress == null || progress.getTaskId() == null) {
                log.warn("进度消息缺少 taskId，无法路由: channel={}", channel);
                return;
            }

            String userId = resolveUserId(progress);
            if (userId == null) {
                // 修复前这里是唯一的出口（且必然命中），消息无声消失。现在改成显式告警：
                // 没有 userId 就没有任何办法确定该推给谁，丢弃前必须留下线索。
                log.warn("进度消息无法确定归属用户，已丢弃: taskId={}, tripId={}, stage={}, channel={}",
                        progress.getTaskId(), progress.getTripId(), progress.getStage(), channel);
                return;
            }

            // 1. 推送实时进度
            sessionManager.sendToUser(userId, "/queue/progress", progress);

            // 2. 关键节点创建通知
            //    用 LinkedHashMap 而非 Map.of：Map.of 不接受 null，缺 stage / percent 的
            //    进度消息会把一次本该成功的通知变成 NPE，然后被下面的 catch 吞掉
            if (shouldCreateNotification(progress)) {
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("taskId", progress.getTaskId());
                data.put("stage", progress.getStage());
                data.put("percent", progress.getPercent());

                notificationService.createAndPush(
                        userId,
                        "PROGRESS",
                        "行程规划进度更新",
                        progress.getMessage(),
                        data,
                        "low"
                );
            }

        } catch (Exception e) {
            log.error("处理进度消息失败: {}", e.getMessage(), e);
        }
    }

    /**
     * 归属用户：消息顶层 userId → {@code data.userId}（老格式）→ 按 taskId 反查。
     *
     * <p>顺带把"见到过的"映射记下来，供后续漏传 userId 的同类消息兜底。</p>
     */
    private String resolveUserId(ProgressMessage progress) {
        String userId = nonBlank(progress.getUserId());
        if (userId == null) {
            userId = PlanningTaskKeys.userIdOf(progress.getData());
        }
        if (userId != null) {
            taskUserResolver.remember(progress.getTaskId(), userId);
            return userId;
        }
        return taskUserResolver.resolve(progress.getTaskId());
    }

    private boolean shouldCreateNotification(ProgressMessage progress) {
        // 仅在关键节点创建持久化通知
        Integer percent = progress.getPercent();
        return percent != null && (percent == 100 || percent == 50 || percent == 25);
    }

    private static String nonBlank(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
