package com.tripplanner.trip.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.common.exception.BizException;
import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.response.Meta;
import com.tripplanner.common.util.CityOwnershipUtils;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.common.util.NameNormalizer;
import com.tripplanner.common.util.TripDateUtils;
import com.tripplanner.trip.client.AuthUserClient;
import com.tripplanner.trip.client.PlanServiceClient;
import com.tripplanner.trip.dto.request.CreateTripRequest;
import com.tripplanner.trip.dto.request.UpdateTripRequest;
import com.tripplanner.trip.dto.response.TripListResponse;
import com.tripplanner.trip.dto.response.TripResponse;
import com.tripplanner.trip.entity.Activity;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.entity.TripVersion;
import com.tripplanner.trip.event.TripEventPublisher;
import com.tripplanner.trip.repository.ActivityRepository;
import com.tripplanner.trip.repository.TripRepository;
import com.tripplanner.trip.repository.TripVersionRepository;
import com.tripplanner.trip.util.PageGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 行程核心业务服务
 */
@Slf4j
@Service
@RequiredArgsConstructor
// ISSUE-023（1.38.23）：这里**没有**类级 @Transactional。
// 原先把 @Transactional 打在类上，createTrip / triggerPlanning 在第一次 DB 写操作时就拿到
// 数据库连接，然后串行等待两次同步 LLM 调用（parseInput + planItinerary），
// 事务最长可延伸 300s（Feign readTimeout）—— 高并发下连接池被长事务占满，
// 其他请求排队超时，网关虽会先熔断但服务端仍在跑。
// 现在事务只标注在纯本地写操作的方法上；含远程调用的方法一律不占事务。
public class TripService {

    private final TripRepository tripRepository;
    private final TripVersionRepository versionRepository;
    private final ActivityRepository activityRepository;
    private final TripVersionService versionService;
    private final TripEventPublisher eventPublisher;
    private final JsonUtils jsonUtils;
    private final ObjectMapper objectMapper;
    private final InlinePlanningService inlinePlanner;
    private final PlanServiceClient planServiceClient;
    private final AuthUserClient authUserClient;
    private final TripShareService tripShareService;

    /**
     * 创建行程 (AI Agent 规划)
     */
    public TripResponse createTrip(String userId, CreateTripRequest request) {
        // 1. 创建 Trip
        Trip trip = new Trip();
        trip.setId(UUID.randomUUID().toString().replace("-", ""));
        trip.setUserId(userId);
        String requestedTitle = request.getTitle() == null ? "" : request.getTitle().trim();
        boolean autoTitle = requestedTitle.isEmpty();
        trip.setTitle(autoTitle ? defaultTitle(userId, earlyCity(request), trip.getId()) : requestedTitle);
        trip.setRawInput(request.getRawInput());
        trip.setParsedInput("{}");
        trip.setTimeStart(request.getTimeStart());
        trip.setTimeEnd(request.getTimeEnd());
        trip.setTransportMode(request.getTransportMode());
        trip.setPace(normalizePace(request.getPace()));
        trip.setPreferences(jsonUtils.toJson(request.getPreferences()));
        boolean saveAsDraft = "draft".equalsIgnoreCase(request.getStatus());
        trip.setStatus(saveAsDraft ? "draft" : "planning");
        trip.setViewCount(0);

        tripRepository.insert(trip);

        // 2. 创建初始版本
        TripVersion version = versionService.createInitialVersion(trip.getId(), request);
        trip.setCurrentVersionId(version.getId());
        tripRepository.updateById(trip);

        // 3. 草稿模式：保存即止，不触发 AI 规划（后续可经规划入口发起）
        if (saveAsDraft) {
            log.info("行程已保存为草稿: tripId={}", trip.getId());
            return toResponse(trip);
        }

        // 4. 执行 AI Agent 规划 (调用 plan-service)
        try {
            log.info("开始 AI Agent 规划: tripId={}", trip.getId());
            
            // 构造内部服务调用 Header
            String authHeader = "Bearer internal-trip-service";
            
            // 先解析输入（cityHint = 表单显式城市，优先级最高）
            Map<String, String> parseRequest = new HashMap<>();
            parseRequest.put("rawInput", request.getRawInput());
            parseRequest.put("timeStart", request.getTimeStart().toString());
            parseRequest.put("timeEnd", request.getTimeEnd().toString());
            parseRequest.put("transportMode", request.getTransportMode());
            parseRequest.put("pace", trip.getPace());
            if (request.getCity() != null && !request.getCity().isBlank()) {
                parseRequest.put("city", request.getCity());
            }
            
            ApiResponse<Map<String, Object>> parseResult = planServiceClient.parseInput(authHeader, parseRequest);
            
            if (parseResult == null || !parseResult.isSuccess()) {
                throw new RuntimeException("解析失败: " + (parseResult != null ? parseResult.getError() : "null response"));
            }
            
            Map<String, Object> parseData = parseResult.getData();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> places = (List<Map<String, Object>>) parseData.get("places");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> meals = (List<Map<String, Object>>) parseData.get("meals");
            String city = (String) parseData.get("city");

            // 用户澄清阶段明确勾选的景点 → 作为「必去（must）」硬约束并入规划请求，
            // 保证它们一定进行程（否则 LLM 可能漏抽，最终「要求景点丢失」）。
            List<Map<String, Object>> mergedPlaces = mergeMustPlaces(places, request.getPlaces());

            // 解析结构（含 city/summary/quote）落库，供前端展示与重规划复用
            trip.setParsedInput(jsonUtils.toJson(parseData));
            if (autoTitle) {
                // 解析后的城市更权威：以解析城市重算默认名（同名序号排号排除自身）
                String namedCity = (city != null && !city.isBlank()) ? city : earlyCity(request);
                trip.setTitle(defaultTitle(userId, namedCity, trip.getId()));
            }
            tripRepository.updateById(trip);
            
            log.info("解析完成: city={}, places={}, meals={}", city, places.size(), meals.size());
            
            // 生成详细行程（city = 解析后的目标城市，plan-service 按此过滤跨城 POI）
            Map<String, Object> itineraryRequest = new HashMap<>();
            itineraryRequest.put("rawInput", request.getRawInput());
            itineraryRequest.put("places", mergedPlaces);
            itineraryRequest.put("meals", meals);
            itineraryRequest.put("timeStart", request.getTimeStart().toString());
            itineraryRequest.put("timeEnd", request.getTimeEnd().toString());
            itineraryRequest.put("distanceMatrix", "无");
            itineraryRequest.put("pace", trip.getPace());
            if (city != null && !city.isBlank()) {
                itineraryRequest.put("city", city);
            }
            // 负向偏好（1.37.0）：解析层归一的类别/点名排除项透传 plan-service（其仍会从 rawInput 兜底推导）
            if (parseData.get("avoid") instanceof List<?> avoidTokens && !avoidTokens.isEmpty()) {
                List<String> tokens = new ArrayList<>();
                for (Object token : avoidTokens) {
                    if (token != null && !String.valueOf(token).isBlank()) {
                        tokens.add(String.valueOf(token).trim());
                    }
                }
                if (!tokens.isEmpty()) {
                    itineraryRequest.put("avoid", tokens);
                    log.info("负向偏好透传: {}", tokens);
                }
            }
            
            ApiResponse<Map<String, Object>> itineraryResult = planServiceClient.planItinerary(authHeader, itineraryRequest);
            // ISSUE-020(1.38.20)：必须连内层 result.success / activities 一起校验 —— 只认外层
            // envelope 会把"规划彻底失败，零个活动"当成成功，最终落一个诚"规划完成"的空行程
            requireUsableItinerary(itineraryResult, "createTrip");
            
            Map<String, Object> itineraryData = itineraryResult.getData();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rawActivities = (List<Map<String, Object>>) itineraryData.get("activities");

            // 字段名映射：plan-service 返回 name/type/startTime -> poi_name/activity_type/scheduled_start
            // （主路径与素材增强兜底共用同一映射，见 mapPlanServiceActivities）
            List<Map<String, Object>> activities = mapPlanServiceActivities(rawActivities);

            // VERIFY_CITY: 校验推荐景点是否在目标城市范围内
            activities = verifyCityOwnership(activities, city, trip.getId());
            // 入库前二次去重：景点/餐食不得重复
            activities = dedupeActivitiesForPersist(activities);
            // 餐次时间窗守卫（1.31.0，仅告警）：兜住不经过 plan-service postPipeline 的直落路径
            MealWindowGuard.warnIfViolations(activities, request.getTimeStart().toString(),
                    "trip=" + trip.getId());

            // 生成路线信息 (基于活动序列)
            List<Map<String, Object>> routes = buildRoutesFromActivities(activities);
            
            // 统计信息（含时长/景点数，供详情页底部汇总展示）
            Map<String, Object> stats = buildStatsFromActivities(
                activities, city, "ai-agent", calculateDays(request.getTimeStart(), request.getTimeEnd()));
            
            versionService.updateVersionResult(
                version.getId(),
                objectMapper.writeValueAsString(activities),
                objectMapper.writeValueAsString(routes),
                "[]",
                objectMapper.writeValueAsString(stats),
                "{\"planner\":\"ai-agent\"}",
                "completed"
            );
            
            trip.setStatus("completed");
            tripRepository.updateById(trip);
            log.info("创建行程并完成 AI Agent 规划: tripId={}, activities={}", trip.getId(), activities.size());
        } catch (Exception e) {
            // ISSUE-023（1.38.23）：原先这里把异常栈写成当前工作目录下的
            // agent-fallback-debug.txt —— 只读文件系统必然失败（异常被 catch 吞掉），
            // 容器多副本还会互相看不到、并发写同一个文件还会互相截断。
            // 排查信息一律走结构化日志（含完整栈），不再落本地文件。
            log.error("AI Agent 规划失败，回退到内联规划: tripId={}, type={}, message={}",
                    trip.getId(), e.getClass().getName(), e.getMessage(), e);

            // 兜底策略升级（1.47.0）：内联静态兜底前，先做素材增强的二次 LLM 规划（只调一次）——
            // plan-service 侧按目的地取素材（静态城市表命中 → 静态景点；未命中 → 高德在线 POI）
            // 生成行程并走完整后处理；仍失败才落 InlinePlanningService 确定性兜底
            try {
                if (tryEnhancedFallbackPlanning(trip, request, version)) {
                    return toResponse(trip);
                }
            } catch (Exception enhEx) {
                log.warn("素材增强二次规划失败, 回落内联静态兜底: tripId={}, {}",
                        trip.getId(), enhEx.getMessage());
            }

            // 回退到内联规划（同样把用户必去景点作为硬约束传入，避免兜底路径把勾选丢掉）
            try {
                Map<String, Object> result = inlinePlanner.planTrip(trip, request.getPlaces());
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> activities = (List<Map<String, Object>>) result.get("activities");
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> routes = (List<Map<String, Object>>) result.get("routes");
                @SuppressWarnings("unchecked")
                Map<String, Object> stats = (Map<String, Object>) result.get("stats");

                // ISSUE-020(1.38.20)：回退也是空结果 → 明确失败，不能标记 completed
                if (activities == null || activities.isEmpty()) {
                    throw new IllegalStateException("内联回退规划未产出任何活动");
                }

                versionService.updateVersionResult(
                    version.getId(),
                    objectMapper.writeValueAsString(activities),
                    objectMapper.writeValueAsString(routes),
                    "[]",
                    objectMapper.writeValueAsString(stats),
                    "{\"planner\":\"inline-fallback\"}",
                    "completed"
                );

                trip.setStatus("completed");
                tripRepository.updateById(trip);
                log.info("回退内联规划完成: tripId={}, activities={}", trip.getId(), activities.size());
            } catch (Exception fallbackEx) {
                log.error("回退规划也失败: tripId={}, type={}, message={}",
                        trip.getId(), fallbackEx.getClass().getName(), fallbackEx.getMessage(), fallbackEx);
                markFailed(trip, fallbackEx);
            }
        }

        return toResponse(trip);
    }

