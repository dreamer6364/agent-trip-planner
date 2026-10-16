package com.tripplanner.trip.service;

import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.PlanServiceClient;
import com.tripplanner.trip.dto.request.ItineraryEditCommand;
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

        // 4) 记下助手回复
        TripChatMessage assistant = new TripChatMessage();
        assistant.setTripId(tripId);
        assistant.setUserId(userId);
        assistant.setRole("assistant");
        assistant.setIntentJson(jsonUtils.toJson(intent));
        assistant.setResultJson(jsonUtils.toJson(applied));
        boolean ok = Boolean.TRUE.equals(applied.get("success"));
        assistant.setApplied(ok);
        assistant.setContent(buildReply(intent, applied, ok));
        if (!ok) {
            Object msg = applied.get("message");
            assistant.setErrorMsg(msg == null ? "未能完成这次修改" : String.valueOf(msg));
        }
        chatRepository.insert(assistant);
        return assistant;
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
        return com.tripplanner.common.util.CityOwnershipUtils.extractCity(trip.getRawInput());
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
    private static String buildReply(Map<String, Object> intent, Map<String, Object> applied, boolean ok) {
        String summary = str(intent.get("summary"));
        Object message = applied.get("message");
        if (ok) {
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
