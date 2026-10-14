package com.tripplanner.worker.service;

import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.worker.solver.model.ActivityVar;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 结果持久化服务
 * 调用 TripService API 保存规划结果
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ResultPersistService {

    @Value("${trip-service.url:http://localhost:8082}")
    private String tripServiceUrl;

    /** ISSUE-010：/api/internal/** 已改为令牌鉴权，内部调用必须携带 */
    @Value("${gateway.internal-token:}")
    private String internalToken;

    /**
     * ISSUE-032：内部调用同样要限时。{@code .block()} 前没有 {@code .timeout()} 时，
     * 下游不响应会让消费线程无限阻塞，卡过 {@code max.poll.interval.ms}（10 分钟）
     * 就触发反复重平衡。默认值写在字段上 —— 否则脱离 Spring 直接 new 出来时是 0，
     * 一调用就立刻超时。
     */
    @Value("${trip-service.timeout-seconds:30}")
    private long tripServiceTimeoutSeconds = 30L;

    private final WebClient webClient;
    private final JsonUtils jsonUtils;

    /**
     * ISSUE-046：LLM 缺失 endTime 时会被解析成 0，{@code latest - earliest} 直接为负，
     * 库里于是出现"结束早于开始"的活动卡片，buildStats 用 mapToLong 累加负值把总时长
     * 也带成负数。时间窗倒挂/零长时按这个兜底时长补齐。
     */
    public static final int DEFAULT_DURATION_MIN = 60;

    /**
     * ISSUE-046：落库时长，恒为正。
     *
     * <p>时间窗合法时取 {@code latest - earliest}；被剔除（任一为 -1）返回 0；
     * 倒挂或零长时依次回退到 minDurationMin → preferredDurationMin → 默认时长。</p>
     */
    public static int resolveDurationMin(ActivityVar act) {
        if (act == null) {
            return 0;
        }
        int start = act.getEarliestMin();
        int end = act.getLatestMin();
        // 被剔除的活动：mergeSolutions 会把 earliest/latest 都置 -1
        if (start < 0 || end < 0) {
            return 0;
        }
        int raw = end - start;
        if (raw > 0) {
            return raw;
        }
        if (act.getMinDurationMin() > 0) {
            return act.getMinDurationMin();
        }
        if (act.getPreferredDurationMin() > 0) {
            return act.getPreferredDurationMin();
        }
        return DEFAULT_DURATION_MIN;
    }

    /**
     * 是否落库：被剔除的活动（时间窗为 -1）不写库，时长无法修正的同样丢弃。
     */
    public static boolean isPersistable(ActivityVar act) {
        return act != null && act.getEarliestMin() >= 0 && resolveDurationMin(act) > 0;
    }

    /**
     * 持久化规划结果（新建版本）
     */
    public String persistResult(String tripId, String baseVersionId, String taskId, 
                                List<ActivityVar> activities, Map<String, Object> solverStats) {
        return doPersist(tripId, baseVersionId, null, taskId, activities, solverStats);
    }

    /**
     * 持久化规划结果到指定目标版本（反馈重规划原地更新，不重复建版）
     *
     * @param targetVersionId 目标版本 ID（createVersionFromFeedback 预建的版本）
     */
    public String persistResultToTarget(String tripId, String targetVersionId, String taskId,
                                        List<ActivityVar> activities, Map<String, Object> solverStats) {
        return doPersist(tripId, targetVersionId, targetVersionId, taskId, activities, solverStats);
    }

    private String doPersist(String tripId, String baseVersionId, String targetVersionId, String taskId,
                             List<ActivityVar> activities, Map<String, Object> solverStats) {
        try {
            // 行程起始时刻 → day1 00:00 锚点（求解窗口自 day1 00:00 起算，保持 HH:mm 往返一致）
            LocalDateTime tripStart = getTripStartTime(tripId).toLocalDate().atStartOfDay();

            // ISSUE-046：被剔除的活动（时间窗 -1）不再一并落库，否则前端会渲染出
            // 1970 年/负时长的幽灵卡片，统计也会被算进去
            List<ActivityVar> persistable = activities == null
                    ? List.of()
                    : activities.stream().filter(ResultPersistService::isPersistable).toList();
            int dropped = (activities == null ? 0 : activities.size()) - persistable.size();
            if (dropped > 0) {
                log.warn("ISSUE-046 剔除不可落库活动: tripId={}, taskId={}, dropped={}/{}",
                        tripId, taskId, dropped, activities == null ? 0 : activities.size());
            }

            // 构建版本数据
            java.util.HashMap<String, Object> versionData = new java.util.HashMap<>();
            versionData.put("tripId", tripId);
            versionData.put("baseVersionId", baseVersionId);
            if (targetVersionId != null) {
                versionData.put("targetVersionId", targetVersionId);
            }
            versionData.put("activities", persistable.stream().map(a -> toActivityMap(a, tripStart)).toList());
            versionData.put("routes", buildRoutes(persistable));
            versionData.put("conflicts", List.of());
            versionData.put("stats", buildStats(persistable));
            // ISSUE-016：带上 taskId —— trip-service 的 createVersion 据此查找"这个任务
            // 是否已经产出过版本"，作为 Redis 幂等守卫之外的最后一道数据库级兜底
            versionData.put("solverMeta", Map.of(
                    "solveTimeMs", solverStats.getOrDefault("solveTimeMs", 0),
                    "iterations", solverStats.getOrDefault("iterations", 0),
                    "objectiveValue", solverStats.getOrDefault("objectiveValue", 0),
                    "solverStatus", solverStats.getOrDefault("status", "COMPLETED"),
                    "algorithm", solverStats.getOrDefault("algorithm", "LLM"),
                    "taskId", taskId == null ? "" : taskId
            ));
            versionData.put("status", "completed");

            // 调用 TripService 内部接口保存
            Map<String, Object> response = webClient.post()
                    .uri(tripServiceUrl + "/api/internal/trips/{tripId}/versions", tripId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Internal-Token", internalToken)
                    .bodyValue(versionData)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .timeout(tripServiceTimeout())
                    .block();

            String resultVersionId = (String) response.get("versionId");
            log.info("规划结果持久化成功: tripId={}, versionId={}, target={}", tripId, resultVersionId, targetVersionId != null);

            return resultVersionId;
        } catch (Exception e) {
            log.error("持久化规划结果失败: tripId={}, error={}", tripId, e.getMessage(), e);
            throw new RuntimeException("持久化失败: " + e.getMessage(), e);
        }
    }

    /**
     * 更新任务状态 (供 PlanService 查询)
     */
    public void updateTaskStatus(String taskId, String status, int progress, String stage, String error) {
        try {
            Map<String, Object> update = Map.of(
                    "status", status,
                    "progress", progress,
                    "stage", stage,
                    "errorMessage", error
            );
            
            webClient.patch()
                    .uri(tripServiceUrl + "/api/internal/planning-tasks/{taskId}/status", taskId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Internal-Token", internalToken)
                    .bodyValue(update)
                    .retrieve()
                    .toBodilessEntity()
                    .timeout(tripServiceTimeout())
                    .block();
        } catch (Exception e) {
            log.warn("更新任务状态失败: taskId={}, error={}", taskId, e.getMessage());
        }
    }

    Map<String, Object> toActivityMap(ActivityVar act, LocalDateTime tripStart) {
        Map<String, Object> map = new java.util.HashMap<>();
        map.put("id", act.getId());
        map.put("seq", act.getSeq());
        map.put("poiId", act.getPoiId());
        map.put("poiName", act.getName());
        map.put("poiCategory", act.getType());
        map.put("poiLocation", act.getLat() + "," + act.getLng());
        map.put("poiAddress", act.getPoiAddress() != null ? act.getPoiAddress() : "");
        // 前端 activityCoord 只读 lat/lng 数值键
        map.put("lat", act.getLat());
        map.put("lng", act.getLng());
        map.put("rating", act.getRating());
        map.put("cost", act.getCost());
        map.put("activityType", act.getType() != null ? act.getType() : "visit");
        map.put("priority", act.getPriority() != null ? act.getPriority() : "recommended");
        // ISSUE-046：结束时刻由"开始 + 修正后时长"推出，绝不会早于开始
        int durationMin = resolveDurationMin(act);
        map.put("scheduledStart", toIsoTime(act.getEarliestMin(), tripStart));
        map.put("scheduledEnd", toIsoTime(act.getEarliestMin() + durationMin, tripStart));
        map.put("durationMin", durationMin);
        map.put("minDuration", act.getMinDurationMin());
        map.put("maxDuration", act.getMaxDurationMin());
        map.put("status", act.getEarliestMin() >= 0 ? "scheduled" : "removed");
        map.put("transportMode", act.getTransportMode() != null ? act.getTransportMode() : "transit");
        map.put("travelDurationMin", act.getTravelDurationMin());
        map.put("travelDistanceM", act.getTravelDistanceM());
        map.put("travelDistanceKm", act.getTravelDistanceM() > 0 ? act.getTravelDistanceM() / 1000.0 : 0.0);
        map.put("routePolyline", act.getRoutePolyline());
        return map;
    }

    private List<Map<String, Object>> buildRoutes(List<ActivityVar> activities) {
        // 简化：返回空路线，实际应包含详细路径
        return List.of();
    }

    Map<String, Object> buildStats(List<ActivityVar> activities) {
        // ISSUE-046：过滤口径与落库口径一致（剔除 earliest<0 的活动），时长一律走
        // resolveDurationMin，负时长不会再被累加进统计
        List<ActivityVar> scheduled = (activities == null ? List.<ActivityVar>of() : activities).stream()
                .filter(ResultPersistService::isPersistable)
                .toList();

        long totalDuration = scheduled.stream()
                .mapToLong(ResultPersistService::resolveDurationMin)
                .sum();

        long transitDuration = scheduled.stream()
                .filter(a -> "transit".equals(a.getType()))
                .mapToLong(ResultPersistService::resolveDurationMin)
                .sum();

        long visitDuration = scheduled.stream()
                .filter(a -> "visit".equals(a.getType()))
                .mapToLong(ResultPersistService::resolveDurationMin)
                .sum();

        long mealDuration = scheduled.stream()
                .filter(a -> "meal".equals(a.getType()))
                .mapToLong(ResultPersistService::resolveDurationMin)
                .sum();

        return Map.of(
                "totalDurationMin", totalDuration,
                "transitDurationMin", transitDuration,
                "visitDurationMin", visitDuration,
                "mealDurationMin", mealDuration,
                "bufferDurationMin", totalDuration - transitDuration - visitDuration - mealDuration,
                "placeCount", Map.of(
                        "must", scheduled.stream().filter(a -> "must".equals(a.getPriority())).count(),
                        "recommended", scheduled.stream().filter(a -> "recommended".equals(a.getPriority())).count(),
                        "optional", scheduled.stream().filter(a -> "optional".equals(a.getPriority())).count()
                )
        );
    }

    private Duration tripServiceTimeout() {
        return Duration.ofSeconds(tripServiceTimeoutSeconds > 0 ? tripServiceTimeoutSeconds : 30L);
    }

    private String toIsoTime(int minutesFromStart, LocalDateTime tripStart) {
        if (tripStart == null) {
            tripStart = LocalDateTime.now().withHour(0).withMinute(0).withSecond(0).withNano(0);
        }
        return tripStart.plusMinutes(minutesFromStart).toString();
    }

    private LocalDateTime getTripStartTime(String tripId) {
        try {
            Map<String, Object> response = webClient.get()
                    .uri(tripServiceUrl + "/api/internal/trips/{tripId}", tripId)
                    .header("X-Internal-Token", internalToken)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .timeout(tripServiceTimeout())
                    .block();
            
            if (response != null && response.get("timeStart") != null) {
                return LocalDateTime.parse((String) response.get("timeStart"));
            }
        } catch (Exception e) {
            log.warn("获取行程开始时间失败: {}", e.getMessage());
        }
        return LocalDateTime.now().withHour(0).withMinute(0).withSecond(0).withNano(0);
    }
}