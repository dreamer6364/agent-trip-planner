package com.tripplanner.worker.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.common.messaging.NonRetryableMessageException;
import com.tripplanner.common.messaging.PlanningTaskKeys;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.common.model.ParsedInput;
import com.tripplanner.worker.dto.SolverResult;
import com.tripplanner.worker.exception.LlmPlanningException;
import com.tripplanner.worker.service.GeocodeClient;
import com.tripplanner.worker.service.InputParsingClient;
import com.tripplanner.worker.service.ItinerarySanitizer;
import com.tripplanner.worker.service.PlanningIdempotencyService;
import com.tripplanner.worker.service.PlanningOrchestrator;
import com.tripplanner.worker.service.ProgressPublisher;
import com.tripplanner.worker.service.ResultPersistService;
import com.tripplanner.worker.util.ActivityIds;
import com.tripplanner.worker.solver.HeuristicSolver;
import com.tripplanner.worker.solver.IncrementalReplanner;
import com.tripplanner.worker.solver.model.ActivityVar;
import com.tripplanner.worker.solver.model.PlanningProblem;
import com.tripplanner.worker.solver.model.TravelMatrix;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 规划任务消费者
 * 消费 planning.jobs (新建行程规划)
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PlanningJobConsumer {

    private final PlanningOrchestrator orchestrator;
    private final GeocodeClient geocodeClient;
    private final InputParsingClient inputParsingClient;
    private final ResultPersistService persistService;
    private final ProgressPublisher progressPublisher;
    private final HeuristicSolver heuristicSolver;
    private final IncrementalReplanner incrementalReplanner;
    private final ItinerarySanitizer itinerarySanitizer;
    private final ObjectMapper objectMapper;
    private final JsonUtils jsonUtils;
    /** ISSUE-016：Kafka 重投去重，避免同一任务产出多份行程版本 */
    private final PlanningIdempotencyService idempotency;

    @KafkaListener(topics = "planning.jobs", groupId = "${kafka.consumer.group.planning:planning-worker-group}", containerFactory = "kafkaListenerContainerFactory")
    public void handlePlanningJob(Map<String, Object> job, Acknowledgment ack) {
        // ISSUE-029：ErrorHandlingDeserializer 在反序列化失败时不会抛异常，而是把 value 置为
        // null、把真正的异常塞进消息头。修复前这里直接 NPE，被判成"可重试"无限重投 ——
        // 一条坏 JSON 能把整个分区后面的任务一起堵死。坏消息应当一步进死信。
        if (job == null || job.isEmpty()) {
            throw new NonRetryableMessageException(
                    "规划任务消息为空或反序列化失败（topic=planning.jobs），无法处理，转入死信队列");
        }

        String taskId = (String) job.get("taskId");
        String tripId = (String) job.get("tripId");
        String versionId = (String) job.get("versionId");
        // ISSUE-030：归属用户由 trip-service 下发任务时写进消息；缺失时下游只能靠
        // taskId→userId 映射兜底，再查不到就真的推不出去（日志会明确记录，不再静默丢弃）
        String userId = PlanningTaskKeys.userIdOf(job);

        log.info("收到规划任务: taskId={}, tripId={}, versionId={}, userId={}", taskId, tripId, versionId, userId);

        // 0. ISSUE-016：幂等守卫。Kafka 是 MANUAL_IMMEDIATE，落库后、ack 前崩溃或重平衡
        //    会重投同一条消息；不去重就会为同一任务再造一份内容相同、ID 全异的版本。
        PlanningIdempotencyService.Claim claim = idempotency.tryClaim(taskId);
        if (claim.status() == PlanningIdempotencyService.Status.DUPLICATE) {
            log.info("重复投递，跳过（该任务已完成，已有版本 {}）: taskId={}", claim.versionId(), taskId);
            ack.acknowledge();
            return;
        }
        if (claim.status() == PlanningIdempotencyService.Status.IN_FLIGHT) {
            log.warn("任务正在被其他消费者处理，跳过本次投递: taskId={}（租约到期或看门狗超时后可重新领取）", taskId);
            ack.acknowledge();
            return;
        }

        try {
            // 1. 发布进度: 开始
            progressPublisher.publishProgress(taskId, tripId, userId, 5, "PARSE_INPUT", "解析输入数据");

            // 2. 调用LLM解析原始输入为结构化数据
            String inputJson = (String) job.get("input");
            @SuppressWarnings("unchecked")
            Map<String, Object> inputMap = jsonUtils.fromJson(inputJson, Map.class);
            String rawInput = (String) inputMap.getOrDefault("rawInput", "");
            String timeStart = (String) inputMap.getOrDefault("timeStart", "");
            String timeEnd = (String) inputMap.getOrDefault("timeEnd", "");
            String transportMode = (String) inputMap.getOrDefault("transportMode", "mixed");

            progressPublisher.publishProgress(taskId, tripId, userId, 10, "LLM_PARSE", "AI解析旅行需求");
            Map<String, Object> parsedResult = inputParsingClient.parseInput(rawInput, timeStart, timeEnd, transportMode);

            // 提取城市信息
            String city = (String) parsedResult.getOrDefault("city", "");
            if (city.isEmpty()) {
                city = inferCity(rawInput);
            }

            // 3. 构建临时活动列表用于地理编码
            PlanningProblem problem = buildProblem(job, parsedResult);

            // 4. 地理编码
            progressPublisher.publishProgress(taskId, tripId, userId, 15, "GEOCODE", "解析地点坐标");
            List<ActivityVar> geocodedActivities = geocodeActivities(problem.getActivities(), city);

            // 5. 获取距离矩阵
            progressPublisher.publishProgress(taskId, tripId, userId, 25, "BUILD_MATRIX", "计算距离矩阵");
            TravelMatrix travelMatrix = geocodeClient.getDistanceMatrix(geocodedActivities, city);

            // 6. 格式化距离矩阵为LLM可读的字符串
            String distanceMatrixStr = formatDistanceMatrix(geocodedActivities, travelMatrix);

            // 7. LLM 生成完整行程规划
            progressPublisher.publishProgress(taskId, tripId, userId, 40, "LLM_PLAN", "AI生成完整行程");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> places = (List<Map<String, Object>>) parsedResult.getOrDefault("places", List.of());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> meals = (List<Map<String, Object>>) parsedResult.getOrDefault("meals", List.of());

            Map<String, Object> itineraryRequest = Map.of(
                    "rawInput", rawInput,
                    "timeStart", timeStart,
                    "timeEnd", timeEnd,
                    "places", places,
                    "meals", meals,
                    "distanceMatrix", distanceMatrixStr,
                    "city", city == null || city.isBlank() ? "" : city
            );

            Map<String, Object> itineraryResult = inputParsingClient.planItinerary(itineraryRequest);

            // 8. 将LLM规划结果转换为ActivityVar列表
            //    ISSUE-014：此前不看 success —— InputParsingClient 超时/异常返回的
            //    {success:false, activities:[]} 也会被当成一次成功的规划原样落库，
            //    用户看到"规划完成"却是空白行程。
            progressPublisher.publishProgress(taskId, tripId, userId, 70, "CONVERT", "转换规划结果");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> llmActivities = (List<Map<String, Object>>) itineraryResult.getOrDefault("activities", List.of());
            boolean llmSuccess = Boolean.TRUE.equals(itineraryResult.get("success")) && !llmActivities.isEmpty();

            // ISSUE-015：行程起点（当天 0 点起的分钟数）。LLM 给的是"第 N 天 HH:mm"，
            // 落库要的是"相对行程起点的分钟数"，两者相差这个基准值。
            java.time.LocalDateTime tripStartDt = parseTripStart(timeStart);
            int tripStartAbsMin = tripStartDt.getHour() * 60 + tripStartDt.getMinute();

            List<ActivityVar> scheduledActivities = new java.util.ArrayList<>();
            String plannerMethod = "llm-direct";
            if (llmSuccess) {
                scheduledActivities = itinerarySanitizer.sanitize(tripId, llmActivities,
                        convertLlmActivities(llmActivities, geocodedActivities, tripStartDt, tripId),
                        tripStartAbsMin);
            } else {
                log.warn("LLM 行程规划未返回可用结果: taskId={}, success={}, activities={}",
                        taskId, itineraryResult.get("success"), llmActivities.size());
            }

            // 8.2 降级：LLM 不可用（超时/解析失败/结果被筛空）时退回启发式求解，
            //     而不是把空行程当成"规划完成"糊弄过去
            if (scheduledActivities.isEmpty()) {
                progressPublisher.publishProgress(taskId, tripId, userId, 75, "FALLBACK_SOLVE", "AI 结果不可用，改用启发式求解");
                scheduledActivities = itinerarySanitizer.sanitizeByDay(tripId,
                        solveWithHeuristic(problem, geocodedActivities, travelMatrix, taskId, tripId), tripStartAbsMin);
                plannerMethod = "heuristic-fallback";
            }

            // 8.3 仍然为空 -> 明确失败，交给重试/死信，绝不落库空行程
            if (scheduledActivities.isEmpty()) {
                throw new LlmPlanningException(
                        "行程规划结果为空：LLM 未返回可用行程且启发式降级无结果 (taskId=" + taskId + ")", true);
            }

            // 8.5 VERIFY_CITY: 校验推荐景点是否在目标城市范围内
            progressPublisher.publishProgress(taskId, tripId, userId, 85, "VERIFY_CITY", "校验景点城市归属");
            scheduledActivities = verifyCityOwnership(scheduledActivities, city, taskId, tripId);

            // 9. 持久化
            progressPublisher.publishProgress(taskId, tripId, userId, 90, "PERSIST", "保存规划结果");
            Map<String, Object> stats = Map.of(
                    "algorithm", "LLM-ITINERARY",
                    "totalActivities", scheduledActivities.size(),
                    "method", plannerMethod
            );
            String resultVersionId = persistService.persistResult(
                    tripId, versionId, taskId, scheduledActivities, stats
            );
            // ISSUE-016：记下"这条任务已经产出过版本"，重投时直接跳过
            idempotency.markDone(taskId, resultVersionId);

            // 10. 完成
            publishCompletedEvent(taskId, tripId, versionId, userId, resultVersionId, stats);
            progressPublisher.publishProgress(taskId, tripId, userId, 100, "COMPLETED", "规划完成");

            log.info("LLM行程规划完成: taskId={}, versionId={}, activities={}",
                    taskId, resultVersionId, scheduledActivities.size());

            ack.acknowledge();
        } catch (Exception e) {
            boolean retryable = JobRetryClassifier.isRetryable(e);
            log.error("规划任务失败: taskId={}, retryable={}, error={}", taskId, retryable, e.getMessage(), e);

            // ISSUE-016：释放本次租约，否则 Kafka 重投时会被自己的 RUNNING 标记挡掉，重试形同虚设
            idempotency.release(taskId, claim.token());

            // 发布失败事件
            publishFailedEvent(taskId, tripId, versionId, userId, e.getMessage(), retryable);
            progressPublisher.publishProgress(taskId, tripId, userId, 0, "FAILED", "规划失败: " + e.getMessage());

            // ISSUE-029：无论可重试与否都<b>不 ack</b>，统一抛给容器错误处理器 ——
            // 可重试的退避重投（最多 kafka.retry.max-retries 次），不可重试的直接投死信主题。
            // 修复前的 else 分支是 ack.acknowledge()：消息就此消失，没有告警也没有留痕。
            throw e;
        }
    }

    /**
     * 构建规划问题
     */
    @SuppressWarnings("unchecked")
    private PlanningProblem buildProblem(Map<String, Object> job, Map<String, Object> parsedResult) {
        String taskId = (String) job.get("taskId");
        String tripId = (String) job.get("tripId");
        String versionId = (String) job.get("versionId");

        // 从解析结果构建活动列表
        List<Map<String, Object>> places = (List<Map<String, Object>>) parsedResult.getOrDefault("places", List.of());
        List<Map<String, Object>> meals = (List<Map<String, Object>>) parsedResult.getOrDefault("meals", List.of());

        // 解析时间
        String timeStart = (String) parsedResult.getOrDefault("timeStart", "");
        String timeEnd = (String) parsedResult.getOrDefault("timeEnd", "");

        List<ActivityVar> activities = buildActivitiesFromParsed(places, meals, tripId);

        // 时间窗
        java.time.LocalDateTime start = timeStart.isEmpty() ? java.time.LocalDateTime.now() :
                java.time.LocalDateTime.parse(timeStart, java.time.format.DateTimeFormatter.ISO_DATE_TIME);
        java.time.LocalDateTime end = timeEnd.isEmpty() ? start.plusDays(1) :
                java.time.LocalDateTime.parse(timeEnd, java.time.format.DateTimeFormatter.ISO_DATE_TIME);
        int startMin = 0;
        int endMin = (int) java.time.Duration.between(start, end).toMinutes();

        // Convert meal windows from absolute (from midnight) to relative (from trip start)
        int tripStartAbsMin = start.getHour() * 60 + start.getMinute();
        activities = activities.stream().map(act -> {
            if ("meal".equals(act.getType())) {
                // Convert absolute meal windows to relative to trip start
                int relativeEarliest = Math.max(0, act.getEarliestMin() - tripStartAbsMin);
                int relativeLatest = Math.min(endMin, act.getLatestMin() - tripStartAbsMin);
                // Ensure the window is valid
                if (relativeLatest <= relativeEarliest) {
                    relativeEarliest = 0;
                    relativeLatest = endMin;
                }
                return act.toBuilder().earliestMin(relativeEarliest).latestMin(relativeLatest).build();
            }
            return act;
        }).toList();

        return PlanningProblem.builder()
                .tripId(tripId)
                .versionId(versionId)
                .taskId(taskId)
                .activities(activities)
                .tripTimeWindow(PlanningProblem.TimeWindow.builder()
                        .startMin(startMin)
                        .endMin(endMin)
                        .horizon(endMin)
                        .build())
                .solverConfig(PlanningProblem.SolverConfig.builder().build())
                .build();
    }

    /**
     * 从解析结果构建活动变量
     */
    private List<ActivityVar> buildActivitiesFromParsed(List<Map<String, Object>> places, List<Map<String, Object>> meals, String tripId) {
        List<ActivityVar> activities = new java.util.ArrayList<>();
        int seq = 0;

        // 出发地 (虚拟活动)
        activities.add(ActivityVar.builder()
                .id("origin")
                .seq(seq++)
                .name("出发")
                .type("transit")
                .priority("must")
                .earliestMin(0)
                .latestMin(0)
                .preferredDurationMin(0)
                .isTransit(true)
                .build());

        // 地点
        for (Map<String, Object> place : places) {
            String name = (String) place.getOrDefault("name", "");
            String type = (String) place.getOrDefault("type", "scenic");
            String priority = (String) place.getOrDefault("priority", "recommended");
            int duration = place.get("preferredDurationMin") != null ? ((Number) place.get("preferredDurationMin")).intValue() : getDefaultDuration(type);

            ActivityVar act = ActivityVar.builder()
                    // ISSUE-016：内容寻址 ID（原来每次 randomUUID，重投后同一景点 ID 全异）
                    .id(ActivityIds.deterministic(tripId, 1, 0, name))
                    .seq(seq++)
                    .name(name)
                    .type(type)
                    .priority(priority)
                    .preferredDurationMin(duration)
                    .minDurationMin(Math.max(15, duration / 2))
                    .maxDurationMin(duration * 2)
                    .earliestMin(0)
                    .latestMin(1440)
                    .transportMode("transit")
                    .priorityWeight(getPriorityWeight(priority))
                    .build();
            activities.add(act);
        }

        // 餐饮
        for (Map<String, Object> meal : meals) {
            String type = (String) meal.getOrDefault("type", "lunch");
            int duration = meal.get("durationMin") != null ? ((Number) meal.get("durationMin")).intValue() : 90;

            ActivityVar act = ActivityVar.builder()
                    .id(ActivityIds.deterministic(tripId, 1, getMealWindowStart(type), type + "餐"))
                    .seq(seq++)
                    .name(type + "餐")
                    .type("meal")
                    .priority("must")
                    .preferredDurationMin(duration)
                    .minDurationMin(30)
                    .maxDurationMin(180)
                    .earliestMin(getMealWindowStart(type))
                    .latestMin(getMealWindowEnd(type))
                    .transportMode("walk")
                    .priorityWeight(100)
                    .build();
            activities.add(act);
        }

        // 返程
        activities.add(ActivityVar.builder()
                .id("destination")
                .seq(seq)
                .name("返程")
                .type("transit")
                .priority("must")
                .earliestMin(0)
                .latestMin(1440)
                .preferredDurationMin(0)
                .isTransit(true)
                .build());

        return activities;
    }

    private int getDefaultDuration(String type) {
        return switch (type) {
            case "scenic" -> 120;
            case "museum" -> 180;
            case "park" -> 90;
            case "temple" -> 60;
            case "restaurant" -> 90;
            case "shopping" -> 90;
            default -> 60;
        };
    }

    private int getPriorityWeight(String priority) {
        return switch (priority) {
            case "must" -> 1000;
            case "recommended" -> 100;
            case "optional" -> 10;
            case "excluded" -> -1000;
            default -> 1;
        };
    }

    private int getMealWindowStart(String type) {
        return switch (type) {
            case "breakfast" -> 7 * 60;   // 07:00
            case "lunch" -> 11 * 60 + 30; // 11:30
            case "dinner" -> 17 * 60;     // 17:00
            default -> 12 * 60;
        };
    }

    private int getMealWindowEnd(String type) {
        return switch (type) {
            case "breakfast" -> 10 * 60;  // 10:00
            case "lunch" -> 14 * 60;      // 14:00
            case "dinner" -> 21 * 60;     // 21:00
            default -> 20 * 60;
        };
    }

    /**
     * 批量地理编码（透传 city，避免跨城同名景点编错）
     */
    private List<ActivityVar> geocodeActivities(List<ActivityVar> activities, String city) {
        return geocodeClient.batchGeocode(activities, city);
    }

    /**
     * VERIFY_CITY: 过滤明确属于其他城市的 visit 景点，并重排 seq
     */
    private List<ActivityVar> verifyCityOwnership(List<ActivityVar> activities, String city,
                                                  String taskId, String tripId) {
        var result = com.tripplanner.common.util.CityOwnershipUtils.filterVisitsForCity(
                activities,
                ActivityVar::getName,
                ActivityVar::getType,
                city
        );
        if (result.rejected().isEmpty()) {
            log.info("VERIFY_CITY 通过: taskId={}, city={}, visitTotal={}",
                    taskId, city, result.visitTotal());
            return activities;
        }
        if (result.isOverwhelmed()) {
            throw new IllegalStateException(
                    "规划结果景点城市归属校验失败: 目标城市=" + city
                            + ", 剔除=" + result.rejectedSummary());
        }
        log.warn("VERIFY_CITY 剔除跨城景点: taskId={}, tripId={}, city={}, rejected={}, visitTotal={}",
                taskId, tripId, city, result.rejectedSummary(), result.visitTotal());

        List<ActivityVar> filtered = new java.util.ArrayList<>();
        int seq = 0;
        for (ActivityVar act : result.kept()) {
            filtered.add(act.toBuilder().seq(seq++).build());
        }
        return filtered;
    }

    /**
     * 格式化距离矩阵为LLM可读的字符串
     */
    private String formatDistanceMatrix(List<ActivityVar> activities, TravelMatrix matrix) {
        StringBuilder sb = new StringBuilder();
        sb.append("景点编号对应:\n");
        for (int i = 0; i < activities.size(); i++) {
            ActivityVar a = activities.get(i);
            if (!a.isTransit() && !a.isBuffer()) {
                sb.append(String.format("%d. %s\n", i, a.getName()));
            }
        }
        sb.append("\n距离矩阵 (米):\n");
        for (int i = 0; i < activities.size(); i++) {
            ActivityVar a = activities.get(i);
            if (a.isTransit() || a.isBuffer()) continue;
            for (int j = 0; j < activities.size(); j++) {
                ActivityVar b = activities.get(j);
                if (b.isTransit() || b.isBuffer()) continue;
                if (i != j && matrix.getDistanceMeters() != null
                        && i < matrix.getDistanceMeters().length
                        && j < matrix.getDistanceMeters()[0].length) {
                    sb.append(String.format("%s -> %s: %dm\n", a.getName(), b.getName(), matrix.getDistanceMeters()[i][j]));
                }
            }
        }
        return sb.toString();
    }

    /**
     * 将LLM返回的活动列表转换为ActivityVar列表
     */
    @SuppressWarnings("unchecked")
    List<ActivityVar> convertLlmActivities(List<Map<String, Object>> llmActivities,
                                           List<ActivityVar> geocodedActivities,
                                           java.time.LocalDateTime tripStart,
                                           String tripId) {
        List<ActivityVar> result = new java.util.ArrayList<>();
        int seq = 0;

        // ISSUE-015：落库用的是"相对行程起点的分钟数"（ResultPersistService 会
        // tripStart.plusMinutes(...)），而 LLM 给的是"第 N 天 HH:mm"。
        // 修复前既没有 day 偏移、也没有减去行程起点，第 2 天起的活动全被压到第 1 天同一时刻。
        int tripStartAbsMin = tripStart.getHour() * 60 + tripStart.getMinute();

        for (Map<String, Object> llmAct : llmActivities) {
            String name = (String) llmAct.getOrDefault("name", "");
            String type = (String) llmAct.getOrDefault("type", "visit");
            String startTime = (String) llmAct.getOrDefault("startTime", "");
            String endTime = (String) llmAct.getOrDefault("endTime", "");
            int durationMin = llmAct.get("durationMin") != null ? ((Number) llmAct.get("durationMin")).intValue() : 60;
            // ISSUE-046：LLM 偶尔给 0 或负时长，会同时污染时间窗（end<start）与统计
            if (durationMin <= 0) {
                durationMin = ResultPersistService.DEFAULT_DURATION_MIN;
            }
            String transport = (String) llmAct.getOrDefault("transportToNext", "");
            int travelTime = llmAct.get("travelTimeMin") != null
                    ? Math.max(0, ((Number) llmAct.get("travelTimeMin")).intValue()) : 0;
            String priority = (String) llmAct.getOrDefault("priority", "recommended");

            int day = toDayIndex(llmAct.get("day"));
            int dayOffset = (day - 1) * ItinerarySanitizer.MINUTES_PER_DAY;
            Integer startPart = parseTimeToMinutes(startTime);
            Integer endPart = parseTimeToMinutes(endTime);
            int startMin = dayOffset + (startPart == null ? 0 : startPart) - tripStartAbsMin;
            int endMin;
            if (endPart != null) {
                endMin = dayOffset + endPart - tripStartAbsMin;
                if (endMin < startMin) {
                    // 跨午夜（如 23:30 -> 00:30）
                    endMin += ItinerarySanitizer.MINUTES_PER_DAY;
                }
            } else {
                // ISSUE-046：缺 endTime 时旧的 parseTimeToMinutes 返回 0，
                // 于是 endMin 被回绕成 startMin + 1440（15 小时幽灵时长）。
                // 这里按声明时长补齐，保证 endMin > startMin。
                endMin = startMin + durationMin;
            }

            double lat = 0, lng = 0;
            for (ActivityVar ga : geocodedActivities) {
                if (ga.getName().equals(name) && ga.getLat() != 0) {
                    lat = ga.getLat();
                    lng = ga.getLng();
                    break;
                }
            }

            boolean isMeal = "meal".equals(type);
            boolean isTransit = "transit".equals(type);

            ActivityVar act = ActivityVar.builder()
                    // ISSUE-016：内容寻址 ID，重复消费产出同一批 ID（原来每次都 randomUUID）
                    .id(ActivityIds.deterministic(tripId, day, startMin, name))
                    .seq(seq++)
                    .name(name)
                    .type(isMeal ? "meal" : isTransit ? "transit" : "visit")
                    .priority(priority)
                    .lat(lat)
                    .lng(lng)
                    .earliestMin(startMin)
                    .latestMin(endMin)
                    .minDurationMin(durationMin)
                    .preferredDurationMin(durationMin)
                    .maxDurationMin(durationMin)
                    .transportMode(transport)
                    .isTransit(isTransit)
                    .travelDurationMin(travelTime)
                    .priorityWeight("must".equals(priority) ? 1000 : "recommended".equals(priority) ? 100 : 10)
                    .build();
            result.add(act);
        }
        return result;
    }

    /**
     * 降级求解：LLM 没给出可用结果时，用启发式求解器把已地理编码的景点排一遍
     *
     * <p>ISSUE-014：此前没有这条退路 —— LLM 一超时，落库的就是空行程，
     * 前端照样显示"规划完成 100%"。</p>
     */
    private List<ActivityVar> solveWithHeuristic(PlanningProblem problem,
                                                 List<ActivityVar> geocodedActivities,
                                                 TravelMatrix travelMatrix,
                                                 String taskId, String tripId) {
        try {
            PlanningProblem fallback = problem.toBuilder()
                    .activities(geocodedActivities)
                    .travelMatrix(travelMatrix)
                    .build();
            SolverResult result = orchestrator.solveWithHeuristic(fallback);
            if (result == null || !result.isSuccess() || result.getScheduled() == null) {
                log.warn("启发式降级求解失败: taskId={}, msg={}", taskId, result == null ? "null" : result.getErrorMessage());
                return List.of();
            }
            List<ActivityVar> scheduled = result.getScheduled().stream()
                    .filter(a -> a != null && !a.isTransit())
                    .toList();
            log.info("启发式降级求解完成: taskId={}, tripId={}, activities={}", taskId, tripId, scheduled.size());
            return scheduled;
        } catch (Exception e) {
            log.error("启发式降级求解异常: taskId={}, error={}", taskId, e.getMessage(), e);
            return List.of();
        }
    }

    /**
     * "HH:mm"（或 "HH:mm:ss"）→ 当天 0 点起的分钟数。
     *
     * <p>ISSUE-046：原来解析不出就返回 0，调用方分不清"真的 00:00"和"字段缺失"，
     * 缺失 endTime 的活动因此拿到 endMin=0 再被跨午夜逻辑回绕成 +1440 分钟。
     * 现在缺失/非法一律返回 {@code null}，由调用方决定兜底策略。</p>
     */
    Integer parseTimeToMinutes(String timeStr) {
        if (timeStr == null || timeStr.isBlank()) return null;
        try {
            String[] parts = timeStr.split(":");
            int hour = Integer.parseInt(parts[0].trim());
            int min = parts.length > 1 ? Integer.parseInt(parts[1].trim()) : 0;
            if (hour < 0 || hour > 23 || min < 0 || min > 59) return null;
            return hour * 60 + min;
        } catch (Exception e) {
            return null;
        }
    }

    /** 解析行程起点；空值或非法值回退到今天 0 点 */
    private java.time.LocalDateTime parseTripStart(String timeStart) {
        if (timeStart != null && !timeStart.isEmpty()) {
            try {
                return java.time.LocalDateTime.parse(timeStart, java.time.format.DateTimeFormatter.ISO_DATE_TIME);
            } catch (Exception e) {
                log.warn("解析行程开始时间失败: {}", timeStart);
            }
        }
        return java.time.LocalDateTime.now().withHour(0).withMinute(0).withSecond(0).withNano(0);
    }

    /** LLM 的 day 字段：可能是数字也可能是字符串，缺失按第 1 天 */
    private int toDayIndex(Object dayValue) {
        if (dayValue instanceof Number n) return Math.max(1, n.intValue());
        if (dayValue instanceof String s) {
            try {
                return Math.max(1, Integer.parseInt(s.trim()));
            } catch (NumberFormatException ignored) {
                return 1;
            }
        }
        return 1;
    }

    /**
     * 从用户输入推断城市名（排除路名误判）
     */
    private String inferCity(String rawInput) {
        String city = com.tripplanner.common.util.CityOwnershipUtils.extractCity(rawInput);
        return city == null ? "" : city;
    }

    /**
     * 发布完成事件
     *
     * <p>ISSUE-011：此前这里构造完 event Map 后只 {@code log.info}，注释写着"这里简化"，
     * Kafka 从未发送 —— planning.events 永远为空，任务状态机卡在 running。
     * 现在委托给 {@link ProgressPublisher}，真正投递到 planning.events。</p>
     */
    private void publishCompletedEvent(String taskId, String tripId, String versionId, String userId,
                                       String resultVersionId, Map<String, Object> stats) {
        progressPublisher.publishCompletedEvent(taskId, tripId, versionId, userId, resultVersionId, stats);
    }

    /**
     * 发布失败事件（ISSUE-011：原实现只打日志，从不投递）
     */
    private void publishFailedEvent(String taskId, String tripId, String versionId, String userId,
                                    String error, boolean retryable) {
        progressPublisher.publishFailedEvent(taskId, tripId, versionId, userId, error, retryable);
    }
}
