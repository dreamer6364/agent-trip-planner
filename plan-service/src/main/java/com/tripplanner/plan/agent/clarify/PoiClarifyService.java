package com.tripplanner.plan.agent.clarify;

import com.fasterxml.jackson.databind.JsonNode;
import com.tripplanner.plan.agent.ZhipuChatModel;
import com.tripplanner.plan.dto.request.ClarifyRequest;
import com.tripplanner.plan.dto.response.ClarifyCandidate;
import com.tripplanner.plan.dto.response.ClarifyResponse;
import com.tripplanner.plan.service.PoiSearchService;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 模糊需求澄清服务（v1.39.0）。
 *
 * <p>编排顺序：拼提示词 → 问 LLM → 解析 → 去重排除 → 用高德 POI 回填坐标 → 还空就降级。
 * 所有"这一步该怎么做"的规则都在 {@link ClarifySupport}，这里只负责调外部依赖。
 *
 * <h3>降级必须存在，不能只是 catch 了日志</h3>
 * LLM 会超时、会被限流、可能根本没配 key。若失败就直接返回空面板，用户会认为
 * 功能坏了。降级路径用 POI 搜索拿真实存在的地点当候选 —— 候选质量下降，但功能没断，
 * 且 {@code fallback=true} 会如实告诉前端，由前端决定要不要给用户提示。
 */
@Slf4j
@Service
public class PoiClarifyService {

    private final PoiSearchService poiSearchService;

    @Value("${zhipu.api-key:${llm.api-key:}}")
    private String apiKey;

    @Value("${zhipu.model:${llm.model:glm-4.5-flash}}")
    private String model;

    @Value("${zhipu.base-url:${llm.base-url:https://open.bigmodel.cn/api/paas/v4}}")
    private String baseUrl;

    /** 澄清是交互中的动作，超时要比离线规划短得多（用户还在等） */
    @Value("${plan.clarify.timeout-seconds:60}")
    private int timeoutSeconds;

    @Value("${plan.clarify.temperature:0.7}")
    private double temperature;

    @Value("${plan.clarify.max-tokens:2048}")
    private int maxTokens;

