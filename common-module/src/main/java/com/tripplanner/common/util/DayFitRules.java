package com.tripplanner.common.util;

import java.time.Duration;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 判断一个活动能不能合理地放进某一天，放不下时给出可替换的候选（v1.48.0）。
 *
 * <h3>解决什么问题</h3>
 * 「加个景点」以前一律接在当天最后一项之后 —— 不管那天上午其实空着两小时，
 * 也不管接上去已经排到 22:00。用户看到的结果就是"改出来的行程不合理"。
 * 这里把"这一天哪里还有空闲"算出来：有整段空档就放进空档、只剩末尾接得上就接末尾、
 * 一个像样的位置都没有就<b>不硬塞</b>，把「替换掉谁来腾位置」或「仍要放入并顺延」
 * 交回给用户决定。
 *
 * <h3>落位顺序为什么是 头段 → 中段 → 末尾</h3>
 * 用户要的是"根据时间空闲来放"。一天里闲着的整段窗口（含 09:00 到第一项之间的头段）
 * 就是愿意见到的落点；把新活动堆在最后只会让"本来松的一天"也越排越长。
 * 只有真的没有整段空档、末尾还接得上时，才退回旧的"接末尾"行为。
 *
 * <h3>为什么放 common-module</h3>
 * 与 {@link DayLoadRules} 同理由：纯逻辑（输入活动 Map、输出判定与候选），
 * 不依赖 Spring，单测可以直接跑。
 */
public final class DayFitRules {

    private DayFitRules() {
    }

    /** 一天有效游览窗口起点 09:00（分钟），与 {@link DayLoadRules#DAY_WINDOW_MIN} 同口径 */
    public static final int WINDOW_START_MIN = 9 * 60;

    /** 一天有效游览窗口终点 21:00（分钟），与 {@link DayLoadRules#DAY_WINDOW_MIN} 同口径 */
    public static final int WINDOW_END_MIN = 21 * 60;

    /** 插入活动在前后两段路程上预留的缓冲，与 {@code nextStartAfter} 的默认旅行时长一致 */
    public static final int TRAVEL_BUFFER_MIN = 30;

    /** 新增活动没给时长时的默认值，与 {@code addByCommand} 原口径一致 */
    public static final int DEFAULT_DURATION_MIN = 90;

    /** 一次最多给几个"可替换"候选：给太多等于没给 */
    static final int MAX_REPLACE_CANDIDATES = 3;

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");

    private static final LocalTime WINDOW_START = LocalTime.of(9, 0);

    private static final LocalTime WINDOW_END = LocalTime.of(21, 0);

    /** 现有活动缺时长时的兜底，与 {@code resequenceDayByTravel} 一致 */
    private static final int DEFAULT_ACT_DURATION_MIN = 60;

    /** 餐次/赶路/住宿不可替换 —— 再满也不该让用户拿一顿饭让位 */
    private static final List<String> UNREPLACEABLE_TYPES = List.of("meal", "transit", "stay");

    // ------------------------------------------------------------------ 判定

    /**
     * 判断 durationMin 分钟的新活动能不能放进这一天。
     *
     * <p>空档判据：{@code 前一项结束 + 前段路程 + 时长 + 缓冲 ≤ 后一项开始}。
     * 前段路程读活动上已有的 {@code travel_duration_min}，缺失按 30 分钟估；
     * 插入后落地侧会按真实路程重算顺延，估多了只是保守，估少了有顺延兜底。
     *
     * @param dayActs     当天的活动（按时间顺序），字段与 TripVersion JSON 一致
     * @param durationMin 新活动时长（分钟）；&le;0 时按默认 90 分钟
     * @return 放得下：{@code {fits:true, kind, position, start, dayEnd}}，
     *         {@code kind} 为 {@code empty | head | mid | tail}，{@code position} 是"当天第几项之前"；
     *         放不下：{@code {fits:false, dayEnd, projectedEnd, overrun, replaceCandidates}}
     */
    public static Map<String, Object> evaluate(List<Map<String, Object>> dayActs, int durationMin) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> acts = dayActs == null ? List.of() : dayActs;
        int dur = durationMin > 0 ? durationMin : DEFAULT_DURATION_MIN;

