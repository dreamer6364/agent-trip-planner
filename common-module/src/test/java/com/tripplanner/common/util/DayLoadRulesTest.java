package com.tripplanner.common.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 当天负荷计算与减负建议守卫（v1.43.0 功能 2B）。
 *
 * <h3>这组用例在守什么</h3>
 * 「太赶了」以前只能换回一句"请说清想要多长"。现在系统要自己算账：
 * 负荷算错 → 该劝减时劝、不该劝时也劝；建议不可执行 → 用户点了卡片落不了地。
 * 所以断言全部指向<b>算出来的数字</b>与<b>建议里的 action/targetName/durationMin</b>，
 * 不指向私有方法长什么样。
 */
class DayLoadRulesTest {

    // ==================== 负荷分级 ====================

    @Test
    @DisplayName("TC-01 轻量日：还有余量，一条建议都不给")
    void lightDayIsOk() {
        // 120 + 90 游览 + 30 路上 = 240 分钟，占 12 小时窗口的三分之一
        List<Map<String, Object>> day = day(
                act("故宫", 120, "09:00", "11:00", 30),
                act("北海公园", 90, "11:30", "13:00", null));

        Map<String, Object> load = DayLoadRules.analyze(day);

        assertEquals(2, ((Number) load.get("count")).intValue());
        assertEquals(210, ((Number) load.get("visitMin")).intValue());
        assertEquals(30, ((Number) load.get("travelMin")).intValue());
        assertEquals("ok", load.get("level"), "占比不到八成应判 ok: " + load);
        assertTrue(DayLoadRules.suggestions(day).isEmpty(),
                "安排合理时不要主动劝用户删景点");
    }

    @Test
    @DisplayName("TC-02 偏满日：占比过八成判 busy，给可执行建议")
    void busyDayGivesSuggestions() {
        // 240+180+120 游览 + 60 路上 = 600，占 83%
        List<Map<String, Object>> day = day(
                act("故宫", 240, "09:00", "13:00", 30),
                act("颐和园", 180, "13:30", "16:30", 30),
                act("天坛", 120, "17:00", "19:00", null));

        Map<String, Object> load = DayLoadRules.analyze(day);

        assertEquals("busy", load.get("level"), "占比 0.83 应判 busy: " + load);
        List<Map<String, Object>> suggestions = DayLoadRules.suggestions(day);
        assertEquals(2, suggestions.size(), "偏满应给出删+缩两条建议: " + suggestions);
        // 删最短的（天坛 120），最长项缩一半（故宫 240→120）
        assertEquals("remove", suggestions.get(0).get("action"));
        assertEquals("天坛", suggestions.get(0).get("targetName"));
        assertEquals("retime", suggestions.get(1).get("action"));
        assertEquals("故宫", suggestions.get(1).get("targetName"));
        assertEquals(120, ((Number) suggestions.get(1).get("durationMin")).intValue());
        for (Map<String, Object> s : suggestions) {
            assertNotNull(s.get("label"), "建议要带一句人话，用户才知道点了会发生什么");
            assertNotNull(s.get("id"), "建议要带 id，前端点选时按 id 回传");
        }
    }

    @Test
    @DisplayName("TC-03 超载日：占比超 100% 判 overload，排到多晚如实说")
    void overloadDayIsFlagged() {
        // 300+60(餐)+150+150 游览 + 90 路上 = 750，占 104%
        List<Map<String, Object>> day = day(
                act("故宫", 300, "08:00", "13:00", 30),
                meal("午餐", 60, "13:00", "14:00", 30),
                act("颐和园", 150, "14:30", "17:00", 30),
                act("天坛", 150, "17:30", "20:00", null));

        Map<String, Object> load = DayLoadRules.analyze(day);

        assertEquals("overload", load.get("level"), "占比超 100% 应判 overload: " + load);
        assertEquals("20:00", load.get("end"));
        assertFalse(Boolean.TRUE.equals(load.get("pastWindow")), "20:00 还在窗口内");
        String text = DayLoadRules.describe(2, load);
        assertTrue(text.contains("超出"), "超载要如实说超出: " + text);
    }