    /**
     * plan-service 行程活动 → trip-service 落库字段映射
     * （主路径与素材增强兜底共用，见 {@link #tryEnhancedFallbackPlanning}）。
     */
    private List<Map<String, Object>> mapPlanServiceActivities(List<Map<String, Object>> rawActivities) {
        List<Map<String, Object>> activities = new ArrayList<>();
        if (rawActivities == null) {
            return activities;
        }
        int seq = 1;
        for (Map<String, Object> raw : rawActivities) {
            Map<String, Object> act = new java.util.LinkedHashMap<>();
            act.put("id", "act" + seq);
            act.put("seq", seq);
            act.put("day", raw.getOrDefault("day", ((seq - 1) / 7) + 1));
            act.put("poi_name", raw.getOrDefault("name", raw.get("poi_name")));
            act.put("activity_type", mapActivityType(raw.getOrDefault("type", raw.get("activity_type"))));
            act.put("scheduled_start", raw.getOrDefault("startTime", raw.get("scheduled_start")));
            act.put("scheduled_end", raw.getOrDefault("endTime", raw.get("scheduled_end")));
            act.put("duration_min", raw.getOrDefault("durationMin", raw.getOrDefault("duration_min", 60)));
            act.put("priority", raw.getOrDefault("priority", "recommended"));
            act.put("status", "scheduled");
            act.put("transport_mode", raw.getOrDefault("transportToNext", raw.getOrDefault("transport_mode", "transit")));
            act.put("travel_duration_min", raw.getOrDefault("travelTimeMin", raw.getOrDefault("travel_duration_min", 0)));
            // 持久化真实路网距离（km），前端 travel_distance_km / routes.distance_km 共用
            Object distKm = raw.containsKey("travelDistanceKm")
                    ? raw.get("travelDistanceKm")
                    : raw.get("travel_distance_km");
            if (distKm != null) {
                act.put("travel_distance_km", distKm);
            }
            if (raw.containsKey("notes")) act.put("slogan", raw.get("notes"));
            // 地图坐标透传（有则存，前端可直接画点/线）
            copyCoordIfPresent(raw, act, "lat");
            copyCoordIfPresent(raw, act, "lng");
            if (raw.containsKey("poi_address")) act.put("poi_address", raw.get("poi_address"));
            // 餐厅评分/人均（v1.15.0 餐厅推荐增强，前端评分与人均展示）
            if (raw.containsKey("rating")) act.put("rating", raw.get("rating"));
            if (raw.containsKey("cost")) act.put("cost", raw.get("cost"));
            activities.add(act);
            seq++;
        }
        return activities;
    }

    /**
     * 素材增强的二次 LLM 规划（兜底策略升级 1.47.0）。
     *
     * <p>主链路 {@code /plan-itinerary} 失败（LLM 不可用/超时/解析失败）后、内联静态兜底
     * 之前的中间层：回 plan-service 的 {@code /plan-itinerary/enhanced-fallback} ——
     * 那边按目的地取素材（静态城市表命中 → 静态景点；未命中 → 高德在线 POI）再调
     * 一次 LLM，并走完整后处理管道。成功结果按主路径同一套字段映射与校验落库，
     * planner 标记 {@code enhanced-fallback} 如实暴露来源。
     *
     * <p>只尝试一次：主路径已含调用层/解析层重试，此处再失败说明 LLM 大概率整体不可用，
     * 继续重调只是白等 —— 抛出异常由调用方回落 {@link InlinePlanningService} 内联静态兜底。
     *
     * <p>city 不透传：走到兜底说明解析环节可能已失败，plan-service 从 rawInput 现场识别。
     *
     * @return true=已落库（enhanced-fallback）；异常/失败由调用方捕获后回落内联兜底
     */
    private boolean tryEnhancedFallbackPlanning(Trip trip, CreateTripRequest request, TripVersion version)
            throws JsonProcessingException {
        String authHeader = "Bearer internal-trip-service";
        Map<String, Object> payload = new HashMap<>();
        payload.put("rawInput", request.getRawInput());
        payload.put("timeStart", request.getTimeStart().toString());
        payload.put("timeEnd", request.getTimeEnd().toString());
        payload.put("pace", trip.getPace());
        // 用户澄清勾选的景点透传（priority 原样携带），plan-service 侧作为硬约束并入素材
        if (request.getPlaces() != null && !request.getPlaces().isEmpty()) {
            List<Map<String, Object>> reqPlaces = new ArrayList<>();
            for (CreateTripRequest.PlaceInput p : request.getPlaces()) {
                Map<String, Object> m = new HashMap<>();
                m.put("name", p.getName());
                if (p.getPriority() != null) m.put("priority", p.getPriority());
                if (p.getType() != null) m.put("type", p.getType());
                if (p.getPreferredDurationMin() != null) m.put("preferredDurationMin", p.getPreferredDurationMin());
                if (p.getLat() != null) m.put("lat", p.getLat());
                if (p.getLng() != null) m.put("lng", p.getLng());
                reqPlaces.add(m);
            }
            payload.put("places", reqPlaces);
        }
        log.info("素材增强二次规划尝试: tripId={}", trip.getId());
        ApiResponse<Map<String, Object>> resp =
                planServiceClient.enhancedFallbackItinerary(authHeader, payload);
        requireUsableItinerary(resp, "enhancedFallback");

        Map<String, Object> data = resp.getData();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rawActivities = (List<Map<String, Object>>) data.get("activities");

        List<Map<String, Object>> activities = mapPlanServiceActivities(rawActivities);
        if (activities.isEmpty()) {
            throw new IllegalStateException("素材增强二次规划未产出任何活动");
        }
        // city 取增强结果带回的规划城市（可能为空，verifyCityOwnership 内部可处理）
        String enhancedCity = (String) data.get("city");
        activities = verifyCityOwnership(activities, enhancedCity, trip.getId());
        activities = dedupeActivitiesForPersist(activities);
        MealWindowGuard.warnIfViolations(activities, request.getTimeStart().toString(),
                "trip=" + trip.getId() + "(enhanced-fallback)");

        List<Map<String, Object>> routes = buildRoutesFromActivities(activities);
        Map<String, Object> stats = buildStatsFromActivities(
                activities, enhancedCity, "ai-agent-enhanced",
                calculateDays(request.getTimeStart(), request.getTimeEnd()));

        versionService.updateVersionResult(
                version.getId(),
                objectMapper.writeValueAsString(activities),
                objectMapper.writeValueAsString(routes),
                "[]",
                objectMapper.writeValueAsString(stats),
                "{\"planner\":\"enhanced-fallback\"}",
                "completed"
        );
        trip.setStatus("completed");
        tripRepository.updateById(trip);
        log.info("素材增强二次规划落库完成: tripId={}, activities={}, city={}",
                trip.getId(), activities.size(), enhancedCity);
        return true;
    }

    /**
     * 把行程置为 failed 的"最后一次尝试"（ISSUE-023, 1.38.23）。
     *
     * <p>原先整个创建流程被一个类级事务包住：一旦兜底写状态这一步失败，异常会一路冒泡到
     * 事务边界触发 rollback，连最开始插入的 trip 行都被抹掉 —— 用户点了"创建行程"，
     * 结果库里什么都没有，连失败记录都查不到，也无法重试。
     * 现在事务已经收窄，每次写操作各自提交，这里的更新即便失败也只是记一条 ERROR 日志，
     * 不会再把已经提交的部分回滚成"什么都没发生"。
     */
    private void markFailed(Trip trip, Throwable cause) {
        try {
            trip.setStatus("failed");
            tripRepository.updateById(trip);
        } catch (Exception updateEx) {
            log.error("标记行程失败状态出错，需人工巡检: tripId={}, cause={}, updateError={}",
                    trip.getId(), cause.getMessage(), updateEx.getMessage(), updateEx);
        }
    }

