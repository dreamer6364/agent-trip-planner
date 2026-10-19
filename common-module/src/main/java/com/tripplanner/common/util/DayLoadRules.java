package com.tripplanner.common.util;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 算一天的行程负荷，并给出<b>可执行</b>的减负建议（v1.43.0 功能 2B）。
 *
 * <h3>解决什么问题</h3>
 * 用户说「太赶了」「第二天太满了」，以前系统只能回一句"请说清想要多长"——
 * 把该自己算的东西推回给用户。这里负责把"赶"变成可以核对的数字
 * （景点数、游览时长、路上耗时、排到几点），再变成两条能直接落地的建议
 * （删掉哪个、谁缩到多少分钟）。
 *
 * <h3>为什么建议必须是"可执行"的</h3>
 * "建议你减少一些景点"这种话对用户没有任何价值 —— 他还得自己决定删哪个、
 * 缩到多久。这里生成的每条建议都带齐 {@code action / targetName / durationMin}，
 * 落地侧拿到就能当改稿指令执行（{@code remove} 或 {@code retime}）。
 * 用户点一下卡片，改动就完成了。
 *
 * <h3>为什么放 common-module</h3>
 * 负荷计算与建议生成是纯逻辑（输入活动 Map、输出数字与建议），不依赖 Spring。
 * 放 common-module 是为了让"算负荷"这件事在单测里可以直接跑，
 * 也避免 trip-service 里再长出一份只有它自己用的计算代码。
 */
public final class DayLoadRules {

    private DayLoadRules() {
    }

    /** 一天有效游览窗口 09:00–21:00（分钟）：排超过这个量就一定拖到深夜 */
    public static final int DAY_WINDOW_MIN = 720;

    /** 占用达到窗口的这个比例算「偏满」：再塞东西就得熬夜 */
    public static final double BUSY_RATIO = 0.8;

    /** 缺时长时的默认值，与 {@code AlternativeService#resequenceDayByTravel} 的口径一致 */
    static final int DEFAULT_DURATION_MIN = 60;

    /** 缩时长建议的下限：再短就不是"游览"了 */
    private static final int MIN_SHRINK_TARGET_MIN = 60;

    /** 少于这么多项时不给"删掉"建议：删任何一项都会明显改变行程，不该由系统替用户决定 */
    private static final int MIN_ACTS_FOR_REMOVE = 3;

    /** 只有长于这个值的景点才值得建议"缩一半" */
    private static final int MIN_DURATION_FOR_SHRINK = 120;

    /** 一次最多给几条建议：给太多等于没给 */
    private static final int MAX_SUGGESTIONS = 3;

    /** 餐次/赶路/住宿不是"可删的景点"：再满也不该建议用户删掉一顿饭 */
    private static final List<String> UNDROPPABLE_TYPES = List.of("meal", "transit", "stay");

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");

    private static final LocalTime WINDOW_END = LocalTime.of(21, 0);

    // ------------------------------------------------------------------ 负荷

    /**
     * 算一天（或一个时段）的负荷。
     *
     * @param dayActs 当天的活动（按时段顺序），字段与 TripVersion JSON 里的活动一致
     * @return {@code {count, visitMin, travelMin, totalMin, ratio, level, start, end, pastWindow}}；
     *         {@code level} 为 {@code ok | busy | overload}；没有时间字段时 start/end 缺失
     */
    public static Map<String, Object> analyze(List<Map<String, Object>> dayActs) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> acts = dayActs == null ? List.of() : dayActs;
        int visitMin = 0;
        int travelMin = 0;
        for (int i = 0; i < acts.size(); i++) {
            visitMin += durationOf(acts.get(i));
            // 活动 i 上的 travel_* 表示「i → i+1」这一段；当天最后一项之后没有路程
            if (i < acts.size() - 1) {
                travelMin += travelOf(acts.get(i));
            }
        }
        int totalMin = visitMin + travelMin;
        double ratio = totalMin / (double) DAY_WINDOW_MIN;

