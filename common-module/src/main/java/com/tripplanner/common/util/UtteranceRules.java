package com.tripplanner.common.util;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 用户口语里的「指代 / 省略 / 重复」判据（v1.45.0）。
 *
 * <h3>为什么必须有这个类</h3>
 * 解析层以前是<b>一句一解析、不带上下文</b>的：用户第一轮说「第二天把故宫换成颐和园」，
 * 第二轮说「把它删了」「这个不要了」「再来一个」，机器看到的就只是一串代词和半个动词，
 * 于是回一句"没能理解这句改稿指令"。人对话里第二轮省略主语是常态，不是异常 ——
 * 补不上这一课，助手永远是"每句话都得重新说全"的机器人。
 *
 * <h3>为什么放 common-module</h3>
 * 和 {@link PlacePhraseRules} 同一个理由：判据要在<b>两处</b>各用一次 ——
 * <ul>
 *   <li>plan-service 规则兜底 {@code EditIntentRules.parse}：抽不出的名字从这里补</li>
 *   <li>plan-service 解析唯一出口 {@code IntentParserService.resolve}：LLM 结果也要补</li>
 * </ul>
 * 两处各写一遍必然漏一遍（ISSUE-052 的教训），所以必须是唯一来源。
 *
 * <h3>判据取向：补不上就别补</h3>
 * 指代消解最危险的不是"没补上"，而是"补错了还执行"—— 用户说「把它删了」，
 * 系统删掉另一个景点，比回一句"你指的是哪个"糟得多。所以这里只认
 * <b>用户自己最近说过、且确实在当前行程里存在</b>的名字：
 * 只有 user 角色的消息才算数（助手的话里常同时出现新旧两个名字，拿它当锚点会选错），
 * 且必须能在活动清单里精确对上。补不出来一律返回 null，让上层走对话/澄清。
 */
public final class UtteranceRules {

    private UtteranceRules() {
    }

    /** 指代词：「这个」「那个」「它」——出现即说明"改哪个"要从上文补 */
    private static final List<String> PRONOUNS = List.of(
            "这个地方", "那个地方", "这个景点", "那个景点", "这个", "那个", "它", "此处", "同上");

    /** 省略式复述：一个名字都没给，地点要看上一轮说的是哪一类 */
    private static final List<String> REPEAT_MARKERS = List.of(
            "再来一个", "再来一家", "再来个", "再一个", "再一家", "再个",
            "多来一个", "多来个", "多一个", "多来一家",
            "来一个", "来一家");

    /**
     * 这句话里有没有指代词。
     *
     * @param text 用户原话（可为 null）
     * @return true = 光看这句话定位不到目标，必须结合上下文
     */
    public static boolean hasPronoun(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        for (String p : PRONOUNS) {
            if (text.contains(p)) {
                return true;
            }
        }
        return false;
    }