    /**
     * 校验 plan-service 的行程规划结果真的可用（ISSUE-020, 1.38.20）。
     *
     * <p>此前只看外层 {@code ApiResponse.success}：而 plan-service 无论内层成败都用
     * {@code ApiResponse.success(result)} 包装，外层恒为 true，
     * 「LLM 失败 + 本地回退失败 → activities=[]」的结果会被当成成功继续往下走，
     * 最终 updateVersionResult(..., "completed") 并把行程置为 completed，
     * 用户看到"规划完成"却是一条空行程。
     *
     * @throws IllegalStateException 外层失败、内层 success=false、activities 缺失或为空
     */
    private void requireUsableItinerary(ApiResponse<Map<String, Object>> response, String scene) {
        if (response == null) {
            throw new IllegalStateException("行程生成失败(" + scene + "): plan-service 无响应");
        }
        if (!response.isSuccess()) {
            throw new IllegalStateException("行程生成失败(" + scene + "): " + response.getError());
        }
        Map<String, Object> data = response.getData();
        if (data == null) {
            throw new IllegalStateException("行程生成失败(" + scene + "): 响应体无 data");
        }
        if (!Boolean.TRUE.equals(data.get("success"))) {
            throw new IllegalStateException("行程生成失败(" + scene + "): plan-service 标记 success=false");
        }
        Object raw = data.get("activities");
        if (!(raw instanceof List<?> activities) || activities.isEmpty()) {
            throw new IllegalStateException("行程生成失败(" + scene + "): plan-service 返回空行程");
        }
    }

    /**
     * 把用户在澄清阶段明确勾选的景点并入规划请求的 places，并标记为「必去（must）」。
     *
     * <p>这是修复「要求景点丢失」的核心：用户勾选是硬约束，必须排进行程，而不是任由
     * LLM 把自由文本里的「想去：…」当软提示漏抽。已存在的同名景点（归一化比较）会被
     * 升级为 must，避免重复；用户点名但 LLM 未识别的，追加为 must。
     */
    private List<Map<String, Object>> mergeMustPlaces(
            List<Map<String, Object>> llmPlaces, List<CreateTripRequest.PlaceInput> userPlaces) {
        List<Map<String, Object>> out = new ArrayList<>(
                llmPlaces == null ? List.of() : llmPlaces);
        if (userPlaces == null || userPlaces.isEmpty()) {
            return out;
        }
        Set<String> existing = new HashSet<>();
        for (Map<String, Object> p : out) {
            existing.add(normalizePlaceName(String.valueOf(p.getOrDefault("name", ""))));
        }
        for (CreateTripRequest.PlaceInput up : userPlaces) {
            if (up == null || up.getName() == null || up.getName().isBlank()) continue;
            String key = normalizePlaceName(up.getName());
            Map<String, Object> must = new LinkedHashMap<>();
            must.put("name", up.getName());
            must.put("priority", "must");
            must.put("type", up.getType() != null && !up.getType().isBlank() ? up.getType() : "scenic");
            if (up.getPreferredDurationMin() != null) {
                must.put("preferredDurationMin", up.getPreferredDurationMin());
            }
            if (up.getLat() != null) must.put("lat", up.getLat());
            if (up.getLng() != null) must.put("lng", up.getLng());
            if (existing.contains(key)) {
                // 同名已存在 → 升级为 must（保留 LLM 给出的其他字段）
                for (Map<String, Object> p : out) {
                    if (normalizePlaceName(String.valueOf(p.getOrDefault("name", ""))).equals(key)) {
                        p.put("priority", "must");
                        if (up.getLat() != null && p.get("lat") == null) p.put("lat", up.getLat());
                        if (up.getLng() != null && p.get("lng") == null) p.put("lng", up.getLng());
                        break;
                    }
                }
                log.info("用户必去（升级同名）: {}", up.getName());
            } else {
                out.add(must);
                existing.add(key);
                log.info("用户必去（追加）: {}", up.getName());
            }
        }
        return out;
    }

    /**
     * 景点名归一化，用于同名判定。
     *
     * <p>刻意复用 common-module 的 {@link NameNormalizer}，不在这里再抄一份后缀表：
     * 「是不是同一个地方」的口径已在本项目里散落三处（澄清候选去重、行程清洗、此处必去合并），
     * 各抄一份必然漂移 —— 出现「故宫博物院」在弹窗里没去重、进了行程却因字面不同又排一次。
     */
    private String normalizePlaceName(String name) {
        return NameNormalizer.normalizeName(name);
    }

    /**
     * 分页查询用户行程
     */
    public TripListResponse listTrips(String userId, int page, int size, String keyword, String status) {
        // ISSUE-021(1.38.21)：keyword 与 status 一律下沉 SQL。
        // 原先先 LIMIT 再在内存里按 status 过滤，且把 total 改写成"本页过滤后条数"：
        // 总数与页码都错，落在后面页的目标状态行程永远取不到。
        // ISSUE-022(1.38.22)：size 钳到 [1,100]，offset 用 long 算并校验上界，
        // 避免免登录的 /api/trips/public 被 size=100000 拖垮、以及 int 溢出拼出 LIMIT 负数
        PageGuard.PageSpec pg = PageGuard.of(page, size, "listTrips");
        int safePage = pg.page();
        int safeSize = pg.size();
        int offset = pg.offset();
        String statusFilter = normalizeStatusFilter(status);
        String kw = keyword != null && !keyword.isBlank() ? keyword.trim() : null;

        List<Trip> trips = tripRepository.searchTrips(userId, kw, statusFilter, offset, safeSize);
        long total = tripRepository.countTrips(userId, kw, statusFilter);

        // ISSUE-043(1.38.43)：版本信息一次性批量加载后内存映射。
        // 原先 toResponse → enrichListMeta 对每条行程各查一次 trip_versions 并解析大 JSON，
        // size=20 就是 1 + 20 次查询；而 /api/trips/public 免登录可达，可被直接放大。
        Map<String, TripVersion> currentVersions = loadCurrentVersions(trips);
        List<TripResponse> items = trips.stream()
                .map(trip -> trip.getCurrentVersionId() == null
                        ? toResponse(trip, null)
                        : toResponse(trip, currentVersions.get(trip.getCurrentVersionId())))
                .toList();
        enrichAuthorNames(items);

        return TripListResponse.builder()
                .items(items)
                .total(total)
                .page(safePage)
                .size(safeSize)
                .totalPages((int) Math.ceil((double) total / safeSize))
                .build();
    }

    /**
     * 归一化列表查询的 status 过滤值（ISSUE-021, 1.38.21）。
     *
     * <p>{@code null} / 空白 / {@code all}（大小写不敏感）都表示"不过滤"，统一转成 null，
     * 由 SQL 层按 {@code <if>} 条件跳过该谓词；其余值去空白后原样作为等值条件。
     */
    private String normalizeStatusFilter(String status) {
        if (status == null || status.isBlank() || "all".equalsIgnoreCase(status.trim())) {
            return null;
        }
        return status.trim();
    }

    /**
     * 获取行程详情 (含最新版本)
     */
    @Transactional
    public TripResponse getTrip(String userId, String tripId) {
        Trip trip = tripRepository.selectById(tripId);
        if (trip == null || "deleted".equals(trip.getStatus())) {
            throw BizException.notFound("行程", tripId);
        }

        // 权限检查：本人，或真正公开（无访问密码）的行程。
        // 兼容旧数据：早期密码分享被写成 isPublic=true，不能因此绕过密码。
        boolean owner = trip.getUserId().equals(userId);
        boolean publicReadable = Boolean.TRUE.equals(trip.getIsPublic())
                && !tripShareService.isPasswordProtected(trip);
        if (!owner && !publicReadable) {
            throw BizException.forbidden("无权访问该行程");
        }

        // 增加查看次数
        if (!trip.getUserId().equals(userId)) {
            trip.setViewCount(trip.getViewCount() + 1);
            tripRepository.updateById(trip);
        }

        // ISSUE-059：非属主读取（公开行程）不回显分享凭据与属主偏好。
        TripResponse response = toResponseWithLatestVersion(trip);
        return owner ? response : sanitizePublicDetailResponse(response);
    }

    /**
     * 更新行程基本信息
     */
    @Transactional
    public TripResponse updateTrip(String userId, String tripId, UpdateTripRequest request) {
        Trip trip = tripRepository.selectById(tripId);
        if (trip == null || "deleted".equals(trip.getStatus())) {
            throw BizException.notFound("行程", tripId);
        }

        // 权限检查
        if (!trip.getUserId().equals(userId)) {
            throw BizException.forbidden("无权修改该行程");
        }

        if (request.getTitle() != null) {
            trip.setTitle(request.getTitle());
        }
        if (request.getTimeStart() != null) {
            trip.setTimeStart(request.getTimeStart());
        }
        if (request.getTimeEnd() != null) {
            trip.setTimeEnd(request.getTimeEnd());
        }
        if (request.getTransportMode() != null) {
            trip.setTransportMode(request.getTransportMode());
        }
        if (request.getPace() != null) {
            trip.setPace(normalizePace(request.getPace()));
        }
        if (request.getStatus() != null) {
            trip.setStatus(request.getStatus());
        }
        if (request.getPreferences() != null) {
            trip.setPreferences(jsonUtils.toJson(request.getPreferences()));
        }
        if (request.getIsPublic() != null) {
            trip.setIsPublic(request.getIsPublic());
        }

        tripRepository.updateById(trip);

        return toResponse(trip);
    }

    /**
     * 删除行程（软删除，列表不再展示）
     */
    @Transactional
    public void deleteTrip(String userId, String tripId) {
        Trip trip = tripRepository.selectById(tripId);
        if (trip == null) {
            throw BizException.notFound("行程", tripId);
        }

        if (!trip.getUserId().equals(userId)) {
            throw BizException.forbidden("无权删除该行程");
        }

        trip.setStatus("deleted");
        trip.setIsPublic(false);
        tripRepository.updateById(trip);

        log.info("删除行程: tripId={}", tripId);
    }