    @Test
    @DisplayName("TC-04 排过 21:00：标记 pastWindow")
    void pastWindowIsFlagged() {
        Map<String, Object> load = DayLoadRules.analyze(day(
                act("故宫", 240, "09:00", "13:00", 30),
                act("颐和园", 180, "13:30", "16:30", 30),
                act("天坛", 240, "17:00", "21:00", null)));

        assertEquals("21:00", load.get("end"));
        assertFalse(Boolean.TRUE.equals(load.get("pastWindow")), "正好 21:00 不算越窗");

        Map<String, Object> late = DayLoadRules.analyze(day(
                act("夜游珠江", 150, "19:00", "21:30", null)));
        assertEquals("21:30", late.get("end"));
        assertTrue(Boolean.TRUE.equals(late.get("pastWindow")), "过了 21:00 要标记越窗");
    }

    // ==================== 建议生成 ====================

    @Test
    @DisplayName("TC-05 删建议跳过餐次：再满也不劝用户删掉一顿饭")
    void removeSuggestionSkipsMeals() {
        // 300+30(餐)+240 游览 + 60 路上 = 630，占比 88% → busy
        List<Map<String, Object>> busy = day(
                act("故宫", 300, "09:00", "14:00", 30),
                meal("午餐·全聚德", 30, "14:00", "14:30", 30),
                act("颐和园", 240, "15:00", "19:00", null));

        List<Map<String, Object>> suggestions = DayLoadRules.suggestions(busy);
        Map<String, Object> remove = suggestions.stream()
                .filter(s -> "remove".equals(s.get("action"))).findFirst().orElse(null);

        assertNotNull(remove, "满的一天应给删除建议: " + suggestions);
        assertEquals("颐和园", remove.get("targetName"),
                "最短的可删项是颐和园(240)，午餐虽最短但不可删: " + suggestions);
        assertEquals(240, ((Number) remove.get("savesMin")).intValue());
        assertTrue(suggestions.stream().noneMatch(s -> String.valueOf(s.get("targetName")).contains("午餐")),
                "任何建议都不该指向餐次: " + suggestions);
    }

    @Test
    @DisplayName("TC-06 缩建议按 30 分钟取整且不低于 1 小时")
    void shrinkSuggestionRoundsToHalfHour() {
        // 最长 150 → 缩到 90；210 → 120；300 → 150（都按 30 分钟取整）
        assertEquals(90, shrinkTargetOf(longestDay(150)));
        assertEquals(120, shrinkTargetOf(longestDay(210)));
        assertEquals(150, shrinkTargetOf(longestDay(300)));
        // 最长才 90 分钟：既排不满一天，也不值得再缩
        assertNull(shrinkTargetOf(longestDay(90)));
    }

    @Test
    @DisplayName("TC-07 超载且项够多：再删一个次短的（与第一条不同项）")
    void overloadAddsSecondRemove() {
        List<Map<String, Object>> day = day(
                act("故宫", 300, "08:00", "13:00", 30),
                meal("午餐", 60, "13:00", "14:00", 30),
                act("颐和园", 150, "14:30", "17:00", 30),
                act("天坛", 150, "17:30", "20:00", null));

        List<Map<String, Object>> suggestions = DayLoadRules.suggestions(day);

        assertEquals(3, suggestions.size(), "超载应给删+缩+再删三条: " + suggestions);
        List<String> removes = suggestions.stream()
                .filter(s -> "remove".equals(s.get("action")))
                .map(s -> String.valueOf(s.get("targetName"))).toList();
        assertEquals(2, removes.size(), "应有两条删除建议");
        assertEquals(2, removes.stream().distinct().count(), "两条删除建议必须指向不同景点");
        assertTrue(removes.contains("颐和园") && removes.contains("天坛"),
                "次短项是天坛（与最短的颐和园不同）: " + removes);
    }

    @Test
    @DisplayName("TC-08 少于 3 项不给删除建议：删哪项都不该由系统替用户决定")
    void noRemoveSuggestionForShortDays() {
        // 300+270 游览 + 30 路上 = 600，占比 83% → busy
        List<Map<String, Object>> day = day(
                act("故宫", 300, "09:00", "14:00", 30),
                act("颐和园", 270, "14:30", "19:00", null));

        List<Map<String, Object>> suggestions = DayLoadRules.suggestions(day);

        assertTrue(suggestions.stream().noneMatch(s -> "remove".equals(s.get("action"))),
                "只有两项时不该劝删: " + suggestions);
        assertEquals(1, suggestions.size(), "只剩缩时长一条建议");
        assertEquals("故宫", suggestions.get(0).get("targetName"));
    }

    // ==================== 选天与时段 ====================

