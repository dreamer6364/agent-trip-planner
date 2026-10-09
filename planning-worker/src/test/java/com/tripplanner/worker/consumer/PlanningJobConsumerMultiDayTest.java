package com.tripplanner.worker.consumer;

import com.tripplanner.worker.solver.model.ActivityVar;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ISSUE-015：多天行程的时间不再塌缩到第 1 天
 *
 * <p>修复前 {@code parseTimeToMinutes} 把 "HH:mm" 直接转成当天分钟数、完全没有 day 偏移，
 * 而 {@code ResultPersistService} 又是 {@code tripStart.plusMinutes(minutes)} ——
 * 第 3 天 10:00 的活动会被算成第 1 天 10:00，多日游所有活动压在同一天互相重叠。</p>
 */
class PlanningJobConsumerMultiDayTest {

    private final PlanningJobConsumer consumer = new PlanningJobConsumer(
            null, null, null, null, null, null, null,
            new com.tripplanner.worker.service.ItinerarySanitizer(),
            null, null, null);

    private static final LocalDateTime TRIP_START = LocalDateTime.of(2026, 5, 1, 9, 0);

    private static Map<String, Object> act(int day, String name, String start, String end) {
        return Map.of(
                "day", day,
                "name", name,
                "type", "visit",
                "startTime", start,
                "endTime", end,
                "durationMin", 120,
                "priority", "must");
    }

    @Test
    @DisplayName("第 N 天的 HH:mm 要换算成相对行程起点的分钟（含 day 偏移并减去行程起点）")
    void shouldApplyDayOffsetAndTripStartBase() {
        List<Map<String, Object>> llmActivities = List.of(
                act(1, "故宫", "09:00", "11:00"),
                act(2, "长城", "09:00", "12:00"),
                act(3, "颐和园", "10:00", "12:00"));

        List<ActivityVar> vars = consumer.convertLlmActivities(llmActivities, List.of(), TRIP_START, "TR1");

        assertThat(vars).hasSize(3);
        // 第 1 天 09:00 = 行程起点 -> 0 分钟；11:00 -> 120 分钟
        assertThat(vars.get(0).getEarliestMin()).isEqualTo(0);
        assertThat(vars.get(0).getLatestMin()).isEqualTo(120);
        // 第 2 天 09:00 -> 1440 分钟（相隔一整天）
        assertThat(vars.get(1).getEarliestMin()).isEqualTo(1440);
        assertThat(vars.get(1).getLatestMin()).isEqualTo(1440 + 180);
        // 第 3 天 10:00 -> 2*1440 + (600 - 540)
        assertThat(vars.get(2).getEarliestMin()).isEqualTo(2 * 1440 + 60);
        assertThat(vars.get(2).getLatestMin()).isEqualTo(2 * 1440 + 180);
    }

    @Test
    @DisplayName("换算回 ISO 时间后，第 3 天的活动确实落在第 3 天（修复前会落到第 1 天）")
    void shouldLandOnCorrectCalendarDay() {
        List<Map<String, Object>> llmActivities = List.of(act(3, "颐和园", "10:00", "12:00"));

        List<ActivityVar> vars = consumer.convertLlmActivities(llmActivities, List.of(), TRIP_START, "TR1");
        int minutes = vars.get(0).getEarliestMin();

        assertThat(TRIP_START.plusMinutes(minutes)).isEqualTo(LocalDateTime.of(2026, 5, 3, 10, 0));
    }

    @Test
    @DisplayName("day 字段缺失或非法时按第 1 天处理，不抛异常")
    void shouldDefaultToDayOne() {
        List<Map<String, Object>> llmActivities = List.of(
                Map.of("name", "故宫", "type", "visit", "startTime", "10:00", "endTime", "12:00"),
                Map.of("day", "x", "name", "天坛", "type", "visit", "startTime", "14:00", "endTime", "16:00"));

        List<ActivityVar> vars = consumer.convertLlmActivities(llmActivities, List.of(), TRIP_START, "TR1");

        assertThat(vars.get(0).getEarliestMin()).isEqualTo(60);   // 10:00 - 09:00
        assertThat(vars.get(1).getEarliestMin()).isEqualTo(300);  // 14:00 - 09:00
    }

    @Test
    @DisplayName("跨午夜的活动（23:30 -> 00:30）结束时间顺延一天，不会出现负时长")
    void shouldHandleCrossMidnight() {
        List<Map<String, Object>> llmActivities = List.of(act(1, "夜市", "23:30", "00:30"));

        List<ActivityVar> vars = consumer.convertLlmActivities(llmActivities, List.of(), TRIP_START, "TR1");

        assertThat(vars.get(0).getLatestMin()).isGreaterThan(vars.get(0).getEarliestMin());
        assertThat(vars.get(0).getLatestMin() - vars.get(0).getEarliestMin()).isEqualTo(60);
    }
}