    /**
     * 保存Agent规划结果（活动列表）
     */
    @SuppressWarnings("unchecked")
    @Transactional
    public void saveActivities(String userId, String tripId, Map<String, Object> body) {
        Trip trip = tripRepository.selectById(tripId);
        if (trip == null) {
            throw BizException.notFound("行程", tripId);
        }

        if (!trip.getUserId().equals(userId)) {
            throw BizException.forbidden("无权修改该行程");
        }

        List<Map<String, Object>> activityList = (List<Map<String, Object>>) body.get("activities");
        if (activityList == null || activityList.isEmpty()) {
            throw BizException.internalError("活动列表不能为空");
        }

        try {
            // 查找最新版本，或创建新版本
            TripVersion latest = versionRepository.findLatestByTripId(tripId);
            int nextNum = (latest != null ? latest.getVersionNum() : 0) + 1;

            TripVersion version = new TripVersion();
            version.setId(UUID.randomUUID().toString().replace("-", ""));
            version.setTripId(tripId);
            version.setVersionNum(nextNum);
            version.setParentVersionId(latest != null ? latest.getId() : null);
            version.setActivities(objectMapper.writeValueAsString(activityList));
            version.setStatus("completed");
            versionRepository.insert(version);

            // 填充 activities 表（扁平化存储，便于查询）
            for (Map<String, Object> am : activityList) {
                Activity act = new Activity();
                act.setId(UUID.randomUUID().toString().replace("-", ""));
                act.setVersionId(version.getId());
                act.setSeq(am.get("seq") != null ? ((Number) am.get("seq")).intValue() : 0);
                act.setPoiName(am.get("poiName") != null ? (String) am.get("poiName") : "Unknown");
                act.setActivityType(am.get("activityType") != null ? (String) am.get("activityType") : "visit");
                act.setPriority(am.get("priority") != null ? (String) am.get("priority") : "recommended");
                act.setDurationMin(am.get("durationMin") != null ? ((Number) am.get("durationMin")).intValue() : 60);
                act.setTransportMode(am.get("transportMode") != null ? (String) am.get("transportMode") : "transit");
                act.setTravelDurationMin(am.get("travelDurationMin") != null ? ((Number) am.get("travelDurationMin")).intValue() : null);
                if (am.get("scheduledStart") != null) {
                    try { act.setScheduledStart(LocalDateTime.parse((String) am.get("scheduledStart"))); } catch (Exception ignored) {}
                }
                if (am.get("scheduledEnd") != null) {
                    try { act.setScheduledEnd(LocalDateTime.parse((String) am.get("scheduledEnd"))); } catch (Exception ignored) {}
                }
                act.setNotes(am.get("notes") != null ? (String) am.get("notes") : null);
                activityRepository.insert(act);
            }

            // 更新行程状态和当前版本
            trip.setCurrentVersionId(version.getId());
            trip.setStatus("completed");
            tripRepository.updateById(trip);

            log.info("保存Agent规划结果: tripId={}, versionNum={}, activities={}", tripId, nextNum, activityList.size());
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.error("保存规划结果失败: tripId={}", tripId, e);
            throw BizException.internalError("保存规划结果失败: " + e.getMessage());
        }
    }

    /**
     * 触发/重新规划 (内联同步)
     *
     * @param variant true=换版规划：主题不变（城市/日期/节奏/用户指定地点），排除基准版本已用 POI，生成内容不同的新路线
     */
    public void triggerPlanning(String userId, String tripId, String baseVersionId) {
        triggerPlanning(userId, tripId, baseVersionId, false);
    }

    public void triggerPlanning(String userId, String tripId, String baseVersionId, boolean variant) {
        Trip trip = tripRepository.selectById(tripId);
        if (trip == null) {
            throw BizException.notFound("行程", tripId);
        }

        if (!trip.getUserId().equals(userId)) {
            throw BizException.forbidden("无权操作该行程");
        }

        trip.setStatus("planning");
        tripRepository.updateById(trip);

        // 创建新版本
        String versionId = baseVersionId != null ? baseVersionId : trip.getCurrentVersionId();
        // 换版规划：先收集基准版本已用 POI 与每日行程摘要（创建新版本前，一次遍历）
        VariantBase variantBase = variant ? collectVariantBase(versionId) : VariantBase.empty();
        TripVersion newVersion = new TripVersion();
        newVersion.setId(UUID.randomUUID().toString().replace("-", ""));
        newVersion.setTripId(tripId);
        TripVersion latestVersion = versionRepository.findLatestByTripId(tripId);
        newVersion.setVersionNum(latestVersion != null ? latestVersion.getVersionNum() + 1 : 1);
        newVersion.setParentVersionId(versionId);
        newVersion.setActivities("[]");
        newVersion.setRoutes("[]");
        newVersion.setConflicts("[]");
        newVersion.setStats("{}");
        newVersion.setStatus("draft");
        versionRepository.insert(newVersion);

        trip.setCurrentVersionId(newVersion.getId());
        tripRepository.updateById(trip);

        // 优先 AI Agent 规划，失败回退内联
        try {
            log.info("开始 AI Agent 重新规划: tripId={}", tripId);
            String authHeader = "Bearer internal-trip-service";

            Map<String, String> parseRequest = new HashMap<>();
            parseRequest.put("rawInput", trip.getRawInput() != null ? trip.getRawInput() : trip.getTitle());
            parseRequest.put("timeStart", trip.getTimeStart().toString());
            parseRequest.put("timeEnd", trip.getTimeEnd().toString());
            parseRequest.put("transportMode", trip.getTransportMode() != null ? trip.getTransportMode() : "transit");
            parseRequest.put("pace", normalizePace(trip.getPace()));
            String priorCity = extractParsedCity(trip.getParsedInput());
            if (priorCity != null && !priorCity.isBlank()) {
                parseRequest.put("city", priorCity);
            }

            ApiResponse<Map<String, Object>> parseResult = planServiceClient.parseInput(authHeader, parseRequest);
            if (parseResult == null || !parseResult.isSuccess()) {
                throw new RuntimeException("解析失败");
            }

            Map<String, Object> parseData = parseResult.getData();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> places = (List<Map<String, Object>>) parseData.get("places");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> meals = (List<Map<String, Object>>) parseData.get("meals");
            String city = (String) parseData.get("city");

            // 重新解析结果覆盖落库，保持 city/summary/quote 与最新一致
            trip.setParsedInput(jsonUtils.toJson(parseData));
            tripRepository.updateById(trip);

            Map<String, Object> itineraryRequest = new HashMap<>();
            itineraryRequest.put("rawInput", trip.getRawInput() != null ? trip.getRawInput() : trip.getTitle());
            itineraryRequest.put("places", places != null ? places : List.of());
            itineraryRequest.put("meals", meals != null ? meals : List.of());
            itineraryRequest.put("timeStart", trip.getTimeStart().toString());
            itineraryRequest.put("timeEnd", trip.getTimeEnd().toString());
            itineraryRequest.put("distanceMatrix", "无");
            itineraryRequest.put("pace", normalizePace(trip.getPace()));
            if (city != null && !city.isBlank()) {
                itineraryRequest.put("city", city);
            }
            // 换版规划：排除基准版本已用 POI + 基准每日行程摘要，让 LLM 换内容不换主题
            if (!variantBase.pois().isEmpty()) {
                itineraryRequest.put("variant", "true");
                itineraryRequest.put("excludePois", variantBase.pois());
                if (variantBase.summary() != null && !variantBase.summary().isBlank()) {
                    itineraryRequest.put("basePlanSummary", variantBase.summary());
                }
                log.info("换版规划启动: tripId={}, 排除POI={}个, 摘要={}字",
                        tripId, variantBase.pois().size(),
                        variantBase.summary() == null ? 0 : variantBase.summary().length());
            }
            // 负向偏好（1.37.0）：重规划同样透传解析层归一的类别/点名排除项
            if (parseData.get("avoid") instanceof List<?> avoidTokens && !avoidTokens.isEmpty()) {
                List<String> tokens = new ArrayList<>();
                for (Object token : avoidTokens) {
                    if (token != null && !String.valueOf(token).isBlank()) {
                        tokens.add(String.valueOf(token).trim());
                    }
                }
                if (!tokens.isEmpty()) {
                    itineraryRequest.put("avoid", tokens);
                }
            }

            ApiResponse<Map<String, Object>> itineraryResult = planServiceClient.planItinerary(authHeader, itineraryRequest);
            // ISSUE-020(1.38.20)：同上，重规划路径的空行程同样不得算完成
            requireUsableItinerary(itineraryResult, "replan");

            Map<String, Object> itineraryData = itineraryResult.getData();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rawActivities = (List<Map<String, Object>>) itineraryData.get("activities");

            List<Map<String, Object>> activities = new ArrayList<>();
            int seq = 1;
            for (Map<String, Object> raw : rawActivities) {
                Map<String, Object> act = new java.util.LinkedHashMap<>();
                act.put("id", "act" + seq);
                act.put("seq", seq);
                act.put("day", raw.getOrDefault("day", ((seq - 1) / 7) + 1));
                act.put("poi_name", raw.getOrDefault("name", raw.get("poi_name")));
                act.put("activity_type", mapActivityType(raw.getOrDefault("type", raw.get("activity_type"))));
                act.put("scheduled_start", raw.getOrDefault("startTime", raw.get("scheduled_start")));
                act.put("scheduled_end", raw.getOrDefault("endTime", raw.get("scheduled_end")));
                act.put("duration_min", raw.getOrDefault("durationMin", raw.getOrDefault("duration_min", 60)));
                act.put("priority", raw.getOrDefault("priority", "recommended"));
                act.put("status", "scheduled");
                act.put("transport_mode", raw.getOrDefault("transportToNext", raw.getOrDefault("transport_mode", "transit")));
                act.put("travel_duration_min", raw.getOrDefault("travelTimeMin", raw.getOrDefault("travel_duration_min", 0)));
                Object distKm = raw.containsKey("travelDistanceKm")
                        ? raw.get("travelDistanceKm")
                        : raw.get("travel_distance_km");
                if (distKm != null) {
                    act.put("travel_distance_km", distKm);
                }
                if (raw.containsKey("notes")) act.put("slogan", raw.get("notes"));
                copyCoordIfPresent(raw, act, "lat");
                copyCoordIfPresent(raw, act, "lng");
                if (raw.containsKey("poi_address")) act.put("poi_address", raw.get("poi_address"));
                // 餐厅评分/人均（v1.15.0 餐厅推荐增强，前端评分与人均展示）
                if (raw.containsKey("rating")) act.put("rating", raw.get("rating"));
                if (raw.containsKey("cost")) act.put("cost", raw.get("cost"));
                activities.add(act);
                seq++;
            }

            // VERIFY_CITY: 校验推荐景点是否在目标城市范围内
            activities = verifyCityOwnership(activities, city, tripId);
            // 入库前二次去重：景点/餐食不得重复
            activities = dedupeActivitiesForPersist(activities);
            // 餐次时间窗守卫（1.31.0，仅告警）：兜住不经过 plan-service postPipeline 的重规划路径
            MealWindowGuard.warnIfViolations(activities,
                    trip.getTimeStart() != null ? trip.getTimeStart().toString() : null,
                    "trip=" + tripId);

            List<Map<String, Object>> routes = buildRoutesFromActivities(activities);
            Map<String, Object> stats = buildStatsFromActivities(
                activities, city != null ? city : "", "ai-agent",
                calculateDays(trip.getTimeStart(), trip.getTimeEnd()));

            versionService.updateVersionResult(
                newVersion.getId(),
                objectMapper.writeValueAsString(activities),
                objectMapper.writeValueAsString(routes),
                "[]",
                objectMapper.writeValueAsString(stats),
                "{\"planner\":\"ai-agent\"}",
                "completed"
            );

            trip.setStatus("completed");
            tripRepository.updateById(trip);
            log.info("AI Agent 重新规划完成: tripId={}, activities={}", tripId, activities.size());
        } catch (Exception aiEx) {
            log.error("AI Agent 重新规划失败，回退内联: tripId={}", tripId, aiEx);
            try {
                Map<String, Object> result = inlinePlanner.planTrip(trip, List.of());
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> activities = (List<Map<String, Object>>) result.get("activities");
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> routes = (List<Map<String, Object>>) result.get("routes");
                @SuppressWarnings("unchecked")
                Map<String, Object> stats = (Map<String, Object>) result.get("stats");

                // ISSUE-020(1.38.20)：回退也是空结果 → 明确失败，不能标记 completed
                if (activities == null || activities.isEmpty()) {
                    throw new IllegalStateException("内联回退重新规划未产出任何活动");
                }

                versionService.updateVersionResult(
                    newVersion.getId(),
                    objectMapper.writeValueAsString(activities),
                    objectMapper.writeValueAsString(routes),
                    "[]",
                    objectMapper.writeValueAsString(stats),
                    "{\"planner\":\"inline-fallback\"}",
                    "completed"
                );

                trip.setStatus("completed");
                tripRepository.updateById(trip);
                log.info("回退内联重新规划完成: tripId={}", tripId);
            } catch (Exception fallbackEx) {
                log.error("内联重新规划也失败: tripId={}, type={}, message={}",
                        tripId, fallbackEx.getClass().getName(), fallbackEx.getMessage(), fallbackEx);
                markFailed(trip, fallbackEx);
            }
        }
    }

