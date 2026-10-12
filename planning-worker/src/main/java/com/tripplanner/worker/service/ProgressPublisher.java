package com.tripplanner.worker.service;

import com.tripplanner.common.messaging.PlanningTaskKeys;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 进度发布器
 * 向 Redis 发布进度 (供 WebSocket 推送)、向 Kafka 发布事件
 *
 * <p>ISSUE-030（1.38.30）：所有发布方法现在都<b>强制</b>携带归属用户 userId —— 此前发布体里
 * 根本没有这个字段，notification-service 的监听器 100% 走进 {@code userId == null} 分支
 * 把消息丢掉，WebSocket 实时推送等于从未上线。旧的无 userId 重载已删除：留着它们就等于
 * 保留一条"看起来能发布、实际推不出去"的路径，下次再有人调用还会犯同样的错。</p>
 *
 * <p>userId 的来源是任务消息（trip-service 下发任务时写入）。它随消息一路走到
 * notification-service，由后者决定推给哪个用户；消息里缺了就没有任何办法确定归属
 * （推送侧另有一份按 taskId 的兜底反查，见 {@code TaskUserResolver}）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProgressPublisher {

    private final RedisTemplate<String, Object> redisTemplate;
    private final KafkaTemplate<String, Object> kafkaTemplate;

    private static final String PROGRESS_PREFIX = "planning:progress:";
    private static final String EVENTS_TOPIC = "planning.events";

    /** 事件类型常量：与 notification-service / plan-service 的 switch 分支一一对应 */
    public static final String PLANNING_COMPLETED = "PLANNING_COMPLETED";
    public static final String PLANNING_FAILED = "PLANNING_FAILED";
    public static final String REPLAN_COMPLETED = "REPLAN_COMPLETED";
    public static final String REPLAN_FAILED = "REPLAN_FAILED";

    /**
     * 发布进度更新
     *
     * @param userId 任务归属用户；为 null 时消息里不带该字段，下游只能靠 Redis 映射兜底
     *               （找不到就真的推不出去，日志会明确记录）
     */
    public void publishProgress(String taskId, String tripId, String userId,
                                int percent, String stage, String message) {
        Map<String, Object> progress = new LinkedHashMap<>();
        progress.put("taskId", taskId);
        progress.put("tripId", tripId != null ? tripId : "");
        progress.put(PlanningTaskKeys.USER_ID_FIELD, userId == null ? "" : userId);
        progress.put("percent", percent);
        progress.put("stage", stage);
        progress.put("message", message);
        progress.put("timestamp", LocalDateTime.now().toString());

        // 1. Redis 存储 (供轮询/WebSocket 查询)
        String key = PROGRESS_PREFIX + taskId;
        redisTemplate.opsForValue().set(key, progress, 2, TimeUnit.HOURS);
        
        // 2. 存储 tripId -> taskId 映射 (供 plan-service 按 tripId 查询进度)
        if (tripId != null) {
            redisTemplate.opsForValue().set("planning:trip:" + tripId + ":taskId", taskId, 2, TimeUnit.HOURS);
        }

        // 3. 发布到 Redis Channel (供实时订阅)
        redisTemplate.convertAndSend(PlanningTaskKeys.PROGRESS_CHANNEL, progress);

        log.debug("发布进度: taskId={}, userId={}, percent={}%, stage={}", taskId, userId, percent, stage);
    }

    /**
     * 发布规划完成事件（默认 {@code PLANNING_COMPLETED}）
     */
    public void publishCompletedEvent(String taskId, String tripId, String versionId, String userId,
                                      String resultVersionId, Map<String, Object> stats) {
        publishCompletedEvent(PLANNING_COMPLETED, taskId, tripId, versionId, userId, resultVersionId, stats);
    }

    /**
     * 发布完成事件（可指定事件类型）
     *
     * <p>ISSUE-011：此前 PlanningJobConsumer / ReplanJobConsumer 各有一份"构造完 event Map
     * 只打日志"的私有实现，Kafka 从不发送。统一由本方法发送。
     * 重规划必须保留 {@code REPLAN_COMPLETED} —— notification-service 与 plan-service
     * 都按事件类型分支处理，混用会让重规划任务永远卡在 running。</p>
     */
    public void publishCompletedEvent(String eventType, String taskId, String tripId, String versionId,
                                      String userId, String resultVersionId, Map<String, Object> stats) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("eventType", eventType);
        event.put("taskId", taskId);
        event.put("tripId", tripId);
        event.put("versionId", versionId);
        event.put(PlanningTaskKeys.USER_ID_FIELD, userId == null ? "" : userId);
        event.put("resultVersionId", resultVersionId);
        event.put("solverStats", stats == null ? Map.of() : stats);
        event.put("timestamp", LocalDateTime.now().toString());

        send(eventType, taskId, tripId, event);
    }

    /**
     * 发布规划失败事件（默认 {@code PLANNING_FAILED}）
     */
    public void publishFailedEvent(String taskId, String tripId, String versionId, String userId,
                                   String error, boolean retryable) {
        publishFailedEvent(PLANNING_FAILED, taskId, tripId, versionId, userId, error, retryable);
    }

    /**
     * 发布失败事件（可指定事件类型）
     */
    public void publishFailedEvent(String eventType, String taskId, String tripId, String versionId,
                                   String userId, String error, boolean retryable) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("eventType", eventType);
        event.put("taskId", taskId);
        event.put("tripId", tripId);
        event.put("versionId", versionId);
        event.put(PlanningTaskKeys.USER_ID_FIELD, userId == null ? "" : userId);
        event.put("errorMessage", error == null ? "" : error);
        event.put("retryable", retryable);
        event.put("timestamp", LocalDateTime.now().toString());

        send(eventType, taskId, tripId, event);
    }

    /**
     * 实际投递到 Kafka
     *
     * <p>发送失败不能让规划流程整体失败（结果已落库），但必须显式记录 —— 静默失败正是
     * 本 issue 此前"事件看起来发了、实际没发"的表现形式。</p>
     */
    private void send(String eventType, String taskId, String tripId, Map<String, Object> event) {
        try {
            kafkaTemplate.send(EVENTS_TOPIC, tripId, event)
                    .whenComplete((result, ex) -> {
                        if (ex != null) {
                            log.error("发布事件失败: eventType={}, taskId={}, error={}", eventType, taskId, ex.getMessage());
                        } else {
                            log.info("事件已发送: eventType={}, taskId={}, partition={}, offset={}",
                                    eventType, taskId,
                                    result.getRecordMetadata().partition(),
                                    result.getRecordMetadata().offset());
                        }
                    });
        } catch (Exception e) {
            log.error("发布事件异常（Kafka 不可用？）: eventType={}, taskId={}, error={}",
                    eventType, taskId, e.getMessage(), e);
        }
    }

    /**
     * 查询进度 (供 HTTP 轮询)
     */
    public Map<String, Object> getProgress(String taskId) {
        String key = PROGRESS_PREFIX + taskId;
        return (Map<String, Object>) redisTemplate.opsForValue().get(key);
    }
}