    @Test
    @DisplayName("TC-09 最满的一天：占比最高；打平取较早的（判据必须确定）")
    void mostLoadedDayIsDeterministic() {
        List<Map<String, Object>> acts = new ArrayList<>();
        acts.addAll(withDay(day(
                act("故宫", 120, "09:00", "11:00", 30),
                act("北海公园", 90, "11:30", "13:00", null)), 1)); // 240/720
        acts.addAll(withDay(day(
                act("颐和园", 240, "09:00", "13:00", 30),
                act("天坛", 240, "13:30", "17:30", 30),
                act("恭王府", 240, "18:00", "22:00", null)), 2)); // 780/720

        assertEquals(2, DayLoadRules.mostLoadedDay(acts), "应挑占比最高的第 2 天");

        // 打平时取较早的一天：两次调用结果必须一致
        List<Map<String, Object>> tie = new ArrayList<>();
        tie.addAll(withDay(List.of(act("故宫", 300, "09:00", "14:00", null)), 1));
        tie.addAll(withDay(List.of(act("颐和园", 300, "09:00", "14:00", null)), 2));
        assertEquals(1, DayLoadRules.mostLoadedDay(tie));
        assertEquals(1, DayLoadRules.mostLoadedDay(tie), "同样输入必须给出同样答案");
    }

    @Test
    @DisplayName("TC-10 没有活动时选不出天（-1），不抛异常")
    void mostLoadedDayHandlesEmpty() {
        assertEquals(-1, DayLoadRules.mostLoadedDay(null));
        assertEquals(-1, DayLoadRules.mostLoadedDay(List.of()));
    }

    @Test
    @DisplayName("TC-15 最松的一天：占比最低；打平取较早的（与 mostLoadedDay 同口径）")
    void leastLoadedDayIsDeterministic() {
        List<Map<String, Object>> acts = new ArrayList<>();
        acts.addAll(withDay(day(
                act("故宫", 120, "09:00", "11:00", 30),
                act("北海公园", 90, "11:30", "13:00", null)), 1)); // 240/720
        acts.addAll(withDay(day(
                act("颐和园", 240, "09:00", "13:00", 30),
                act("天坛", 240, "13:30", "17:30", 30),
                act("恭王府", 240, "18:00", "22:00", null)), 2)); // 780/720

        assertEquals(1, DayLoadRules.leastLoadedDay(acts), "应挑占比最低的第 1 天");

        // 与 mostLoadedDay 必须挑不出同一天（否则"加最松"会变成"加最满"）
        assertNotEquals(DayLoadRules.mostLoadedDay(acts), DayLoadRules.leastLoadedDay(acts));

        // 最松的必须挑得出来，而不是"永远第 1 天"：这里第 1 天排满、第 2 天几乎空着，
        // 恒返回第一天这种退化只有这条用例能抓住（其余用例最松的恰好都是第 1 天）
        List<Map<String, Object>> reversed = new ArrayList<>();
        reversed.addAll(withDay(day(
                act("颐和园", 240, "09:00", "13:00", 30),
                act("天坛", 240, "13:30", "17:30", 30),
                act("恭王府", 240, "18:00", "22:00", null)), 1)); // 780/720
        reversed.addAll(withDay(day(
                act("故宫", 120, "09:00", "11:00", 30),
                act("北海公园", 90, "11:30", "13:00", null)), 2)); // 240/720
        assertEquals(2, DayLoadRules.leastLoadedDay(reversed),
                "第 1 天排满、第 2 天最松时必须挑第 2 天: " + DayLoadRules.leastLoadedDay(reversed));
        assertEquals(1, DayLoadRules.mostLoadedDay(reversed), "最满的应是第 1 天");

        List<Map<String, Object>> tie = new ArrayList<>();
        tie.addAll(withDay(List.of(act("故宫", 300, "09:00", "14:00", null)), 1));
        tie.addAll(withDay(List.of(act("颐和园", 300, "09:00", "14:00", null)), 2));
        assertEquals(1, DayLoadRules.leastLoadedDay(tie));
        assertEquals(1, DayLoadRules.leastLoadedDay(tie), "同样输入必须给出同样答案");
    }

    @Test
    @DisplayName("TC-16 最松的一天：没有活动时返回 -1，不抛异常")
    void leastLoadedDayHandlesEmpty() {
        assertEquals(-1, DayLoadRules.leastLoadedDay(null));
        assertEquals(-1, DayLoadRules.leastLoadedDay(List.of()));
    }