    /** 换版基准信息：排除列表 + 每日行程摘要 */
    private record VariantBase(List<String> pois, String summary) {
        static VariantBase empty() {
            return new VariantBase(List.of(), null);
        }
    }

    /**
     * 收集基准版本已用 POI 与每日行程摘要（换版规划用，一次遍历）
     * 景点取 poi_name；餐饮「午餐·餐厅名」额外拆出餐厅名，避免换版后仍用同一餐厅；
     * 摘要按天聚合为「Day1: 西湖 → 午餐·楼外楼 → …」，供 LLM 显式避开相同组合
     */
    private VariantBase collectVariantBase(String baseVersionId) {
        if (baseVersionId == null || baseVersionId.isBlank()) {
            return VariantBase.empty();
        }
        TripVersion base = versionRepository.findById(baseVersionId);
        if (base == null || base.getActivities() == null || base.getActivities().isBlank()) {
            return VariantBase.empty();
        }
        try {
            List<Map<String, Object>> acts = objectMapper.readValue(
                    base.getActivities(), new TypeReference<List<Map<String, Object>>>() {});
            Set<String> names = new LinkedHashSet<>();
            Map<Integer, List<String>> byDay = new TreeMap<>();
            for (Map<String, Object> act : acts) {
                Object raw = act.getOrDefault("poi_name", act.getOrDefault("poiName", act.get("name")));
                if (raw == null) {
                    continue;
                }
                String poiName = String.valueOf(raw).trim();
                if (poiName.isEmpty() || "null".equals(poiName)) {
                    continue;
                }
                names.add(poiName);
                int sep = poiName.indexOf('·');
                if (sep > 0 && sep < poiName.length() - 1) {
                    names.add(poiName.substring(sep + 1).trim());
                }
                Object rawType = act.getOrDefault("activity_type", act.getOrDefault("activityType", act.get("type")));
                String type = rawType == null ? "" : String.valueOf(rawType);
                if (!"transit".equals(type)) {
                    int day = act.get("day") instanceof Number n ? n.intValue() : 1;
                    byDay.computeIfAbsent(day, k -> new ArrayList<>()).add(poiName);
                }
            }
            StringBuilder summary = new StringBuilder();
            for (Map.Entry<Integer, List<String>> entry : byDay.entrySet()) {
                if (summary.length() > 0) {
                    summary.append("；\n");
                }
                summary.append("Day").append(entry.getKey()).append(": ")
                        .append(String.join(" → ", entry.getValue()));
            }
            return new VariantBase(new ArrayList<>(names), summary.toString());
        } catch (Exception e) {
            log.warn("收集基准版本POI失败: versionId={}, err={}", baseVersionId, e.getMessage());
            return VariantBase.empty();
        }
    }

    /**
     * 获取公开行程列表（keyword 非空时按标题/描述/行程内地点名搜索）
     */
    public TripListResponse listPublicTrips(int page, int size, String keyword) {
        // ISSUE-022(1.38.22)：本接口是 permitAll（免登录可达），size 必须有上界，
        // 否则一次请求就能把整表拉进内存；offset 溢出还会拼出 LIMIT 负数的非法 SQL
        PageGuard.PageSpec pg = PageGuard.of(page, size, "listPublicTrips");
        int safePage = pg.page();
        int safeSize = pg.size();
        int offset = pg.offset();
        String kw = keyword == null ? "" : keyword.trim();
        List<Trip> trips;
        long total;
        if (kw.isEmpty()) {
            trips = tripRepository.findPublicTrips(offset, safeSize);
            total = tripRepository.countPublicTrips();
        } else {
            trips = tripRepository.searchPublicTrips(kw, offset, safeSize);
            total = tripRepository.countPublicTripsByKeyword(kw);
        }
        // ISSUE-043(1.38.43)：同上，公开列表同样走批量加载，不再 N+1
        // ISSUE-059：公开列表是免登录可达面，原始输入/解析结果/偏好/分享 token 一律不出。
        Map<String, TripVersion> currentVersions = loadCurrentVersions(trips);
        List<TripResponse> items = trips.stream()
                .map(trip -> trip.getCurrentVersionId() == null
                        ? toPublicListResponse(trip, null)
                        : toPublicListResponse(trip, currentVersions.get(trip.getCurrentVersionId())))
                .toList();
        enrichAuthorNames(items);

        return TripListResponse.builder()
                .items(items)
                .total(total)
                .page(safePage)
                .size(safeSize)
                .totalPages((int) Math.ceil((double) total / safeSize))
                .build();
    }

    /**
     * 批量补充作者显示名（公开行程卡片展示用户名）
     * 跨服务尽力而为：auth-service 不可用时降级为不返回名字（卡片回退展示 userId），绝不影响列表主流程
     */
    private void enrichAuthorNames(List<TripResponse> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        Set<String> userIds = items.stream()
                .map(TripResponse::getUserId)
                .filter(id -> id != null && !id.isBlank())
                .collect(Collectors.toSet());
        if (userIds.isEmpty()) {
            return;
        }
        try {
            ApiResponse<Map<String, String>> resp = authUserClient.getUserNames(new ArrayList<>(userIds));
            Map<String, String> names = (resp != null && resp.getData() != null) ? resp.getData() : Map.of();
            for (TripResponse item : items) {
                item.setAuthorName(names.get(item.getUserId()));
            }
        } catch (Exception e) {
            log.warn("获取作者显示名失败，降级为无作者名: {}", e.getMessage());
        }
    }

    /**
     * 通过分享 Token 访问
     *
     * <p>ISSUE-019：此前这里只校验 {@code trip 存在 && isPublic}，expireDays 生成的过期时间、
     * 写入的分享密码、以及软删除状态<b>一个都不校验</b> —— 链接一经生成永久可访问，
     * 密码保护形同虚设。现在统一走 {@link TripShareService#validateShareAccess}
     * （过期 → 404，密码缺失/错误 → 401），校验通过后才累加浏览量。</p>
     *
     * @param password 分享密码，未设密的链接传 null
     */
    @Transactional
    public TripResponse getByShareToken(String token, String password) {
        return buildShareResponse(tripShareService.validateShareAccess(token, password));
    }

    /**
     * 带客户端 IP 的分享访问入口（ISSUE-059）：用于分享密码的尝试次数限制。
     *
     * @param clientIp 访问者 IP（由网关解析后透传），用于按 IP 维度限流
     */
    @Transactional
    public TripResponse getByShareToken(String token, String password, String clientIp) {
        return buildShareResponse(tripShareService.validateShareAccess(token, password, clientIp));
    }

    /**
     * 分享页响应组装：校验通过 → 累加浏览量 → 组装响应。
     *
     * <p>ISSUE-059：分享是属主<b>主动</b>把这一趟行程交给某个链接持有者，
     * 因此行程内容（描述、解析结果、偏好）照常返回，只把分享凭据 {@code shareToken}
     * 本身摘掉 —— 调用方已经在 URL 里拿着它，回显只会让它多落一份到浏览器与日志里。</p>
     */
    private TripResponse buildShareResponse(Trip trip) {
        Integer viewCount = trip.getViewCount();
        trip.setViewCount((viewCount == null ? 0 : viewCount) + 1);
        tripRepository.updateById(trip);

        return sanitizeSharedResponse(toResponseWithLatestVersion(trip));
    }


