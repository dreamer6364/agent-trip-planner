package com.tripplanner.common.util;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;

/**
 * 行程天数口径工具。
 *
 * <p>天数一律按<b>日历日</b>计算：{@code DAYS.between(start.toLocalDate(), end.toLocalDate()) + 1}，
 * 即「起止各算一天」——5/1 10:00 到 5/3 18:00 是 3 天，而不是 {@code Duration.toDays()} 的 2 天。
 *
 * <p>历史上至少有三处各自实现过天数计算，其中两处用 {@code Duration.toDays()} /
 * {@code ceil(Duration.toHours() / 24)}，会把「跨日但不足 24 小时」的行程少算一天
 * （5/1 22:00 → 5/2 10:00 正确是 2 天，时长算出来是 0 天）。跨服务、跨入口的口径不一致
 * 会让同一个行程在不同路径下生成不同天数的活动，因此收敛到本类统一提供。
 */
public final class TripDateUtils {

    /** 天数下限：起止缺失、或结束日期早于开始日期时兜底的天数 */
    public static final int MIN_DAYS = 1;

    /**
     * 单次规划允许展开的最大天数。
     *
     * <p>规划路径是按天循环生成活动的，而起止时间由用户提交、服务端未做跨度校验
     * （{@code CreateTripRequest} 只有 {@code @NotNull}）。不加截断的话，一个「100 年后」
     * 的跨度会让循环产出数万天的活动直接撑爆内存。60 天对自助行程已远超合理上限。
     */
    public static final int MAX_PLANNING_DAYS = 60;

    private TripDateUtils() {
    }

    /**
     * 日历日口径计算天数。
     *
     * @param start 开始时间，为 null 时返回 {@link #MIN_DAYS}
     * @param end   结束时间，为 null 时返回 {@link #MIN_DAYS}
     * @return 起止各算一天的天数；结束早于开始时返回 {@link #MIN_DAYS}
     */
    public static int calculateDays(LocalDateTime start, LocalDateTime end) {
        if (start == null || end == null) {
            return MIN_DAYS;
        }
        return calculateDays(start.toLocalDate(), end.toLocalDate());
    }

    /**
     * 日历日口径计算天数（日期版）。
     *
     * @return 起止各算一天的天数；结束早于开始时返回 {@link #MIN_DAYS}
     */
    public static int calculateDays(LocalDate start, LocalDate end) {
        if (start == null || end == null) {
            return MIN_DAYS;
        }
        long days = ChronoUnit.DAYS.between(start, end) + 1;
        if (days < MIN_DAYS) {
            return MIN_DAYS;
        }
        // ChronoUnit.DAYS.between 返回 long，极端跨度（LocalDate 支持 ±10 亿年）会超过 int 范围
        return (int) Math.min(days, Integer.MAX_VALUE);
    }

    /**
     * 规划路径专用：日历日口径，并截断到 {@link #MAX_PLANNING_DAYS}。
     *
     * <p>只用于「按天循环生成活动」的规划代码；统计/展示口径请用 {@link #calculateDays}，
     * 不要为了省事在这里截断——截断会让「我要规划 90 天」这种输入的统计数字对不上。
     */
    public static int planningDays(LocalDateTime start, LocalDateTime end) {
        return Math.min(calculateDays(start, end), MAX_PLANNING_DAYS);
    }
}
