package com.tripplanner.worker.consumer;

import com.tripplanner.worker.service.ResultPersistService;
import com.tripplanner.worker.solver.model.ActivityVar;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ISSUE-046 守卫（LLM 转换侧）：LLM 返回的活动缺 endTime / 给负时长时，
 * 时间窗不会被解析成倒挂或"回绕一整天"。
 *
 * <p>反向验证：把 PlanningJobConsumer 还原到修复前，{@code parseTimeToMinutes} 返回
 * int 且缺失回退 0，这里应全部变红（缺 endTime 的活动时长被算成 1440 分钟）。</p>
 */
@DisplayName("ISSUE-046 LLM 活动时间解析不产生倒挂/回绕")
class PlanningJobConsumerTimeParseGuardTest {

    private static final int HOUR = 60;

    /** 依赖全为 null：只用到 convertLlmActivities / parseTimeToMinutes 这两个纯解析方法 */
    private PlanningJobConsumer consumer() {
        return new PlanningJobConsumer(null, null, null, null, null,
                null, null, null, null, null, null);
    }

    private List<ActivityVar> convert(Map<String, Object> llmAct, LocalDateTime tripStart) {
        return consumer().convertLlmActivities(List.of(llmAct), List.of(), tripStart, "trip-1");
    }

    @Test
    @DisplayName("缺 endTime：按 durationMin 补齐，不回绕成一整天")
    void missingEndTimeUsesDuration() {
        Map<String, Object> llm = Map.of(
                "name", "故宫", "type", "visit", "day", 1,
                "startTime", "09:00", "durationMin", 90);

        List<ActivityVar> vars = convert(llm, LocalDateTime.of(2026, 5, 1, 0, 0));

        assertThat(vars).hasSize(1);
        ActivityVar v = vars.get(0);
        assertThat(v.getEarliestMin()).isEqualTo(9 * HOUR);
        assertThat(v.getLatestMin()).isEqualTo(9 * HOUR + 90);
        assertThat(v.getLatestMin() - v.getEarliestMin()).isEqualTo(90);
        assertThat(ResultPersistService.resolveDurationMin(v)).isEqualTo(90);
    }

    @Test
    @DisplayName("startTime 与 endTime 都缺失：也不产生负时长")
    void bothTimesMissingStillPositive() {
        Map<String, Object> llm = Map.of("name", "故宫", "type", "visit", "day", 2);

        List<ActivityVar> vars = convert(llm, LocalDateTime.of(2026, 5, 1, 8, 0));

        ActivityVar v = vars.get(0);
        assertThat(v.getLatestMin() - v.getEarliestMin())
                .isEqualTo(ResultPersistService.DEFAULT_DURATION_MIN);
        assertThat(ResultPersistService.resolveDurationMin(v)).isPositive();
    }

    @Test
    @DisplayName("LLM 给 0 或负时长：兜底成默认时长，时间窗约束同步修正")
    void nonPositiveDurationIsNormalized() {
        Map<String, Object> llm = Map.of(
                "name", "故宫", "type", "visit", "day", 1,
                "startTime", "09:00", "endTime", "10:00", "durationMin", -30);

        ActivityVar v = convert(llm, LocalDateTime.of(2026, 5, 1, 0, 0)).get(0);

        assertThat(v.getMinDurationMin()).isEqualTo(ResultPersistService.DEFAULT_DURATION_MIN);
        assertThat(v.getMaxDurationMin()).isEqualTo(ResultPersistService.DEFAULT_DURATION_MIN);
        assertThat(v.getTravelDurationMin()).isZero();
    }

    @Test
    @DisplayName("跨午夜活动（23:30 → 00:30）仍按次日结束处理")
    void crossingMidnightStillWork() {
        Map<String, Object> llm = Map.of(
                "name", "夜宵", "type", "meal", "day", 1,
                "startTime", "23:30", "endTime", "00:30", "durationMin", 60);

        ActivityVar v = convert(llm, LocalDateTime.of(2026, 5, 1, 0, 0)).get(0);

        assertThat(v.getEarliestMin()).isEqualTo(23 * HOUR + 30);
        assertThat(v.getLatestMin()).isEqualTo(24 * HOUR + 30);
        assertThat(ResultPersistService.resolveDurationMin(v)).isEqualTo(60);
    }

    @Test
    @DisplayName("第 2 天的活动带上整天偏移，且时长仍为正")
    void secondDayKeepsOffset() {
        Map<String, Object> llm = Map.of(
                "name", "外滩", "type", "visit", "day", 2,
                "startTime", "10:00", "endTime", "11:00", "durationMin", 60);

        ActivityVar v = convert(llm, LocalDateTime.of(2026, 5, 1, 0, 0)).get(0);

        assertThat(v.getEarliestMin()).isEqualTo(24 * HOUR + 10 * HOUR);
        assertThat(ResultPersistService.resolveDurationMin(v)).isEqualTo(60);
    }

    @Test
    @DisplayName("parseTimeToMinutes：缺失/非法返回 null，正常值照常解析")
    void parseTimeToMinutes_nullOnMissing() {
        PlanningJobConsumer c = consumer();

        assertThat(c.parseTimeToMinutes(null)).isNull();
        assertThat(c.parseTimeToMinutes("")).isNull();
        assertThat(c.parseTimeToMinutes("  ")).isNull();
        assertThat(c.parseTimeToMinutes("abc")).isNull();
        assertThat(c.parseTimeToMinutes("25:00")).isNull();
        assertThat(c.parseTimeToMinutes("10:75")).isNull();
        assertThat(c.parseTimeToMinutes("09:30")).isEqualTo(570);
        assertThat(c.parseTimeToMinutes("09:30:15")).isEqualTo(570);
        assertThat(c.parseTimeToMinutes("00:00")).isZero();
    }
}
