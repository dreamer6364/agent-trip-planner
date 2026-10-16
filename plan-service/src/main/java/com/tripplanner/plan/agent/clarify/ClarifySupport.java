package com.tripplanner.plan.agent.clarify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.common.util.NameNormalizer;
import com.tripplanner.plan.dto.request.ClarifyAnswer;
import com.tripplanner.plan.dto.request.ClarifyRequest;
import com.tripplanner.plan.dto.response.ClarifyCandidate;
import com.tripplanner.plan.dto.response.ClarifyQuestion;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 模糊需求澄清的纯逻辑层（v1.39.0）。
 *
 * <p>这里刻意不引任何 Spring 依赖、不发网络请求，全部是「输入 → 输出」的纯函数，
 * 这样每条规则都能在单测里被真实执行（而不是扫源码文本证明）。
 * {@link PoiClarifyService} 负责编排 LLM / POI 调用，再调这里做解析与收敛。
 *
 * <h3>为什么"解析"要单独成类</h3>
 * LLM 的输出不可信：它可能裹 markdown 代码围栏、可能在 JSON 前后加寒暄、
 * 可能把数字写成字符串、可能给一个根本不存在的字段名。把这些脏活集中在
 * 一处，既方便测试，也避免多处各解析一遍（各抄一遍必漏一遍）。
 */
public final class ClarifySupport {

    private ClarifySupport() {
    }

    /** 候选数量上限：再多用户也看不过来，而且每一条都要花一次 POI 回填 */
    public static final int MAX_CANDIDATES = 10;
    public static final int DEFAULT_CANDIDATES = 6;
    /** 单个候选停留时长的兜底值（分钟） */
    public static final int DEFAULT_DURATION_MIN = 90;
    /** 澄清问题数量上限：一轮问太多等于没问 */
    public static final int MAX_QUESTIONS = 3;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Pattern FENCE = Pattern.compile("^\\s*```(?:json)?\\s*|\\s*```\\s*$");

    // ---------------------------------------------------------------- 提示词

    /**
     * 构造澄清提示词。
     *
     * <p>多轮的关键在这里：轮次大于 1 时，把用户已选的景点、已作答的问题
     * 原样写进提示词，LLM 才知道要"在此基础上收窄"，而不是从头再猜一遍。
     */
    public static String buildPrompt(ClarifyRequest request) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是旅行需求澄清助手。用户给了一句模糊的旅行需求，你的任务是把它摊开成可选择的选项。\n\n");

        sb.append("【用户需求】\n").append(nvl(request.getRawInput())).append("\n\n");

        sb.append("【已知上下文】\n");
        sb.append("- 目的地城市：").append(blank(request.getCity()) ? "（未给出，请从需求推断）" : request.getCity()).append('\n');
        sb.append("- 出行时间：").append(blank(request.getTimeStart()) ? "未给出" : request.getTimeStart())
                .append(" ~ ").append(blank(request.getTimeEnd()) ? "未给出" : request.getTimeEnd()).append('\n');
        sb.append("- 交通方式：").append(blank(request.getTransportMode()) ? "未给出" : request.getTransportMode()).append('\n');
        sb.append("- 节奏偏好：").append(blank(request.getPace()) ? "未给出" : request.getPace()).append('\n');

        int round = request.getRound() == null || request.getRound() < 1 ? 1 : request.getRound();
        if (round > 1) {
            sb.append("- 当前是第 ").append(round).append(" 轮澄清：用户已经看过之前的候选并作出了选择/补充，请**在此基础上收窄**，").append("不要从头重新理解需求。\n");
        }

        List<String> selected = nonEmpty(request.getSelected());
        if (!selected.isEmpty()) {
            sb.append("\n【用户已选中的景点】（这些是用户明确要去的，新候选应与之搭配，不要重复推荐）\n");
            for (String s : selected) {
                sb.append("- ").append(s).append('\n');
            }
        }

