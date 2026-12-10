package com.tripplanner.trip.service;

import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.util.CityOwnershipUtils;
import com.tripplanner.common.util.DayLoadRules;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.PlanServiceClient;
import com.tripplanner.trip.dto.request.FitChoiceRequest;
import com.tripplanner.trip.dto.request.ItineraryEditCommand;
import com.tripplanner.trip.dto.request.PlaceChoiceRequest;
import com.tripplanner.trip.dto.request.SuggestionPickRequest;
import com.tripplanner.trip.entity.AssistantMemory;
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
    private final AssistantInsightService assistantInsightService;
    private final AssistantMemoryService assistantMemoryService;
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

        // 0) 先取历史：指代消解要的是"用户在这句话之前说过什么"。
        //    必须在落库当前这句之前取，否则历史里就包含这句本身，
        //    「把它删了」会被自己污染（句里的「它」永远指向不到上一个话题）。
        List<Map<String, Object>> history = recentHistory(tripId);

        // 1) 用户的话先落库 —— 后面无论解析/落地怎么失败，这句话都留下了
        TripChatMessage userMsg = new TripChatMessage();
        userMsg.setTripId(tripId);
        userMsg.setUserId(userId);
        userMsg.setRole("user");
        userMsg.setContent(message.trim());
        userMsg.setApplied(false);
        chatRepository.insert(userMsg);

        // 2) 先答记忆问题（v1.55.0）。
        // 「你记得我改过什么」「还记得我让你改了几次吗」有确定答案，直接读记忆表；
        // 交给 LLM 既慢又可能编，尤其在 LLM 超时的环境里会把一句可答的话变成兜底。
        Map<String, Object> memoryInsight = memoryReply(userId, tripId, message.trim());
        if (memoryInsight != null) {
            return insightTurn(tripId, userId, memoryInsight);
        }

        // 3) 再问本地确定性技能（v1.49.0）。
        // 「对比版本」「第二天交通要多久」这类问题有确定答案，交给意图解析/LLM 既慢，
        // 还可能被误判成 diagnose 或编一个数；版本和活动本来就在 trip-service，
        // 本地算完直接回。改稿指令通常不带问句特征，tryAnswer 会返回 null，
        // 再走下面的意图解析与落地，不影响「加景点」「换交通」等操作。
        Map<String, Object> insight = assistantInsightService.tryAnswer(
                trip, message.trim(), currentActivities(trip), cityOf(trip));
        if (insight != null && !insight.isEmpty()) {
            return insightTurn(tripId, userId, insight);
        }

        // 4) 解析意图（带上历史与记忆：第二轮说「把它删了」才接得上）
        Map<String, Object> intent = parseIntent(trip, userId, message.trim(), history);
        if (intent.get("action") == null) {
            return chatTurn(tripId, userId, trip, message.trim(), history);
        }

        // 4.5) 一句话多个动作（v1.60.0）：按用户说的顺序逐个落地。
        //      单意图响应里没有 intents 字段，这一步对老行为完全无感。
        List<Map<String, Object>> intents = intentsOf(intent);
        if (intents.size() >= 2) {
            return applyMulti(tripId, userId, trip, intent, intents);
        }

        // 5) 落地
        Map<String, Object> applied = applyOne(tripId, userId, toCommand(intent));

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
        if (ok && !diagnosed) {
            assistantMemoryService.recordAction(
                    userId, tripId, assistant.getId(), intent, applied);
        }
        return assistant;
    }

    /**
     * 多意图顺序落地（v1.60.0）。
     *
     * <p>「第二天太赶了，把故宫删了，再加个咖啡馆」按用户说的顺序做三件事：诊断只读不改；
     * 删除真的落一版；新增是泛指词，硬闸门拦下后去拉候选让用户挑。三件事合成<b>一条</b>
     * 助手回复 —— 用户发一句话，就该看到一次连贯的回应，而不是三条各自为政的消息。
     *
     * <p>每一步都复用 {@link AlternativeService#applyEditIntent} 这个唯一落地入口：
     * 路程重算、当天顺延、版本提交这些规则一处都不重抄。顺序调用保证后一步看到的是
     * 前一步改过的行程（例如先删故宫再加咖啡馆，落点不会还按删之前的安排算）。
     */
    private TripChatMessage applyMulti(String tripId, String userId, Trip trip,
                                       Map<String, Object> intent, List<Map<String, Object>> intents) {
        Map<String, Object> agg = new LinkedHashMap<>();
        agg.put("tripId", tripId);
        agg.put("multi", true);
        List<Map<String, Object>> steps = new ArrayList<>();
        StringBuilder reply = new StringBuilder();
        List<String> summaries = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        boolean anyApplied = false;
        boolean diagnosed = false;
        boolean needChoice = false;
        boolean needFit = false;
        Map<String, Object> pendingIntent = null;

        int index = 0;
        for (Map<String, Object> one : intents) {
            index++;
            ItineraryEditCommand cmd = toCommand(one);
            Map<String, Object> applied = applyOne(tripId, userId, cmd);
            boolean ok = Boolean.TRUE.equals(applied.get("success"));
            boolean diag = Boolean.TRUE.equals(applied.get("diagnosed"));

            Map<String, Object> step = new LinkedHashMap<>();
            step.put("index", index);
            step.put("action", str(one.get("action")));
            step.put("summary", str(one.get("summary")));
            step.put("result", applied);
            steps.add(step);
            anyApplied |= ok;

            // 诊断只读：建议照那一步看到的活动算，不在后面的改动里"补算"
            if (diag && !diagnosed) {
                diagnosed = true;
                for (String key : List.of("diagnosed", "day", "level", "diagnosis", "suggestions")) {
                    if (applied.containsKey(key)) {
                        agg.put(key, applied.get(key));
                    }
                }
            }
            // 待用户选择的步骤：候选要浮到顶层，前端的卡片渲染只读顶层字段
            if (Boolean.TRUE.equals(applied.get("needChoice"))) {
                needChoice = true;
                pendingIntent = one;
                fillCandidates(applied, trip, one);
                copyIfPresent(agg, applied, "candidates", "candidateSource", "candidateNotice");
            }
            if (Boolean.TRUE.equals(applied.get("needFitDecision"))) {
                needFit = true;
                pendingIntent = one;
                copyIfPresent(agg, applied, "needFitDecision", "dayFit");
            }

            String line = buildReply(one, applied, ok, diag);
            if (line != null && !line.isBlank()) {
                if (reply.length() > 0) {
                    reply.append('\n');
                }
                reply.append(index).append(". ").append(line);
            }
            if (ok && applied.get("summary") != null) {
                summaries.add(str(applied.get("summary")));
            }
            if (!ok && !diag && !Boolean.TRUE.equals(applied.get("needChoice"))
                    && !Boolean.TRUE.equals(applied.get("needFitDecision"))) {
                failures.add(str(applied.get("message")));
            }
        }

        if (needChoice) {
            agg.put("needChoice", true);
        }
        if (needFit) {
            agg.put("needFitDecision", true);
        }
        agg.put("steps", steps);
        agg.put("success", anyApplied);
        agg.put("summary", String.join("；", summaries));
        agg.put("message", reply.length() == 0
                ? (failures.isEmpty() ? "没能完成这几步修改" : String.join("；", failures))
                : reply.toString());

        TripChatMessage assistant = new TripChatMessage();
        assistant.setTripId(tripId);
        assistant.setUserId(userId);
        assistant.setRole("assistant");
        // 待选择时，存那条可执行意图：用户点候选后 choose() 要照它落地
        Map<String, Object> stored = pendingIntent == null ? intent : new LinkedHashMap<>(pendingIntent);
        stored.put("intents", intents);
        assistant.setIntentJson(jsonUtils.toJson(stored));
        assistant.setResultJson(jsonUtils.toJson(agg));
        assistant.setApplied(anyApplied);
        assistant.setContent(reply.length() == 0 ? str(agg.get("message")) : reply.toString());
        if (!anyApplied && !diagnosed) {
            assistant.setErrorMsg(str(agg.get("message")));
        }
        chatRepository.insert(assistant);
        if (anyApplied) {
            assistantMemoryService.recordAction(userId, tripId, assistant.getId(), stored, agg);
        }
        return assistant;
    }

    /** 单步落地：失败是业务结果，不让它冒泡打断后续步骤 */
    private Map<String, Object> applyOne(String tripId, String userId, ItineraryEditCommand cmd) {
        try {
            return alternativeService.applyEditIntent(tripId, userId, cmd);
        } catch (Exception e) {
            log.warn("改稿落地失败: tripId={}, cmd={}, err={}", tripId, cmd, e.toString());
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("success", false);
            r.put("message", "改稿失败：" + e.getMessage());
            return r;
        }
    }

    /** 解析结果里的多意图列表；老服务没这个字段时返回空列表 */
    private static List<Map<String, Object>> intentsOf(Map<String, Object> intent) {
        if (intent == null || !(intent.get("intents") instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : list) {
            if (o instanceof Map<?, ?> m) {
                @SuppressWarnings("unchecked")
                Map<String, Object> cast = (Map<String, Object>) m;
                out.add(cast);
            }
        }
        return out;
    }

    private static void copyIfPresent(Map<String, Object> to, Map<String, Object> from, String... keys) {
        for (String key : keys) {
            if (from.containsKey(key)) {
                to.put(key, from.get(key));
            }
        }
    }

    /**
     * 本地技能轮：版本对比 / 版本列表 / 交通耗时（v1.49.0）。
     *
     * <p>这类问题的答案是确定性的，直接由 {@link AssistantInsightService} 算好，
     * 落一条 {@code applied=false} 的助手消息；结构化结果原样写进 {@code resultJson}，
     * 前端据此渲染版本对比、交通方式等卡片。与对话轮一样不改行程、不落版本。
     */
    private TripChatMessage insightTurn(String tripId, String userId, Map<String, Object> insight) {
        TripChatMessage assistant = new TripChatMessage();
        assistant.setTripId(tripId);
        assistant.setUserId(userId);
        assistant.setRole("assistant");
        Map<String, Object> intent = new LinkedHashMap<>();
        intent.put("action", null);
        intent.put("kind", insight.get("kind"));
        assistant.setIntentJson(jsonUtils.toJson(intent));
        assistant.setResultJson(jsonUtils.toJson(insight));
        assistant.setApplied(false);
        Object reply = insight.get("reply");
        assistant.setContent(reply == null || String.valueOf(reply).isBlank()
                ? "这次没能算出结果，换个问法再试一次。"
                : String.valueOf(reply));
        chatRepository.insert(assistant);
        return assistant;
    }

    /**
     * 对话助手轮：回复一句人话，不改行程（v1.44.0 功能 3）。
     *
     * <p>与改稿轮的区别不只是"不落地"：改稿轮的回答主体是<b>结果</b>（新增了什么、
     * 换掉了什么），这一轮的回答主体就是<b>话本身</b>。求推荐的轮次会附带一批
     * 真实候选（{@code candidates}），前端渲染成卡片，用户点一张卡才由
     * {@link #choose} 合成一条 add 指令落地。
     *
     * <h3>为什么也走 plan-service</h3>
     * 生成回复要 LLM 和推荐检索，这两样都只在 plan-service 侧；trip-service 只负责
     * 编排与落库，和改稿解析/落地分离保持同一个格局。
     *
     * <h3>失败怎么降级</h3>
     * plan-service 挂了也要给用户一句有用的话（说明现在接不上大脑、能做什么），
     * 而不是把异常抛成 500 —— 对话记录必须完整，用户看得见自己说过什么。
     */
    private TripChatMessage chatTurn(String tripId, String userId, Trip trip, String message,
                                     List<Map<String, Object>> history) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("message", message);
        request.put("city", cityOf(trip));
        request.put("activities", slimForPrompt(currentActivities(trip)));
        request.put("history", history == null ? List.of() : history);
        request.put("memories", assistantMemoryService.promptLines(userId, tripId));

        String reply = null;
        Object candidates = null;
        Object candidateSource = null;
        try {
            ApiResponse<Map<String, Object>> resp = planServiceClient.chat(AUTH_HEADER, request);
            if (resp != null && resp.isSuccess() && resp.getData() != null) {
                reply = str(resp.getData().get("reply"));
                candidates = resp.getData().get("candidates");
                candidateSource = resp.getData().get("candidateSource");
            } else {
                log.warn("对话助手返回异常: tripId={}", trip.getId());
            }
        } catch (Exception e) {
            log.warn("调用 plan-service 对话失败: tripId={}, err={}", trip.getId(), e.toString());
        }

        TripChatMessage assistant = new TripChatMessage();
        assistant.setTripId(tripId);
        assistant.setUserId(userId);
        assistant.setRole("assistant");
        Map<String, Object> intent = new LinkedHashMap<>();
        intent.put("action", null);
        intent.put("kind", "chat");
        assistant.setIntentJson(jsonUtils.toJson(intent));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("chat", true);
        if (candidates instanceof List<?> list && !list.isEmpty()) {
            // 候选卡片与 2A 完全同构：前端 candidatesOf 读的就是这个字段
            result.put("candidates", candidates);
            if (candidateSource != null) {
                result.put("candidateSource", candidateSource);
            }
        }
        assistant.setResultJson(jsonUtils.toJson(result));
        // 对话轮不改行程：applied 恒 false（前端据此不刷新行程、不显示"改动结果"）
        assistant.setApplied(false);
        assistant.setContent(reply == null || reply.isBlank()
                ? "这会儿接不上大脑，请稍后再试一次。"
                : reply);
        chatRepository.insert(assistant);
        return assistant;
    }

    /**
     * 最近几轮对话（时间正序，最多 8 条）。
     *
     * <p>给 LLM 当上下文：没有历史时「改成 3 天」这种指代接不上，
     * 助手会表现得像失忆。取 8 条是成本与效果的折中 —— 更早的对话对当前这句
     * 基本没有影响，却每条都要花 token。
     */
    private List<Map<String, Object>> recentHistory(String tripId) {
        List<TripChatMessage> list = chatRepository.findByTripIdOrderByCreatedAt(tripId);
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        int from = Math.max(0, list.size() - 8);
        List<Map<String, Object>> out = new ArrayList<>();
        for (TripChatMessage m : list.subList(from, list.size())) {
            if (m.getContent() == null || m.getContent().isBlank()) {
                continue;
            }
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("role", m.getRole());
            one.put("content", m.getContent());
            out.add(one);
        }
        return out;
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
        // 对话推荐的点选（v1.44.0 功能 3）：这条回复没有改稿意图，但只要它是
        // 对话轮（resultJson.chat=true），点的就是推荐候选 —— 合成一条 add 落地
        boolean chatPick = intent == null || intent.get("action") == null;
        if (chatPick && !Boolean.TRUE.equals(readField(pending.getResultJson(), "chat"))) {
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
        ItineraryEditCommand cmd;
        Integer pickedDay = null;
        if (chatPick) {
            cmd = new ItineraryEditCommand();
            cmd.setAction("add");
            // 用户没说加哪天 → 挑最松的那天：加在最满的那天等于把推荐变成添乱
            pickedDay = leastLoadedDay(tripId);
            if (pickedDay != null) {
                cmd.setDay(pickedDay);
            }
        } else {
            cmd = toCommand(intent);
        }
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
        assistant.setContent(replyAfterPick(intent, applied, ok, chatPick, pickedDay));
        if (!ok) {
            Object msg = applied.get("message");
            assistant.setErrorMsg(msg == null ? "未能完成这次修改" : String.valueOf(msg));
        }
        chatRepository.insert(assistant);
        if (ok) {
            assistantMemoryService.recordAction(
                    userId, tripId, assistant.getId(), intent, applied);
        }
        return assistant;
    }

    /**
     * 用户对"放不下"的询问做了决定：替换一个安排，或仍要放入（v1.48.0）。
     *
     * <p>与 2A/2B 的点选是同一个套路：回读那条助手消息里存的 {@code dayFit}
     * （当时算出的天数、地点名、时长、坐标、候选），把用户的选择补进去再落地。
     * 替换目标<b>必须命中服务端存下的候选</b> —— 不让客户端自由传目标名，
     * 就没有"拿一个早就算错的名字去换"的空间。
     *
     * <p>「仍要放入」把 {@code force=true} 交给落地侧：跳过装不下的拦截，
     * 放进当天末尾、时间顺延；回复里如实告知会排到几点（超了舒适上限也要说）。
     *
     * @return 本轮助手消息
     */
    public TripChatMessage fitChoice(String tripId, String userId, String messageId,
                                     FitChoiceRequest pick) {
        if (pick == null || pick.getChoice() == null || pick.getChoice().isBlank()) {
            throw new IllegalArgumentException("要选一种处理方式");
        }
        String choice = pick.getChoice().trim();
        if (!"replace".equals(choice) && !"insert".equals(choice)) {
            throw new IllegalArgumentException("不认识的处理方式: " + choice);
        }
        TripChatMessage pending = chatRepository.selectById(messageId);
        if (pending == null || !tripId.equals(pending.getTripId())) {
            throw new IllegalArgumentException("找不到对应的对话");
        }
        if (!"assistant".equals(pending.getRole())) {
            throw new IllegalArgumentException("只能在待处理的回复上做选择");
        }
        Map<String, Object> dayFit = dayFitOf(pending);
        if (dayFit == null) {
            throw new IllegalArgumentException("这条回复不需要选择替换还是放入");
        }
        String newName = str(dayFit.get("newName"));
        Integer day = intOf(dayFit.get("day"));
        Integer duration = intOf(dayFit.get("durationMin"));

        ItineraryEditCommand cmd = new ItineraryEditCommand();
        Map<String, Object> storeIntent = new LinkedHashMap<>();
        storeIntent.put("newName", newName);
        storeIntent.put("day", day);
        storeIntent.put("via", "fit-choice");
        String pickContent;
        if ("replace".equals(choice)) {
            // 目标必须是服务端当时算出的候选之一：客户端手里可能的过期/伪造目标一律不认
            Map<String, Object> candidate = findReplaceCandidate(dayFit, pick.getTargetName());
            if (candidate == null) {
                throw new IllegalArgumentException("这个替换对象已经不在候选里，请刷新后重新选择");
            }
            cmd.setAction("replace");
            cmd.setTargetName(str(candidate.get("name")));
            cmd.setNewName(newName);
            cmd.setDay(day);
            cmd.setLat(numOf(dayFit.get("lat")));
            cmd.setLng(numOf(dayFit.get("lng")));
            pickContent = "选：" + candidate.get("label");
            storeIntent.put("action", "replace");
            storeIntent.put("targetName", candidate.get("name"));
        } else {
            cmd.setAction("add");
            cmd.setNewName(newName);
            cmd.setDay(day);
            cmd.setDurationMin(duration);
            cmd.setLat(numOf(dayFit.get("lat")));
            cmd.setLng(numOf(dayFit.get("lng")));
            // 用户明确选了"仍要放入"：跳过装不下的拦截，放末尾并如实告知顺延到几点
            cmd.setForce(true);
            Object insertLabel = dayFit.get("insertLabel");
            pickContent = "选：" + (insertLabel == null ? newName : String.valueOf(insertLabel));
            storeIntent.put("action", "add");
        }

        // 1) 记下用户选了什么
        TripChatMessage pickMsg = new TripChatMessage();
        pickMsg.setTripId(tripId);
        pickMsg.setUserId(userId);
        pickMsg.setRole("user");
        pickMsg.setContent(pickContent);
        pickMsg.setApplied(false);
        chatRepository.insert(pickMsg);

        // 2) 落地
        Map<String, Object> applied;
        try {
            applied = alternativeService.applyEditIntent(tripId, userId, cmd);
        } catch (Exception e) {
            log.warn("处理「放不下」的选择失败: tripId={}, choice={}, err={}", tripId, choice, e.toString());
            applied = new LinkedHashMap<>();
            applied.put("success", false);
            applied.put("message", "改稿失败：" + e.getMessage());
        }

        TripChatMessage assistant = new TripChatMessage();
        assistant.setTripId(tripId);
        assistant.setUserId(userId);
        assistant.setRole("assistant");
        assistant.setIntentJson(jsonUtils.toJson(storeIntent));
        assistant.setResultJson(jsonUtils.toJson(applied));
        boolean ok = Boolean.TRUE.equals(applied.get("success"));
        assistant.setApplied(ok);
        assistant.setContent("insert".equals(choice)
                ? insertReply(storeIntent, applied, ok)
                : buildReply(storeIntent, applied, ok, false));
        if (!ok) {
            Object msg = applied.get("message");
            assistant.setErrorMsg(msg == null ? "未能完成这次修改" : String.valueOf(msg));
        }
        chatRepository.insert(assistant);
        if (ok) {
            assistantMemoryService.recordAction(
                    userId, tripId, assistant.getId(), storeIntent, applied);
        }
        return assistant;
    }

    /**
     * 回读一条助手消息里存的 {@code dayFit}。
     *
     * <p>没有 {@code needFitDecision} 标记的一律返回 null 让上层拒绝 ——
     * 在一条不该做选择的回复上做选择，执行任何改动都是错的。
     */
    private Map<String, Object> dayFitOf(TripChatMessage pending) {
        if (pending.getResultJson() == null || pending.getResultJson().isBlank()) {
            return null;
        }
        try {
            Map<String, Object> result = jsonUtils.fromJson(pending.getResultJson(), Map.class);
            if (result == null || !Boolean.TRUE.equals(result.get("needFitDecision"))) {
                return null;
            }
            Object dayFit = result.get("dayFit");
            if (dayFit instanceof Map<?, ?> m) {
                @SuppressWarnings("unchecked")
                Map<String, Object> cast = (Map<String, Object>) m;
                return cast;
            }
            return null;
        } catch (Exception e) {
            log.warn("解析 dayFit 失败: err={}", e.toString());
            return null;
        }
    }

    /** 在服务端存下的替换候选里按名字精确命中一条 */
    private Map<String, Object> findReplaceCandidate(Map<String, Object> dayFit, String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        Object list = dayFit.get("replaceCandidates");
        if (list instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof Map<?, ?> m && name.trim().equals(String.valueOf(m.get("name")))) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> c = (Map<String, Object>) m;
                    return c;
                }
            }
        }
        return null;
    }

    /**
     * 「仍要放入」的落地回复：在落地摘要之外，如实报告当天排到了几点。
     *
     * <p>用户选了"仍要放入"就意味着接受顺延，但接受的前提是知情 ——
     * 超过 21:00 的舒适上限也要说出来，并给一个"之后可以再让我调整"的台阶。
     */
    private static String insertReply(Map<String, Object> intent, Map<String, Object> applied, boolean ok) {
        if (!ok) {
            return buildReply(intent, applied, false, false);
        }
        Object summary = applied.get("summary");
        String base = summary == null || String.valueOf(summary).isBlank()
                ? "已更新行程" : String.valueOf(summary);
        Object dayEnd = applied.get("dayEnd");
        if (dayEnd != null && isPastWindow(String.valueOf(dayEnd))) {
            return base + "。当天会排到 " + dayEnd + "，超过 21:00 的舒适上限，之后可以让我再调整。";
        }
        return base + "。";
    }

    /** HH:mm 是否晚于 21:00（零填充字符串可直接比较） */
    private static boolean isPastWindow(String clock) {
        return clock.compareTo("21:00") > 0;
    }

    private static Integer intOf(Object v) {
        return v instanceof Number n ? n.intValue() : null;
    }

    private static Double numOf(Object v) {
        return v instanceof Number n ? n.doubleValue() : null;
    }

    /**
     * 点选之后的回复文案。
     *
     * <p>对话点选要多说一句"加在了第几天"：用户只说「推荐一个博物馆」，加到哪天
     * 是系统替他决定的 —— 替他决定了就得如实告诉他，否则他翻行程时会对不上。
     */
    private static String replyAfterPick(Map<String, Object> intent, Map<String, Object> applied,
                                         boolean ok, boolean chatPick, Integer pickedDay) {
        if (chatPick && ok) {
            Object summary = applied.get("summary");
            String base = summary == null || String.valueOf(summary).isBlank()
                    ? "已更新行程" : String.valueOf(summary);
            if (pickedDay == null) {
                return base + "。";
            }
            String dayMark = "第 " + pickedDay + " 天";
            // v1.48.0 起落地侧摘要自带落点（「新增了 X，放在第 2 天 14:30」），
            // 那就只补一句为什么挑这天；否则按旧文案"加在了第 N 天"说全
            return base.contains(dayMark)
                    ? base + "（这天安排最松）。"
                    : base + "，加在了" + dayMark + "（这天安排最松）。";
        }
        return buildReply(intent, applied, ok, false);
    }

    /** 当前行程里安排最松的一天（对话推荐点选后的默认落点）；没有活动时返回 null */
    private Integer leastLoadedDay(String tripId) {
        Trip trip = tripRepository.selectById(tripId);
        if (trip == null) {
            return null;
        }
        int day = DayLoadRules.leastLoadedDay(currentActivities(trip));
        return day < 0 ? null : day;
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
        if (ok) {
            assistantMemoryService.recordAction(
                    userId, tripId, assistant.getId(), intent, applied);
        }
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

    /**
     * 用户问「你记得我改过什么」/「清除记忆」时的确定性回复（v1.55.0）。
     *
     * <p>返回 null 表示这句话不是记忆指令，继续走原有的意图解析/对话链路。
     * 问句判据故意收得比较窄：像「你记得把故宫换成颐和园吗」这种带改稿动作的句子
     * 仍然要交给意图解析，不能被记忆问答截胡。
     */
    private Map<String, Object> memoryReply(String userId, String tripId, String message) {
        // 「不要清除记忆」别掉进改稿解析，最后回一句「没找到清除记忆」；明确告知会保留
        if (isNegatedClearMemoryCommand(message)) {
            Map<String, Object> insight = new LinkedHashMap<>();
            insight.put("kind", "memory_keep");
            insight.put("reply", "好的，这趟行程的记忆会保留。");
            return insight;
        }
        if (isClearMemoryCommand(message)) {
            int cleared = assistantMemoryService.clear(userId, tripId);
            Map<String, Object> insight = new LinkedHashMap<>();
            insight.put("kind", "memory_forget");
            insight.put("cleared", cleared);
            insight.put("reply", cleared > 0
                    ? "已清空这趟行程的 " + cleared + " 条改动记忆。之后我不会再引用之前的改动。"
                    : "这趟行程还没有可清除的改动记忆。");
            return insight;
        }
        if (!isMemoryQuestion(message)) {
            return null;
        }

        List<AssistantMemory> recent = assistantMemoryService.list(userId, tripId);
        Map<String, Object> insight = new LinkedHashMap<>();
        insight.put("kind", "memory");
        insight.put("count", recent.size());
        if (recent.isEmpty()) {
            insight.put("reply", "目前还没有记住任何改动。你让我改行程后，我会把成功的改动记下来。");
            return insight;
        }

        int shown = Math.min(recent.size(), AssistantMemoryService.PROMPT_LIMIT);
        StringBuilder reply = new StringBuilder("我记得你在这趟行程里做过 ")
                .append(recent.size()).append(" 次改动");
        reply.append(recent.size() > shown ? "，最近 " + shown + " 次是：" : "：");
        // recent 是新→旧；回复按发生顺序（旧→新）列，读起来像一条时间线
        for (int i = shown - 1; i >= 0; i--) {
            reply.append('\n').append(shown - i).append(". ").append(recent.get(i).getContent());
        }
        insight.put("reply", reply.toString());
        return insight;
    }

    private static boolean isClearMemoryCommand(String message) {
        String m = message.replaceAll("\\s+", "");
        if (m.isEmpty()) {
            return false;
        }
        // 「不要清除记忆」「别删掉记忆」这类否定句不能触发删除
        boolean negated = m.contains("不要") || m.contains("别")
                || m.contains("不用") || m.contains("不想");
        boolean explicit = !negated && (m.contains("清除") || m.contains("清空")
                || m.contains("删掉") || m.contains("删除"))
                && (m.contains("记忆") || m.contains("改动") || m.contains("改过"));
        boolean forget = !negated && (m.contains("忘掉") || m.contains("忘记"))
                && (m.contains("记忆") || m.contains("之前的改动")
                || m.contains("历史改动") || m.contains("改过什么"));
        return explicit || forget;
    }

    private static boolean isNegatedClearMemoryCommand(String message) {
        String m = message.replaceAll("\\s+", "");
        boolean negated = m.contains("不要") || m.contains("别")
                || m.contains("不用") || m.contains("不想");
        boolean clear = (m.contains("清除") || m.contains("清空")
                || m.contains("删掉") || m.contains("删除") || m.contains("忘掉") || m.contains("忘记"))
                && (m.contains("记忆") || m.contains("改动") || m.contains("改过"));
        return negated && clear;
    }

    private static boolean isMemoryQuestion(String message) {
        String m = message.replaceAll("\\s+", "");
        boolean asks = m.contains("记得") || m.contains("记忆")
                || m.contains("改过什么") || m.contains("改了什么")
                || m.contains("改过哪些") || m.contains("做了什么")
                || m.contains("历史改动") || m.contains("之前的改动")
                || m.contains("上次改");
        boolean question = m.contains("吗") || m.contains("什么") || m.contains("哪些")
                || m.contains("多少") || m.contains("看看") || m.contains("查看")
                || m.contains("说说") || m.contains("没有") || m.contains("？") || m.contains("?");
        if (!asks || !question) {
            return false;
        }
        // 带具体改稿动作的句子优先当指令执行，例如「你记得把故宫换成颐和园吗」
        boolean edit = m.contains("换成") || m.contains("换到") || m.contains("改成")
                || m.contains("删掉") || m.contains("删除") || m.contains("加个")
                || m.contains("加上") || m.contains("移到") || m.contains("挪到")
                || m.contains("调整") || m.contains("提前") || m.contains("推迟")
                || m.contains("撤销");
        return !edit || m.contains("改过什么") || m.contains("改了什么")
                || m.contains("改过哪些") || m.contains("做了什么");
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 请 plan-service 把自然语言收敛成结构化意图。
     *
     * <p>解析不出来时返回一个 {@code action} 为空的意图，而不是 null ——
     * 返回 null 会让下游各自判空，迟早漏一处。
     */
    private Map<String, Object> parseIntent(Trip trip, String userId, String message,
                                            List<Map<String, Object>> history) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("rawInput", message);
        request.put("city", cityOf(trip));
        request.put("activities", slimForPrompt(currentActivities(trip)));
        // 带历史是「把它删了」这类指代能不能接上的分界线（v1.45.0）
        request.put("history", history == null ? List.of() : history);
        // 记忆让「把刚才那个改回来」有上下文可指（v1.55.0）
        request.put("memories", assistantMemoryService.promptLines(userId, trip.getId()));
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

    /**
     * 当前版本的完整活动列表。
     *
     * <p><b>必须返回完整字段</b>：负荷计算（{@code leastLoadedDay}）要读
     * {@code duration_min} / {@code travel_duration_min}。早先这里为了省 token 直接返回
     * 只含 {@code day}+{@code poi_name} 的瘦身列表，结果算负荷时缺失的时长被默认值顶上，
     * 每天算出来一样重，「挑最松的一天」静默退化成「挑项最少的那天」——
     * 实测把推荐加到了游览时长最满的那天。瘦身只在拼提示词那一处做
     * （见 {@link #slimForPrompt}）。
     */
    private List<Map<String, Object>> currentActivities(Trip trip) {
        if (trip.getCurrentVersionId() == null) {
            return List.of();
        }
        TripVersion version = versionRepository.findById(trip.getCurrentVersionId());
        if (version == null || version.getActivities() == null || version.getActivities().isBlank()) {
            return List.of();
        }
        List<Map<String, Object>> acts = jsonUtils.fromJson(version.getActivities(), List.class);
        return acts == null ? List.of() : acts;
    }

    /**
     * 只留提示词需要的字段：整份活动 JSON 有十几个字段，全塞进去纯属浪费 token。
     *
     * <p>瘦身<b>只能</b>用在拼提示词这一处 —— 任何要算账的地方都得用完整列表。
     */
    private static List<Map<String, Object>> slimForPrompt(List<Map<String, Object>> acts) {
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
        Object sourceDay = intent.get("sourceDay");
        if (sourceDay instanceof Number n) {
            cmd.setSourceDay(n.intValue());
        }
        Object dur = intent.get("durationMin");
        if (dur instanceof Number n) {
            cmd.setDurationMin(n.intValue());
        }
        Object shift = intent.get("shiftMin");
        if (shift instanceof Number n) {
            cmd.setShiftMin(n.intValue());
        }
        Object version = intent.get("versionNum");
        if (version instanceof Number n) {
            cmd.setVersionNum(n.intValue());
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
            String m = String.valueOf(message);
            // needChoice / needFitDecision 的 message 本身就是可操作的下一步（「点一个就行」
            // 「可以替换一个安排，或直接仍要放入」），再接「换个说法再试试？」会拼成病句
            if (Boolean.TRUE.equals(applied.get("needChoice"))
                    || Boolean.TRUE.equals(applied.get("needFitDecision"))) {
                return m;
            }
            // 落地侧的原因常常是一个完整的句子（「第 2 天还没有安排任何活动」），
            // 直接接上后缀会拼成「…没有安排任何活动换个说法再试试？」这种病句
            String tail = "换个说法再试试？";
            char last = m.charAt(m.length() - 1);
            boolean closed = last == '。' || last == '！' || last == '？' || last == '.' || last == '!';
            return closed ? m + tail : m + "。" + tail;
        }
        if (summary != null && !summary.isBlank()) {
            return "理解为：" + summary + "，但这次没能落地。换个说法再试试？";
        }
        return "没太理解这句话，可以说说想改哪个景点吗？";
    }
}
