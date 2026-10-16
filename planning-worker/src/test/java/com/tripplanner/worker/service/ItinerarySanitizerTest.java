package com.tripplanner.worker.service;

import com.tripplanner.worker.solver.model.ActivityVar;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ISSUE-014：LLM 行程结果落库前的校验与修补
 *
 * <p>修复前 {@code {success:false, activities:[]}} 之外的三类脏数据也照单全收：
 * 同一个景点排两次、活动排到 23:00、整天没有餐次。这里逐条钉住。</p>
 */
class ItinerarySanitizerTest {

    private final ItinerarySanitizer sanitizer = new ItinerarySanitizer();

    private static ActivityVar visit(String name, int startMin, int durationMin) {
        return ActivityVar.builder()
                .id(name)
                .seq(0)
                .name(name)
                .type("visit")
                .priority("recommended")
                .earliestMin(startMin)
                .latestMin(startMin + durationMin)
                .minDurationMin(30)
                .preferredDurationMin(durationMin)
                .maxDurationMin(durationMin)
                .build();
    }

    private static ActivityVar meal(String name, int startMin, int durationMin) {
        return visit(name, startMin, durationMin).toBuilder().type("meal").priority("must").build();
    }

    private static Map<String, Object> raw(int day) {
        return Map.of("day", day);
    }

    private static List<String> names(List<ActivityVar> acts) {
        return acts.stream().map(ActivityVar::getName).toList();
    }

    @Test
    @DisplayName("同一天同名景点去重：故宫出现两次只保留一个")
    void shouldDedupeSameNameInSameDay() {
        List<ActivityVar> acts = List.of(visit("故宫", 9 * 60, 120), visit("故宫", 14 * 60, 120));

        List<ActivityVar> result = sanitizer.sanitize(List.of(raw(1), raw(1)), acts);

        assertThat(names(result).stream().filter("故宫"::equals).count()).isEqualTo(1); // 修复前是 2
        assertThat(result).hasSizeLessThanOrEqualTo(3); // 景点 1 + 补的午/晚餐
    }

    @Test
    @DisplayName("同一天内近义同名也要去重：「西湖」与「西湖风景区」是同一个人去的同一个湖")
    void shouldDedupeNearDuplicateNamesWithinSameDay() {
        List<ActivityVar> acts = List.of(visit("西湖", 9 * 60, 120), visit("西湖风景区", 14 * 60, 120));

        List<ActivityVar> result = sanitizer.sanitize(List.of(raw(1), raw(1)), acts);

        long lakeMentions = result.stream()
                .filter(a -> "西湖".equals(a.getName()) || "西湖风景区".equals(a.getName()))
                .count();
        assertThat(lakeMentions).isEqualTo(1); // 修复前是 2（只做了原始 trim 比较）
        assertThat(names(result)).contains("西湖");
        assertThat(names(result)).doesNotContain("西湖风景区");
    }

    @Test
    @DisplayName("不同天的同名景点不算重复（第 1 天与第 2 天各去一次是合理行程）")
    void shouldKeepSameNameAcrossDays() {
        List<ActivityVar> acts = List.of(visit("故宫", 9 * 60, 120), visit("故宫", 20 * 60, 60));

        List<ActivityVar> result = sanitizer.sanitize(List.of(raw(1), raw(2)), acts);

        assertThat(names(result)).contains("故宫");
        assertThat(names(result).stream().filter("故宫"::equals).count()).isEqualTo(2);
    }

    @Test
    @DisplayName("超过 21:00 的活动被压缩到 21:00，而不是原样排到 23:00")
    void shouldClampActivityEndingAfterDayLimit() {
        // 20:00 开始、原定 180 分钟 -> 23:00，压到 21:00 即 60 分钟
        List<ActivityVar> acts = List.of(visit("夜游王府井", 20 * 60, 180));

        List<ActivityVar> result = sanitizer.sanitize(List.of(raw(1)), acts);

        ActivityVar clamped = result.stream().filter(a -> "夜游王府井".equals(a.getName())).findFirst().orElseThrow();
        assertThat(clamped.getLatestMin()).isEqualTo(21 * 60);
        assertThat(clamped.getPreferredDurationMin()).isEqualTo(60);
    }

    @Test
    @DisplayName("21:00 之后才开始的活动直接剔除")
    void shouldDropActivityStartingAfterDayLimit() {
        List<ActivityVar> acts = List.of(visit("酒吧街", 22 * 60, 90));

        List<ActivityVar> result = sanitizer.sanitize(List.of(raw(1)), acts);

        assertThat(names(result)).doesNotContain("酒吧街");
    }

    @Test
    @DisplayName("压不进 21:00（不足 30 分钟）的活动剔除，不留 10 分钟景点")
    void shouldDropActivityThatCannotFitBeforeDayLimit() {
        List<ActivityVar> acts = List.of(visit("观景台", 20 * 60 + 50, 60));

        List<ActivityVar> result = sanitizer.sanitize(List.of(raw(1)), acts);

        assertThat(names(result)).doesNotContain("观景台");
    }

    @Test
    @DisplayName("缺失午餐/晚餐时按餐窗补齐")
    void shouldAddMissingLunchAndDinner() {
        List<ActivityVar> acts = List.of(visit("故宫", 9 * 60, 120));

        List<ActivityVar> result = sanitizer.sanitize(List.of(raw(1)), acts);

        assertThat(names(result)).contains("午餐", "晚餐");
        ActivityVar lunch = result.stream().filter(a -> "午餐".equals(a.getName())).findFirst().orElseThrow();
        assertThat(lunch.getType()).isEqualTo("meal");
        assertThat(lunch.getEarliestMin()).isEqualTo(11 * 60 + 30);
        assertThat(lunch.getLatestMin()).isEqualTo(11 * 60 + 30 + 90);
    }

