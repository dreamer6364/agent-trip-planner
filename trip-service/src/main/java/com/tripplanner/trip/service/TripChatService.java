package com.tripplanner.trip.service;

import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.util.CityOwnershipUtils;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.PlanServiceClient;
import com.tripplanner.trip.dto.request.ItineraryEditCommand;
import com.tripplanner.trip.dto.request.PlaceChoiceRequest;
import com.tripplanner.trip.dto.request.SuggestionPickRequest;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.entity.TripChatMessage;
import com.tripplanner.trip.entity.TripVersion;
import com.tripplanner.trip.repository.TripChatMessageRepository;
import com.tripplanner.trip.repository.TripRepository;
import com.tripplanner.trip.repository.TripVersionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 规划后对话改稿的编排（v1.41.0 功能 2）。
 *
 * <p>一轮对话的完整链路：记下用户这句话 → 请 plan-service 把它收敛成结构化意图 →
 * 交给 {@link AlternativeService} 落地（重算时间距离、生成新版本）→ 记下助手的回复。
 *
 * <h3>为什么用户消息要"先落库再解析"</h3>
 * 如果先解析再落库，一旦解析抛异常，用户说过的话就凭空消失了 ——
 * 用户会遇到"我明明发了，但聊天记录里没有"。先落库保证<b>说的话一定会留下</b>，
 * 解析失败时助手也会回复一条失败原因，对话是完整的。
 *
 * <h3>失败不等于异常</h3>
 * 用户说了一句听不懂的话、或要改的景点行程里根本没有，都是正常业务结果。
 * 这些情况照常记一条 assistant 消息（{@code applied=false} + 原因），
 * 而不是抛异常让前端弹 500。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TripChatService {

    private static final String AUTH_HEADER = "Bearer internal-trip-service";

    private final TripRepository tripRepository;
    private final TripVersionRepository versionRepository;
    private final TripChatMessageRepository chatRepository;
    private final PlanServiceClient planServiceClient;
    private final AlternativeService alternativeService;
    private final JsonUtils jsonUtils;

    /**
     * 处理一句改稿指令。
     *
     * @return 本轮的助手消息（含意图与落地结果）；不抛业务异常
     */
    public TripChatMessage send(String tripId, String userId, String message) {
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("消息不能为空");
        }
        Trip trip = tripRepository.selectById(tripId);
        if (trip == null) {
            throw new IllegalArgumentException("行程不存在");
        }

        // 1) 用户的话先落库 —— 后面无论解析/落地怎么失败，这句话都留下了
        TripChatMessage userMsg = new TripChatMessage();
        userMsg.setTripId(tripId);
        userMsg.setUserId(userId);
        userMsg.setRole("user");
        userMsg.setContent(message.trim());
        userMsg.setApplied(false);
        chatRepository.insert(userMsg);

        // 2) 解析意图
        Map<String, Object> intent = parseIntent(trip, message.trim());

        // 3) 落地
        ItineraryEditCommand cmd = toCommand(intent);
        Map<String, Object> applied;
        try {
            applied = alternativeService.applyEditIntent(tripId, userId, cmd);
        } catch (Exception e) {
            log.warn("改稿落地失败: tripId={}, intent={}, err={}", tripId, intent, e.toString());
            applied = new LinkedHashMap<>();
            applied.put("success", false);
            applied.put("message", "改稿失败：" + e.getMessage());
        }

        // 3.5) 泛指词被硬闸门拦下：去拿一批真实候选，让用户挑（v1.42.0 功能 2A）
        // 这一步失败不该影响对话本身 —— 照样回一句"没找到，你可以直接说名字"
        if (Boolean.TRUE.equals(applied.get("needChoice"))) {
            fillCandidates(applied, trip, intent);
        }

        // 4) 记下助手回复
        TripChatMessage assistant = new TripChatMessage();
        assistant.setTripId(tripId);
        assistant.setUserId(userId);
        assistant.setRole("assistant");
        assistant.setIntentJson(jsonUtils.toJson(intent));
        assistant.setResultJson(jsonUtils.toJson(applied));
        boolean ok = Boolean.TRUE.equals(applied.get("success"));
        // 诊断结论不是"改动"：行程没变，applied 必须是 false（v1.43.0 功能 2B）
        boolean diagnosed = Boolean.TRUE.equals(applied.get("diagnosed"));
        assistant.setApplied(ok);
        assistant.setContent(buildReply(intent, applied, ok, diagnosed));
        if (!ok && !diagnosed) {
            Object msg = applied.get("message");
            assistant.setErrorMsg(msg == null ? "未能完成这次修改" : String.valueOf(msg));
        }
        chatRepository.insert(assistant);
        return assistant;
    }

    /**
     * 用户从候选卡片里挑了一个地点，拿着真实地名重新落地（v1.42.0 功能 2A）。
     *
     * <p>复用 {@code needChoice} 那条助手消息里存的意图：动作、目标、天次都原样保留，
     * 只把 {@code newName} 换成用户挑的真实地名（连坐标一起带上）。
     *
     * <p>会另记一条用户消息（"选：XX"）和一条助手消息，对话历史读起来是连贯的 ——
     * 不静默改历史消息，用户翻记录时能看到自己到底选了什么。
     *
     * @return 本轮助手消息
     */
    public TripChatMessage choose(String tripId, String userId, String messageId, PlaceChoiceRequest choice) {
        if (choice == null || choice.getName() == null || choice.getName().isBlank()) {
            throw new IllegalArgumentException("要选一个地点");
        }
        TripChatMessage pending = chatRepository.selectById(messageId);
        if (pending == null || !tripId.equals(pending.getTripId())) {
            throw new IllegalArgumentException("找不到对应的对话");
        }
        if (!"assistant".equals(pending.getRole())) {
            throw new IllegalArgumentException("只能在待选择的回复上挑选地点");
        }
        Map<String, Object> intent = jsonUtils.fromJson(pending.getIntentJson(), Map.class);
        if (intent == null || intent.get("action") == null) {
            throw new IllegalArgumentException("这条回复没有可执行的改稿意图");
        }

        // 1) 记下用户选了什么
        TripChatMessage pickMsg = new TripChatMessage();
        pickMsg.setTripId(tripId);
        pickMsg.setUserId(userId);
        pickMsg.setRole("user");
        pickMsg.setContent("选：" + choice.getName().trim());
        pickMsg.setApplied(false);
        chatRepository.insert(pickMsg);

        // 2) 原意图 + 用户挑的真实地名 → 重新落地
        ItineraryEditCommand cmd = toCommand(intent);
        cmd.setNewName(choice.getName().trim());
        cmd.setLat(choice.getLat());
        cmd.setLng(choice.getLng());
        if (choice.getDurationMin() != null) {
            cmd.setDurationMin(choice.getDurationMin());
        }
        Map<String, Object> applied;
        try {
            applied = alternativeService.applyEditIntent(tripId, userId, cmd);
        } catch (Exception e) {
            log.warn("选择候选后落地失败: tripId={}, name={}, err={}", tripId, choice.getName(), e.toString());
            applied = new LinkedHashMap<>();
            applied.put("success", false);
            applied.put("message", "改稿失败：" + e.getMessage());
        }

        TripChatMessage assistant = new TripChatMessage();
        assistant.setTripId(tripId);
        assistant.setUserId(userId);
        assistant.setRole("assistant");
        assistant.setIntentJson(jsonUtils.toJson(intent));
        assistant.setResultJson(jsonUtils.toJson(applied));
        boolean ok = Boolean.TRUE.equals(applied.get("success"));
        assistant.setApplied(ok);
        assistant.setContent(buildReply(intent, applied, ok, false));
        if (!ok) {
            Object msg = applied.get("message");
            assistant.setErrorMsg(msg == null ? "未能完成这次修改" : String.valueOf(msg));
        }
        chatRepository.insert(assistant);
        return assistant;
    }

    /**
     * 用户从诊断建议卡片里挑了一条，拿着服务端算好的命令重新落地（v1.43.0 功能 2B）。
     *
     * <p>与 2A 的 {@link #choose} 是同一个套路：回读那条助手消息里存的东西
     * （这里存的是诊断结论），把用户的选择补进去再落地。区别是建议本身就是
     * 一条完整的改稿指令，所以只按 {@code suggestionId} 找到它、原样执行，
     * <b>不让客户端传动作/目标名</b> —— 建议是照着当时那个版本算的，
     * 客户端手里的字段可能早已过期，传过来反而是错的信息。
     *
     * <p>同样会另记一条用户消息（"选：XX"）和一条助手消息，历史读起来连贯。
     *
     * @return 本轮助手消息
     */
    public TripChatMessage applySuggestion(String tripId, String userId, String messageId,
                                           SuggestionPickRequest pick) {
        if (pick == null || pick.getSuggestionId() == null || pick.getSuggestionId().isBlank()) {
            throw new IllegalArgumentException("要选一条建议");
        }
        TripChatMessage pending = chatRepository.selectById(messageId);
        if (pending == null || !tripId.equals(pending.getTripId())) {
            throw new IllegalArgumentException("找不到对应的对话");
        }
        if (!"assistant".equals(pending.getRole())) {
            throw new IllegalArgumentException("只能在诊断结论上挑选建议");
        }
        Map<String, Object> intent = jsonUtils.fromJson(pending.getIntentJson(), Map.class);
        if (intent == null || !"diagnose".equals(String.valueOf(intent.get("action")))) {
            throw new IllegalArgumentException("这条回复没有可执行的诊断建议");
        }
        Map<String, Object> suggestion = findSuggestion(pending.getResultJson(), pick.getSuggestionId());
        if (suggestion == null) {
            throw new IllegalArgumentException("这条建议已经失效了，请重新问一次");
        }

        // 1) 记下用户选了什么
        TripChatMessage pickMsg = new TripChatMessage();
        pickMsg.setTripId(tripId);
        pickMsg.setUserId(userId);
        pickMsg.setRole("user");
        pickMsg.setContent("选：" + suggestion.get("label"));
        pickMsg.setApplied(false);
        chatRepository.insert(pickMsg);

        // 2) 建议 → 改稿指令：动作/目标/时长全部用服务端算的那份，只把天次补上
        //    （建议就是照着诊断那天的活动算出来的）
        ItineraryEditCommand cmd = toCommand(intent);
        cmd.setAction(String.valueOf(suggestion.get("action")));
        cmd.setNewName(null);
        cmd.setTargetName(str(suggestion.get("targetName")));
        Object dur = suggestion.get("durationMin");
        cmd.setDurationMin(dur instanceof Number n ? n.intValue() : null);
        Object day = readField(pending.getResultJson(), "day");
        if (day instanceof Number n) {
            cmd.setDay(n.intValue());
        }

        Map<String, Object> applied;
        try {
            applied = alternativeService.applyEditIntent(tripId, userId, cmd);
        } catch (Exception e) {
            log.warn("执行诊断建议失败: tripId={}, suggestion={}, err={}", tripId, suggestion, e.toString());
            applied = new LinkedHashMap<>();
            applied.put("success", false);
            applied.put("message", "改稿失败：" + e.getMessage());
        }

        TripChatMessage assistant = new TripChatMessage();
        assistant.setTripId(tripId);
        assistant.setUserId(userId);
        assistant.setRole("assistant");
        assistant.setIntentJson(jsonUtils.toJson(intent));
        assistant.setResultJson(jsonUtils.toJson(applied));
        boolean ok = Boolean.TRUE.equals(applied.get("success"));
        assistant.setApplied(ok);
        assistant.setContent(buildReply(intent, applied, ok, false));
        if (!ok) {
            Object msg = applied.get("message");
            assistant.setErrorMsg(msg == null ? "未能完成这次修改" : String.valueOf(msg));
        }
        chatRepository.insert(assistant);
        return assistant;
    }

    /**
     * 从诊断结论里按 id 找一条建议。
     *
     * <p>找不到一律返回 null 让上层拒绝：建议不存在说明这条消息不是诊断结论、
     * 或用户传了瞎编的 id —— 两种情况都不该执行任何改动。
     */
    private Map<String, Object> findSuggestion(String resultJson, String id) {
        if (resultJson == null || resultJson.isBlank()) {
            return null;
        }
        try {
            Map<String, Object> result = jsonUtils.fromJson(resultJson, Map.class);
            Object list = result == null ? null : result.get("suggestions");
            if (list instanceof List<?> l) {
                for (Object o : l) {
                    if (o instanceof Map<?, ?> m && id.equals(String.valueOf(m.get("id")))) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> s = (Map<String, Object>) m;
                        return s;
                    }
                }
            }
        } catch (Exception e) {
            log.warn("解析诊断结论失败: err={}", e.toString());
        }
        return null;
    }

    /** 读结果 JSON 里的一个顶层字段（读不出来返回 null，不抛） */
    private Object readField(String resultJson, String field) {
        if (resultJson == null || resultJson.isBlank()) {
            return null;
        }
        try {
            Map<String, Object> result = jsonUtils.fromJson(resultJson, Map.class);
            return result == null ? null : result.get(field);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 泛指词被拦下后，去 plan-service 拿一批真实候选塞进结果里（v1.42.0 功能 2A）。
     *
     * <p>调用失败只降级 message，绝不让它冒泡成 500 ——
     * 推荐是"锦上添花"，对话本身必须完整。
     *
     * <p>城市要逐个试：{@code extractCity} 只返回第一个匹配，遇到
     * 「海南3日游，目的地海口」这种省级写在前面、真正目的地写在后面的表述，
     * 只会拿到「海南」——按省级检索 POI 基本什么都搜不到。
     */
    private void fillCandidates(Map<String, Object> applied, Trip trip, Map<String, Object> intent) {
        // 优先用解析侧给的 placeQuery（原话信息量最大）；老版本没有这个字段时退回 newName
        Object placeQuery = intent.get("placeQuery");
        Object query = placeQuery == null ? intent.get("newName") : placeQuery;
        List<String> exclude = currentActivities(trip).stream()
                .map(a -> a.get("poi_name") == null ? null : String.valueOf(a.get("poi_name")))
                .filter(java.util.Objects::nonNull)
                .toList();

        boolean found = false;
        for (String city : candidateCities(trip)) {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("city", city);
            request.put("query", query);
            request.put("exclude", exclude);
            request.put("limit", 5);
            try {
                ApiResponse<Map<String, Object>> resp = planServiceClient.recommendPlaces(AUTH_HEADER, request);
                if (resp != null && resp.isSuccess() && resp.getData() != null) {
                    Object candidates = resp.getData().get("candidates");
                    List<?> list = candidates instanceof List<?> l ? l : List.of();
                    if (!list.isEmpty()) {
                        found = true;
                        applied.put("candidates", candidates);
                        Object source = resp.getData().get("source");
                        if (source != null) {
                            applied.put("candidateSource", source);
                        }
                        Object notice = resp.getData().get("notice");
                        if (notice != null) {
                            applied.put("candidateNotice", notice);
                        }
                        break;
                    }
                }
            } catch (Exception e) {
                log.warn("拉取地点候选失败: tripId={}, city={}, err={}", trip.getId(), city, e.toString());
            }
        }

        if (!found) {
            applied.put("candidates", List.of());
            applied.put("message", "没找到合适的地方，你可以直接说出想去的名字");
        } else {
            applied.put("message", "给你找了这几个地方，点一个就行");
        }
    }

    /**
     * 推荐用的候选城市列表：主城市在前，其余识别出的城市依次跟上。
     *
     * <p>跨城行程（「海南3日游，目的地海口」）里主城市是省级，按它搜不到东西，
     * 必须能把后面的城市也试一遍。识别不出任何城市时退回 null 让上游按无城市检索。
     */
    private List<String> candidateCities(Trip trip) {
        List<String> cities = new ArrayList<>();
        String primary = cityOf(trip);
        if (primary != null && !primary.isBlank()) {
            cities.add(primary);
        }
        if (trip.getRawInput() != null) {
            for (String c : CityOwnershipUtils.extractCities(trip.getRawInput())) {
                if (!cities.contains(c)) {
                    cities.add(c);
                }
            }
        }
        if (cities.isEmpty()) {
            cities.add(null);
        }
        return cities;
    }

    /** 取一段行程的完整对话（时间正序） */
    public List<TripChatMessage> history(String tripId) {
        List<TripChatMessage> list = chatRepository.findByTripIdOrderByCreatedAt(tripId);
        return list == null ? List.of() : list;
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 请 plan-service 把自然语言收敛成结构化意图。
     *
     * <p>解析不出来时返回一个 {@code action} 为空的意图，而不是 null ——
     * 返回 null 会让下游各自判空，迟早漏一处。
     */
    private Map<String, Object> parseIntent(Trip trip, String message) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("rawInput", message);
        request.put("city", cityOf(trip));
        request.put("activities", currentActivities(trip));
        request.put("round", 1);
        try {
            ApiResponse<Map<String, Object>> resp = planServiceClient.parseEditIntent(AUTH_HEADER, request);
            if (resp != null && resp.isSuccess() && resp.getData() != null) {
                return resp.getData();
            }
            log.warn("改稿意图解析失败: tripId={}", trip.getId());
        } catch (Exception e) {
            log.warn("调用 plan-service 解析改稿意图失败: tripId={}, err={}", trip.getId(), e.toString());
        }
        Map<String, Object> empty = new LinkedHashMap<>();
        empty.put("action", null);
        empty.put("notice", "意图解析服务暂时不可用");
        return empty;
    }

    private List<Map<String, Object>> currentActivities(Trip trip) {
        if (trip.getCurrentVersionId() == null) {
            return List.of();
        }
        TripVersion version = versionRepository.findById(trip.getCurrentVersionId());
        if (version == null || version.getActivities() == null || version.getActivities().isBlank()) {
            return List.of();
        }
        List<Map<String, Object>> acts = jsonUtils.fromJson(version.getActivities(), List.class);
        if (acts == null) {
            return List.of();
        }
        // 只带定位需要的字段：整份活动 JSON 可能有几十个字段，全塞进提示词纯属浪费 token
        List<Map<String, Object>> slim = new ArrayList<>();
        for (Map<String, Object> a : acts) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("day", a.get("day"));
            one.put("poi_name", a.get("poi_name") == null ? a.get("name") : a.get("poi_name"));
            slim.add(one);
        }
        return slim;
    }

    private String cityOf(Trip trip) {
        if (trip.getRawInput() == null) {
            return null;
        }
        return CityOwnershipUtils.extractCity(trip.getRawInput());
    }

    private static ItineraryEditCommand toCommand(Map<String, Object> intent) {
        ItineraryEditCommand cmd = new ItineraryEditCommand();
        if (intent == null) {
            return cmd;
        }
        cmd.setAction(str(intent.get("action")));
        cmd.setTargetName(str(intent.get("targetName")));
        cmd.setNewName(str(intent.get("newName")));
        cmd.setTimeOfDay(str(intent.get("timeOfDay")));
        Object day = intent.get("day");
        if (day instanceof Number n) {
            cmd.setDay(n.intValue());
        }
        Object dur = intent.get("durationMin");
        if (dur instanceof Number n) {
            cmd.setDurationMin(n.intValue());
        }
        return cmd;
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    /** 助手回复文案：说清楚"理解成了什么"与"结果如何"，便于用户判断要不要换个说法 */
    private static String buildReply(Map<String, Object> intent, Map<String, Object> applied,
                                     boolean ok, boolean diagnosed) {
        if (diagnosed) {
            // 诊断轮不改行程：回复就是诊断结论本身（含"点一条建议我就改"的下一步）
            Object message = applied.get("message");
            if (message != null && !String.valueOf(message).isBlank()) {
                return String.valueOf(message);
            }
            Object diagnosis = applied.get("diagnosis");
            if (diagnosis != null && !String.valueOf(diagnosis).isBlank()) {
                return String.valueOf(diagnosis);
            }
            return "看了下行程，没能算出这一天的安排。";
        }
        String summary = str(intent.get("summary"));
        Object message = applied.get("message");
        if (ok) {
            // 优先用落地侧自己生成的摘要（「新增了 X」「把 A 换成了 B」）—— 它本来就是
            // 完成态，直接说就行。解析侧的 summary 是「用户想…」这种意图描述，
            // 前面加「已」会变成「已用户想在行程中新增一个咖啡馆活动」这种病句。
            Object appliedSummary = applied.get("summary");
            if (appliedSummary != null && !String.valueOf(appliedSummary).isBlank()) {
                return String.valueOf(appliedSummary) + "。";
            }
            if (summary != null && !summary.isBlank()) {
                return "已" + summary + "。";
            }
            return "已更新行程。";
        }
        if (message != null && !String.valueOf(message).isBlank()) {
            return String.valueOf(message) + "换个说法再试试？";
        }
        if (summary != null && !summary.isBlank()) {
            return "理解为：" + summary + "，但这次没能落地。换个说法再试试？";
        }
        return "没太理解这句话，可以说说想改哪个景点吗？";
    }
}