    /**
     * 活动频率归一：仅接受 compact(紧凑)/moderate(适中)/relaxed(宽松)，非法或空值回落到「适中」
     */
    private static String normalizePace(String pace) {
        if (pace == null || pace.isBlank()) {
            return "moderate";
        }
        String p = pace.trim().toLowerCase();
        return "compact".equals(p) || "relaxed".equals(p) ? p : "moderate";
    }

    private TripResponse toResponse(Trip trip) {
        return toResponse(trip, null);
    }

    /**
     * @param prefetchedVersion 调用方已经批量查好的「当前版本」；为 {@code null} 时
     *                          由 {@link #enrichListMeta} 按需单查（单条详情场景）。
     *                          列表场景**必须**先调 {@link #loadCurrentVersions} 再传进来 ——
     *                          否则又变回每条行程一次查询 + 一次大 JSON 解析（ISSUE-043）。
     */
    private TripResponse toResponse(Trip trip, TripVersion prefetchedVersion) {
        Map<String, Object> parsedInput = jsonUtils.fromJson(trip.getParsedInput(), Map.class);
        TripResponse response = TripResponse.builder()
                .id(trip.getId())
                .userId(trip.getUserId())
                .title(trip.getTitle())
                .rawInput(trip.getRawInput())
                .summary(extractSummary(parsedInput))
                .parsedInput(parsedInput)
                .timeStart(trip.getTimeStart())
                .timeEnd(trip.getTimeEnd())
                .transportMode(trip.getTransportMode())
                .pace(normalizePace(trip.getPace()))
                .preferences(shareConfigFreePreferences(trip.getPreferences()))
                .status(trip.getStatus())
                .currentVersionId(trip.getCurrentVersionId())
                .isPublic(trip.getIsPublic())
                .shareToken(trip.getShareToken())
                .viewCount(trip.getViewCount())
                .createdAt(trip.getCreatedAt())
                .updatedAt(trip.getUpdatedAt())
                .build();
        enrichListMeta(response, trip, prefetchedVersion);
        return response;
    }

    /**
     * 分享配置里包含密码哈希/导出开关，只属于属主与分享校验逻辑；
     * 行程详情、公开列表、分享页响应都不能把它带出去。
     */
    private Map<String, Object> shareConfigFreePreferences(String preferences) {
        Map<String, Object> prefs = jsonUtils.fromJson(preferences, Map.class);
        if (prefs == null) {
            return null;
        }
        Map<String, Object> safe = new LinkedHashMap<>(prefs);
        safe.remove("shareConfig");
        return safe;
    }

    /**
     * 取解析结果里的摘要（ISSUE-059）。
     *
     * <p>公开列表/分享页过去直接展示 {@code rawInput} —— 那是用户写给 AI 的原始需求，
     * 可能夹带「带老人」「对海鲜过敏」「同事叫张三」这类个人信息。摘要来自 AI 解析后的
     * 结构化结果，是同一件事的「对外表述」，公开面改用它，原文只留给属主。</p>
     */
    private String extractSummary(Map<String, Object> parsedInput) {
        if (parsedInput == null) {
            return null;
        }
        Object summary = parsedInput.get("summary");
        if (summary == null) {
            return null;
        }
        String text = String.valueOf(summary).trim();
        return text.isEmpty() ? null : text;
    }

    /**
     * 公开列表响应脱敏（ISSUE-059）。
     *
     * <p>{@code /api/trips/public} 是<b>匿名可达</b>的批量接口：一次请求就能列出几十上百条
     * 行程，属于「不登录就能规模化抓取」的入口。这里的口径因此是「只给已发布产物」：</p>
     * <ul>
     *   <li>{@code rawInput} —— 用户写给 AI 的原话，常夹带「带老人」「对海鲜过敏」这类个人信息；</li>
     *   <li>{@code parsedInput} —— 里面既有整段 {@code rawInput}，也有逐条 {@code quote} 原话片段；</li>
     *   <li>{@code preferences} —— 属主的个人偏好配置；</li>
     *   <li>{@code shareToken} —— <b>分享凭据本身</b>。链接被公开列出等于凭据被公开分发：
     *       属主之后把行程转私密（仅改 is_public、不撤销分享）时，此前被抓取到的
     *       token 仍然有效，属于典型的能力泄漏。</li>
     * </ul>
     *
     * <p>保留的是「已发布产物」：标题、时间、城市、地标、活动数、作者显示名，
     * 以及 AI 生成的意图摘要 {@code summary}（对外表述，非用户原话）——
     * 前端卡片用它显示描述。</p>
     */
    private TripResponse sanitizePublicListResponse(TripResponse response) {
        if (response == null) {
            return null;
        }
        response.setRawInput(null);
        response.setParsedInput(null);
        response.setPreferences(null);
        response.setShareToken(null);
        return response;
    }

    /**
     * 他人可读的公开行程详情脱敏（ISSUE-059）。
     *
     * <p>行程本身是属主<b>主动公开</b>的（{@code is_public=true}），详情页就是这趟行程的
     * 正式展示面（描述、解析结果、行程时间线都在这里），因此内容照常返回。
     * 但两个字段必须出：</p>
     * <ul>
     *   <li>{@code shareToken} —— 凭据。它能被公开列表批量抓走，之后属主再把行程转私密，
     *       被抓走的 token 依然能打开这趟行程；</li>
     *   <li>{@code preferences} —— 属主的个人偏好配置，与「这趟行程长什么样」无关。</li>
     * </ul>
     */
    private TripResponse sanitizePublicDetailResponse(TripResponse response) {
        if (response == null) {
            return null;
        }
        response.setShareToken(null);
        response.setPreferences(null);
        return response;
    }

    /**
     * 分享页响应脱敏（ISSUE-059）。
     *
     * <p>分享是属主<b>主动</b>把这一趟行程交给某个链接持有者，因此行程内容
     * （描述、解析结果、偏好）照常返回，只把 {@code shareConfig} 摘掉；
     * 但 {@code shareToken} 本身不再回显 —— 调用方已经在 URL 里拿着它，
     * 回显只会让它多落一份到浏览器/日志里。</p>
     */
    private TripResponse sanitizeSharedResponse(TripResponse response) {
        if (response == null) {
            return null;
        }
        response.setShareToken(null);
        return response;
    }

    /**
     * 公开列表专用响应：走与属主列表相同的组装逻辑（城市/活动数/地标/摘要），
     * 但把原始输入、偏好与分享 token 全部摘掉。
     */
    private TripResponse toPublicListResponse(Trip trip, TripVersion prefetchedVersion) {
        return sanitizePublicListResponse(toResponse(trip, prefetchedVersion));
    }

    /**
     * 批量加载一批行程的「当前版本」（ISSUE-043, 1.38.43）。
     *
     * <p>列表查询的 N+1 就出在这里：{@link #toResponse} → {@link #enrichListMeta}
     * 对每条行程各查一次 {@code trip_versions} 并整行取出（含 activities / routes /
     * conflicts / solver_meta 等大 JSON 列），size=20 就是 1 + 20 次查询与 20 次全量解析，
     * 而 {@code /api/trips/public} 是免登录接口，可被直接放大。</p>
     *
     * <p>这里一次 {@code where id in (...)} 拿回全部需要的版本，并且**只 select 列表真正
     * 用到的三列**（id / stats / activities），不再把 routes 等无关大列拖进内存。
     * 批量查询失败时返回空 Map 让调用方回退逐条查询 —— 列表功能不能因为一次批量失败就整体报错。</p>
     *
     * @return versionId → TripVersion；查不到或批量查询失败时为空 Map
     */
    private Map<String, TripVersion> loadCurrentVersions(List<Trip> trips) {
        List<String> ids = (trips == null ? List.<Trip>of() : trips).stream()
                .map(Trip::getCurrentVersionId)
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        try {
            // 用列名而不是 LambdaQueryWrapper + 方法引用：后者要靠 MyBatis-Plus 的
            // lambda 缓存（TableInfo）解析 SFunction，而该缓存只在 Spring 上下文里由
            // MybatisPlusAutoConfiguration 初始化 —— 一旦拿不到就抛
            // "can not find lambda cache for this entity"，被下面的 catch 兜住后
            // 静默退回逐条查询，这个 N+1 修复就变成了"看环境心情"的行为。
            List<TripVersion> versions = versionRepository.selectList(
                    new QueryWrapper<TripVersion>()
                            .in(VERSION_COL_ID, ids)
                            .select(VERSION_COL_ID, VERSION_COL_STATS, VERSION_COL_ACTIVITIES));
            Map<String, TripVersion> byId = new HashMap<>(Math.max(16, versions.size() * 2));
            for (TripVersion v : versions) {
                if (v != null && v.getId() != null) {
                    byId.put(v.getId(), v);
                }
            }
            return byId;
        } catch (Exception e) {
            log.warn("批量加载当前版本失败，回退逐条查询: ids={}, err={}", ids.size(), e.getMessage());
            return Map.of();
        }
    }

