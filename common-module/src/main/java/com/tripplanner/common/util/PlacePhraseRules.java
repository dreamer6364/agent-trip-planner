package com.tripplanner.common.util;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 判断一句话里的"地点"到底是<b>具体地名</b>还是<b>一类需求</b>（v1.42.0 功能 2A）。
 *
 * <h3>为什么必须有这个类</h3>
 * 用户说「加个咖啡馆」「第二天加个安静的地方」「把故宫换成别的博物馆」，
 * 说的是<b>类别或需求</b>，不是地名。v1.41.x 直接把它当成地名写进行程，
 * 行程里就凭空出现一个名叫「咖啡馆」「安静的地方」的活动 —— 没有坐标、
 * 没有营业时间，而且全程不报错。这类假地点必须拦住。
 *
 * <h3>为什么放 common-module</h3>
 * 判定要在两个地方各用一次：
 * <ul>
 *   <li>plan-service 解析层：判断要不要先问用户（出候选）</li>
 *   <li>trip-service 落地闸门：即使解析层漏判，也绝不让泛指词落库</li>
 * </ul>
 * 两处各抄一遍必然漏一遍（ISSUE-052 的教训），所以必须是唯一来源。
 *
 * <h3>判据取向：宁可保守，不误杀真地名</h3>
 * 中文地名里带类别词极常见（中山公园、中国国家博物馆、西湖风景区）。
 * 把这些误判成"泛指"会打扰用户的正常改稿（明明说了具体地方却硬要你再选一次）。
 * 所以这里只认<b>明确的泛指形态</b>：
 * <ol>
 *   <li>带泛指标记：别的 / 其他 / 另一个 / 类似的 / 随便 …</li>
 *   <li>带泛指后缀：…的地方 / …去处 / …场所</li>
 *   <li>整个名字就是一个类别词：咖啡馆、博物馆</li>
 *   <li>类别词 + 泛指限定词前缀：附近的公园、有名的餐厅</li>
 * </ol>
 * 拿不准时一律判"不是泛指"，让指令照常落地 —— 落地错了用户看得见，
 * 反过来把"故宫"也拦下要用户选，那是纯粹的打扰。
 */
public final class PlacePhraseRules {

    private PlacePhraseRules() {
    }

    /** 类别词 → 送给 POI 搜索的关键词。Map.of 最多 10 对，这里远超，故用静态块。 */
    private static final Map<String, String> CATEGORY_KEYWORD = new LinkedHashMap<>();

