package com.tripplanner.plan.agent.edit;

import com.fasterxml.jackson.databind.JsonNode;
import com.tripplanner.common.util.TransportModeRules;
import com.tripplanner.common.util.UtteranceRules;
import com.tripplanner.plan.dto.request.EditIntentRequest;
import com.tripplanner.plan.dto.response.EditIntent;

import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 改稿意图的纯逻辑（v1.41.0 功能 2）：提示词构造、LLM 输出解析、离线规则兜底。
 *
 * <p>全部是静态方法、不碰外部依赖 —— 规则兜底要能在单测里直接跑，
 * 也才敢在 LLM 挂掉的时候靠它顶上。
 *
 * <h3>刻意不做的事</h3>
 * <ul>
 *   <li><b>不做模糊匹配</b>：规则抽到的是用户<b>原话里写的名字</b>，不去猜"故"是不是"故宫"。
 *       匹配真实活动是 trip-service 的事（它手上有完整活动清单）；在猜不准的地方硬猜，
 *       改错行程比没改更糟。</li>
 *   <li><b>不追求覆盖所有说法</b>：覆盖不到就返回不完整的意图（confidence 低），
 *       由落地侧请用户再说清楚。</li>
 *   <li><b>不把"太赶了"翻译成魔法比例</b>：只抱怨赶/满而不给时长的说法解析为
 *       {@code diagnose}（v1.43.0 功能 2B），由落地侧算负荷、给可执行建议。</li>
 * </ul>
 */
public final class EditIntentRules {

    private EditIntentRules() {
    }

    // ------------------------------------------------------------------ 规则兜底

    // 备选项必须「长的在前」：否则「替换为」会被更短的「替换」先匹配掉，
    // 剩下的「为」被当成新名字的一部分（实测「替换为雍和宫」解析成「为雍和宫」）。
    private static final Pattern REPLACE = Pattern.compile(
            "(?:把\\s*)?([^\\s，,。、！!？?]{1,20}?)\\s*(?:替换为|替换成|调整成|调整为|换成|换为|调成|改成|改为|替换)\\s*([^\\s，,。、！!？?]{1,20})");

    // v1.50.0：「交换 A 和 B 的位置」是独立动作，不是 replace。
    // 用户实测：「请你帮我交换颐和园和国家博物馆的位置」被 LLM 判成 replace，
    // 颐和园被静默改成了第二个国家博物馆。名字本身还可能含「和」（颐和园），
    // 纯靠懒惰/贪婪切分会切错，所以先定位"名字段"，再枚举所有可能的
    // 「和/与/跟」切分点，挑最像两个真名字的一对（见 swapNames）。
    private static final String SWAP_VERB =
            "(?:互换|交换|对调|调换|换一下|换一换|换换|换下|换个?位置|换个?顺序)";

    /** 「交换 …」/「换一下 …」：谓语在名字前面 */
    private static final Pattern SWAP_LEAD = Pattern.compile(
            "^(?:" + SWAP_VERB + ")\\s*(?:一下\\s*)?(?:把\\s*)?");

    /** 「把 …（的位置）换个位置」：把字句 */
    private static final Pattern SWAP_BA_LEAD = Pattern.compile("^把\\s*");

    /** 名字段结尾的谓语「（的位置）交换一下」 */
    private static final Pattern SWAP_TAIL = Pattern.compile(
            "(?:的(?:位置|顺序|先后))?\\s*(?:" + SWAP_VERB + ")(?:一下)?\\s*[。.!！?？]?$");

    // v1.45.0：中文口语里「删了」「不要了」比「删掉」「不要」更常见，
    // 原表只认前者 → 说「把故宫删了」机器看见的是一句没有动词的话。
    private static final Pattern REMOVE = Pattern.compile(
            "(?:去掉|删除|移除|不要|别去|不去|取消|拿掉|删掉|删了|撤掉|撤了|划掉|拿走)"
                    + "\\s*([^\\s，,。、！!？?]{1,20})");

    /**
     * 删除的把字句：「把故宫删了」「把这个去掉」。
     *
     * <p>必须单独写：{@link #REMOVE} 要求动词在名字<b>前面</b>，而把字句的动词在名字后面，
     * 「把故宫删了」用 REMOVE 会匹配到「删了」+ 后面什么都没有，直接落空。
     */
    private static final Pattern REMOVE_BA = Pattern.compile(
            "把\\s*([^\\s，,。、！!？?]{1,20}?)\\s*(?:删了|删掉|去掉|移除|拿掉|撤掉|撤了|取消|不要了|划掉|拿走)");