    @Test
    @DisplayName("TC-11 时段过滤：上午/下午/晚上各取各的，没时间的活动进不来")
    void timeOfDayFilter() {
        List<Map<String, Object>> day = day(
                act("故宫", 120, "09:00", "11:00", 30),
                act("颐和园", 180, "13:00", "16:00", 30),
                act("天坛", 120, "19:00", "21:00", null),
                act("没时间的活动", 90, null, null, null));

        assertEquals(1, DayLoadRules.ofTimeOfDay(day, "morning").size());
        assertEquals(1, DayLoadRules.ofTimeOfDay(day, "afternoon").size());
        assertEquals(1, DayLoadRules.ofTimeOfDay(day, "evening").size());
        assertTrue(DayLoadRules.ofTimeOfDay(day, null).isEmpty(), "没说时段就不过滤");
        // 18:00 整算晚上
        assertEquals(1, DayLoadRules.ofTimeOfDay(day(act("夜游", 60, "18:00", "19:00", null)),
                "evening").size());
    }

    // ==================== 边界 ====================

    @Test
    @DisplayName("TC-12 缺字段不炸：时长缺省 60、路程缺省 0、没时间就没有起止")
    void missingFieldsDoNotExplode() {
        Map<String, Object> load = DayLoadRules.analyze(day(
                Map.of("poi_name", "神秘活动"), // 啥都没带
                act("故宫", 120, null, null, null)));

        assertEquals(2, ((Number) load.get("count")).intValue());
        // 60（缺省）+ 120 = 180 游览；第一项没时间 → 没有 start；最后一项也没时间 → 没有 end
        assertEquals(180, ((Number) load.get("visitMin")).intValue());
        assertEquals(0, ((Number) load.get("travelMin")).intValue());
        assertNull(load.get("start"), "没有时间字段时不应编造起始时刻");
        assertNull(load.get("end"));
        assertNull(load.get("pastWindow"));
    }

    @Test
    @DisplayName("TC-13 空输入：0 项、ok、无建议")
    void emptyInputIsSafe() {
        Map<String, Object> load = DayLoadRules.analyze(List.of());
        assertEquals(0, ((Number) load.get("count")).intValue());
        assertEquals("ok", load.get("level"));
        assertTrue(DayLoadRules.suggestions(List.of()).isEmpty());
        assertTrue(DayLoadRules.suggestions(null).isEmpty());
        assertNotNull(DayLoadRules.describe(1, load));
    }

    @Test
    @DisplayName("TC-14 没有结束时刻时用 开始+时长 推")
    void endIsDerivedFromStartPlusDuration() {
        Map<String, Object> load = DayLoadRules.analyze(day(
                act("故宫", 120, "09:00", null, null)));

        assertEquals("11:00", load.get("end"), "没有 scheduled_end 时应按开始+时长推算");
    }

    // ------------------------------------------------------------------ fixture

    private static Map<String, Object> act(String name, int durationMin, String start, String end, Integer travelMin) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("poi_name", name);
        a.put("duration_min", durationMin);
        if (start != null) a.put("scheduled_start", start);
        if (end != null) a.put("scheduled_end", end);
        if (travelMin != null) a.put("travel_duration_min", travelMin);
        return a;
    }

    private static Map<String, Object> meal(String name, int durationMin, String start, String end, Integer travelMin) {
        Map<String, Object> a = act(name, durationMin, start, end, travelMin);
        a.put("activity_type", "meal");
        return a;
    }

    private static List<Map<String, Object>> day(Map<String, Object>... acts) {
        return new ArrayList<>(List.of(acts));
    }

    private static List<Map<String, Object>> withDay(List<Map<String, Object>> acts, int day) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> a : acts) {
            Map<String, Object> copy = new LinkedHashMap<>(a);
            copy.put("day", day);
            out.add(copy);
        }
        return out;
    }

    /** 造一个"最长项是指定分钟数"的一天：四项拼到必 overload（不足 12 小时的 90 分钟用例除外） */
    private static List<Map<String, Object>> longestDay(int longestMin) {
        int other = Math.min(longestMin, 150);
        return day(
                act("最长景点", longestMin, "08:00", null, 30),
                act("伴游A", other, null, null, 30),
                act("伴游B", other, null, null, 30),
                act("伴游C", other, null, null, null));
    }

    /** 取缩时长建议的目标分钟数；没有该建议返回 null */
    private static Integer shrinkTargetOf(List<Map<String, Object>> day) {
        return DayLoadRules.suggestions(day).stream()
                .filter(s -> "retime".equals(s.get("action")))
                .map(s -> ((Number) s.get("durationMin")).intValue())
                .findFirst().orElse(null);
    }
}