    static {
        // 饮品 / 餐饮
        CATEGORY_KEYWORD.put("咖啡馆", "咖啡馆");
        CATEGORY_KEYWORD.put("咖啡厅", "咖啡馆");
        CATEGORY_KEYWORD.put("咖啡", "咖啡馆");
        CATEGORY_KEYWORD.put("茶馆", "茶馆");
        CATEGORY_KEYWORD.put("奶茶", "奶茶");
        CATEGORY_KEYWORD.put("甜品", "甜品");
        CATEGORY_KEYWORD.put("餐厅", "餐厅");
        CATEGORY_KEYWORD.put("饭店", "餐厅");
        CATEGORY_KEYWORD.put("餐馆", "餐厅");
        CATEGORY_KEYWORD.put("美食", "美食");
        CATEGORY_KEYWORD.put("火锅", "火锅");
        CATEGORY_KEYWORD.put("小吃", "小吃");
        CATEGORY_KEYWORD.put("夜市", "夜市");
        // 菜系/吃法（v1.44.1 补）：「推荐个老字号涮肉」曾被 LLM 整句当成地名落地，
        // 行程里凭空出现一个叫「推荐个老字号涮肉」的假景点
        CATEGORY_KEYWORD.put("涮肉", "涮肉");
        CATEGORY_KEYWORD.put("烤肉", "烤肉");
        CATEGORY_KEYWORD.put("烤鸭", "烤鸭");
        CATEGORY_KEYWORD.put("日料", "日料");
        CATEGORY_KEYWORD.put("寿司", "寿司");
        CATEGORY_KEYWORD.put("韩餐", "韩餐");
        CATEGORY_KEYWORD.put("西餐", "西餐");
        CATEGORY_KEYWORD.put("川菜", "川菜");
        CATEGORY_KEYWORD.put("粤菜", "粤菜");
        CATEGORY_KEYWORD.put("湘菜", "湘菜");
        CATEGORY_KEYWORD.put("海鲜", "海鲜");
        CATEGORY_KEYWORD.put("烧烤", "烧烤");
        CATEGORY_KEYWORD.put("自助餐", "自助餐");
        CATEGORY_KEYWORD.put("快餐", "快餐");
        CATEGORY_KEYWORD.put("面馆", "面馆");
        CATEGORY_KEYWORD.put("饺子", "饺子");
        CATEGORY_KEYWORD.put("早茶", "早茶");
        CATEGORY_KEYWORD.put("小龙虾", "小龙虾");
        CATEGORY_KEYWORD.put("素菜", "素菜");
        // 文化 / 观光
        CATEGORY_KEYWORD.put("博物馆", "博物馆");
        CATEGORY_KEYWORD.put("美术馆", "美术馆");
        CATEGORY_KEYWORD.put("展览馆", "展览馆");
        CATEGORY_KEYWORD.put("纪念馆", "纪念馆");
        CATEGORY_KEYWORD.put("图书馆", "图书馆");
        CATEGORY_KEYWORD.put("寺庙", "寺庙");
        CATEGORY_KEYWORD.put("古镇", "古镇");
        CATEGORY_KEYWORD.put("古迹", "古迹");
        CATEGORY_KEYWORD.put("景点", "旅游景点");
        CATEGORY_KEYWORD.put("景区", "旅游景点");
        CATEGORY_KEYWORD.put("观景台", "观景台");
        // 休闲 / 购物
        CATEGORY_KEYWORD.put("书店", "书店");
        CATEGORY_KEYWORD.put("公园", "公园");
        CATEGORY_KEYWORD.put("湿地", "湿地公园");
        CATEGORY_KEYWORD.put("广场", "广场");
        CATEGORY_KEYWORD.put("商场", "购物中心");
        CATEGORY_KEYWORD.put("购物中心", "购物中心");
        CATEGORY_KEYWORD.put("步行街", "步行街");
        CATEGORY_KEYWORD.put("酒吧", "酒吧");
        CATEGORY_KEYWORD.put("温泉", "温泉");
        CATEGORY_KEYWORD.put("海滩", "海滩");
    }

    /** 泛指标记：出现即说明用户没指定是哪个 */
    private static final List<String> GENERIC_MARKERS = List.of(
            "别的", "其他", "其它", "另一个", "另外一个", "类似的", "差不多的", "同类的",
            "随便", "任意", "什么", "某个", "任一", "挑一个", "来一个");

    /**
     * 请求句式标记（v1.44.1）：出现即说明这是<b>一句请求</b>而不是地名。
     *
     * <p>「推荐个老字号涮肉」被 LLM 解析成 add、把整句话当地名落地过 ——
     * 这些词在任何真实 POI 名字里都几乎不出现，判据安全。
     */
    private static final List<String> REQUEST_MARKERS = List.of(
            "推荐", "介绍", "安利", "帮我找", "帮忙找", "帮我推荐", "求推荐",
            "哪里有", "哪家好", "哪家不错", "有什么好的");

    /** 泛指后缀：「安静的地方」「有意思的去处」 */
    private static final Pattern VAGUE_SUFFIX =
            Pattern.compile("(?:地方|去处|场所|馆子|店家|点什么|啥地方)");

    /** 泛指限定词前缀：「附近的公园」里的「附近的」 */
    private static final List<String> GENERIC_PREFIX = List.of(
            "附近", "周边", "周围", "旁边", "当地", "本地", "当地", "有名", "著名", "热门",
            "便宜", "安静", "热闹", "特色", "好玩", "有意思", "小众", "网红", "好", "大", "小",
            "一个", "一家", "个", "些", "那", "这",
            // v1.44.1：「老字号涮肉」「正宗川菜」这类是需求描述，不是店名
            "老字号", "地道", "正宗", "知名", "老牌");