        List<LocalTime[]> spans = new ArrayList<>();
        boolean allTimed = true;
        for (Map<String, Object> a : acts) {
            LocalTime start = clockOf(a);
            LocalTime end = endOf(a);
            if (start == null || end == null) {
                allTimed = false;
                spans.add(null);
            } else {
                spans.add(new LocalTime[]{start, end});
            }
        }
        LocalTime dayEnd = null;
        for (int i = spans.size() - 1; i >= 0; i--) {
            if (spans.get(i) != null) {
                dayEnd = spans.get(i)[1];
                break;
            }
        }
        if (dayEnd != null) {
            out.put("dayEnd", clock(dayEnd));
        }

        if (acts.isEmpty()) {
            out.put("fits", true);
            out.put("kind", "empty");
            out.put("position", 0);
            out.put("start", clock(WINDOW_START));
            return out;
        }

        // 时间字段缺失（老数据）→ 判不了空档，退回"接末尾"的旧行为，不打扰用户
        if (!allTimed) {
            out.put("fits", true);
            out.put("kind", "tail");
            out.put("position", acts.size());
            out.put("start", dayEnd == null
                    ? clock(WINDOW_START) : clock(dayEnd.plusMinutes(TRAVEL_BUFFER_MIN)));
            return out;
        }

        // ① 头段：09:00 → 第一项开始
        if (minutesBetween(WINDOW_START, spans.get(0)[0]) >= dur + TRAVEL_BUFFER_MIN) {
            return fits(out, "head", 0, WINDOW_START);
        }

        // ② 中段空档：前一项结束 + 路程 → 后一项开始（取最早放得下的那段）
        for (int i = 0; i + 1 < spans.size(); i++) {
            LocalTime gapStart = spans.get(i)[1].plusMinutes(travelOf(acts.get(i)));
            if (minutesBetween(gapStart, spans.get(i + 1)[0]) >= dur + TRAVEL_BUFFER_MIN) {
                return fits(out, "mid", i + 1, gapStart);
            }
        }

        // ③ 末尾接续：当天最后一项结束 + 缓冲之后还放得下
        LocalTime tailStart = dayEnd.plusMinutes(TRAVEL_BUFFER_MIN);
        if (minutesBetween(tailStart, WINDOW_END) >= dur) {
            return fits(out, "tail", acts.size(), tailStart);
        }

