package com.tripplanner.worker.service;

import com.tripplanner.common.util.NameNormalizer;
import com.tripplanner.worker.solver.model.ActivityVar;
import com.tripplanner.worker.util.ActivityIds;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * LLM 行程结果的落库前校验与修补（ISSUE-014）
 *
 * <p>此前 LLM 返回什么就原样落库：{@code {success:false, activities:[]}} 会被当成一次成功的规划，
 * 用户看到"规划完成"却是空白行程；排到 23:00 的景点、重复的景点、缺失的餐次也全都照单全收。
 * 这里做四件事：</p>
 * <ol>
 *   <li>同一天同名景点去重（LLM 最爱把同一个景点排在两天或一天内排两次）；</li>
 *   <li>21:00 收尾硬约束 —— 超时的活动压缩，压不下（或 21:00 之后才开始）的直接剔除；</li>
 *   <li>每天早餐/午餐/晚餐保底，缺失就按餐窗补一个；</li>
 *   <li>按时间重排 seq。</li>
 * </ol>
 *
 * <p>时间表示：分钟数相对行程起点，跨天按 {@code +1440/天} 累加（见 ISSUE-015）。
 * 当前 LLM 结果仍是"塌缩到第 1 天"的旧表示，本类对两种表示都成立 —— 取模得到当天内的分钟数，
 * 补餐次时的天基准从当天已有活动推导，不硬编码 {@code (day-1)*1440}。</p>
 */
@Slf4j
@Component
public class ItinerarySanitizer {

    /** 每日收尾时间：21:00（景点闭园 / 晚餐收档） */
    public static final int DAY_END_LIMIT_MIN = 21 * 60;

    public static final int MINUTES_PER_DAY = 24 * 60;

    /** 压缩后仍短于此值的活动没有体验价值，直接剔除 */
    private static final int MIN_KEEP_DURATION_MIN = 30;

    private static final int LUNCH_START = 11 * 60 + 30;
    private static final int LUNCH_DURATION = 90;
    private static final int DINNER_START = 17 * 60 + 30;
    private static final int DINNER_DURATION = 120;

    /**
     * @param llmActivities LLM 返回的原始活动（用于取 day 字段）
     * @param converted     由 {@code llmActivities} 转换得到的活动变量（两者一一对应）
     * @return 去重 / 截断 / 补餐次并重排 seq 之后的列表
     */
    public List<ActivityVar> sanitize(List<Map<String, Object>> llmActivities, List<ActivityVar> converted) {
        return sanitize(llmActivities, converted, 0);
    }

    /**
     * @param tripId 行程 ID —— ISSUE-016：补出来的餐次 ID 也要内容寻址，
     *               重复消费时产出的 ID 才能与上一次完全一致
     * @see #sanitize(List, List, int)
     */
    public List<ActivityVar> sanitize(String tripId,
                                      List<Map<String, Object>> llmActivities,
                                      List<ActivityVar> converted,
                                      int tripStartMinOfDay) {
        if (converted == null || converted.isEmpty()) {
            return List.of();
        }

        List<DayAct> acts = zip(llmActivities, converted).stream()
                .map(da -> new DayAct(da.day(), shift(da.act(), tripStartMinOfDay)))
                .toList();
        List<DayAct> deduped = dedupeSameDaySameName(acts);
        List<DayAct> inTime = clampToDayEnd(deduped);
        List<DayAct> withMeals = ensureDailyMeals(inTime, tripId);
        return reindex(withMeals).stream()
                .map(act -> shift(act, -tripStartMinOfDay))
                .toList();
    }

    /**
     * @param llmActivities      LLM 返回的原始活动（用于取 day 字段）
     * @param converted          由 {@code llmActivities} 转换得到的活动变量（两者一一对应）
     * @param tripStartMinOfDay  行程起点在当天中的分钟数（如 09:00 → 540）。
     *                           落库用的是"相对行程起点的分钟数"，而 21:00 约束与补餐次
     *                           必须按"当天中的时刻"判断，故内部先折算成绝对分钟再折算回去。
     * @return 去重 / 截断 / 补餐次并重排 seq 之后的列表
     */
    public List<ActivityVar> sanitize(List<Map<String, Object>> llmActivities,
                                      List<ActivityVar> converted,
                                      int tripStartMinOfDay) {
        return sanitize("", llmActivities, converted, tripStartMinOfDay);
    }

