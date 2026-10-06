package com.tripplanner.plan.agent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.tripplanner.plan.agent.VariantExclusions.isExcludedName;
import static com.tripplanner.plan.agent.VariantExclusions.variantNorm;

/**
 * 负向偏好（avoid）· 纯函数工具集（1.37.0）
 *
 * <p>承载用户「我不喜欢博物馆」「不想逛商场」「避开寺庙」这类表达：既可能是<b>类别</b>
 * （museum/park/temple/shopping/scenic/other），也可能是<b>被点名排除的具体景点</b>。
 * 三道防线共用本对象：</p>
 * <ol>
 *   <li>解析层：不再为该类别生成 place（excluded 优先级的 place 一并转为 avoid）</li>
 *   <li>规划层：提示词硬约束 + 候选池过滤</li>
 *   <li>产出行：清洗/替换 LLM 与兜底重新引入的违例活动</li>
 * </ol>
 *
 * <p>例外（与换版排除同语义）：<b>用户原文点名的地点保留</b>——原文主题优先，
 * 例如「不喜欢博物馆，但必去故宫博物院」时故宫不被清洗。</p>
 *
 * @author TripForge Team
 * @since 1.37.0
 */
public final class AvoidSpec {

    /** 空规格：无负向偏好，所有判定恒为「不避免」（零开销 no-op） */
    public static final AvoidSpec EMPTY = new AvoidSpec(Set.of(), List.of());

    /**
     * 类别关键词表：判定顺序即优先级（短词/宽泛词靠后，避免「山」先于「公园」命中）。
     * key=类别码（与 place.type 取值对齐），value=名称/文本关键词。
     */
    private static final Map<String, String[]> CATEGORY_KEYWORDS = new LinkedHashMap<>();

    /** 类别码 → 提示词展示名 */
    private static final Map<String, String> CATEGORY_LABELS = Map.of(
            "museum", "博物馆/纪念馆/展览馆等文博展馆类",
            "temple", "寺庙/道观/教堂等宗教场所类",
            "park", "公园/植物园/动物园等公园类",
            "shopping", "商场/购物中心/步行街/夜市等购物类",
            "scenic", "山岳/湖海岛/古镇/森林等自然观光类",
            "other", "夜生活/娱乐类场所");

    /** 类别码同义词（LLM 或用户可能直接给英文码/中文类别名） */
    private static final Map<String, String> CATEGORY_SYNONYMS = new LinkedHashMap<>();

    static {
        CATEGORY_KEYWORDS.put("museum", new String[]{
                "博物馆", "博物院", "纪念馆", "美术馆", "展览馆", "科技馆", "天文馆",
                "艺术馆", "陈列馆", "图书馆", "画馆", "标本馆", "遗址馆"});
        CATEGORY_KEYWORDS.put("temple", new String[]{
                "寺庙", "寺院", "佛寺", "道观", "教堂", "庵", "孔庙", "宗庙", "祠堂", "礼拜堂"});
        CATEGORY_KEYWORDS.put("park", new String[]{
                "公园", "植物园", "动物园", "湿地", "游乐园", "乐园", "花园", "森林公园", "地质公园"});
        CATEGORY_KEYWORDS.put("shopping", new String[]{
                "商场", "购物中心", "步行街", "夜市", "商圈", "市场", "购物", "免税",
                "奥特莱斯", "奥莱", "商业街", "集市", "批发市场"});
        CATEGORY_KEYWORDS.put("scenic", new String[]{
                "山", "湖", "岛", "滩", "峡谷", "瀑布", "古镇", "古村", "古城", "森林",
                "草原", "沙漠", "温泉", "滑雪", "漂流", "园林", "海滩", "海岛", "乡村",
                "农场", "遗址", "游船", "夜景"});
        CATEGORY_KEYWORDS.put("other", new String[]{
                "酒吧", "夜店", "赌场", "KTV", "洗浴", "按摩", "夜总会"});

        CATEGORY_SYNONYMS.put("museum", "museum");
        CATEGORY_SYNONYMS.put("博物馆", "museum");
        CATEGORY_SYNONYMS.put("纪念馆", "museum");
        CATEGORY_SYNONYMS.put("展览馆", "museum");
        CATEGORY_SYNONYMS.put("temple", "temple");
        CATEGORY_SYNONYMS.put("寺庙", "temple");
        CATEGORY_SYNONYMS.put("教堂", "temple");
        CATEGORY_SYNONYMS.put("park", "park");
        CATEGORY_SYNONYMS.put("公园", "park");
        CATEGORY_SYNONYMS.put("shopping", "shopping");
        CATEGORY_SYNONYMS.put("购物", "shopping");
        CATEGORY_SYNONYMS.put("商场", "shopping");
        CATEGORY_SYNONYMS.put("scenic", "scenic");
        CATEGORY_SYNONYMS.put("自然风光", "scenic");
        CATEGORY_SYNONYMS.put("爬山", "scenic");
        CATEGORY_SYNONYMS.put("登山", "scenic");
        CATEGORY_SYNONYMS.put("other", "other");
    }