    /** 是不是「再来一个」这类一个名字都没给的复述 */
    public static boolean isRepeatRequest(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String s = text.replaceAll("[\\s\\u3000]+", "");
        for (String marker : REPEAT_MARKERS) {
            if (s.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 去掉名字前面的指代词：「这个故宫」→「故宫」，「它」→ 空串。
     *
     * <p>只剥前缀：中文里「故宫这个」极少见，剥后缀反而可能削掉专名的结尾。
     */
    public static String stripPronoun(String name) {
        if (name == null) {
            return null;
        }
        String s = name.trim().replaceAll("[\\s\\u3000]+", "");
        // 反复剥：理论上「这个那个故宫」不成立，但剥到不能再剥为止更稳
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String p : PRONOUNS) {
                // 整个名字就是一个代词（「它」「这个」）：剥完什么都不剩，才算需要上下文。
                // 少了这一条，「它」会被原样返回，看起来像个真名字。
                if (s.equals(p)) {
                    return "";
                }
                if (s.length() > p.length() && s.startsWith(p)) {
                    s = s.substring(p.length());
                    changed = true;
                    break;
                }
            }
        }
        return s;
    }

    /**
     * 这个名字是不是"必须靠上下文才能补"：为空、或剥掉指代词后什么都不剩。
     */
    public static boolean needsContext(String name) {
        if (name == null) {
            return true;
        }
        String s = stripPronoun(name);
        return s == null || s.isEmpty();
    }

    /**
     * 最近一次被用户点名、且确实存在于当前行程里的活动名。
     *
     * <p>只看 user 角色的消息：助手的话里常常同时出现新旧两个名字
     * （「已把故宫换成颐和园」），拿它当锚点有一半概率选中被换掉的那个旧名字。
     * 用户自己的话不会有这种歧义，且点选候选时会另记一条「选：XX」的 user 消息，
     * 覆盖得到"用户挑了哪个"这个最新事实。
     *
     * @param history    最近对话（时间正序，含 {@code role} / {@code content}）
     * @param activities 当前行程活动清单（含 {@code poi_name} 或 {@code name}）
     * @return 活动名；补不出来返回 null（调用方必须据此放弃，而不是猜一个）
     */
    public static String lastMentionedName(List<Map<String, Object>> history,
                                           List<Map<String, Object>> activities) {
        List<String> names = activityNames(activities);
        if (names.isEmpty() || history == null || history.isEmpty()) {
            return null;
        }
        // 倒序：最近一句优先
        for (int i = history.size() - 1; i >= 0; i--) {
            Map<String, Object> m = history.get(i);
            if (m == null || !"user".equals(String.valueOf(m.get("role")))) {
                continue;
            }
            Object c = m.get("content");
            if (c == null) {
                continue;
            }
            String content = String.valueOf(c);
            if (content.isBlank()) {
                continue;
            }
            // 一句话里出现多个行程名时取"最后出现的那个"：
            // 「先把故宫去了，再去恭王府」最近的话题是恭王府
            String hit = null;
            int hitPos = -1;
            for (String n : names) {
                int p = content.lastIndexOf(n);
                if (p < 0) {
                    continue;
                }
                if (hit == null || p > hitPos || (p == hitPos && n.length() > hit.length())) {
                    hit = n;
                    hitPos = p;
                }
            }
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    /**
     * 用户最近一次说过的地点<b>类别</b>（「加个咖啡馆」→「咖啡馆」）。
     *
     * <p>给「再来一个」这类复述兜底：用户没说加什么，但上一轮刚说过一类地方，
     * 那就是他想要的东西。取不到就返回 null，让上层出通用推荐或请用户说清楚。
     */
    public static String lastCategoryPhrase(List<Map<String, Object>> history) {
        if (history == null || history.isEmpty()) {
            return null;
        }
        for (int i = history.size() - 1; i >= 0; i--) {
            Map<String, Object> m = history.get(i);
            if (m == null || !"user".equals(String.valueOf(m.get("role")))) {
                continue;
            }
            Object c = m.get("content");
            if (c == null) {
                continue;
            }
            String kw = PlacePhraseRules.searchKeyword(String.valueOf(c));
            if (kw != null) {
                return kw;
            }
        }
        return null;
    }

    /** 取活动清单里的名字（去重、保序、跳过空值） */
    private static List<String> activityNames(List<Map<String, Object>> activities) {
        Set<String> seen = new LinkedHashSet<>();
        List<String> out = new ArrayList<>();
        if (activities == null) {
            return out;
        }
        for (Map<String, Object> act : activities) {
            String n = nameOf(act);
            if (n != null && !n.isBlank() && seen.add(n)) {
                out.add(n);
            }
        }
        return out;
    }

    /** 与 {@code EditIntentRules.nameOf} 同口径：兼容 poi_name / poiName / name 三种写法 */
    public static String nameOf(Map<String, Object> act) {
        if (act == null) {
            return null;
        }
        Object v = act.get("poi_name");
        if (v == null) {
            v = act.get("poiName");
        }
        if (v == null) {
            v = act.get("name");
        }
        return v == null ? null : String.valueOf(v);
    }
}