        List<ClarifyAnswer> answers = request.getAnswers() == null ? List.of() : request.getAnswers();
        List<ClarifyAnswer> real = new ArrayList<>();
        for (ClarifyAnswer a : answers) {
            if (a != null && (!blank(a.getFreeText()) || !blank(a.getChoice()))) {
                real.add(a);
            }
        }
        if (!real.isEmpty()) {
            sb.append("\n【用户对本轮问题的回答/补充】\n");
            for (ClarifyAnswer a : real) {
                String text = blank(a.getFreeText()) ? a.getChoice() : a.getFreeText();
                sb.append("- ").append(blank(a.getPrompt()) ? a.getQuestionId() : a.getPrompt())
                        .append("：").append(text).append('\n');
            }
        }

        List<String> exclude = nonEmpty(request.getExclude());
        if (!exclude.isEmpty()) {
            sb.append("\n【禁止再出现的景点】（用户点了“换一批”，这些名字绝对不能再出现在 candidates 里）\n");
            for (String e : exclude) {
                sb.append("- ").append(e).append('\n');
            }
        }

        int limit = clampLimit(request.getLimit());

        sb.append("\n【输出要求】\n");
        sb.append("1. 候选景点 ").append(limit).append(" 个：必须是上述城市**真实存在**的地点，禁止编造不存在的景点名。\n");
        sb.append("2. 候选的 reason 必须说清“为什么它符合用户那句模糊描述”，只给名字等于让用户盲选。\n");
        sb.append("3. 澄清问题 2~").append(MAX_QUESTIONS).append(" 个：只问能显著收窄结果的问题；每问给 2~4 个预设选项。\n");
        sb.append("4. 若信息仍然不足，把缺什么写进 missing。\n\n");