    /** 修饰语长度上限：超过这个长度基本是专名（"中山公园" 的 "中山"） */
    private static final int MAX_GENERIC_PREFIX = 4;

    /**
     * 这个名字是不是"一类需求"而不是具体地名。
     *
     * @param name 待判定的名字（可为 null）
     * @return true = 泛指，需要先给用户候选再落地；false = 可以当具体地名用
     */
    public static boolean isVague(String name) {
        if (name == null) {
            return false;
        }
        String s = name.trim().replaceAll("[\\s\\u3000]+", "");
        if (s.isEmpty()) {
            return false;
        }

        // 1) 泛指标记：别的 / 其他 / 类似的 …
        for (String marker : GENERIC_MARKERS) {
            if (s.contains(marker)) {
                return true;
            }
        }
        // 1.5) 请求句式：「推荐个老字号涮肉」「介绍几家烤鸭」——这是一句请求，
        // 不是地名。放在最前面是因为这类话可能很长，泛指前缀的长度上限罩不住
        if (isRequestSentence(s)) {
            return true;
        }
        // 2) 泛指后缀：安静的地方 / 有意思的去处
        if (VAGUE_SUFFIX.matcher(s).find()) {
            return true;
        }
        // 2.5) 纯描述短语：有特色的 / 有意思的 / 风景好的
        // 这类话里一个类别词都没有（规则 4 覆盖不到），但确实是"需求"而不是地名。
        // 判据安全：中文地名基本不以「的」结尾。
        if (s.endsWith("的")) {
            return true;
        }
        // 3) 整个名字就是类别词：咖啡馆 / 博物馆
        if (CATEGORY_KEYWORD.containsKey(s)) {
            return true;
        }
        // 4) 类别词 + 泛指限定词前缀：附近的公园 / 有名的餐厅 / 一个咖啡馆
        for (String kw : CATEGORY_KEYWORD.keySet()) {
            if (s.length() > kw.length() && s.endsWith(kw)) {
                String prefix = s.substring(0, s.length() - kw.length());
                if (isGenericPrefix(prefix)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 从一段话里提取 POI 搜索关键词（"加个咖啡馆" → "咖啡馆"）。
     *
     * <p>取**最长匹配**，否则「咖啡馆」会先被更短的「咖啡」命中，
     * 搜出来的关键词不同、结果排序也不同。
     *
     * @param text 用户原话（可为 null）
     * @return 搜索关键词；识别不出类别时返回 null（调用方应退化为"该城通用推荐"）
     */
    public static String searchKeyword(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String s = text.trim();
        String best = null;
        for (Map.Entry<String, String> e : CATEGORY_KEYWORD.entrySet()) {
            if (s.contains(e.getKey()) && (best == null || e.getKey().length() > best.length())) {
                best = e.getKey();
            }
        }
        return best == null ? null : CATEGORY_KEYWORD.get(best);
    }

    /**
     * 这句话是不是「请求/征询」（推荐、介绍、帮我找……），而不是在指名道姓。
     *
     * <p>请求句不该被当成改稿指令落地：LLM 见到「推荐个老字号涮肉」可能自作主张
     * 挑一个已有店名当 newName 直接 add（线上真出过）——请求要交给推荐/对话链路。
     *
     * @param text 用户原话（可为 null）
     * @return true = 这是一句请求，不能直接按 add/replace 落地
     */
    public static boolean isRequestSentence(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String s = text.trim().replaceAll("[\\s\\u3000]+", "");
        for (String marker : REQUEST_MARKERS) {
            if (s.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /** 前缀是泛指限定词（且短得不像专名）时，整体视为泛指 */
    private static boolean isGenericPrefix(String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            return true;
        }
        if (prefix.length() > MAX_GENERIC_PREFIX) {
            return false;
        }
        for (String g : GENERIC_PREFIX) {
            if (prefix.contains(g)) {
                return true;
            }
        }
        return false;
    }
}
