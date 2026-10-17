package com.tripplanner.plan.agent.edit;

import com.fasterxml.jackson.databind.JsonNode;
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

    private static final Pattern REMOVE = Pattern.compile(
            "(?:去掉|删除|移除|不要|别去|不去|取消|拿掉|删掉)\\s*([^\\s，,。、！!？?]{1,20})");

    private static final Pattern ADD = Pattern.compile(
            "(?:加上|增加|添加|新增|加个|来个|补个|安排个|再加|加)\\s*([^\\s，,。、！!？?]{1,20})");

    /** 只认"明显在说时间/强度"的说法；"故宫"这种名字不会命中 */
    private static final Pattern RETIME = Pattern.compile(
            "太赶|太紧|太累|太满|太密|别那么赶|不那么赶|紧凑|时间太长|时间太短|延长|缩短|多留|少留|晚点|早点");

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

        Matcher m = REPLACE.matcher(text);
        if (m.find()) {
            out.setAction("replace");
            out.setTargetName(clean(m.group(1)));
            out.setNewName(clean(m.group(2)));
            out.setConfidence(0.8);
        } else if ((m = REMOVE.matcher(text)).find()) {
            out.setAction("remove");
            out.setTargetName(clean(m.group(1)));
            out.setConfidence(0.75);
        } else if ((m = ADD.matcher(text)).find()) {
            out.setAction("add");
            out.setNewName(clean(m.group(1)));
            out.setConfidence(0.7);
        } else {
            // 没有 replace/remove/add 动词时，才看"是不是在说时间/强度"：
            // ① 明确说了太赶/延长这类词；② 直接给了具体时长（"故宫待 2 小时"）。
            // 只抱怨赶/满而不给时长的说法解析为 diagnose（v1.43.0 功能 2B）——
            // 让系统算负荷给建议，而不是硬猜一个"缩短 20%"之类的魔法比例。
            Integer durationMin = extractDurationMin(text);
            boolean retimeWord = RETIME.matcher(text).find();
            if (!retimeWord && durationMin == null) {
                out.setNotice("没能理解这句改稿指令");
                out.setConfidence(0.0);
                return out;
            }
            if (retimeWord && durationMin == null) {
                out.setAction("diagnose");
                out.setConfidence(0.6);
            } else {
                // 这类说法常常不点名景点，只带天或时段，故 isComplete() 认可 day != null
                out.setAction("retime");
                out.setTargetName(nearestName(text));
                out.setConfidence(0.55);
            }
        }

        out.setDay(extractDay(text));
        out.setTimeOfDay(extractTimeOfDay(text));
        out.setDurationMin(extractDurationMin(text));
        out.setSummary(describe(out));
        return out;
    }

    /** 在"太赶"这类没点名景点的句子里，尝试从文本里捞出一个像景点名的片段 */
    private static String nearestName(String text) {
        Matcher m = Pattern.compile("([\\u4e00-\\u9fa5A-Za-z]{2,12})(?:太赶|太累|太紧|待太久|时间太长)")
                .matcher(text);
        return m.find() ? m.group(1) : null;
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
        sb.append("允许的动作（action）只有五种：replace（替换）、remove（删除）、add（新增）、")
                .append("retime（调整时间/时长）、diagnose（只抱怨赶/满，让系统算负荷给建议）。\n");
        sb.append("字段：action, targetName（要改的景点名，原文照抄）, newName（replace/add 的目标名）, ");
        sb.append("day（第几天，整数，没说就 null）, timeOfDay（morning|afternoon|evening，没说就 null）, ");
        sb.append("durationMin（retime 的目标时长或 add 的期望时长，没说就 null）, ");
        sb.append("confidence（0~1）, summary（一句话解释）。\n\n");
        sb.append("要求：\n");
        sb.append("1. 只输出一个 JSON 对象，不要任何解释文字。\n");
        sb.append("2. targetName / newName 必须是当前行程里真实存在的名字，或用户原话里写的名字，不要自己编造。\n");
        sb.append("3. 认不出动作就返回 {\"action\": null}，不要猜。\n");
        sb.append("4. 用户只说「太赶了」「第二天太满」这类感受、没有给出具体时长时，action=diagnose")
                .append("（系统会自己算负荷并给删减/缩时长建议）；只有明确给了目标时长才是 retime。\n\n");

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

        // 动作必须是五种之一，否则视为没解析出来 —— 不能让未知动作流到落地侧
        if (out.getAction() == null || !List.of("replace", "remove", "add", "retime", "diagnose").contains(out.getAction())) {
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
        return switch (it.getAction()) {
            case "replace" -> "把 " + it.getTargetName() + " 换成 " + it.getNewName() + day;
            case "remove" -> "去掉 " + it.getTargetName() + day;
            case "add" -> "新增 " + it.getNewName() + day;
            case "retime" -> "调整 " + (it.getTargetName() == null ? "当天安排" : it.getTargetName())
                    + " 的时间" + day;
            case "diagnose" -> "看看" + (it.getDay() == null ? "行程" : "第 " + it.getDay() + " 天")
                    + "的安排合不合理";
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