    /**
     * 删除的倒装句：「故宫不要了」「恭王府删了」——名字在动词前面。
     *
     * <p>必须排在 {@link #REMOVE} <b>之前</b>：否则「故宫不要了」会被 REMOVE 匹配成
     * 「不要」+「了」，名字抽出来是「了」（还会被 clean 剥成 null），用户明明说了故宫
     * 却要靠上下文去猜。匹配前先 {@link #stripScene} 去掉「第二天下午」这类场景修饰，
     * 否则懒惰匹配会把「第二天故宫」整个当成一个名字。
     */
    private static final Pattern REMOVE_PREFIX = Pattern.compile(
            "^([^\\s，,。、！!？?]{2,20}?)\\s*(?:不要了|不去了|别去了|不要|不去|去掉|删掉|删了|取消|拿掉|撤掉|撤了|划掉|拿走)");

    /** 场景修饰词：剥掉它们才好在倒装句里定位真正的名字 */
    private static final Pattern SCENE = Pattern.compile(
            "第\\s*[一二三四五六七八九十两\\d]+\\s*天|今天|明天|后天|上午|下午|晚上|早上|早晨|中午|午后|傍晚|夜里|的");

    private static final Pattern ADD = Pattern.compile(
            "(?:加上|增加|添加|新增|加个|来个|补个|安排个|再加个|再加|加)\\s*([^\\s，,。、！!？?]{1,20})");

    /**
     * 「再来一个」：一个名字都没给，要看上一轮说的是哪一类（v1.45.0）。
     *
     * <p>名字组是 {@code {0,20}}（可以为空）：「再来一个」后面确实什么都没有，
     * 而「来一个咖啡馆」后面跟着真名字。写死成至少 1 个字符会让前者整个落空。
     */
    private static final Pattern REPEAT_ADD = Pattern.compile(
            "(?:再来一个|再来一家|再来个|再一个|再一家|再个|多来一个|多来个|多一个|多来一家|来一个|来一家)"
                    + "\\s*([^\\s，,。、！!？?]{0,20})");

    /** 只认"明显在说时间/强度"的说法；"故宫"这种名字不会命中 */
    private static final Pattern RETIME = Pattern.compile(
            "太赶|太紧|太累|太满|太密|别那么赶|不那么赶|紧凑|时间太长|时间太短|延长|缩短|多留|少留|晚点|早点");

    /**
     * 「挪/调/提前/推迟」这类搬动安排的说法（v1.45.0）。
     *
     * <p>不能并进 {@link #RETIME}：那张表的词都没给时长，命中即判 diagnose；
     * 而「挪到下午」是要<b>改时段</b>的真指令，判成 diagnose 就变成
     * "我看下安排合不合理"，用户的话被当成了一句抱怨。
     */
    private static final Pattern MOVE = Pattern.compile("挪|调[到成]|改到|移到|提前|推迟|延后|往后|往前");

    /**
     * 「故宫待 2 小时」「恭王府只留 90 分钟」「颐和园挪到下午」——名字在时间词前面。
     *
     * <p>原来只认"太赶/太累"这类后缀，说「故宫提前一小时」时名字捞不出来，
     * 整句被判成"没能理解"或退化成"看看整天安排"。
     */
    private static final Pattern NAME_BEFORE_DURATION = Pattern.compile(
            "([\\u4e00-\\u9fa5A-Za-z0-9]{2,12})\\s*"
                    + "(?:提前|推迟|延后|延长|缩短|多留|少留|挪[到后前]|改到|调到|待|停留|只留|留|玩|逛|安排|参观)"
                    + "\\s*(?:\\d|[一二三四五六七八九十两]|上午|下午|中午|晚上|早上|傍晚)");

    private static final Pattern DAY = Pattern.compile("第\\s*([一二三四五六七八九十两]|\\d+)\\s*天");

    private static final Pattern TIME_OF_DAY = Pattern.compile("(上午|早上|早晨|中午|下午|午后|晚上|傍晚|夜里)");

    // 时长接受中文数字：「延长两小时」「待 2 小时」都要认
    private static final Pattern HOURS = Pattern.compile(
            "(\\d+(?:\\.\\d+)?|[一二三四五六七八九十两])\\s*(?:个小时|小时|h|H)");
    private static final Pattern MINUTES = Pattern.compile("(\\d+)\\s*分钟");