        sb.append("【严格只输出如下 JSON，不要任何解释文字、不要 markdown 代码围栏】\n");
        sb.append("{\n");
        sb.append("  \"city\": \"城市名\",\n");
        sb.append("  \"summary\": \"一句话说明你理解的用户想要什么\",\n");
        sb.append("  \"slots\": {\"theme\": \"主题\", \"pace\": \"节奏\", \"companion\": \"同行人\", \"budget\": \"预算\"},\n");
        sb.append("  \"missing\": [\"还缺的信息\"],\n");
        sb.append("  \"candidates\": [{\"name\": \"景点名\", \"category\": \"类别\", \"reason\": \"推荐理由\", \"tags\": [\"标签\"], \"durationMin\": 90}],\n");
        sb.append("  \"questions\": [{\"id\": \"q1\", \"prompt\": \"问题\", \"options\": [\"选项A\", \"选项B\"]}]\n");
        sb.append("}\n");
        return sb.toString();
    }

    // ---------------------------------------------------------------- JSON 解析

    /**
     * 从 LLM 输出里抠出第一个完整的 JSON 对象。
     *
     * <p>LLM 常见输出形态全部要覆盖：带 ```json 围栏、前后夹带寒暄、直接就是 JSON。
     * 括号计数必须跳过字符串内部的花括号（否则 reason 里写个 "{" 就断掉）。
     *
     * @return 解析出的节点；无法解析时返回 null（调用方据此走降级）
     */
    public static JsonNode extractJsonObject(String text) {
        if (blank(text)) {
            return null;
        }
        String stripped = stripFence(text);
        JsonNode direct = tryParse(stripped);
        if (direct != null) {
            return direct;
        }
        String sliced = sliceFirstObject(stripped);
        return sliced == null ? null : tryParse(sliced);
    }

    static String stripFence(String text) {
        String s = FENCE.matcher(text).replaceAll("");
        return s.trim();
    }

    /**
     * 用括号计数切出第一个 JSON 对象；引号内的括号不计数，支持转义引号。
     */
    static String sliceFirstObject(String text) {
        int start = text.indexOf('{');
        if (start < 0) {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\') {
                escaped = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
                continue;
            }
            if (inString) {
                continue;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return text.substring(start, i + 1);
                }
            }
        }
        return null;
    }

    private static JsonNode tryParse(String s) {
        try {
            JsonNode node = MAPPER.readTree(s);
            return (node == null || node.isMissingNode() || !node.isObject()) ? null : node;
        } catch (Exception e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- 节点 → DTO

    /** 解析候选数组；脏数据（缺名、重复、超限）在这里一次性收敛 */
    public static List<ClarifyCandidate> parseCandidates(JsonNode root, int limit) {
        List<ClarifyCandidate> out = new ArrayList<>();
        if (root == null) {
            return out;
        }
        JsonNode arr = root.get("candidates");
        if (arr == null || !arr.isArray()) {
            return out;
        }
        int cap = clampLimit(limit);
        for (JsonNode n : arr) {
            if (out.size() >= cap) {
                break;
            }
            String name = textOf(n, "name");
            if (name.isEmpty()) {
                continue;
            }
            ClarifyCandidate c = new ClarifyCandidate();
            c.setName(name);
            c.setCategory(defaultIfBlank(textOf(n, "category"), "scenic"));
            c.setReason(defaultIfBlank(textOf(n, "reason"), "符合你的需求描述"));
            c.setTags(parseTags(n.get("tags")));
            c.setDurationMin(Clamp.intOr(n.get("durationMin"), DEFAULT_DURATION_MIN, 10, 24 * 60));
            c.setSource("llm");
            c.setId("c" + out.size());
            out.add(c);
        }
        return out;
    }

    public static List<ClarifyQuestion> parseQuestions(JsonNode root) {
        List<ClarifyQuestion> out = new ArrayList<>();
        if (root == null) {
            return out;
        }
        JsonNode arr = root.get("questions");
        if (arr == null || !arr.isArray()) {
            return out;
        }
        for (JsonNode n : arr) {
            if (out.size() >= MAX_QUESTIONS) {
                break;
            }
            String prompt = textOf(n, "prompt");
            if (prompt.isEmpty()) {
                continue;
            }
            ClarifyQuestion q = new ClarifyQuestion();
            q.setId(defaultIfBlank(textOf(n, "id"), "q" + (out.size() + 1)));
            q.setPrompt(prompt);
            q.setOptions(parseOptions(n.get("options")));
            q.setAllowFreeText(true);
            out.add(q);
        }
        return out;
    }

    public static Map<String, Object> parseSlots(JsonNode root) {
        Map<String, Object> slots = new LinkedHashMap<>();
        if (root == null) {
            return slots;
        }
        JsonNode node = root.get("slots");
        if (node == null || !node.isObject()) {
            return slots;
        }
        node.fields().forEachRemaining(e -> {
            JsonNode v = e.getValue();
            if (v == null || v.isNull()) {
                return;
            }
            if (v.isTextual()) {
                String s = v.asText().trim();
                if (!s.isEmpty()) {
                    slots.put(e.getKey(), s);
                }
            } else if (v.isNumber()) {
                slots.put(e.getKey(), v.numberValue());
            } else if (v.isBoolean()) {
                slots.put(e.getKey(), v.booleanValue());
            } else if (v.isArray()) {
                List<String> items = new ArrayList<>();
                v.forEach(i -> {
                    if (i.isTextual() && !i.asText().isBlank()) {
                        items.add(i.asText().trim());
                    }
                });
                if (!items.isEmpty()) {
                    slots.put(e.getKey(), items);
                }
            }
        });
        return slots;
    }

    public static List<String> parseMissing(JsonNode root) {
        List<String> out = new ArrayList<>();
        if (root == null) {
            return out;
        }
        JsonNode arr = root.has("missing") ? root.get("missing") : root.get("missingSlots");
        if (arr == null || !arr.isArray()) {
            return out;
        }
        arr.forEach(n -> {
            if (n.isTextual() && !n.asText().isBlank()) {
                out.add(n.asText().trim());
            }
        });
        return out;
    }

    // ---------------------------------------------------------------- 收敛规则

    /**
     * 去重 + 排除 + 截断。
     *
     * <p>排除比较必须走 {@link #normalizeName(String)}：LLM 常常把同一个地方写成
     * "西湖风景区" 和 "西湖"，逐字比较等于没排除，用户点"换一批"会看到同一个景点变个名字回来。
     */
    public static List<ClarifyCandidate> dedupeExclude(List<ClarifyCandidate> input,
                                                       Collection<String> exclude,
                                                       int limit) {
        List<ClarifyCandidate> out = new ArrayList<>();
        if (input == null) {
            return out;
        }
        Set<String> banned = new LinkedHashSet<>();
        if (exclude != null) {
            for (String e : exclude) {
                String k = normalizeName(e);
                if (!k.isEmpty()) {
                    banned.add(k);
                }
            }
        }
        Set<String> seen = new LinkedHashSet<>();
        int cap = clampLimit(limit);
        for (ClarifyCandidate c : input) {
            if (c == null || blank(c.getName())) {
                continue;
            }
            String key = normalizeName(c.getName());
            if (key.isEmpty() || banned.contains(key) || !seen.add(key)) {
                continue;
            }
            out.add(c);
            if (out.size() >= cap) {
                break;
            }
        }
        return out;
    }

    /**
     * 名称归一化，用于"是不是同一个地方"的比较。
     *
     * <p>口径统一下沉到 {@link com.tripplanner.common.util.NameNormalizer}，
     * 与行程落库前的清洗（{@code ItinerarySanitizer}）共用同一套规则，
     * 避免"弹窗里没去重、进了行程却因为字面不同又排一次"的漂移。
     */
    public static String normalizeName(String name) {
        return NameNormalizer.normalizeName(name);
    }

    /**
     * 把"用户描述里已经点名过的景点"从候选里剔除。
     *
     * <p>用户写"我想去西湖和故宫"，澄清若再把西湖/故宫当候选列一遍就是废话，
     * 而且会让用户误以为还能再选一次、最终行程里排重。比较走归一化：
     * 描述里写"西湖"，候选"西湖风景区"也一并剔掉（两者是同一个人去的同一个湖）。
     *
     * @param input    候选（可为 null）
     * @param rawInput 用户原始描述（空则原样返回，不剔除）
     * @return 剔除已点名景点后的列表
     */
    public static List<ClarifyCandidate> excludeMentionedByText(List<ClarifyCandidate> input, String rawInput) {
        List<ClarifyCandidate> out = new ArrayList<>();
        if (input == null) {
            return out;
        }
        if (blank(rawInput)) {
            return new ArrayList<>(input);
        }
        String haystack = normalizeName(rawInput);
        for (ClarifyCandidate c : input) {
            if (c == null || blank(c.getName())) {
                continue;
            }
            String key = normalizeName(c.getName());
            // 过短的 key（如单字）容易在长描述里误命中，放过
            if (key.length() >= 2 && haystack.contains(key)) {
                continue;
            }
            out.add(c);
        }
        return out;
    }

    /**
     * 用高德 POI 结果回填候选的坐标/地址/评分/时长。
     *
     * <p>只有真的匹配上才置 {@code poiMatched=true} —— LLM 编出来的名字回填不上，
     * 前端据此不展示"在地图上看"，避免把用户导航到一个不存在的地点。
     */
    public static void applyPoiDetail(ClarifyCandidate candidate, Map<String, Object> poi) {
        if (candidate == null || poi == null || poi.isEmpty()) {
            return;
        }
        Object lat = poi.get("lat");
        Object lng = poi.get("lng");
        if (lat instanceof Number && lng instanceof Number) {
            candidate.setLat(((Number) lat).doubleValue());
            candidate.setLng(((Number) lng).doubleValue());
        } else {
            // 没有坐标的 POI 对本功能没有意义（无法估算路途时间），视为未匹配
            return;
        }
        String address = poi.get("address") == null ? null : String.valueOf(poi.get("address")).trim();
        if (!address.isEmpty()) {
            candidate.setAddress(address);
        }
        Object rating = poi.get("rating");
        if (rating instanceof Number r && r.doubleValue() > 0) {
            candidate.setRating(r.doubleValue());
        }
        Object duration = poi.get("preferredDurationMin");
        if (duration instanceof Number d && d.intValue() > 0) {
            candidate.setDurationMin(d.intValue());
        }
        // type 字段缺失是常态（高德部分 POI 不回类别）；判空漏了会在这里 NPE，
        // 异常冒泡到 enrichWithPoi 被逐条 catch 吞掉 —— 表现为"候选莫名其妙没有坐标"
        String type = poi.get("type") == null ? null : String.valueOf(poi.get("type")).trim();
        if (type != null && !type.isEmpty() && !"scenic".equalsIgnoreCase(candidate.getCategory())) {
            candidate.setCategory(type);
        }
        candidate.setPoiMatched(true);
    }

    // ---------------------------------------------------------------- 降级

    /**
     * 降级路径的关键词抽取：从模糊描述里挑出最像地点/主题的片段。
     *
     * <p>目标是"LLM 挂了也别让用户对着空面板"——用这些词直接打 POI 搜索，
     * 拿真实存在的地点当候选，质量不如 LLM 但不会编造。
     */
    public static List<String> fallbackKeywords(String rawInput) {
        List<String> out = new ArrayList<>();
        if (blank(rawInput)) {
            return out;
        }
        // 按常见分隔符切开，剔除过短与明显的语气片段
        String[] parts = rawInput.split("[，,。；;、\\n\\r\\t!！?？\\s]+");
        for (String p : parts) {
            String s = p.trim();
            if (s.length() < 2 || s.length() > 12) {
                continue;
            }
            if (STOPWORDS.contains(s)) {
                continue;
            }
            out.add(s);
            if (out.size() >= 4) {
                break;
            }
        }
        return out;
    }

    /** 降级时给的通用澄清问题：虽然不如 LLM 针对性，但比没有强 */
    public static List<ClarifyQuestion> defaultQuestions() {
        ClarifyQuestion pace = new ClarifyQuestion();
        pace.setId("q-pace");
        pace.setPrompt("这趟行程希望的节奏是？");
        pace.setOptions(List.of("紧凑，多看几个点", "适中，留点弹性", "轻松，宁可少看"));

        ClarifyQuestion companion = new ClarifyQuestion();
        companion.setId("q-companion");
        companion.setPrompt("大概和谁一起去？");
        companion.setOptions(List.of("一个人", "情侣/朋友", "带老人或小孩", "多人团队"));

        ClarifyQuestion budget = new ClarifyQuestion();
        budget.setId("q-budget");
        budget.setPrompt("预算方面更接近哪种？");
        budget.setOptions(List.of("能省则省", "正常消费", "品质优先"));

        return List.of(pace, companion, budget);
    }

    /** 这些片段语义上是语气词而非关键词，降级时不该拿去查 POI */
    private static final Set<String> STOPWORDS = Set.of(
            "我想", "想要", "希望", "打算", "想去", "喜欢", "比较", "有点", "一些", "那种",
            "可以", "最好", "不要", "不想", "有没有", "推荐", "安排", "计划", "一趟", "附近");

    // ---------------------------------------------------------------- 小工具

    public static int clampLimit(Integer limit) {
        if (limit == null || limit <= 0) {
            return DEFAULT_CANDIDATES;
        }
        return Math.min(limit, MAX_CANDIDATES);
    }

    public static boolean blank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }

    private static String defaultIfBlank(String s, String fallback) {
        return blank(s) ? fallback : s.trim();
    }

    private static String textOf(JsonNode node, String field) {
        if (node == null) {
            return "";
        }
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return "";
        }
        return v.isTextual() ? v.asText().trim() : v.asText().trim();
    }

    private static List<String> parseTags(JsonNode arr) {
        List<String> out = new ArrayList<>();
        if (arr == null || !arr.isArray()) {
            return out;
        }
        arr.forEach(n -> {
            if (n.isTextual() && !n.asText().isBlank()) {
                out.add(n.asText().trim());
            }
        });
        return out;
    }

    private static List<String> parseOptions(JsonNode arr) {
        return parseTags(arr);
    }

    private static List<String> nonEmpty(List<String> list) {
        List<String> out = new ArrayList<>();
        if (list == null) {
            return out;
        }
        for (String s : list) {
            if (!blank(s)) {
                out.add(s.trim());
            }
        }
        return out;
    }

    /** 数值钳制：LLM 常把时长写成字符串或给离谱的值 */
    static final class Clamp {
        static int intOr(JsonNode node, int fallback, int min, int max) {
            int v = fallback;
            if (node != null && !node.isNull()) {
                if (node.isNumber()) {
                    v = node.asInt();
                } else if (node.isTextual()) {
                    try {
                        v = Integer.parseInt(node.asText().trim());
                    } catch (NumberFormatException ignored) {
                        v = fallback;
                    }
                }
            }
            return Math.max(min, Math.min(v, max));
        }
    }
}
