package com.tripplanner.trip.service;

import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.entity.Trip;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 内联回退规划的天数口径守卫（ISSUE-044）
 *
 * <p>直接调用 {@link InlinePlanningService#planTrip(Trip, java.util.List)} 真实执行，断言两件事：
 * <ol>
 *   <li>{@code stats.totalDays} 等于日历日口径的期望天数；</li>
 *   <li>生成的活动里 {@code day} 字段从 1 连续覆盖到期望天数 —— 少算一天时最后一天的活动
 *       会整个消失，这是用户能直接看见的后果。</li>
 * </ol>
 *
 * <p>原实现用 {@code Duration.toDays()} 折算时长：5/1 10:00 → 5/3 18:00 只算出 2 天，
 * 5/1 22:00 → 5/2 10:00 只算出 0 天（还有一行 {@code hours >= 4 ? 1 : 1} 的恒等分支兜底成 1）。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class InlinePlanningDaysTest {

    @Mock
    private TripVersionService versionService;

    @Mock
    private JsonUtils jsonUtils;

    private InlinePlanningService planner;

    @BeforeEach
    void setUp() {
        planner = new InlinePlanningService(versionService, jsonUtils);
    }

    private static Trip trip(String rawInput, LocalDateTime start, LocalDateTime end) {
        Trip t = new Trip();
        t.setId("trip-test");
        t.setRawInput(rawInput);
        t.setTimeStart(start);
        t.setTimeEnd(end);
        t.setPace("moderate");
        return t;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> statsOf(Map<String, Object> result) {
        return (Map<String, Object>) result.get("stats");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> activitiesOf(Map<String, Object> result) {
        return (List<Map<String, Object>>) result.get("activities");
    }

    /** 收集活动里出现过的 day 值 */
    private static Set<Integer> daysCovered(List<Map<String, Object>> activities) {
        Set<Integer> days = new HashSet<>();
        for (Map<String, Object> act : activities) {
            Object day = act.get("day");
            if (day instanceof Number n) {
                days.add(n.intValue());
            }
        }
        return days;
    }

    private void assertDays(String scenario, Map<String, Object> result, int expected) {
        Map<String, Object> stats = statsOf(result);
        assertEquals(expected, stats.get("totalDays"),
                scenario + "：stats.totalDays 应为 " + expected + "，实际 " + stats.get("totalDays"));

        List<Map<String, Object>> activities = activitiesOf(result);
        assertFalse(activities.isEmpty(), scenario + "：不应产出空活动列表");

        Set<Integer> covered = daysCovered(activities);
        assertEquals(expected, covered.size(),
                scenario + "：活动覆盖的天数应为 " + expected + "，实际 " + covered.size() + " 天 " + covered);
        for (int d = 1; d <= expected; d++) {
            assertTrue(covered.contains(d), scenario + "：缺少第 " + d + " 天的活动");
        }
        assertFalse(covered.contains(expected + 1), scenario + "：多出第 " + (expected + 1) + " 天的活动");
    }

    // ==================== 核心回归 ====================

    @Test
    @DisplayName("跨 3 个日历日 - 5/1 10:00 到 5/3 18:00 - 应规划 3 天（原实现 2 天）")
    void planTrip_threeCalendarDays_shouldPlan3Days() {
        Map<String, Object> result = planner.planTrip(trip(
                "北京三日游，想去故宫和颐和园",
                LocalDateTime.of(2026, 5, 1, 10, 0),
                LocalDateTime.of(2026, 5, 3, 18, 0)), List.of());
        assertDays("5/1 10:00 → 5/3 18:00", result, 3);
    }

    @Test
    @DisplayName("跨日但不足 24 小时 - 5/1 22:00 到 5/2 10:00 - 应规划 2 天（原实现 1 天）")
    void planTrip_crossMidnightLessThan24h_shouldPlan2Days() {
        Map<String, Object> result = planner.planTrip(trip(
                "杭州两日游，想去西湖",
                LocalDateTime.of(2026, 5, 1, 22, 0),
                LocalDateTime.of(2026, 5, 2, 10, 0)), List.of());
        assertDays("5/1 22:00 → 5/2 10:00", result, 2);
    }

    @Test
    @DisplayName("同一天 - 5/1 08:00 到 5/1 20:00 - 应规划 1 天")
    void planTrip_sameDay_shouldPlan1Day() {
        Map<String, Object> result = planner.planTrip(trip(
                "上海一日游，想去外滩",
                LocalDateTime.of(2026, 5, 1, 8, 0),
                LocalDateTime.of(2026, 5, 1, 20, 0)), List.of());
        assertDays("同一天", result, 1);
    }

    // ==================== 边界与异常输入 ====================

    @Test
    @DisplayName("结束早于开始 - 应兜底 1 天且不抛异常")
    void planTrip_endBeforeStart_shouldFallbackToOneDay() {
        Map<String, Object> result = planner.planTrip(trip(
                "成都三日游",
                LocalDateTime.of(2026, 5, 3, 10, 0),
                LocalDateTime.of(2026, 5, 1, 10, 0)), List.of());
        assertDays("结束早于开始", result, 1);
    }

    @Test
    @DisplayName("起止时间为 null - 应兜底 1 天且不抛异常")
    void planTrip_nullRange_shouldFallbackToOneDay() {
        Map<String, Object> result = planner.planTrip(trip("西安三日游，想吃泡馍", null, null), List.of());
        assertDays("起止为 null", result, 1);
    }

    @Test
    @DisplayName("跨月 - 1/31 到 2/2 - 应规划 3 天")
    void planTrip_acrossMonth_shouldPlan3Days() {
        Map<String, Object> result = planner.planTrip(trip(
                "哈尔滨三日游",
                LocalDateTime.of(2026, 1, 31, 9, 0),
                LocalDateTime.of(2026, 2, 2, 21, 0)), List.of());
        assertDays("跨月", result, 3);
    }

    @Test
    @DisplayName("跨年 - 12/30 到 1/2 - 应规划 4 天")
    void planTrip_acrossYear_shouldPlan4Days() {
        Map<String, Object> result = planner.planTrip(trip(
                "厦门跨年四日游",
                LocalDateTime.of(2026, 12, 30, 9, 0),
                LocalDateTime.of(2027, 1, 2, 21, 0)), List.of());
        assertDays("跨年", result, 4);
    }

    @Test
    @DisplayName("超大跨度 - 应截断到 MAX_PLANNING_DAYS，不会按天循环撑爆内存")
    void planTrip_hugeRange_shouldClamp() {
        Map<String, Object> result = planner.planTrip(trip(
                "环游世界",
                LocalDateTime.of(2026, 5, 1, 10, 0),
                LocalDateTime.of(2126, 5, 1, 10, 0)), List.of());
        Map<String, Object> stats = statsOf(result);
        assertEquals(60, stats.get("totalDays"));
        Set<Integer> covered = daysCovered(activitiesOf(result));
        assertEquals(60, covered.size());
    }

    @Test
    @DisplayName("无城市信息 - 走默认景点兜底 - 天数口径仍应正确")
    void planTrip_noCityHint_shouldStillCountDays() {
        Map<String, Object> result = planner.planTrip(trip(
                "随便走走吃点好吃的",
                LocalDateTime.of(2026, 5, 1, 22, 0),
                LocalDateTime.of(2026, 5, 3, 10, 0)), List.of());
        assertDays("无城市提示", result, 3);
    }
}