        out.put("count", acts.size());
        out.put("visitMin", visitMin);
        out.put("travelMin", travelMin);
        out.put("totalMin", totalMin);
        out.put("ratio", Math.round(ratio * 100.0) / 100.0);
        out.put("level", levelOf(ratio));
        LocalTime start = clockOf(acts.isEmpty() ? null : acts.get(0));
        LocalTime end = endOf(acts.isEmpty() ? null : acts.get(acts.size() - 1));
        if (start != null) {
            out.put("start", start.format(CLOCK));
        }
        if (end != null) {
            out.put("end", end.format(CLOCK));
            out.put("pastWindow", end.isAfter(WINDOW_END));
        }
        return out;
    }

    private static String levelOf(double ratio) {
        if (ratio > 1.0) {
            return "overload";
        }
        if (ratio >= BUSY_RATIO) {
            return "busy";
        }
        return "ok";
    }

    /**
     * 挑出"最满"的那一天。
     *
     * <p>用户只说「太赶了」没说哪天时用它。占比相同取较早的一天 ——
     * 判据必须确定，不能两次调用给出不同答案。
     *
     * @return 天数（1 基）；没有任何活动时返回 -1
     */
    public static int mostLoadedDay(List<Map<String, Object>> activities) {
        if (activities == null || activities.isEmpty()) {
            return -1;
        }
        Map<Integer, List<Map<String, Object>>> byDay = new LinkedHashMap<>();
        for (Map<String, Object> a : activities) {
            byDay.computeIfAbsent(dayOf(a), k -> new ArrayList<>()).add(a);
        }
        int best = -1;
        double bestRatio = -1;
        for (Map.Entry<Integer, List<Map<String, Object>>> e : byDay.entrySet()) {
            double ratio = ((Number) analyze(e.getValue()).get("ratio")).doubleValue();
            if (ratio > bestRatio) {
                bestRatio = ratio;
                best = e.getKey();
            }
        }
        return best;
    }

    /**
     * 挑出"最松"的那一天。
     *
     * <p>对话推荐地点后的默认落点（v1.44.0 功能 3）：用户只说「推荐一个博物馆」，
     * 没说加哪天。加在最满的那天等于把推荐变成添乱，所以挑占比最低的这天。
     * 与 {@link #mostLoadedDay} 同一个口径：打平取较早的一天，判据必须确定。
     *
     * @return 天数（1 基）；没有任何活动时返回 -1
     */
    public static int leastLoadedDay(List<Map<String, Object>> activities) {
        if (activities == null || activities.isEmpty()) {
            return -1;
        }
        Map<Integer, List<Map<String, Object>>> byDay = new LinkedHashMap<>();
        for (Map<String, Object> a : activities) {
            byDay.computeIfAbsent(dayOf(a), k -> new ArrayList<>()).add(a);
        }
        int best = -1;
        double bestRatio = Double.MAX_VALUE;
        for (Map.Entry<Integer, List<Map<String, Object>>> e : byDay.entrySet()) {
            double ratio = ((Number) analyze(e.getValue()).get("ratio")).doubleValue();
            if (ratio < bestRatio) {
                bestRatio = ratio;
                best = e.getKey();
            }
        }
        return best;
    }

    /**
     * 取某一天的活动（1 基）。
     *
     * <p>放这里而不是各服务自己写循环：两个服务都要"按天取活动"，
     * 各写一遍必然出现一处用 {@code day} 另一处用 {@code seq} 的漂移。
     */
    public static List<Map<String, Object>> ofDay(List<Map<String, Object>> activities, Integer day) {
        if (activities == null || day == null) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> a : activities) {
            if (dayOf(a) == day) {
                out.add(a);
            }
        }
        return out;
    }

    /**
     * 按时段过滤活动（用户说「下午太赶了」时就只看下午那几项）。
     *
     * <p>没有时间字段的活动进不来 —— 过滤结果可能为空，调用方应退回全天。
     */
    public static List<Map<String, Object>> ofTimeOfDay(List<Map<String, Object>> acts, String timeOfDay) {
        if (acts == null || timeOfDay == null) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> a : acts) {
            LocalTime t = clockOf(a);
            if (t == null) {
                continue;
            }
            int h = t.getHour();
            boolean match = switch (timeOfDay) {
                case "morning" -> h < 12;
                case "afternoon" -> h >= 12 && h < 18;
                case "evening" -> h >= 18;
                default -> false;
            };
            if (match) {
                out.add(a);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ 建议

    /**
     * 给出可执行的减负建议（v1.43.0 功能 2B）。
     *
     * <p>安排合理（{@code level=ok}）时一条都不给 —— 用户没抱怨满，就不要主动劝他删景点。
     *
     * <p>三条建议的取向：
     * <ol>
     *   <li><b>删掉最短的可删项</b>：体验损失最小；餐次/赶路/住宿不可删</li>
     *   <li><b>最长的一项缩到一半</b>（按 30 分钟取整、不低于 1 小时）</li>
     *   <li><b>超载时再删一个次短的</b>：只删一条还不解决问题时才给</li>
     * </ol>
     *
     * @return 每项 {@code {id, action, targetName, durationMin, label, savesMin}}；
     *         {@code durationMin} 仅 retime 建议有值
     */
    public static List<Map<String, Object>> suggestions(List<Map<String, Object>> dayActs) {
        List<Map<String, Object>> acts = dayActs == null ? List.of() : dayActs;
        Map<String, Object> load = analyze(acts);
        String level = String.valueOf(load.get("level"));
        if (!"busy".equals(level) && !"overload".equals(level)) {
            return List.of();
        }

        List<Map<String, Object>> out = new ArrayList<>();
        int seq = 0;

        // ① 删掉最短的可删项
        if (acts.size() >= MIN_ACTS_FOR_REMOVE) {
            Map<String, Object> shortest = shortestDroppable(acts, null);
            if (shortest != null) {
                int dur = durationOf(shortest);
                out.add(suggestion(++seq, "remove", nameOf(shortest), null,
                        "删掉 " + nameOf(shortest) + "，当天少排 " + dur + " 分钟", dur));
            }
        }

        // ② 最长的一项缩到一半
        Map<String, Object> longest = longest(acts);
        if (longest != null && durationOf(longest) >= MIN_DURATION_FOR_SHRINK) {
            int d = durationOf(longest);
            int target = Math.max(MIN_SHRINK_TARGET_MIN, (int) Math.round(d / 60.0) * 30);
            if (target < d) {
                out.add(suggestion(++seq, "retime", nameOf(longest), target,
                        "把 " + nameOf(longest) + " 从 " + d + " 分钟缩到 " + target + " 分钟", d - target));
            }
        }

        // ③ 仍然超载且项足够多：再删一个次短的（与 ① 不同项）
        if ("overload".equals(level) && acts.size() >= MIN_ACTS_FOR_REMOVE + 1) {
            Map<String, Object> first = out.isEmpty() ? null : out.get(0);
            String exclude = first == null ? null : String.valueOf(first.get("targetName"));
            Map<String, Object> second = shortestDroppable(acts, exclude);
            if (second != null) {
                int dur = durationOf(second);
                out.add(suggestion(++seq, "remove", nameOf(second), null,
                        "再删掉 " + nameOf(second) + "，还能少排 " + dur + " 分钟", dur));
            }
        }

        return out.size() > MAX_SUGGESTIONS ? new ArrayList<>(out.subList(0, MAX_SUGGESTIONS)) : out;
    }

    private static Map<String, Object> suggestion(int seq, String action, String targetName,
                                                  Integer durationMin, String label, int savesMin) {
        Map<String, Object> one = new LinkedHashMap<>();
        one.put("id", "sg-" + seq);
        one.put("action", action);
        one.put("targetName", targetName);
        if (durationMin != null) {
            one.put("durationMin", durationMin);
        }
        one.put("label", label);
        one.put("savesMin", savesMin);
        return one;
    }

    /** 最短的"可删"活动；exclude 指定的名字跳过（用于找次短项） */
    private static Map<String, Object> shortestDroppable(List<Map<String, Object>> acts, String exclude) {
        Map<String, Object> best = null;
        for (Map<String, Object> a : acts) {
            if (!isDroppable(a)) {
                continue;
            }
            if (exclude != null && exclude.equals(nameOf(a))) {
                continue;
            }
            if (best == null || durationOf(a) < durationOf(best)) {
                best = a;
            }
        }
        return best;
    }

    private static Map<String, Object> longest(List<Map<String, Object>> acts) {
        Map<String, Object> best = null;
        for (Map<String, Object> a : acts) {
            if (best == null || durationOf(a) > durationOf(best)) {
                best = a;
            }
        }
        return best;
    }

    private static boolean isDroppable(Map<String, Object> act) {
        return !UNDROPPABLE_TYPES.contains(typeOf(act));
    }

    // ------------------------------------------------------------------ 文案

    /**
     * 诊断结论的一句话（给用户看的）。
     *
     * <p>只陈述算出来的事实（几项、游览多久、路上多久、排到几点）和分级结论，
     * <b>不在这里编建议</b> —— 建议由 {@link #suggestions} 出，两边各司其职。
     */
    public static String describe(int day, Map<String, Object> load) {
        int count = ((Number) load.get("count")).intValue();
        int visit = ((Number) load.get("visitMin")).intValue();
        int travel = ((Number) load.get("travelMin")).intValue();
        StringBuilder sb = new StringBuilder();
        sb.append("第 ").append(day).append(" 天安排了 ").append(count).append(" 项，游览 ")
                .append(visit).append(" 分钟、路上 ").append(travel).append(" 分钟");
        Object start = load.get("start");
        Object end = load.get("end");
        if (start != null && end != null) {
            sb.append("，从 ").append(start).append(" 排到 ").append(end);
        }
        String level = String.valueOf(load.get("level"));
        if ("overload".equals(level)) {
            sb.append("，超出了一天能舒服安排的量（有效游览时间约 ")
                    .append(DAY_WINDOW_MIN / 60).append(" 小时）");
        } else if ("busy".equals(level)) {
            sb.append("，安排得比较满");
        } else {
            sb.append("，还有余量");
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ 字段读取

    private static int dayOf(Map<String, Object> act) {
        return numToInt(act.get("day"), 1);
    }

    private static int durationOf(Map<String, Object> act) {
        int d = numToInt(first(act.get("durationMin"), act.get("duration_min")), DEFAULT_DURATION_MIN);
        return d <= 0 ? DEFAULT_DURATION_MIN : d;
    }

    private static int travelOf(Map<String, Object> act) {
        return numToInt(first(act.get("travelDurationMin"), first(act.get("travel_duration_min"), 0)), 0);
    }

    private static String typeOf(Map<String, Object> act) {
        Object v = first(act.get("activity_type"), first(act.get("activityType"), act.get("type")));
        return v == null ? "" : String.valueOf(v).trim().toLowerCase();
    }

    private static String nameOf(Map<String, Object> act) {
        Object v = first(act.get("poi_name"), first(act.get("poiName"), act.get("name")));
        return v == null ? "" : String.valueOf(v);
    }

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
