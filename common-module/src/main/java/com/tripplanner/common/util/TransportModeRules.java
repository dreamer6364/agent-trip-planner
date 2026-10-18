package com.tripplanner.common.util;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 交通方式判据（v1.46.0 ISSUE-061）：解析层与落地层共用的单一真源。
 *
 * <p>用户说「把所有的交通都换成地铁」时，解析层要能认出这是<b>交通方式改稿</b>
 * 而不是「把「都」这个景点换掉」；落地层要把中文原词归一成路线服务真正支持的
 * 模式。两处各写一张表必然漂移（ISSUE-052 的教训），所以收在这里。
 *
 * <h3>规范模式的口径</h3>
 * 路线服务（plan-service {@code RouteService}）只支持 {@code transit / drive / walk / bike}
 * 四种：地铁、轻轨、公交本质上都是公共出行，统一为 {@code transit}；
 * 打车与驾车统一为 {@code drive}。用户原词保留在 {@code newName} 里，回复时用
 * {@link #labelOrName} 还原成中文。
 */
public final class TransportModeRules {

    private TransportModeRules() {
    }

    /**
     * 句子在谈交通方式吗。注意要覆盖「行程的工具」—— 语音输入常把「交通工具」
     * 转写掉「交通」二字（ISSUE-061 截图原句就没有「交通」），只认「交通」会漏。
     * 裸「工具」不认：太容易误伤地名，宁可漏也不错杀。
     */
    private static final Pattern TOPIC = Pattern.compile(
            "交通(?:工具|方式)?|(?:出行|代步)(?:工具|方式)?|(?:行程|安排)的?工具|坐车|乘车|用车");

    /** 句子里可能出现的交通方式原词 */
    private static final Pattern WORD = Pattern.compile(
            "地铁|轻轨|公交|巴士|公共汽车|公共交通|大巴|驾车|开车|自驾|打车|出租车|打的|叫车"
                    + "|步行|走路|徒步|骑行|骑车|自行车|单车");

    /** 有「换成/改成」这类动作词，才是一条改稿指令而不是闲聊 */
    public static final Pattern CHANGE_VERB = Pattern.compile(
            "换成|改成|改为|换为|调整为|调整成|替换为|替换成|替换|都坐|全坐|都改|统一");

    /** 中文原词（含英文说法）→ 规范模式；<b>长词必须排在前面</b>，否则「公交」会先于「公共交通」命中 */
    private static final Map<String, String> WORDS = buildWords();

    private static Map<String, String> buildWords() {
        Map<String, String> m = new LinkedHashMap<>();
        // ---- transit：公共出行 ----
        m.put("公共交通", "transit");
        m.put("公共汽车", "transit");
        m.put("地铁", "transit");
        m.put("轻轨", "transit");
        m.put("公交", "transit");
        m.put("巴士", "transit");
        m.put("大巴", "transit");
        m.put("subway", "transit");
        m.put("bus", "transit");
        // ---- drive：机动车 ----
        m.put("出租车", "drive");
        m.put("打车", "drive");
        m.put("驾车", "drive");
        m.put("开车", "drive");
        m.put("自驾", "drive");
        m.put("打的", "drive");
        m.put("叫车", "drive");
        m.put("taxi", "drive");
        m.put("drive", "drive");
        m.put("car", "drive");
        // ---- walk ----
        m.put("步行", "walk");
        m.put("走路", "walk");
        m.put("徒步", "walk");
        m.put("walk", "walk");
        // ---- bike ----
        m.put("自行车", "bike");
        m.put("骑行", "bike");
        m.put("骑车", "bike");
        m.put("单车", "bike");
        m.put("bike", "bike");
        return m;
    }

    /** 规范模式 → 用户可读标签 */
    private static final Map<String, String> LABELS = Map.of(
            "transit", "地铁/公交",
            "drive", "驾车/打车",
            "walk", "步行",
            "bike", "骑行");

    /**
     * 这句话在谈交通方式吗。单独一个「地铁」不算 —— 「去地铁站的博物馆」不存在，
     * 但「把去地铁站的这段换掉」也不是交通改稿；必须话题词与动作词同时在场
     * （动作词由调用方配合 {@link #CHANGE_VERB} 判）。
     */
    public static boolean isTransportTopic(String text) {
        return text != null && TOPIC.matcher(text).find();
    }

    /**
     * 从句子里找出交通方式原词（取第一个命中）。没提到任何方式返回 {@code null}。
     */
    public static String mentioned(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher m = WORD.matcher(text);
        return m.find() ? m.group() : null;
    }

    /**
     * 中文原词 / 任意包含某同义词的说法 → 规范模式；认不出返回 {@code null}。
     *
     * <p>落地侧拿到 {@code null} 必须明确拒绝并列出支持的方式，
     * <b>不能拿 null 继续往下写</b>。
     */
    public static String normalize(String word) {
        if (word == null) {
            return null;
        }
        String s = word.trim().toLowerCase().replaceAll("[\\s\\u3000]+", "");
        if (s.isEmpty()) {
            return null;
        }
        for (Map.Entry<String, String> e : WORDS.entrySet()) {
            if (s.contains(e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }

    /** 规范模式 → 中文标签；未知模式原样返回 */
    public static String label(String canonical) {
        return canonical == null ? null : LABELS.getOrDefault(canonical, canonical);
    }

    /**
     * 给摘要用：优先把词（或含同义词的说法）归一成规范模式再翻中文，
     * 归不出来就原样返回 —— 摘要里出现 null 或「transit」都算事故。
     */
    public static String labelOrName(String word) {
        if (word == null || word.isBlank()) {
            return "某个交通方式";
        }
        String canonical = normalize(word);
        return canonical != null ? label(canonical) : word.trim();
    }
}