    /** POI 回填并行度：每个候选都要查一次高德，串行 6 次会让用户等太久 */
    private final ExecutorService poiExecutor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "clarify-poi");
        t.setDaemon(true);
        return t;
    });

    public PoiClarifyService(PoiSearchService poiSearchService) {
        this.poiSearchService = poiSearchService;
    }

    @PreDestroy
    void shutdownPool() {
        poiExecutor.shutdownNow();
    }

    /**
     * 澄清一轮。
     *
     * @return 永不返回 null；{@code success=false} 表示连降级都没给出候选
     */
    public ClarifyResponse clarify(ClarifyRequest request) {
        int round = request.getRound() == null || request.getRound() < 1 ? 1 : request.getRound();
        int limit = ClarifySupport.clampLimit(request.getLimit());

        ClarifyResponse response = new ClarifyResponse();
        response.setRound(round);
        response.setCity(request.getCity());

        if (ClarifySupport.blank(request.getRawInput())) {
            response.setSuccess(false);
            response.setNotice("需求描述不能为空");
            return response;
        }

        // 即便用户没填「目的城市」框、LLM 也失败，也要尽量从描述里认出城市，
        // 否则降级用的 POI 搜索无的放矢、一个候选都给不出（现象就是"模糊输入却不弹窗"）。
        String resolvedCity = ClarifySupport.blank(request.getCity())
                ? ClarifySupport.extractCity(request.getRawInput())
                : request.getCity();
        if (ClarifySupport.blank(request.getCity()) && !ClarifySupport.blank(resolvedCity)) {
            request.setCity(resolvedCity); // 让提示词也带上推断出的城市
        }

        // ---- 1) LLM 主路径 ----
        List<ClarifyCandidate> candidates = new ArrayList<>();
        String notice = null;
        try {
            ClarifyResponse llm = callLlm(request, round, limit);
            if (llm != null) {
                candidates.addAll(llm.getCandidates());
                response.setSummary(llm.getSummary());
                response.setSlots(llm.getSlots());
                response.setMissingSlots(llm.getMissingSlots());
                response.setQuestions(llm.getQuestions());
                if (ClarifySupport.blank(response.getCity()) && !ClarifySupport.blank(llm.getCity())) {
                    response.setCity(llm.getCity());
                }
            } else {
                notice = "大模型未返回可解析的结果";
            }
        } catch (Exception e) {
            log.warn("澄清调用大模型失败，转降级路径: rawInput={}, city={}, err={}",
                    request.getRawInput(), request.getCity(), e.toString());
            notice = "大模型不可用（" + e.getClass().getSimpleName() + "）";
        }

        // LLM 没给出城市时，用从文本提取的城市兜底，保证后续 POI 搜索/降级有的放矢
        if (ClarifySupport.blank(response.getCity()) && !ClarifySupport.blank(resolvedCity)) {
            response.setCity(resolvedCity);
        }

        // ---- 2) 兜底补足：LLM 给的候选不足，用 POI 补齐到 limit ----
        boolean usedFallbackPool = false;
        if (candidates.size() < limit) {
            List<ClarifyCandidate> filled = fillFromPoi(request, response.getCity(), candidates, limit);
            if (!filled.isEmpty()) {
                candidates.addAll(filled);
                usedFallbackPool = true;
            }
        }

        // ---- 3) 去重/排除/截断（LLM 与 POI 两路合并后仍要再收敛一次） ----
        List<String> exclude = request.getExclude() == null ? List.of() : request.getExclude();
        candidates = ClarifySupport.dedupeExclude(candidates, exclude, limit);

        // ---- 4) POI 回填坐标/地址/评分 ----
        enrichWithPoi(candidates, response.getCity());

        // ---- 5) 仍然为空 → 降级库 ----
        if (candidates.isEmpty()) {
            List<ClarifyCandidate> degraded = degrade(request, response.getCity(), limit);
            if (!degraded.isEmpty()) {
                candidates.addAll(degraded);
                enrichWithPoi(candidates, response.getCity());
                candidates = ClarifySupport.dedupeExclude(candidates, exclude, limit);
            }
        }

        // ---- 6) 剔除用户描述里已经点名过的景点（"我想去西湖"不必再把西湖列一遍） ----
        if (!candidates.isEmpty()) {
            candidates = ClarifySupport.excludeMentionedByText(candidates, request.getRawInput());
        }

        if (candidates.isEmpty()) {
            response.setSuccess(false);
            response.setFallback(true);
            response.setNotice(notice == null ? "未能生成任何候选，请换一种说法试试" : notice);
            return response;
        }

        response.setCandidates(candidates);
        if (response.getQuestions() == null || response.getQuestions().isEmpty()) {
            response.setQuestions(ClarifySupport.defaultQuestions());
        }
        if (ClarifySupport.blank(response.getSummary())) {
            response.setSummary(summarize(request, candidates));
        }
        // 连高德都拿不到、只能靠内置地标库兜底时，也要如实告诉前端这是离线建议
        boolean usedBuiltin = candidates.stream().anyMatch(c -> "builtin".equals(c.getSource()));
        response.setSuccess(true);
        response.setFallback(notice != null || usedBuiltin);
        if (usedBuiltin && notice == null) {
            response.setNotice("使用离线景点建议，规划时以实际开放情况为准");
        } else {
            response.setNotice(notice);
        }
        if (usedFallbackPool && notice != null) {
            log.info("澄清补齐: POI 补了候选，llmNotice={}", notice);
        }
        return response;
    }

    /**
     * 调 LLM 并解析。抽成独立方法便于单测用 spy 验证"异常能否被转成降级"。
     *
     * @return 解析成功的结果；无 key / 解析失败 / 无候选时返回 null
     */
    ClarifyResponse callLlm(ClarifyRequest request, int round, int limit) {
        if (ClarifySupport.blank(apiKey)) {
            log.warn("未配置 LLM apiKey，澄清走降级路径");
            return null;
        }
        String prompt = ClarifySupport.buildPrompt(request);
        // 澄清是同步交互：单次预算 45s，且不允许重试（否则 2×45s 会超过前端 60s 超时）。
        // 离线规划仍使用默认 2 次重试的构造函数。
        ZhipuChatModel chatModel = new ZhipuChatModel(
                baseUrl, apiKey, model, temperature, maxTokens, Duration.ofSeconds(timeoutSeconds), 1);
        ChatResponse resp = chatModel.chat(ChatRequest.builder()
                .messages(List.of(UserMessage.from(prompt)))
                .build());
        String text = resp == null || resp.aiMessage() == null ? null : resp.aiMessage().text();
        JsonNode root = ClarifySupport.extractJsonObject(text);
        if (root == null) {
            log.warn("澄清返回不可解析: preview={}", preview(text));
            return null;
        }

        ClarifyResponse out = new ClarifyResponse();
        out.setRound(round);
        String city = root.get("city") == null ? null : root.get("city").asText();
        if (!ClarifySupport.blank(city)) {
            out.setCity(city.trim());
        }
        JsonNode summary = root.get("summary");
        if (summary != null && summary.isTextual()) {
            out.setSummary(summary.asText().trim());
        }
        out.setSlots(ClarifySupport.parseSlots(root));
        out.setMissingSlots(ClarifySupport.parseMissing(root));
        out.setCandidates(ClarifySupport.parseCandidates(root, limit));
        out.setQuestions(ClarifySupport.parseQuestions(root));
        if (out.getCandidates().isEmpty()) {
            log.warn("澄清返回无候选: preview={}", preview(text));
            return null;
        }
        return out;
    }

    /** 用 POI 搜索把候选补到 limit 条（LLM 给少了时用） */
    private List<ClarifyCandidate> fillFromPoi(ClarifyRequest request, String city,
                                               List<ClarifyCandidate> existing, int limit) {
        if (ClarifySupport.blank(city)) {
            return List.of();
        }
        int need = limit - existing.size();
        if (need <= 0) {
            return List.of();
        }
        List<Map<String, Object>> pois = poiSearchService.searchCityDiverse(city, need + 4);
        List<ClarifyCandidate> out = new ArrayList<>();
        for (Map<String, Object> poi : pois) {
            if (out.size() >= need) {
                break;
            }
            ClarifyCandidate c = fromPoi(poi);
            if (c != null) {
                out.add(c);
            }
        }
        return out;
    }

    /** 最后的降级：拿 rawInput 里的关键词直接打 POI 搜索 */
    private List<ClarifyCandidate> degrade(ClarifyRequest request, String city, int limit) {
        List<String> keywords = ClarifySupport.fallbackKeywords(request.getRawInput());
        if (keywords.isEmpty() && ClarifySupport.blank(city)) {
            return List.of();
        }
        List<Map<String, Object>> pois = new ArrayList<>();
        if (!keywords.isEmpty()) {
            for (String kw : keywords) {
                pois.addAll(poiSearchService.searchByKeyword(kw, city, 4));
            }
        }
        if (pois.isEmpty() && !ClarifySupport.blank(city)) {
            pois.addAll(poiSearchService.searchCityDiverse(city, limit));
        }
        List<ClarifyCandidate> out = new ArrayList<>();
        for (Map<String, Object> poi : pois) {
            ClarifyCandidate c = fromPoi(poi);
            if (c != null) {
                out.add(c);
                if (out.size() >= limit) {
                    break;
                }
            }
        }
        // 最后兜底：POI 也拿不到（外部服务抖动），用内置地标库给出候选，保证功能不消失
        if (out.isEmpty() && !ClarifySupport.blank(city)) {
            for (String name : ClarifySupport.builtinLandmarks(city)) {
                ClarifyCandidate c = new ClarifyCandidate();
                c.setName(name);
                c.setCategory("scenic");
                c.setReason("该城市代表性景点（离线建议，规划时以实际为准）");
                c.setTags(new ArrayList<>());
                c.setDurationMin(ClarifySupport.DEFAULT_DURATION_MIN);
                c.setSource("builtin");
                out.add(c);
                if (out.size() >= limit) {
                    break;
                }
            }
        }
        return out;
    }

    /** POI 结果 → 候选（降级路径用；reason 只能泛泛而谈，不假装 LLM 读过需求） */
    static ClarifyCandidate fromPoi(Map<String, Object> poi) {
        if (poi == null) {
            return null;
        }
        Object nameObj = poi.get("name");
        String name = nameObj == null ? "" : String.valueOf(nameObj).trim();
        if (name.isEmpty()) {
            return null;
        }
        ClarifyCandidate c = new ClarifyCandidate();
        c.setName(name);
        c.setCategory(poi.get("type") == null ? "scenic" : String.valueOf(poi.get("type")));
        c.setReason("该城市热门地点");
        c.setTags(new ArrayList<>());
        Object d = poi.get("preferredDurationMin");
        c.setDurationMin(d instanceof Number n ? n.intValue() : ClarifySupport.DEFAULT_DURATION_MIN);
        c.setSource("fallback");
        ClarifySupport.applyPoiDetail(c, poi);
        return c;
    }

    /**
     * 并行回填坐标。任一条失败只影响那一条（其余照常带坐标返回），
     * 不允许一次网络抖动把整批候选打回"无坐标"。
     */
    void enrichWithPoi(List<ClarifyCandidate> candidates, String city) {
        if (candidates == null || candidates.isEmpty()) {
            return;
        }
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (ClarifyCandidate c : candidates) {
            futures.add(CompletableFuture.runAsync(() -> {
                try {
                    List<Map<String, Object>> hits = poiSearchService.searchByKeyword(c.getName(), city, 1);
                    if (hits != null && !hits.isEmpty()) {
                        ClarifySupport.applyPoiDetail(c, hits.get(0));
                    }
                } catch (Exception e) {
                    log.debug("候选 POI 回填失败: name={}, err={}", c.getName(), e.toString());
                }
            }, poiExecutor));
        }
        CompletableFuture<Void> all = CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
        try {
            all.get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("候选 POI 回填超时/中断，部分候选将没有坐标: {}", e.toString());
        }
    }

    /** 没有 summary 时的兜底文案：如实说明这是按什么给的，不编造"我理解你…" */
    private String summarize(ClarifyRequest request, List<ClarifyCandidate> candidates) {
        String city = ClarifySupport.blank(request.getCity()) ? "" : request.getCity();
        return (city.isEmpty() ? "" : city + " · ")
                + "按你的描述挑了 " + candidates.size() + " 个候选，可多选，也可直接在下方补充要求";
    }

    private static String preview(String text) {
        if (text == null) {
            return "<null>";
        }
        String s = text.trim();
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }
}
