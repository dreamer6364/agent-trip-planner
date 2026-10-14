package com.tripplanner.common.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 行程天数口径单元测试（日历日口径，起止各算一天）
 *
 * <p>用例同时充当 ISSUE-044 的守卫：内联规划与行程详情曾经各自用 Duration.toDays() /
 * ceil(toHours()/24) 折算，跨日但不足 24 小时的行程会少算一天。
 */
class TripDateUtilsTest {

    // ==================== 基本口径 ====================

    @Test
    @DisplayName("完整三天 - 5/1 10:00 到 5/3 18:00 - 应为 3 天（时长折算只有 2 天）")
    void calculateDays_threeCalendarDays_shouldBeThree() {
        int days = TripDateUtils.calculateDays(
                LocalDateTime.of(2026, 5, 1, 10, 0),
                LocalDateTime.of(2026, 5, 3, 18, 0));
        assertEquals(3, days);
    }

    @Test
    @DisplayName("跨日但不足 24 小时 - 5/1 22:00 到 5/2 10:00 - 应为 2 天（时长折算为 0 天）")
    void calculateDays_crossMidnightLessThan24h_shouldBeTwo() {
        int days = TripDateUtils.calculateDays(
                LocalDateTime.of(2026, 5, 1, 22, 0),
                LocalDateTime.of(2026, 5, 2, 10, 0));
        assertEquals(2, days);
    }

    @Test
    @DisplayName("同一天不同时刻 - 应为 1 天")
    void calculateDays_sameDay_shouldBeOne() {
        assertEquals(1, TripDateUtils.calculateDays(
                LocalDateTime.of(2026, 5, 1, 8, 0),
                LocalDateTime.of(2026, 5, 1, 20, 0)));
    }

    @Test
    @DisplayName("跨月 - 1/31 到 2/2 - 应为 3 天")
    void calculateDays_acrossMonth_shouldBeThree() {
        assertEquals(3, TripDateUtils.calculateDays(
                LocalDateTime.of(2026, 1, 31, 9, 0),
                LocalDateTime.of(2026, 2, 2, 21, 0)));
    }

    @Test
    @DisplayName("跨年 - 12/30 到 1/2 - 应为 4 天")
    void calculateDays_acrossYear_shouldBeFour() {
        assertEquals(4, TripDateUtils.calculateDays(
                LocalDateTime.of(2026, 12, 30, 9, 0),
                LocalDateTime.of(2027, 1, 2, 21, 0)));
    }

    @Test
    @DisplayName("闰年 2 月 - 2028/2/27 到 2028/3/1 - 应为 4 天（2028 是闰年）")
    void calculateDays_leapFebruary_shouldBeFour() {
        assertEquals(4, TripDateUtils.calculateDays(
                LocalDateTime.of(2028, 2, 27, 9, 0),
                LocalDateTime.of(2028, 3, 1, 12, 0)));
    }

    // ==================== 边界与异常输入 ====================

    @Test
    @DisplayName("结束早于开始 - 应兜底 1 天而不是负数或 0")
    void calculateDays_endBeforeStart_shouldFallbackToOne() {
        assertEquals(1, TripDateUtils.calculateDays(
                LocalDateTime.of(2026, 5, 3, 10, 0),
                LocalDateTime.of(2026, 5, 1, 10, 0)));
    }

    @Test
    @DisplayName("起止为 null - 应兜底 1 天")
    void calculateDays_nullInput_shouldFallbackToOne() {
        assertEquals(1, TripDateUtils.calculateDays(
                (LocalDateTime) null, (LocalDateTime) null));
        assertEquals(1, TripDateUtils.calculateDays(LocalDateTime.of(2026, 5, 1, 10, 0), null));
        assertEquals(1, TripDateUtils.calculateDays(null, LocalDateTime.of(2026, 5, 3, 10, 0)));
    }

    @Test
    @DisplayName("日期版 - 与日期时间版口径一致")
    void calculateDays_localDate_shouldMatchDateTime() {
        assertEquals(1, TripDateUtils.calculateDays(LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 1)));
        assertEquals(3, TripDateUtils.calculateDays(LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 3)));
        assertEquals(1, TripDateUtils.calculateDays(LocalDate.of(2026, 5, 3), LocalDate.of(2026, 5, 1)));
        assertEquals(1, TripDateUtils.calculateDays((LocalDate) null, (LocalDate) null));
    }

    @Test
    @DisplayName("极端跨度 - 不应因 long 转 int 溢出成负数")
    void calculateDays_yearRange_shouldNotOverflow() {
        int days = TripDateUtils.calculateDays(LocalDate.MIN, LocalDate.MAX);
        assertEquals(Integer.MAX_VALUE, days, "超出 int 范围的天数必须截断，不能溢出成负数");
    }

    // ==================== 规划路径截断 ====================

    @Test
    @DisplayName("规划天数 - 正常跨度 - 与计算天数一致")
    void planningDays_normalRange_shouldNotClamp() {
        assertEquals(3, TripDateUtils.planningDays(
                LocalDateTime.of(2026, 5, 1, 10, 0), LocalDateTime.of(2026, 5, 3, 18, 0)));
    }

    @Test
    @DisplayName("规划天数 - 100 年跨度 - 应截断到 MAX_PLANNING_DAYS，避免按天循环撑爆内存")
    void planningDays_hugeRange_shouldClamp() {
        int days = TripDateUtils.planningDays(
                LocalDateTime.of(2026, 5, 1, 10, 0), LocalDateTime.of(2126, 5, 1, 10, 0));
        assertEquals(TripDateUtils.MAX_PLANNING_DAYS, days);
        assertEquals(60, days);
    }

    @Test
    @DisplayName("规划天数 - 起止为 null - 应兜底 1 天")
    void planningDays_nullInput_shouldFallbackToOne() {
        assertEquals(1, TripDateUtils.planningDays(null, null));
    }

    @Test
    @DisplayName("常量 - MIN_DAYS 为 1 且 MAX_PLANNING_DAYS 大于它")
    void constants_shouldBeSane() {
        assertEquals(1, TripDateUtils.MIN_DAYS);
        assertTrue(TripDateUtils.MAX_PLANNING_DAYS > TripDateUtils.MIN_DAYS);
    }
}