    /**
     * 填充列表页展示用的城市、活动数、地标景点
     *
     * @param prefetchedVersion 已批量查好的当前版本（列表场景）；为 null 时按需单查
     */
    @SuppressWarnings("unchecked")
    private void enrichListMeta(TripResponse response, Trip trip, TripVersion prefetchedVersion) {
        String city = null;
        int activityCount = 0;
        List<String> landmarks = new ArrayList<>();

        TripVersion version = prefetchedVersion;
        // 判空口径必须与 loadCurrentVersions 一致（null **或** 空白）：
        // 只判 null 的话，current_version_id 为空白串的行程会拿 "  " 去查一次库，
        // 既浪费一次查询，也让"无版本行程不查库"这条断言不成立
        if (version == null && trip.getCurrentVersionId() != null
                && !trip.getCurrentVersionId().isBlank()) {
            version = versionRepository.findById(trip.getCurrentVersionId());
        }

        if (version != null) {
            Map<String, Object> stats = null;
            try {
                stats = jsonUtils.fromJson(version.getStats(), Map.class);
            } catch (Exception ignored) {}

            if (stats != null && stats.get("city") != null) {
                city = String.valueOf(stats.get("city"));
            }
            // 活动数优先取 stats.totalActivities：列表卡片只要一个数字，
            // 没必要为此把整个 activities JSON 反序列化一遍
            Integer fromStats = stats == null ? null : toIntOrNull(stats.get("totalActivities"));
            if (fromStats != null) {
                activityCount = fromStats;
            }

            // 地标仍需解析 activities；但超大行程直接跳过 —— 为一张卡片拖垮整个列表不值得
            String rawActivities = version.getActivities();
            if (rawActivities != null && !rawActivities.isBlank()
                    && rawActivities.length() <= MAX_LIST_ACTIVITIES_CHARS) {
                try {
                    List<Map<String, Object>> activities = jsonUtils.fromJson(rawActivities, List.class);
                    if (activities != null) {
                        if (fromStats == null) {
                            activityCount = activities.size();
                        }
                        for (Map<String, Object> act : activities) {
                            String type = String.valueOf(act.getOrDefault(
                                    "activity_type", act.getOrDefault("type", "visit")));
                            if (!"visit".equals(type) && !"shopping".equals(type) && !"museum".equals(type)) {
                                continue;
                            }
                            String name = String.valueOf(act.getOrDefault(
                                    "poi_name", act.getOrDefault("poiName", act.getOrDefault("name", ""))));
                            if (!name.isBlank() && !landmarks.contains(name) && landmarks.size() < 6) {
                                landmarks.add(name);
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }
        }

        if (city == null || city.isBlank()) {
            city = extractCityFromText(trip.getRawInput() + " " + trip.getTitle());
        }

        response.setCity(city);
        response.setActivityCount(activityCount);
        response.setLandmarks(landmarks);
    }

    /**
     * 列表批量加载只取这三列（ISSUE-043）。
     *
     * <p>用常量而不是散落在方法里的字面量，是为了让测试能对账：列名与
     * {@link TripVersion} 的 {@code @TableField} 一旦漂移，对账用例会直接报红，
     * 而不是等到线上某次列表查询拿到一堆 null 才被发现。</p>
     */
    private static final String VERSION_COL_ID = "id";
    private static final String VERSION_COL_STATS = "stats";
    private static final String VERSION_COL_ACTIVITIES = "activities";

    /**
     * 列表场景允许解析的单个 activities JSON 字符上限（512KB）。
     * 超出则只给活动数（从 stats 取）、不再解析地标 —— 列表卡片不需要为一条超长行程
     * 付出整页变慢的代价。
     */
    private static final int MAX_LIST_ACTIVITIES_CHARS = 512 * 1024;

    /**
     * Number / 数字字符串 → Integer，无法解析返回 {@code null}。
     * 与 {@link #toIntQuiet} 的区别：后者把无法解析一律兜成 0，
     * 而这里必须区分「stats 里没有这个字段」与「字段值是 0」，否则会覆盖掉从
     * activities 实算出的活动数。
     */
    private static Integer toIntOrNull(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                return (int) Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static final List<String> KNOWN_CITIES = List.of(
            "北京", "上海", "广州", "深圳", "杭州", "成都", "西安", "南京",
            "重庆", "苏州", "武汉", "长沙", "厦门", "青岛", "昆明", "大理",
            "三亚", "桂林", "丽江", "天津", "郑州", "合肥", "福州", "济南"
    );

    private String extractCityFromText(String text) {
        if (text == null) return null;
        for (String city : KNOWN_CITIES) {
            if (text.contains(city)) return city;
        }
        return null;
    }

    /**
     * AI 解析前可确定的规划城市：表单显式 city 优先，其次从原始描述识别（1.36.0）
     */
    private String earlyCity(CreateTripRequest request) {
        if (request.getCity() != null && !request.getCity().isBlank()) {
            return request.getCity().trim();
        }
        String city = CityOwnershipUtils.extractCity(request.getRawInput());
        if (city == null) {
            city = extractCityFromText(request.getRawInput());
        }
        return city;
    }

    /**
     * 自动生成默认行程名：城市名 + 同一用户名下同名序号（宁夏、宁夏2、宁夏3）。
     * 仅当该用户名下已存在与城市名完全相同的标题时才追加序号，序号取「城市+数字」后缀最大值 +1；
     * 若无同名但存在带序号的残留标题，仍直接使用城市名（名称空位优先回填）。
     *
     * @param excludeTripId 需排除的行程 ID（自身已落库后重算时使用，避免把自己算作占用）
     * @return 默认行程名；城市无法识别时返回「未命名行程」
     */
    private String defaultTitle(String userId, String city, String excludeTripId) {
        if (city == null || city.isBlank()) {
            return "未命名行程";
        }
        String base = city.trim();
        boolean baseTaken = false;
        int maxSeq = 1;
        List<Trip> sameCity = tripRepository.findTitlesByUserCity(userId, base);
        if (sameCity != null) {
            for (Trip t : sameCity) {
                if (t == null || (excludeTripId != null && excludeTripId.equals(t.getId()))) {
                    continue;
                }
                String title = t.getTitle() == null ? "" : t.getTitle().trim();
                if (title.equals(base)) {
                    baseTaken = true;
                } else if (title.startsWith(base)) {
                    String suffix = title.substring(base.length());
                    if (isAllDigits(suffix)) {
                        try {
                            maxSeq = Math.max(maxSeq, Integer.parseInt(suffix));
                        } catch (NumberFormatException ignore) {
                            // 后缀数字超范围：视为不占用序号
                        }
                    }
                }
            }
        }
        return baseTaken ? base + (maxSeq + 1) : base;
    }

    private static boolean isAllDigits(String text) {
        if (text.isEmpty() || text.length() > 6) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private TripResponse toResponseWithLatestVersion(Trip trip) {
        // ISSUE-043(1.38.43)：先查一次版本，再把它交给 toResponse 复用。
        // 原先 toResponse → enrichListMeta 已经查过同一行，这里又查一遍，
        // 单次详情请求对同一张 trip_versions 发两次相同的查询。
        TripVersion version = null;
        if (trip.getCurrentVersionId() != null && !trip.getCurrentVersionId().isBlank()) {
            version = versionRepository.findById(trip.getCurrentVersionId());
        }
        TripResponse response = toResponse(trip, version);

        if (version != null) {
            response.setLatestVersion(versionService.toResponse(version));
        }
        return response;
    }

    /**
     * 根据活动列表构建路线信息
     */
    private List<Map<String, Object>> buildRoutesFromActivities(List<Map<String, Object>> activities) {
        List<Map<String, Object>> routes = new ArrayList<>();
        for (int i = 0; i < activities.size() - 1; i++) {
            Map<String, Object> from = activities.get(i);
            Map<String, Object> to = activities.get(i + 1);

            Map<String, Object> route = new java.util.LinkedHashMap<>();
            route.put("from", from.getOrDefault("poi_name", from.get("name")));
            route.put("to", to.getOrDefault("poi_name", to.get("name")));
            route.put("mode", from.getOrDefault("transport_mode", from.getOrDefault("transportToNext", "transit")));
            // 统一 distance_km：优先持久化的 travel_distance_km，兼容旧键 travelDistanceKm
            Object distKm = from.getOrDefault("travel_distance_km",
                    from.getOrDefault("travelDistanceKm", 0.0));
            route.put("distance_km", distKm);
            route.put("duration_min", from.getOrDefault("travel_duration_min", from.getOrDefault("travelTimeMin", 0)));
            // 端点坐标：有则带上，便于前端兜底连线 / 拉取真实路径
            if (from.get("lat") != null && from.get("lng") != null) {
                route.put("from_lat", from.get("lat"));
                route.put("from_lng", from.get("lng"));
            }
            if (to.get("lat") != null && to.get("lng") != null) {
                route.put("to_lat", to.get("lat"));
                route.put("to_lng", to.get("lng"));
            }
            routes.add(route);
        }
        return routes;
    }

    /** 坐标字段透传：raw 里有有限数值 lat/lng 才写入 */
    private void copyCoordIfPresent(Map<String, Object> raw, Map<String, Object> act, String key) {
        Object v = raw.get(key);
        if (v == null) return;
        try {
            double d = v instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(v));
            if (Double.isFinite(d)) {
                act.put(key, d);
            }
        } catch (Exception ignored) {
            // 非数值坐标丢弃
        }
    }

    /**
     * 从已落库的 parsedInput JSON 中读取 city 字段（用于重规划时保持表单/LLM 城市优先级）
     *
     * @param parsedInput trip.parsedInput 原始 JSON
     * @return city 值；缺失或解析失败返回 null
     */
    private String extractParsedCity(String parsedInput) {
        if (parsedInput == null || parsedInput.isBlank() || "{}".equals(parsedInput.trim())) {
            return null;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> data = objectMapper.readValue(parsedInput, Map.class);
            Object city = data.get("city");
            String value = city != null ? String.valueOf(city).trim() : "";
            return value.isEmpty() || "null".equals(value) ? null : value.replace("市", "");
        } catch (Exception e) {
            log.debug("解析 parsedInput.city 失败: {}", e.getMessage());
            return null;
        }
    }

    /**
     * VERIFY_CITY: 过滤明确属于其他城市的 visit 景点，并重排 seq。
     *
     * <p>外城餐厅（如「午餐·XX(西单店)」在长白山行程）不整条剔除：正餐槽位必须
     * 每日保留（缺午餐破坏用餐兜底），改为清掉餐厅专名与异地坐标降级为通用餐次
     * （BUGFIX 1.30.0）；跨城 visit 仍剔除。</p>
     */
    private List<Map<String, Object>> verifyCityOwnership(
            List<Map<String, Object>> activities, String city, String tripId) {
        if (activities == null || city == null || city.isBlank()) {
            return activities;
        }
        List<Map<String, Object>> out = new ArrayList<>();
        List<String> rejected = new ArrayList<>();
        List<String> degradedMeals = new ArrayList<>();
        int checked = 0;
        int seq = 1;
        for (Map<String, Object> act : activities) {
            String type = String.valueOf(act.getOrDefault("activity_type", act.getOrDefault("type", "visit")));
            String name = String.valueOf(act.getOrDefault("poi_name", act.getOrDefault("name", "")));
            boolean isTransport = "transit".equals(type) || "buffer".equals(type)
                    || "transport".equals(type) || "rest".equals(type);
            Map<String, Object> copy = new java.util.LinkedHashMap<>(act);
            copy.put("id", "act" + seq);
            copy.put("seq", seq);
            if (!isTransport && !name.isBlank()) {
                checked++;
                if (!com.tripplanner.common.util.CityOwnershipUtils.belongsToCity(name, city)) {
                    if ("meal".equals(type)) {
                        degradeForeignMeal(copy, name);
                        degradedMeals.add(name);
                    } else {
                        rejected.add(name);
                        continue;
                    }
                }
            }
            out.add(copy);
            seq++;
        }
        if (rejected.isEmpty() && degradedMeals.isEmpty()) {
            log.info("VERIFY_CITY 通过: tripId={}, city={}, visitTotal={}",
                    tripId, city, checked);
            return activities;
        }
        if (checked > 0 && rejected.size() * 2 > checked) {
            throw new IllegalStateException(
                    "规划结果景点城市归属校验失败: 目标城市=" + city
                            + ", 剔除=" + String.join("、", rejected));
        }
        if (!degradedMeals.isEmpty()) {
            log.warn("VERIFY_CITY 降级外城餐厅为通用餐次: tripId={}, city={}, meals={}",
                    tripId, city, String.join("、", degradedMeals));
        }
        if (!rejected.isEmpty()) {
            log.warn("VERIFY_CITY 剔除跨城景点: tripId={}, city={}, rejected={}, visitTotal={}",
                    tripId, city, String.join("、", rejected), checked);
        }
        return out;
    }

    /**
     * 外城餐厅降级：只留「午餐/晚餐」餐次名，清掉外城餐厅的描述与坐标，
     * 避免行程里出现异地餐厅名与异地地图钉。
     */
    private void degradeForeignMeal(Map<String, Object> act, String name) {
        int dot = name.indexOf('·');
        String slot = dot > 0 ? name.substring(0, dot).trim() : "餐食";
        if (slot.isEmpty()) {
            slot = "餐食";
        }
        act.put("name", slot);
        act.put("poi_name", slot);
        for (String key : new String[]{"description", "address", "lat", "lng",
                "latitude", "longitude", "location", "rating", "cost"}) {
            act.remove(key);
        }
    }

    /**
     * 根据活动列表汇总统计信息（总时长/游览/交通/用餐/景点数）
     */
    private Map<String, Object> buildStatsFromActivities(
            List<Map<String, Object>> activities, String city, String planner, int totalDays) {
        int visitDuration = 0;
        int transitDuration = 0;
        int mealDuration = 0;
        int restDuration = 0;
        Map<String, Long> placeCount = new java.util.LinkedHashMap<>();
        placeCount.put("must", 0L);
        placeCount.put("recommended", 0L);
        placeCount.put("optional", 0L);

        for (Map<String, Object> act : activities) {
            int duration = toIntQuiet(act.getOrDefault("duration_min", act.getOrDefault("durationMin", 0)));
            int travel = toIntQuiet(act.getOrDefault("travel_duration_min", act.getOrDefault("travelTimeMin", 0)));
            String type = String.valueOf(act.getOrDefault("activity_type", act.getOrDefault("type", "visit")));

            if ("transit".equals(type)) {
                transitDuration += duration + travel;
            } else if ("meal".equals(type)) {
                mealDuration += duration;
                transitDuration += travel;
            } else if ("rest".equals(type)) {
                restDuration += duration;
                transitDuration += travel;
            } else {
                visitDuration += duration;
                transitDuration += travel;
                String priority = String.valueOf(act.getOrDefault("priority", "recommended"));
                placeCount.merge(priority, 1L, Long::sum);
            }
        }

        Map<String, Object> stats = new java.util.LinkedHashMap<>();
        stats.put("totalDurationMin", visitDuration + transitDuration + mealDuration + restDuration);
        stats.put("visitDurationMin", visitDuration);
        stats.put("transitDurationMin", transitDuration);
        stats.put("mealDurationMin", mealDuration);
        stats.put("restDurationMin", restDuration);
        stats.put("bufferDurationMin", 0);
        stats.put("placeCount", placeCount);
        stats.put("totalActivities", activities.size());
        stats.put("totalDays", totalDays);
        if (city != null) stats.put("city", city);
        if (planner != null) stats.put("planner", planner);
        return stats;
    }

    private int toIntQuiet(Object value) {
        if (value == null) return 0;
        if (value instanceof Number n) return n.intValue();
        try {
            return (int) Double.parseDouble(value.toString());
        } catch (Exception e) {
            return 0;
        }
    }

    private String mapActivityType(Object type) {
        if (type == null) return "visit";
        String t = type.toString();
        return switch (t) {
            case "restaurant", "meal" -> "meal";
            case "shopping" -> "shopping";
            case "transit", "transport" -> "transit";
            case "rest" -> "rest";
            case "museum", "temple", "park", "scenic", "other", "visit" -> "visit";
            default -> "visit";
        };
    }

    /**
     * 入库前二次去重：同名景点全程只保留首次；同日同餐次只保留一餐；餐食名与景点名等价视为重复
     */
    private List<Map<String, Object>> dedupeActivitiesForPersist(List<Map<String, Object>> activities) {
        if (activities == null || activities.isEmpty()) return activities == null ? new ArrayList<>() : activities;
        List<Map<String, Object>> out = new ArrayList<>();
        List<String> seenVisit = new ArrayList<>();
        List<String> seenMeal = new ArrayList<>();
        java.util.Set<String> keptMealSlots = new java.util.HashSet<>();
        for (Map<String, Object> a : activities) {
            String type = String.valueOf(a.getOrDefault("activity_type", a.getOrDefault("type", "visit")));
            String name = String.valueOf(a.getOrDefault("poi_name", a.getOrDefault("name", ""))).trim();
            boolean transit = "transit".equals(type) || "transport".equals(type);
            boolean meal = "meal".equals(type) || "restaurant".equals(type);
            boolean rest = "rest".equals(type) || "buffer".equals(type);
            if (rest) {
                out.add(a);
                continue;
            }
            if ((meal || (!transit && !name.isEmpty())) && !name.isEmpty()) {
                String key = normalizeActivityName(name);
                boolean dup = false;
                if (meal) {
                    // 同日同餐次只保留一餐：slot 已占用 → 判重剔除
                    int day = toIntQuiet(a.getOrDefault("day", 1));
                    String slot = mealSlotOf(name, a.get("scheduled_start"));
                    if (!keptMealSlots.add(day + ":" + slot)) {
                        dup = true;
                    } else {
                        // 撞名（与全程既有餐厅/景点重名）但当日该餐次仍空缺 → 保留：
                        // 「同名餐厅全程去重」不得删空当日晚/午餐（见 CHANGELOG 1.29.0）
                        boolean nameDup = false;
                        for (String prev : seenMeal) {
                            if (key.equals(normalizeActivityName(prev)) || nameContains(name, prev)) {
                                nameDup = true;
                                break;
                            }
                        }
                        if (!nameDup) {
                            for (String prev : seenVisit) {
                                if (key.equals(normalizeActivityName(prev))) {
                                    nameDup = true;
                                    break;
                                }
                            }
                        }
                        if (nameDup) {
                            log.info("入库去重: 撞名但当日{}餐空缺，保留正餐: day={}, name={}", slot, day, name);
                        }
                    }
                    if (!dup) seenMeal.add(name);
                } else {
                    for (String prev : seenVisit) {
                        if (key.equals(normalizeActivityName(prev)) || nameContains(name, prev)) {
                            dup = true;
                            break;
                        }
                    }
                    if (!dup) {
                        for (String prev : seenMeal) {
                            if (key.equals(normalizeActivityName(prev))) {
                                dup = true;
                                break;
                            }
                        }
                    }
                    if (!dup) seenVisit.add(name);
                }
                if (dup) {
                    log.info("入库去重剔除: day={}, type={}, name={}", a.get("day"), type, name);
                    continue;
                }
            }
            out.add(a);
        }
        // 重排 id/seq
        int seq = 1;
        for (Map<String, Object> a : out) {
            a.put("id", "act" + seq);
            a.put("seq", seq);
            seq++;
        }
        if (out.size() != activities.size()) {
            log.info("入库二次去重: {} -> {}", activities.size(), out.size());
        }
        return out;
    }

    private String normalizeActivityName(String name) {
        if (name == null) return "";
        String k = name.trim().replaceAll("\\s+", "");
        return k.replaceFirst("^(早餐|午餐|晚餐|早饭|午饭|晚饭|夜宵)[·・\\.\\-—_\\s]+", "");
    }

    private boolean nameContains(String a, String b) {
        String na = normalizeActivityName(a);
        String nb = normalizeActivityName(b);
        if (na.isEmpty() || nb.isEmpty()) return false;
        if (na.equals(nb)) return true;
        int min = Math.min(na.length(), nb.length());
        return min >= 3 && (na.contains(nb) || nb.contains(na));
    }

    private String mealSlotOf(String name, Object start) {
        if (name != null) {
            if (name.contains("早")) return "b";
            if (name.contains("晚")) return "d";
            if (name.contains("午")) return "l";
        }
        // 时间回退：兼容 "HH:mm" 与 ISO "yyyy-MM-ddTHH:mm:ss"（旧逻辑 substring(11,13)
        // 对 HH:mm 恒越界 → 无餐次字的晚餐被判成午餐，被 slot 去重删空，见 BUGFIX 1.29.0）
        try {
            String t = start == null ? "" : start.toString().trim();
            int ci = t.indexOf(':');
            if (ci > 0) {
                int h = Integer.parseInt(t.substring(Math.max(0, ci - 2), ci));
                if (h < 10) return "b";
                if (h > 16) return "d";
                return "l";
            }
        } catch (Exception ignored) {}
        return "l";
    }

    /**
     * 计算天数（日历日口径，与内联规划共用 {@link TripDateUtils}）
     */
    private int calculateDays(LocalDateTime start, LocalDateTime end) {
        return TripDateUtils.calculateDays(start, end);
    }
}