    /**
     * 没有原始 day 字段时（如启发式降级结果）按分钟数反推所属天：
     * {@code day = 1 + (minutes + tripStartMinOfDay) / 1440}
     */
    public List<ActivityVar> sanitizeByDay(List<ActivityVar> converted, int tripStartMinOfDay) {
        return sanitizeByDay("", converted, tripStartMinOfDay);
    }

    /** @see #sanitizeByDay(List, int) */
    public List<ActivityVar> sanitizeByDay(String tripId, List<ActivityVar> converted, int tripStartMinOfDay) {
        if (converted == null || converted.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> raw = converted.stream()
                .map(a -> Map.<String, Object>of("day",
                        1 + (Math.max(0, a.getEarliestMin() + tripStartMinOfDay) / MINUTES_PER_DAY)))
                .toList();
        return sanitize(tripId, raw, converted, tripStartMinOfDay);
    }

    private static ActivityVar shift(ActivityVar act, int offsetMinutes) {
        if (offsetMinutes == 0) {
            return act;
        }
        return act.toBuilder()
                .earliestMin(act.getEarliestMin() + offsetMinutes)
                .latestMin(act.getLatestMin() + offsetMinutes)
                .build();
    }

    // ------------------------------------------------------------------ 1. 去重

    private List<DayAct> dedupeSameDaySameName(List<DayAct> acts) {
        Set<String> seen = new HashSet<>();
        List<DayAct> kept = new ArrayList<>();
        for (DayAct da : acts) {
            // 归一化比较（剥行政后缀）：同天里"西湖"与"西湖风景区"视为同一处，合并掉
            String key = da.day() + "#" + NameNormalizer.normalizeName(da.act().getName());
            if (seen.add(key)) {
                kept.add(da);
            } else {
                log.warn("剔除重复景点: day={}, name={}", da.day(), da.act().getName());
            }
        }
        return kept;
    }

    // --------------------------------------------------- 2. 21:00 收尾硬约束

    private List<DayAct> clampToDayEnd(List<DayAct> acts) {
        List<DayAct> kept = new ArrayList<>();
        for (DayAct da : acts) {
            ActivityVar act = da.act();
            if (isVirtual(act)) {
                kept.add(da);
                continue;
            }
            int start = act.getEarliestMin();
            int end = Math.max(act.getLatestMin(), start + durationOf(act));
            int startOfDay = minuteOfDay(start);
            int endOfDay = minuteOfDay(end);
            int dayBase = start - startOfDay;

            if (startOfDay >= DAY_END_LIMIT_MIN) {
                log.warn("剔除 21:00 之后才开始的活动: day={}, name={}, start={}", da.day(), act.getName(), fmt(startOfDay));
                continue;
            }
            if (endOfDay <= DAY_END_LIMIT_MIN) {
                kept.add(da);
                continue;
            }

            int newEnd = dayBase + DAY_END_LIMIT_MIN;
            int newDuration = newEnd - start;
            int minAcceptable = Math.min(MIN_KEEP_DURATION_MIN, Math.max(15, act.getMinDurationMin()));
            if (newDuration < minAcceptable) {
                log.warn("剔除压不进 21:00 的活动: day={}, name={}, 压缩后仅{}分钟", da.day(), act.getName(), newDuration);
                continue;
            }
            log.warn("压缩超时活动到 21:00: day={}, name={}, {}分钟 -> {}分钟", da.day(), act.getName(), end - start, newDuration);
            kept.add(new DayAct(da.day(), act.toBuilder()
                    .latestMin(newEnd)
                    .preferredDurationMin(newDuration)
                    .maxDurationMin(newDuration)
                    .minDurationMin(Math.min(act.getMinDurationMin(), newDuration))
                    .build()));
        }
        return kept;
    }

    // ------------------------------------------------------------- 3. 餐次保底

    private List<DayAct> ensureDailyMeals(List<DayAct> acts, String tripId) {
        if (acts.isEmpty()) {
            return acts;
        }
        Set<Integer> days = new TreeSet<>();
        for (DayAct da : acts) {
            days.add(da.day());
        }

        Set<String> present = new HashSet<>();
        for (DayAct da : acts) {
            String kind = mealKindOf(da.act());
            if (kind != null) {
                present.add(da.day() + "#" + kind);
            }
        }

        List<DayAct> result = new ArrayList<>(acts);
        for (Integer day : days) {
            int dayBase = dayBaseOf(acts, day);
            if (!present.contains(day + "#lunch")) {
                result.add(new DayAct(day, buildMeal(tripId, day, "午餐", dayBase + LUNCH_START, LUNCH_DURATION)));
                log.info("补齐缺失的午餐: day={}", day);
            }
            if (!present.contains(day + "#dinner")) {
                result.add(new DayAct(day, buildMeal(tripId, day, "晚餐", dayBase + DINNER_START, DINNER_DURATION)));
                log.info("补齐缺失的晚餐: day={}", day);
            }
        }
        return result;
    }

    /** 当天已有活动里最早的那个推导出"第 N 天的分钟基准"，兼容塌缩表示与跨天累加表示 */
    private int dayBaseOf(List<DayAct> acts, int day) {
        int min = Integer.MAX_VALUE;
        for (DayAct da : acts) {
            if (da.day() == day && !isVirtual(da.act())) {
                min = Math.min(min, da.act().getEarliestMin());
            }
        }
        if (min == Integer.MAX_VALUE) {
            return (day - 1) * MINUTES_PER_DAY;
        }
        return min - minuteOfDay(min);
    }

    private ActivityVar buildMeal(String tripId, int day, String name, int startMin, int durationMin) {
        return ActivityVar.builder()
                // ISSUE-016：内容寻址 ID（原来 randomUUID，重复消费后同一餐次 ID 全异）
                .id(ActivityIds.deterministic(tripId, day, startMin, name))
                .name(name)
                .type("meal")
                .priority("must")
                .earliestMin(startMin)
                .latestMin(startMin + durationMin)
                .minDurationMin(Math.min(30, durationMin))
                .preferredDurationMin(durationMin)
                .maxDurationMin(durationMin)
                .transportMode("walk")
                .priorityWeight(100)
                .build();
    }

    /**
     * 判定餐次种类：先看中英文名称（"午餐" / "lunch" / "dinner"），
     * 名称没有线索时按所处时间窗推断（生成的餐次名可能是店名，如"老北京炸酱面"）。
     */
    static String mealKindOf(ActivityVar act) {
        if (act == null || !"meal".equals(act.getType())) {
            return null;
        }
        String name = act.getName() == null ? "" : act.getName();
        String lower = name.toLowerCase();
        if (lower.contains("breakfast") || name.contains("早餐") || name.contains("早饭")) return "breakfast";
        if (lower.contains("lunch") || name.contains("午餐") || name.contains("午饭") || name.contains("中餐")) return "lunch";
        if (lower.contains("dinner") || lower.contains("supper") || name.contains("晚餐") || name.contains("晚饭")) return "dinner";

        int start = minuteOfDay(act.getEarliestMin());
        if (start >= 6 * 60 && start <= 10 * 60) return "breakfast";
        if (start > 10 * 60 && start <= 15 * 60) return "lunch";
        if (start > 15 * 60 && start <= 22 * 60) return "dinner";
        return "other";
    }

    // ------------------------------------------------------------------ 工具

    private List<ActivityVar> reindex(List<DayAct> acts) {
        List<DayAct> sorted = new ArrayList<>(acts);
        sorted.sort(Comparator
                .comparingInt((DayAct da) -> da.act().getEarliestMin())
                .thenComparingInt(da -> da.act().getSeq()));
        List<ActivityVar> result = new ArrayList<>();
        int seq = 0;
        for (DayAct da : sorted) {
            result.add(da.act().toBuilder().seq(seq++).build());
        }
        return result;
    }

    private List<DayAct> zip(List<Map<String, Object>> llmActivities, List<ActivityVar> converted) {
        List<DayAct> zipped = new ArrayList<>(converted.size());
        for (int i = 0; i < converted.size(); i++) {
            int day = 1;
            if (llmActivities != null && i < llmActivities.size() && llmActivities.get(i) != null) {
                day = toInt(llmActivities.get(i).get("day"), 1);
            }
            zipped.add(new DayAct(day, converted.get(i)));
        }
        return zipped;
    }

    private static boolean isVirtual(ActivityVar act) {
        return act.isTransit() || "transit".equals(act.getType());
    }

    private static int durationOf(ActivityVar act) {
        int d = act.getPreferredDurationMin();
        return d > 0 ? d : Math.max(act.getMinDurationMin(), 60);
    }

    /** 取"当天内的分钟数"，对塌缩表示与跨天累加表示都成立 */
    private static int minuteOfDay(int minutes) {
        int m = minutes % MINUTES_PER_DAY;
        return m < 0 ? m + MINUTES_PER_DAY : m;
    }

    private static int toInt(Object v, int fallback) {
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static String fmt(int minuteOfDay) {
        return String.format("%02d:%02d", minuteOfDay / 60, minuteOfDay % 60);
    }

    /** 活动 + 所属天（day 从 1 开始） */
    private record DayAct(int day, ActivityVar act) {
    }
}