    /** 中文天数 → 数字：用序号查表，避免 Map.of 的 10 对上限（11 个条目会编译失败） */
    private static final String CN_DAY_CHARS = "一二三四五六七八九十";

    /**
     * 离线规则解析。LLM 不可用时的兜底，也是"规则到底能覆盖多少"的可测边界。
     *
     * @return 意图；认不出动作时 {@code action} 为空（{@link EditIntent#isComplete()} 为 false），
     *         绝不返回 null。
     */
    public static EditIntent parse(EditIntentRequest request) {
        EditIntent out = new EditIntent();
        out.setRawInput(request == null ? null : request.getRawInput());
        out.setFallback(true);
        out.setConfidence(0.5);

        if (request == null || request.getRawInput() == null || request.getRawInput().isBlank()) {
            return out;
        }
        String text = request.getRawInput().trim();

        String prefixName = removePrefixName(text);
        Matcher m = REPLACE.matcher(text);
        // v1.46.0：交通方式改稿必须抢在 REPLACE 之前 —— 「把所有的行程的工具都换成地铁」
        // 走 REPLACE 会被懒惰匹配抽成「把「都」换成地铁」，报出「没找到要替换的景点「都」」
        // 这种鬼话（ISSUE-061 截图）。判据三件套：话题词（交通/坐车/出行）+ 方式词（地铁…）
        // + 动作词（换成/改成…），缺一件都不算 —— 「去地铁站附近的咖啡馆」只是句 add。
        String modeWord = TransportModeRules.mentioned(text);
        String[] swap = swapNames(text, request.getActivities());
        if (modeWord != null && TransportModeRules.isTransportTopic(text)
                && TransportModeRules.CHANGE_VERB.matcher(text).find()) {
            out.setAction("transport");
            out.setNewName(modeWord);
            out.setConfidence(0.75);
        } else if (swap != null) {
            // 交换是独立动作（v1.50.0）：不能落进 REPLACE —— 那会把前一个名字
            // 整个换成后一个名字（数据已被破坏才知道说错了话）
            out.setAction("swap");
            out.setTargetName(swap[0]);
            out.setNewName(swap[1]);
            out.setConfidence(0.8);
        } else if (m.find()) {
            // 量词防御：「把所有的都删了」的懒惰匹配会把「都」抽成目标景点。
            // 剥掉量词后剩不下任何真名 → targetName 置空走不完整路径，请用户说清楚，
            // 绝不拿「都」当地名去行程里找（找不到就回「没找到「都」」更莫名其妙）。
            out.setAction("replace");
            out.setTargetName(stripQuantifier(clean(m.group(1))));
            out.setNewName(clean(m.group(2)));
            out.setConfidence(0.8);
        } else if ((m = REMOVE_BA.matcher(text)).find()) {
            out.setAction("remove");
            out.setTargetName(stripQuantifier(clean(m.group(1))));
            out.setConfidence(0.75);
        } else if (prefixName != null) {
            out.setAction("remove");
            out.setTargetName(prefixName);
            out.setConfidence(0.75);
        } else if ((m = REMOVE.matcher(text)).find()) {
            out.setAction("remove");
            out.setTargetName(clean(m.group(1)));
            out.setConfidence(0.75);
        } else if ((m = ADD.matcher(text)).find()) {
            out.setAction("add");
            out.setNewName(clean(m.group(1)));
            out.setConfidence(0.7);
        } else {
            Matcher rm = REPEAT_ADD.matcher(text);
            if (rm.find()) {
                // 「再来一个」：后面没跟名字时 newName 为 null，
                // 交给 resolveAnaphora 用上一轮说过的类别补
                out.setAction("add");
                out.setNewName(clean(rm.group(1)));
                out.setConfidence(0.5);
            }
        }
        if (out.getAction() == null) {
            // 没有 replace/remove/add 动词时，才看"是不是在说时间/强度"：
            // ① 明确说了太赶/延长这类词；② 直接给了具体时长（"故宫待 2 小时"）。
            // 只抱怨赶/满而不给时长的说法解析为 diagnose（v1.43.0 功能 2B）——
            // 让系统算负荷给建议，而不是硬猜一个"缩短 20%"之类的魔法比例。
            Integer durationMin = extractDurationMin(text);
            boolean retimeWord = RETIME.matcher(text).find();
            boolean moveWord = MOVE.matcher(text).find();
            if (!retimeWord && !moveWord && durationMin == null) {
                out.setNotice("没能理解这句改稿指令");
                out.setConfidence(0.0);
                return out;
            }
            // 只抱怨赶/满 → diagnose；明确给了时长、或说了"挪/提前" → retime
            if (retimeWord && !moveWord && durationMin == null) {
                out.setAction("diagnose");
                // 「这个故宫太赶了」：诊断也把名字带上 —— 落地侧能据此定位到那天，
                // 否则用户点名说了故宫，系统却在汇报另一天的负荷。
                // 先剥场景词，否则「第二天下午太赶了」会把「第二天下午」当成景点名
                out.setTargetName(nearestName(stripScene(text)));
                out.setConfidence(0.6);
            } else {
                // 这类说法常常不点名景点，只带天或时段，故 isComplete() 认可 day != null
                out.setAction("retime");
                out.setTargetName(nearestName(stripScene(text)));
                out.setConfidence(0.55);
            }
        }

        out.setDay(extractDay(text));
        out.setTimeOfDay(extractTimeOfDay(text));
        out.setDurationMin(extractDurationMin(text));

        // 指代/省略补全必须在 describe 之前：summary 里要出现补全后的真名，
        // 否则用户看到的是「去掉 null」这种鬼话
        EditIntent it = resolveAnaphora(out, request);
        it.setSummary(describe(it));
        return it;
    }