        // 没有一个位置放得下：如实报"会排到几点"，并给出可替换的候选
        LocalTime projectedEnd = tailStart.plusMinutes(dur);
        out.put("fits", false);
        out.put("projectedEnd", clock(projectedEnd));
        out.put("overrun", projectedEnd.isAfter(WINDOW_END));
        out.put("replaceCandidates", replaceCandidates(acts));
        return out;
    }

    private static Map<String, Object> fits(Map<String, Object> out, String kind,
                                            int position, LocalTime start) {
        out.put("fits", true);
        out.put("kind", kind);
        out.put("position", position);
        out.put("start", clock(start));
        return out;
    }

    /**
     * 放不下时的"可替换"候选：让位代价最小的排前面。
     *
     * <p>排序判据：可选项(optional) &lt; 常规 &lt; 必去(must)，同级取时长短的 ——
     * 让用户尽快看到"换掉谁损失最小"。餐次/赶路/住宿天然不可替换。
     */
    private static List<Map<String, Object>> replaceCandidates(List<Map<String, Object>> acts) {
        List<Map<String, Object>> droppable = new ArrayList<>();
        for (Map<String, Object> a : acts) {
            if (!UNREPLACEABLE_TYPES.contains(typeOf(a)) && !nameOf(a).isEmpty()) {
                droppable.add(a);
            }
        }
        droppable.sort(Comparator
                .comparingInt(DayFitRules::priorityRank)
                .thenComparingInt(DayFitRules::durationOf));

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> a : droppable) {
            if (out.size() >= MAX_REPLACE_CANDIDATES) {
                break;
            }
            int dur = durationOf(a);
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("name", nameOf(a));
            c.put("durationMin", dur);
            c.put("label", "替换「" + nameOf(a) + "」（少排 " + dur + " 分钟）");
            out.add(c);
        }
        return out;
    }

    private static int priorityRank(Map<String, Object> act) {
        Object v = act.get("priority");
        String p = v == null ? "" : String.valueOf(v).trim().toLowerCase();
        return switch (p) {
            case "optional" -> 0;
            case "must" -> 2;
            default -> 1;
        };
    }

    // ------------------------------------------------------------------ 文案

    /** 放不下时给用户的那句话（前端卡片上方展示） */
    public static String askText(int day, String newName, int durationMin, Map<String, Object> fit) {
        StringBuilder sb = new StringBuilder("第 ").append(day).append(" 天");
        Object dayEnd = fit.get("dayEnd");
        if (dayEnd == null) {
            sb.append("时间已经排满");
        } else {
            sb.append("已经排到 ").append(dayEnd);
        }
        sb.append("，没有能整段放下「").append(newName).append("」（")
                .append(durationMin).append(" 分钟）的空档。");
        sb.append("可以替换一个安排，或直接仍要放入。");
        return sb.toString();
    }

    /** 「仍要放入」按钮的文案：如实预告会排到几点 */
    public static String insertLabel(int day, Map<String, Object> fit) {
        Object projectedEnd = fit.get("projectedEnd");
        return projectedEnd == null
                ? "仍要放入第 " + day + " 天"
                : "仍要放入第 " + day + " 天（会排到 " + projectedEnd + "）";
    }

    // ------------------------------------------------------------------ 字段读取

    private static LocalTime clockOf(Map<String, Object> act) {
        if (act == null) {
            return null;
        }
        return parseClock(first(act.get("scheduledStart"), first(act.get("scheduled_start"), act.get("startTime"))));
    }

    /** 活动的结束时刻：有 scheduled_end/endTime 直接用，否则用 开始+时长 推 */
    private static LocalTime endOf(Map<String, Object> act) {
        if (act == null) {
            return null;
        }
        LocalTime end = parseClock(first(act.get("scheduledEnd"), first(act.get("scheduled_end"), act.get("endTime"))));
        if (end != null) {
            return end;
        }
        LocalTime start = clockOf(act);
        return start == null ? null : start.plusMinutes(durationOf(act));
    }

    private static int durationOf(Map<String, Object> act) {
        int d = numToInt(first(act.get("durationMin"), act.get("duration_min")), DEFAULT_ACT_DURATION_MIN);
        return d <= 0 ? DEFAULT_ACT_DURATION_MIN : d;
    }

    private static int travelOf(Map<String, Object> act) {
        int t = numToInt(first(act.get("travelDurationMin"), act.get("travel_duration_min")),
                TRAVEL_BUFFER_MIN);
        return Math.max(0, t);
    }

    private static String typeOf(Map<String, Object> act) {
        Object v = first(act.get("activity_type"), first(act.get("activityType"), act.get("type")));
        return v == null ? "" : String.valueOf(v).trim().toLowerCase();
    }

    private static String nameOf(Map<String, Object> act) {
        Object v = first(act.get("poi_name"), first(act.get("poiName"), act.get("name")));
        return v == null ? "" : String.valueOf(v);
    }

    private static LocalTime parseClock(Object v) {
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v).trim();
        int tIdx = s.indexOf('T');
        if (tIdx >= 0) {
            s = s.substring(tIdx + 1);
        }
        if (s.length() > 8) {
            s = s.substring(0, 8);
        }
        try {
            return LocalTime.parse(s);
        } catch (Exception e) {
            return null;
        }
    }

    private static int minutesBetween(LocalTime from, LocalTime to) {
        return (int) Duration.between(from, to).toMinutes();
    }

    private static String clock(LocalTime t) {
        return t.format(CLOCK);
    }

    private static Object first(Object a, Object b) {
        if (a != null && !String.valueOf(a).isBlank()) {
            return a;
        }
        return b;
    }

    private static int numToInt(Object v, int dft) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Exception e) {
            return dft;
        }
    }
}