    @Test
    @DisplayName("已有中文餐次时不重复补（修复前匹配的是 lunch/晚餐 英文子串，中文名永远匹配不上）")
    void shouldNotDuplicateExistingChineseMeals() {
        List<ActivityVar> acts = List.of(visit("故宫", 9 * 60, 120), meal("午餐", 12 * 60, 90), meal("晚餐", 18 * 60, 120));

        List<ActivityVar> result = sanitizer.sanitize(List.of(raw(1), raw(1), raw(1)), acts);

        assertThat(names(result).stream().filter("午餐"::equals).count()).isEqualTo(1);
        assertThat(names(result).stream().filter("晚餐"::equals).count()).isEqualTo(1);
    }

    @Test
    @DisplayName("多天行程每天各补一套餐次")
    void shouldEnsureMealsPerDay() {
        // 第 2 天用跨天累加表示（+1440），与 ISSUE-015 的口径一致
        List<ActivityVar> acts = List.of(visit("故宫", 9 * 60, 120), visit("长城", 24 * 60 + 9 * 60, 180));

        List<ActivityVar> result = sanitizer.sanitize(List.of(raw(1), raw(2)), acts);

        assertThat(result.stream().filter(a -> "午餐".equals(a.getName())).count()).isEqualTo(2);
        assertThat(result.stream().filter(a -> "晚餐".equals(a.getName())).count()).isEqualTo(2);
        ActivityVar day2Lunch = result.stream()
                .filter(a -> "午餐".equals(a.getName()) && a.getEarliestMin() > 24 * 60)
                .findFirst().orElseThrow();
        assertThat(day2Lunch.getEarliestMin()).isEqualTo(24 * 60 + 11 * 60 + 30);
    }

    @Test
    @DisplayName("空结果不做无中生有，返回空（由上层降级/失败处理）")
    void shouldReturnEmptyForEmptyInput() {
        assertThat(sanitizer.sanitize(List.of(), List.of())).isEmpty();
    }

    @Test
    @DisplayName("seq 按时间重排，落库顺序与实际行程一致")
    void shouldReindexByTime() {
        List<ActivityVar> acts = List.of(visit("颐和园", 14 * 60, 120), visit("故宫", 9 * 60, 120));

        List<ActivityVar> result = sanitizer.sanitize(List.of(raw(1), raw(1)), acts);

        assertThat(result).extracting(ActivityVar::getSeq).isSorted();
        assertThat(result.get(0).getEarliestMin()).isLessThanOrEqualTo(result.get(result.size() - 1).getEarliestMin());
    }

    @Test
    @DisplayName("行程不是从 0 点开始时，21:00 约束按“当天时刻”判断（内部折算往返）")
    void shouldHonorDayLimitWhenTripStartsLate() {
        // 行程 09:00 出发：相对分钟 660 = 20:00，原定 180 分钟 -> 23:00，应压到 21:00
        int tripStartAbsMin = 9 * 60;
        List<ActivityVar> acts = List.of(visit("夜游王府井", 11 * 60, 180));

        List<ActivityVar> result = sanitizer.sanitize(List.of(raw(1)), acts, tripStartAbsMin);

        ActivityVar clamped = result.stream().filter(a -> "夜游王府井".equals(a.getName())).findFirst().orElseThrow();
        // 21:00 相对 09:00 出发 = 720 分钟
        assertThat(clamped.getLatestMin()).isEqualTo(12 * 60);
        assertThat(clamped.getEarliestMin()).isEqualTo(11 * 60);
    }

    @Test
    @DisplayName("sanitizeByDay：没有 day 字段时按分钟数反推所属天，多天各补一套餐次")
    void shouldDeriveDayFromMinutes() {
        List<ActivityVar> acts = List.of(visit("故宫", 0, 120), visit("长城", 1440, 180));

        List<ActivityVar> result = sanitizer.sanitizeByDay(acts, 9 * 60);

        assertThat(result.stream().filter(a -> "午餐".equals(a.getName())).count()).isEqualTo(2);
        assertThat(result.stream().filter(a -> "晚餐".equals(a.getName())).count()).isEqualTo(2);
    }

    @Test
    @DisplayName("餐次种类识别：中文名、英文名、以及店名按时间窗兜底")
    void shouldDetectMealKind() {
        assertThat(ItinerarySanitizer.mealKindOf(meal("午餐", 12 * 60, 90))).isEqualTo("lunch");
        assertThat(ItinerarySanitizer.mealKindOf(meal("lunch", 12 * 60, 90))).isEqualTo("lunch");
        assertThat(ItinerarySanitizer.mealKindOf(meal("晚餐", 18 * 60, 120))).isEqualTo("dinner");
        assertThat(ItinerarySanitizer.mealKindOf(meal("breakfast", 8 * 60, 30))).isEqualTo("breakfast");
        // 店名里没有餐次线索 —— 按时间窗判定
        assertThat(ItinerarySanitizer.mealKindOf(meal("老北京炸酱面", 12 * 60, 60))).isEqualTo("lunch");
        assertThat(ItinerarySanitizer.mealKindOf(visit("故宫", 9 * 60, 120))).isNull();
    }
}