    /**
     * 倒装句「故宫不要了」里的名字；不是倒装句返回 null。
     *
     * <p>包级可见是为了能直接测：这个判断嵌在一串 else-if 里，靠整句解析去覆盖，
     * 用例稍有重叠就测不准（要测的判断必须可达）。
     */
    static String removePrefixName(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher pm = REMOVE_PREFIX.matcher(stripScene(text));
        if (!pm.lookingAt()) {
            return null;
        }
        return clean(pm.group(1));
    }

    /** 剥掉句子里的场景修饰（第N天 / 今天 / 上午 / 的），好让倒装句的名字贴到句首 */
    private static String stripScene(String text) {
        if (text == null) {
            return "";
        }
        return SCENE.matcher(text).replaceAll("");
    }

    /**
     * 交换句里的两个地名（先出现的是 targetName，后出现的是 newName）；不是交换句返回 null。
     *
     * <p>名字本身可能含「和」（颐和园、和平饭店），先用谓语/把字剥出"名字段"，
     * 再枚举段内每一处「和/与/跟」切分点，按"两边是否命中行程里的真活动"（8 分）
     * 与形状启发式（两边都 ≥2 字 +2，右侧不含连接词 +1）挑最像的一对。
     * 有歧义且行程里找不到对应名字时，宁可返回 null 让上层请用户说清楚 ——
     * 交换切错了名字，落地的就是一次错的破坏性改动。
     */
    static String[] swapNames(String text, List<Map<String, Object>> activities) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String t = stripLead(stripScene(text.trim()));
        String segment;
        Matcher lead = SWAP_LEAD.matcher(t);
        if (lead.find()) {
            segment = t.substring(lead.end());
        } else {
            Matcher ba = SWAP_BA_LEAD.matcher(t);
            String rest = ba.find() ? t.substring(ba.end()) : t;
            // 谓语既不在前、也不在后 → 不是交换句（「去掉颐和园和天坛」别被误当交换）
            Matcher tail = SWAP_TAIL.matcher(rest);
            if (!tail.find()) {
                return null;
            }
            segment = rest.substring(0, tail.start());
        }
        if (segment.isBlank()) {
            return null;
        }
        String[] best = null;
        int bestScore = -1;
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c != '和' && c != '与' && c != '跟') {
                continue;
            }
            String a = cleanSwapName(segment.substring(0, i));
            String b = cleanSwapName(segment.substring(i + 1));
            if (a == null || b == null) {
                continue;
            }
            // 名字里再混着动作词说明切错了位置（如「第二天交换恭王府」）
            if (ACTION_NOISE.matcher(a).find() || ACTION_NOISE.matcher(b).find()) {
                continue;
            }
            int score = 0;
            if (matchActivityName(activities, a) != null) {
                score += 4;
            }
            if (matchActivityName(activities, b) != null) {
                score += 4;
            }
            if (a.length() >= 2 && b.length() >= 2) {
                score += 2;
            }
            if (b.indexOf('和') < 0 && b.indexOf('与') < 0 && b.indexOf('跟') < 0) {
                score += 1;
            }
            if (score > bestScore) {
                bestScore = score;
                best = new String[]{a, b};
            }
        }
        if (best == null || best[0].equals(best[1])) {
            return null;
        }
        return best;
    }

    /** 切出来的"名字"里混着这些词 = 切错了，不是地名 */
    private static final Pattern ACTION_NOISE = Pattern.compile(
            "互换|交换|对调|调换|换成|换为|改成|改为|替换|调成|调到|"
                    + "去掉|删除|移除|删掉|删了|不要|新增|添加|加个");

    /**
     * 剥掉打招呼/请求的前缀，避免「请你帮我」被贪婪名字组吞进地名。
     *
     * <p>「请你帮我颐和园和国家博物馆换个位置」里名字组必须从「颐和园」开始；
     * 不剥前缀时名字组会贪婪到把「请你帮我颐和园」当成一个地名。
     */
    private static String stripLead(String text) {
        String out = text;
        for (int i = 0; i < 4; i++) {
            String next = out.replaceFirst(
                    "^(?:请你|请帮我|帮我|帮忙|麻烦|请|能不能|可不可以|可以|我想|我要)", "").trim();
            if (next.equals(out)) {
                break;
            }
            out = next;
        }
        return out;
    }

    /** 交换句里的名字：剥掉「把」与「的位置/的顺序」这类附着成分 */
    private static String cleanSwapName(String s) {
        if (s == null) {
            return null;
        }
        String out = s.trim();
        out = out.replaceFirst("^把\\s*", "");
        out = out.replaceFirst("\\s*(?:的)?(?:位置|顺序|先后)\\s*$", "");
        return clean(out);
    }

    /**
     * 指代 / 省略补全（v1.45.0）。
     *
     * <p>用户第二轮说「把它删了」「这个不要了」「再来一个」时，光看这一句定位不到目标。
     * 这里把省略掉的东西从<b>最近对话</b>里补回来 —— 而且只补"用户自己说过、
     * 且确实在当前行程里存在"的名字，补不出来就保持缺失，让上层去澄清。
     *
     * <h3>只在"不补就不完整"时补</h3>
     * retime 允许"只说第几天"（「第二天延长两小时」说的是整天），
     * 这种本来就是完整的意图，硬塞一个 targetName 反而把整天改成单个景点。
     * 所以判据是 {@link EditIntent#isComplete()} 为 false 才补。
     *
     * <p>幂等：补全后的名字不再是代词，第二次调用不会改变结果。
     * 规则兜底与 LLM 两条路径都从这里过，不会出现"漏了 LLM 那条"。
     */
    public static EditIntent resolveAnaphora(EditIntent intent, EditIntentRequest request) {
        if (intent == null || intent.getAction() == null || request == null) {
            return intent;
        }
        String action = intent.getAction();
        List<Map<String, Object>> history = request.getHistory();

        // transport 的目标是"交通段"本身而不是某个景点，targetName 恒为 null 是正常形态，
        // 不能进指代补全（否则「把交通换成地铁」会被塞一个上一轮的景点名）
        if (!"add".equals(action) && !"transport".equals(action)) {
            String target = intent.getTargetName();
            // 「第二天延长两小时」说的是整天，本来就是完整意图，缺的是"没名字"而不是
            // "名字是个代词"——这种不能补，硬塞一个景点会把改整天变成改单个景点。
            boolean wholeDayRetime = "retime".equals(action)
                    && (target == null || target.isBlank())
                    && intent.isComplete();
            if (UtteranceRules.needsContext(target)) {
                // 「把它删了」：只剩代词（或压根没写），去最近对话里找用户点过名的景点
                if (!wholeDayRetime) {
                    String mentioned = UtteranceRules.lastMentionedName(history, request.getActivities());
                    if (mentioned != null) {
                        intent.setTargetName(mentioned);
                        intent.setConfidence(Math.min(intent.getConfidence(), 0.7));
                        // 模型给的 summary 里常带着「它」这种代词，补全后就成了病句
                        if (summaryMentionsPronoun(intent.getSummary())) {
                            intent.setSummary(describe(intent));
                        }
                    } else {
                        // 补不出来就把代词清掉：留着「它」当名字，落地侧会去找一个叫
                        // 「它」的景点，然后回一句"行程里没有它" —— 不如直接说定位不到
                        intent.setTargetName(null);
                    }
                }
            } else {
                // 「这个故宫太赶了」：代词 + 真名，剥掉代词就是真名
                intent.setTargetName(UtteranceRules.stripPronoun(target));
            }
        }

        if ("add".equals(action) && (intent.getNewName() == null || intent.getNewName().isBlank())) {
            // 「再来一个」：用户没说加什么，上一轮刚说过的那一类就是他要的
            if (!intent.isComplete()) {
                String category = UtteranceRules.lastCategoryPhrase(history);
                if (category != null) {
                    intent.setNewName(category);
                    intent.setConfidence(Math.min(intent.getConfidence(), 0.6));
                }
            }
        }

        if (!intent.isComplete() && intent.getNotice() == null) {
            intent.setNotice("没定位到要改的景点，可以说出名字再试一次");
        }
        return intent;
    }

    /** 名字缺失时的占位（避免摘要里出现 null） */
    private static String orUnknown(String name, String fallback) {
        return name == null || name.isBlank() ? fallback : name;
    }

    /** 摘要里还在说「它 / 这个 / 那个」——补全成真名后它就成了病句，得重写 */
    private static boolean summaryMentionsPronoun(String summary) {
        if (summary == null || summary.isBlank()) {
            return true;
        }
        return UtteranceRules.hasPronoun(summary);
    }

    /** 在"太赶"这类没点名景点的句子里，尝试从文本里捞出一个像景点名的片段 */
    private static String nearestName(String text) {
        Matcher m = Pattern.compile("([\\u4e00-\\u9fa5A-Za-z]{2,12})(?:太赶|太累|太紧|待太久|时间太长)")
                .matcher(text);
        if (m.find()) {
            return m.group(1);
        }
        // 「故宫待 2 小时」：名字在时长前面。原来只认"太赶/太累"这类后缀，
        // 说「故宫只留 90 分钟」时名字捞不出来，整句被判成"没能理解"
        Matcher d = NAME_BEFORE_DURATION.matcher(text);
        return d.find() ? d.group(1) : null;
    }

    /**
     * 从候选活动清单里找出文本里被提到的那一个（消歧用）。
     *
     * <p>只做<b>完全相等</b>或<b>互为前缀</b>（较短者 ≥ 2 字）的匹配，刻意不做模糊包含：
     * "博物馆"是"中国丝绸博物馆"的子串，但两者不是一个地方。
     */
    public static String matchActivityName(List<Map<String, Object>> activities, String mentioned) {
        if (activities == null || mentioned == null || mentioned.isBlank()) {
            return null;
        }
        String want = mentioned.trim();
        for (Map<String, Object> act : activities) {
            String name = nameOf(act);
            if (name != null && name.equals(want)) {
                return name;
            }
        }
        for (Map<String, Object> act : activities) {
            String name = nameOf(act);
            if (name == null) {
                continue;
            }
            String shorter = name.length() <= want.length() ? name : want;
            String longer = name.length() <= want.length() ? want : name;
            if (shorter.length() >= 2 && longer.startsWith(shorter)) {
                return name;
            }
        }
        return null;
    }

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

    // ------------------------------------------------------------------ 提示词

    public static String buildPrompt(EditIntentRequest request) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是行程编辑助手。用户会对已生成的行程说一句修改指令，请把它转成结构化意图。\n\n");
        sb.append("允许的动作（action）只有七种：replace（替换）、remove（删除）、add（新增）、")
                .append("retime（调整时间/时长）、diagnose（只抱怨赶/满，让系统算负荷给建议）、")
                .append("transport（把交通方式换成指定的一种，如地铁/公交/打车/驾车/步行/骑行）、")
                .append("swap（交换两个景点的先后位置，如「交换颐和园和国家博物馆的位置」）。\n");
        sb.append("字段：action, targetName（要改的景点名，原文照抄）, newName（replace/add 的目标名）, ");
        sb.append("day（第几天，整数，没说就 null）, timeOfDay（morning|afternoon|evening，没说就 null）, ");
        sb.append("durationMin（retime 的目标时长或 add 的期望时长，没说就 null）, ");
        sb.append("confidence（0~1）, summary（一句话解释）。\n\n");
        sb.append("要求：\n");
        sb.append("1. 只输出一个 JSON 对象，不要任何解释文字。\n");
        sb.append("2. targetName / newName 必须是当前行程里真实存在的名字，或用户原话里写的名字，不要自己编造。\n");
        sb.append("3. 认不出动作就返回 {\"action\": null}，不要猜。\n");
        sb.append("4. 用户只说「太赶了」「第二天太满」这类感受、没有给出具体时长时，action=diagnose")
                .append("（系统会自己算负荷并给删减/缩时长建议）；只有明确给了目标时长才是 retime。\n");
        sb.append("5. 用户说「把它删了」「这个不要了」「再来一个」这类指代或省略时，")
                .append("必须结合下面最近对话与当前行程，把 targetName / newName 补成")
                .append("行程里真实存在（或用户原话里写过）的名字；补不出来就返回 {\"action\": null}，不要猜。\n");
        sb.append("6. 用户说「把所有的交通都换成地铁」这类交通方式改稿时，action=transport，")
                .append("newName 填用户原话里的方式词（地铁/公交/打车/驾车/步行/骑行等），")
                .append("targetName 留空 —— 它的目标是交通段本身，不是某个景点。\n");
        sb.append("7. 用户说「交换颐和园和国家博物馆的位置」「把 A 和 B 换个顺序」时，action=swap，")
                .append("targetName 填第一个景点，newName 填第二个景点（原文照抄）；")
                .append("这不是 replace —— 交换只调先后，不改变行程里有哪些景点。\n\n");

        List<Map<String, Object>> hist = request.getHistory();
        if (hist != null && !hist.isEmpty()) {
            sb.append("最近对话（时间正序）：\n");
            int from = Math.max(0, hist.size() - 8);
            for (Map<String, Object> h : hist.subList(from, hist.size())) {
                if (h == null) {
                    continue;
                }
                Object role = h.get("role");
                Object content = h.get("content");
                if (content == null || String.valueOf(content).isBlank()) {
                    continue;
                }
                sb.append("- ").append("assistant".equals(String.valueOf(role)) ? "助手" : "用户")
                        .append("：").append(content).append('\n');
            }
            sb.append('\n');
        }

        if (request.getCity() != null && !request.getCity().isBlank()) {
            sb.append("目标城市：").append(request.getCity()).append('\n');
        }
        List<Map<String, Object>> acts = request.getActivities();
        if (acts != null && !acts.isEmpty()) {
            sb.append("当前行程活动（格式：第N天 | 名称）：\n");
            for (Map<String, Object> act : acts) {
                Object day = act.get("day");
                sb.append("- day=").append(day == null ? "?" : day)
                        .append(" | ").append(nameOf(act)).append('\n');
            }
        }
        sb.append("\n用户指令：").append(request.getRawInput());
        return sb.toString();
    }

    // ------------------------------------------------------------------ LLM 输出解析

    /** @return 解析出的意图；JSON 不合法或动作缺失时返回 null（调用方据此走兜底） */
    public static EditIntent fromJson(JsonNode root, String rawInput) {
        if (root == null) {
            return null;
        }
        EditIntent out = new EditIntent();
        out.setRawInput(rawInput);
        out.setFallback(false);

        String action = textOrNull(root.get("action"));
        if (action != null) {
            out.setAction(action.trim().toLowerCase());
        }
        out.setTargetName(textOrNull(root.get("targetName")));
        out.setNewName(textOrNull(root.get("newName")));
        out.setTimeOfDay(textOrNull(root.get("timeOfDay")));

        JsonNode day = root.get("day");
        if (day != null && day.isNumber()) {
            out.setDay(day.asInt());
        }
        JsonNode dur = root.get("durationMin");
        if (dur != null && dur.isNumber()) {
            out.setDurationMin(dur.asInt());
        }
        JsonNode conf = root.get("confidence");
        if (conf != null && conf.isNumber()) {
            out.setConfidence(conf.asDouble());
        } else {
            out.setConfidence(0.8);
        }
        out.setSummary(textOrNull(root.get("summary")));

        // 动作必须是白名单之一，否则视为没解析出来 —— 不能让未知动作流到落地侧。
        // v1.50.0：transport 曾在提示词里但漏在白名单外（LLM 的交通改稿会被静默丢弃），一并补回
        if (out.getAction() == null || !List.of("replace", "remove", "add", "retime",
                "diagnose", "transport", "swap").contains(out.getAction())) {
            return null;
        }
        if (out.getSummary() == null) {
            out.setSummary(describe(out));
        }
        return out;
    }

    // ------------------------------------------------------------------ 小工具

    private static String describe(EditIntent it) {
        if (it.getAction() == null) {
            return "没能理解这句改稿指令";
        }
        String day = it.getDay() == null ? "" : "（第 " + it.getDay() + " 天）";
        // 名字可能还没补上（「再来一个」「把它删了」又没上下文）——
        // 直接拼会输出「新增 null」这种鬼话，用户看到只会更懵
        String unknown = "一个地方";
        return switch (it.getAction()) {
            case "replace" -> "把 " + orUnknown(it.getTargetName(), unknown)
                    + " 换成 " + orUnknown(it.getNewName(), unknown) + day;
            case "remove" -> "去掉 " + orUnknown(it.getTargetName(), unknown) + day;
            case "add" -> "新增 " + orUnknown(it.getNewName(), unknown) + day;
            case "retime" -> "调整 " + (it.getTargetName() == null ? "当天安排" : it.getTargetName())
                    + " 的时间" + day;
            case "diagnose" -> "看看" + (it.getDay() == null ? "行程" : "第 " + it.getDay() + " 天")
                    + "的安排合不合理";
            case "transport" -> "把" + (it.getDay() == null ? "全程" : "第 " + it.getDay() + " 天的")
                    + "交通换成 " + TransportModeRules.labelOrName(it.getNewName());
            case "swap" -> "把 " + orUnknown(it.getTargetName(), unknown)
                    + " 和 " + orUnknown(it.getNewName(), unknown) + " 的位置交换" + day;
            default -> "未知动作";
        };
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || node.isNull() || !node.isTextual()) {
            return null;
        }
        String s = node.asText().trim();
        return s.isEmpty() ? null : s;
    }

    private static final Pattern QUANTIFIER = Pattern.compile("(?:所有的?|全部的?|全都|全部|都)");

    /**
     * 剥掉名字片段里混进来的全称量词：「所有的行程的工具都」→「行程的工具」。
     * 剥完剩不下东西返回 {@code null} —— 那说明用户根本没点名对象，
     * 上层会走"请说清楚"的路径，绝不拿「都」当地名去行程里找。
     */
    private static String stripQuantifier(String s) {
        if (s == null) {
            return null;
        }
        String out = QUANTIFIER.matcher(s).replaceAll("").trim();
        return out.isEmpty() ? null : out;
    }

    /** 去掉名字尾部常见的语气词/量词，例如「加个咖啡馆吧」→「咖啡馆」 */
    private static String clean(String s) {
        if (s == null) {
            return null;
        }
        String out = s.trim();
        out = out.replaceAll("^(?:个|一下|一个)+", "");
        out = out.replaceAll("(?:吧|呢|啊|哦|啦|了|的)+$", "");
        return out.isEmpty() ? null : out;
    }

    private static Integer extractDay(String text) {
        Matcher m = DAY.matcher(text);
        if (!m.find()) {
            return null;
        }
        String g = m.group(1);
        if (g.length() == 1) {
            int idx = CN_DAY_CHARS.indexOf(g);
            if (idx >= 0) {
                return idx + 1;
            }
            if ("两".equals(g)) {
                return 2;
            }
        }
        try {
            return Integer.parseInt(g);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String extractTimeOfDay(String text) {
        Matcher m = TIME_OF_DAY.matcher(text);
        if (!m.find()) {
            return null;
        }
        return switch (m.group(1)) {
            case "上午", "早上", "早晨" -> "morning";
            case "中午", "下午", "午后" -> "afternoon";
            default -> "evening";
        };
    }

    private static Integer extractDurationMin(String text) {
        Matcher h = HOURS.matcher(text);
        if (h.find()) {
            Double hours = toNumber(h.group(1));
            if (hours != null) {
                return (int) Math.round(hours * 60);
            }
        }
        Matcher mi = MINUTES.matcher(text);
        if (mi.find()) {
            Double minutes = toNumber(mi.group(1));
            if (minutes != null) {
                return minutes.intValue();
            }
        }
        return null;
    }

    /** 阿拉伯数字或中文数字 → 数值；认不出返回 null（不给时长，其余字段照常生效） */
    private static Double toNumber(String s) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException ignored) {
            // 不是阿拉伯数字，按中文数字处理
        }
        if (s.length() == 1) {
            int idx = CN_DAY_CHARS.indexOf(s);
            if (idx >= 0) {
                return (double) (idx + 1);
            }
            if ("两".equals(s)) {
                return 2.0;
            }
        }
        return null;
    }
}