    /** 负向表达触发词（按分句判定） */
    private static final String[] NEGATIVE_MARKERS = {
            "不喜欢", "不想去", "不想逛", "不想看", "不想进", "不想登", "不爱", "讨厌",
            "反感", "没兴趣", "不感兴趣", "无感", "不考虑", "不想爬", "不想安排",
            "避开", "避免", "别去", "不要去", "不去", "别安排", "不安排", "不推荐", "跳过"};

    /** 负向词的否决词：出现即认为该分句其实是「必去/不得不去」，不触发避免 */
    private static final String[] NEGATIVE_VETOES = {
            "不得不", "必去", "必须去", "一定要去", "一定去", "必打卡", "不去不可", "不能不去"};

    private final Set<String> categories;
    private final List<String> names;

    private AvoidSpec(Set<String> categories, List<String> names) {
        this.categories = Set.copyOf(categories);
        this.names = List.copyOf(names);
    }

    /** 归属类别集合（museum/park/temple/shopping/scenic/other） */
    public Set<String> getCategories() {
        return categories;
    }

    /** 被点名排除的具体景点名 */
    public List<String> getNames() {
        return names;
    }

    public boolean isEmpty() {
        return categories.isEmpty() && names.isEmpty();
    }

    /**
     * 从混合词表构造：命中类别词（码/中文名）进 categories，其余按具体地点名处理
     */
    public static AvoidSpec of(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return EMPTY;
        }
        Set<String> cats = new LinkedHashSet<>();
        List<String> names = new ArrayList<>();
        for (String item : raw) {
            if (item == null) {
                continue;
            }
            String token = item.trim();
            if (token.isEmpty()) {
                continue;
            }
            String code = CATEGORY_SYNONYMS.get(token);
            if (code == null) {
                code = CATEGORY_SYNONYMS.get(token.toLowerCase());
            }
            if (code != null) {
                cats.add(code);
            } else if (isPureCategoryWord(token) != null) {
                // 「博物馆」「商场」等纯类别词归入类别；「寒山寺」等具体地名（可能含类别字）归入名称
                cats.add(isPureCategoryWord(token));
            } else {
                names.add(token);
            }
        }
        return new AvoidSpec(cats, names);
    }

    /**
     * 从用户原文按分句提取负向类别（「我不喜欢博物馆，也不想逛商场」→ museum+shopping）
     *
     * <p>不依赖 LLM：解析与规划两条路径都可用，LLM 返回的 avoid 与本方法结果合并。</p>
     */
    public static AvoidSpec fromRawInput(String rawInput) {
        if (rawInput == null || rawInput.isBlank()) {
            return EMPTY;
        }
        Set<String> cats = new LinkedHashSet<>();
        List<String> names = new ArrayList<>();
        String[] clauses = rawInput.split("[，。；、！？!?；,;\\n\\r]+");
        for (String clause : clauses) {
            if (clause.isBlank()) {
                continue;
            }
            boolean negative = false;
            for (String marker : NEGATIVE_MARKERS) {
                if (clause.contains(marker)) {
                    negative = true;
                    break;
                }
            }
            // 否决词优先：本分句其实是「必去/不得不去」，不触发避免
            if (negative) {
                for (String veto : NEGATIVE_VETOES) {
                    if (clause.contains(veto)) {
                        negative = false;
                        break;
                    }
                }
            }
            if (!negative) {
                continue;
            }
            // 一个分句可能并列多个类别（「不喜欢博物馆和商场」）：逐类别扫描取全部命中
            Set<String> strict = categoriesIn(clause, true);
            Set<String> loose = categoriesIn(clause, false);
            String named = namedAfterMarker(clause);
            if (named != null && !isGenericPhrase(named) && isPureCategoryWord(named) == null) {
                // 具体点名（「避开寒山寺」）：只认该地点，不把名称里的「山」扩成整类风景负向
                names.add(named);
                cats.addAll(strict);
            } else {
                // 纯类别词（「不想去寺庙」）或泛指短语：按类别处理
                cats.addAll(strict);
                cats.addAll(loose);
            }
        }
        return cats.isEmpty() && names.isEmpty() ? EMPTY : new AvoidSpec(cats, names);
    }

    /**
     * 文本中命中的类别码
     *
     * @param strictOnly true=仅统计长度 ≥2 的明确类别词（博物馆/商场/公园…）；
     *                   false=额外纳入单字宽泛词（山/湖/岛/滩/庵），仅在无具体点名时使用
     */
    private static Set<String> categoriesIn(String text, boolean strictOnly) {
        Set<String> hits = new LinkedHashSet<>();
        for (Map.Entry<String, String[]> e : CATEGORY_KEYWORDS.entrySet()) {
            for (String kw : e.getValue()) {
                if (strictOnly && kw.length() < 2) {
                    continue;
                }
                if (text.contains(kw)) {
                    hits.add(e.getKey());
                    break;
                }
            }
        }
        return hits;
    }

    /**
     * 纯类别词判定：去掉该类别的全部关键词后无剩余字符
     *
     * @return 类别码；非纯类别词（具体地名/含其他成分）返回 null
     */
    private static String isPureCategoryWord(String token) {
        String code = categoryOf(token);
        if (code == null) {
            return null;
        }
        String rest = token;
        for (String kw : CATEGORY_KEYWORDS.get(code)) {
            rest = rest.replace(kw, "");
        }
        return rest.isEmpty() ? code : null;
    }

    /** 泛指短语（「山里的景点」「博物馆这类地方」）→ 不作为具体点名，回退类别判定 */
    private static boolean isGenericPhrase(String named) {
        return named.contains("的") || named.contains("和") || named.contains("与")
                || named.contains("跟") || named.endsWith("地方") || named.endsWith("景点")
                || named.endsWith("去处") || named.endsWith("场所");
    }

    /**
     * 从负向分句中截取被点名的地名（触发词之后优先，其后取之前）
     *
     * <p>例：「不想去武侯祠」→ 武侯祠；「武侯祠不考虑」→ 武侯祠。
     * 过长或为空视为无法定位，返回 null。</p>
     */
    private static String namedAfterMarker(String clause) {
        for (String marker : NEGATIVE_MARKERS) {
            int at = clause.indexOf(marker);
            if (at < 0) {
                continue;
            }
            String suffix = clause.substring(at + marker.length());
            String candidate = suffix.isBlank() ? clause.substring(0, at) : suffix;
            candidate = candidate.trim()
                    .replaceFirst("^(的)?(地方|景点|去处|场所|这类|这种)?", "")
                    .replaceAll("[。，、！？!?\\s]+$", "");
            if (!candidate.isEmpty() && candidate.length() <= 12) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 从解析结果收集：priority=excluded 的 place 视为「点名排除」，
     * 其 type/name 反推类别一并纳入（用户「不想去苏州博物馆」→ museum + 该名）
     */
    public static AvoidSpec fromPlaces(List<Map<String, Object>> places) {
        if (places == null || places.isEmpty()) {
            return EMPTY;
        }
        Set<String> cats = new LinkedHashSet<>();
        List<String> names = new ArrayList<>();
        for (Map<String, Object> p : places) {
            if (p == null) {
                continue;
            }
            if (!"excluded".equalsIgnoreCase(String.valueOf(p.getOrDefault("priority", "")))) {
                continue;
            }
            String name = String.valueOf(p.getOrDefault("name", "")).trim();
            if (!name.isEmpty()) {
                names.add(name);
                String code = categoryOf(name);
                if (code != null) {
                    cats.add(code);
                }
            }
            String type = String.valueOf(p.getOrDefault("type", "")).trim();
            if (CATEGORY_KEYWORDS.containsKey(type)) {
                cats.add(type);
            }
        }
        return cats.isEmpty() && names.isEmpty() ? EMPTY : new AvoidSpec(cats, names);
    }

    /** 合并（类别与名称取并集） */
    public AvoidSpec merge(AvoidSpec other) {
        if (other == null || other.isEmpty()) {
            return this;
        }
        if (isEmpty()) {
            return other;
        }
        Set<String> cats = new LinkedHashSet<>(categories);
        cats.addAll(other.categories);
        List<String> names = new ArrayList<>(this.names);
        for (String n : other.names) {
            if (!names.contains(n)) {
                names.add(n);
            }
        }
        return new AvoidSpec(cats, names);
    }

    /** 类别是否被避免 */
    public boolean avoidsType(String type) {
        return !isEmpty() && type != null && categories.contains(type.trim().toLowerCase());
    }

    /** 名称是否被避免（类别关键词命中 或 点名排除名单命中），忽略 rawInput 点名例外 */
    public boolean avoidsName(String name) {
        if (isEmpty() || name == null || name.isBlank()) {
            return false;
        }
        String code = categoryOf(name);
        if (code != null && categories.contains(code)) {
            return true;
        }
        return !names.isEmpty() && isExcludedName(name, names);
    }

    /**
     * 该活动/地点是否应当被剔除（最终判定）
     *
     * <p>优先级：点名排除名单 &gt; 原文点名例外 &gt; 类别判定。</p>
     *
     * @param name     地点名称
     * @param type     地点类别（place.type / POI type，可空）
     * @param rawInput 用户原文；原文点名的地点保留（「不喜欢博物馆，但必去故宫博物院」）
     */
    public boolean shouldDrop(String name, String type, String rawInput) {
        if (isEmpty() || name == null || name.isBlank()) {
            return false;
        }
        String bare = name.trim();
        // 点名排除（priority=excluded 转来）无例外：用户明说「不去 XX」就一定不排
        if (!names.isEmpty() && isExcludedName(bare, names)) {
            return true;
        }
        if (rawInput != null && !rawInput.isBlank() && rawInput.contains(bare)) {
            return false;
        }
        return avoidsType(type) || avoidsName(bare);
    }

    /** 从候选池原地剔除违例项（rawInput 点名的保留） */
    public void removeFrom(Collection<Map<String, Object>> pool, String rawInput) {
        if (isEmpty() || pool == null || pool.isEmpty()) {
            return;
        }
        pool.removeIf(m -> m != null && shouldDrop(
                String.valueOf(m.getOrDefault("name", "")),
                String.valueOf(m.getOrDefault("type", "")),
                rawInput));
    }

    /** 从地点列表剔除违例项（rawInput 点名的保留） */
    public void removeFromPlaces(List<Map<String, Object>> places, String rawInput) {
        if (isEmpty() || places == null || places.isEmpty()) {
            return;
        }
        places.removeIf(m -> m != null && shouldDrop(
                String.valueOf(m.getOrDefault("name", "")),
                String.valueOf(m.getOrDefault("type", "")),
                rawInput));
    }

    /**
     * 跨服务透传用的原始词表：类别输出为类别码（museum/park/…），点名排除输出原名；
     * {@link #of(Collection)} 可原样还原本对象（plan-service → trip-service → plan-service 往返安全）
     */
    public List<String> toTokens() {
        List<String> tokens = new ArrayList<>(categories);
        tokens.addAll(names);
        return tokens;
    }

    /** 提示词展示行：类别中文标签 + 点名排除项 */
    public List<String> promptLines() {
        List<String> lines = new ArrayList<>();
        for (String code : categories) {
            String label = CATEGORY_LABELS.get(code);
            lines.add(label != null ? label : code);
        }
        for (String name : names) {
            lines.add(name);
        }
        return lines;
    }

    /**
     * 名称/文本 → 类别码（按 {@link #CATEGORY_KEYWORDS} 顺序取首个命中）
     *
     * @return 类别码；无命中返回 null
     */
    public static String categoryOf(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        for (Map.Entry<String, String[]> e : CATEGORY_KEYWORDS.entrySet()) {
            for (String kw : e.getValue()) {
                if (text.contains(kw)) {
                    return e.getKey();
                }
            }
        }
        return null;
    }

    /** 归一名称（供已用集合比对，忽略空白） */
    public static String norm(String name) {
        return variantNorm(name);
    }

    @Override
    public String toString() {
        return "AvoidSpec{categories=" + categories + ", names=" + names + "}";
    }
}
