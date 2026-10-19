package com.tripplanner.common.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「新活动能不能放进这一天」判定守卫（v1.48.0）。
 *
 * <h3>这组用例在守什么</h3>
 * 以前「加个景点」一律接在当天最后一项之后，不看空档、不看会排到几点。
 * 现在判定的每一档都要有确定的边界：有空档必须落空档、只有末尾接得上就接末尾、
 * 一个位置都没有时<b>不许硬塞</b>（返回 fits=false + 可替换候选），
 * 否则用户又会拿到"不合理的行程"。
 */
class DayFitRulesTest {

    // ==================== 放得下的三种位置 ====================

    @Test
    @DisplayName("TC-01 空天：直接放 09:00")
    void emptyDayStartsAtWindowOpen() {
        Map<String, Object> fit = DayFitRules.evaluate(List.of(), 120);

        assertEquals(true, fit.get("fits"));
        assertEquals("empty", fit.get("kind"));
        assertEquals(0, ((Number) fit.get("position")).intValue());
        assertEquals("09:00", fit.get("start"));
    }

    @Test
    @DisplayName("TC-02 上午空着（第一项 14:00 开始）：放进头段 09:00")
    void idleMorningTakesHeadSlot() {
        Map<String, Object> fit = DayFitRules.evaluate(List.of(
                act("故宫", 120, "14:00", "16:00")), 90);

        assertEquals(true, fit.get("fits"));
        assertEquals("head", fit.get("kind"), "09:00 到 14:00 放着 120+30 分钟的空档，必须用上: " + fit);
        assertEquals(0, ((Number) fit.get("position")).intValue());
        assertEquals("09:00", fit.get("start"));
    }

    @Test
    @DisplayName("TC-03 中段空档：插进空档开头，不挪动已有安排")
    void midGapIsPreferred() {
        // 12:00 结束 + 30 分钟路程 = 12:30，下一项 18:00 才开始，中间空 330 分钟
        Map<String, Object> fit = DayFitRules.evaluate(List.of(
                act("故宫", 180, "09:00", "12:00", 30),
                act("什刹海", 120, "18:00", "20:00")), 120);

        assertEquals(true, fit.get("fits"));
        assertEquals("mid", fit.get("kind"));
        assertEquals(1, ((Number) fit.get("position")).intValue(), "应插在「什刹海」之前");
        assertEquals("12:30", fit.get("start"));
    }

    @Test
    @DisplayName("TC-04 没有空档但末尾接得上：接在最后一项之后")
    void tailSlotWhenNoGap() {
        // 前段 16:00 结束、16:30 就是下一项（没有空档）；末尾 18:00 后还接得下 60 分钟
        Map<String, Object> fit = DayFitRules.evaluate(List.of(
                act("故宫", 420, "09:00", "16:00", 30),
                act("晚餐", 90, "16:30", "18:00")), 60);

        assertEquals(true, fit.get("fits"));
        assertEquals("tail", fit.get("kind"));
        assertEquals(2, ((Number) fit.get("position")).intValue());
        assertEquals("18:30", fit.get("start"), "末尾接续要留 30 分钟路程缓冲");
    }

    // ==================== 放不下：不硬塞 ====================

    @Test
    @DisplayName("TC-05 一个位置都没有：fits=false，并如实预告会排到几点")
    void tightDayRefusesToStuff() {
        // 09:00-14:00 + 14:30-20:30，头段放不下、中段零空档、末尾只剩 30 分钟
        List<Map<String, Object>> day = List.of(
                act("故宫", 300, "09:00", "14:00", 30),
                act("颐和园", 360, "14:30", "20:30"));

        Map<String, Object> fit = DayFitRules.evaluate(day, 60);

        assertEquals(false, fit.get("fits"), "塞不下时必须返回 fits=false，让上层去问用户: " + fit);
        assertEquals("20:30", fit.get("dayEnd"));
        assertEquals("22:00", fit.get("projectedEnd"), "接末尾会排到 20:30+30+60=22:00");
        assertEquals(true, fit.get("overrun"), "22:00 已超 21:00 舒适上限");

        String ask = DayFitRules.askText(2, "天坛", 60, fit);
        assertTrue(ask.contains("第 2 天") && ask.contains("20:30"),
                "要说清哪一天排到了几点: " + ask);
        assertTrue(ask.contains("天坛") && ask.contains("60 分钟"),
                "要说清放不下的是什么、多长: " + ask);
        assertTrue(ask.contains("替换") && ask.contains("仍要放入"),
                "要给出两条出路: " + ask);
        assertTrue(DayFitRules.insertLabel(2, fit).contains("会排到 22:00"),
                "「仍要放入」按钮要预告后果: " + DayFitRules.insertLabel(2, fit));
    }

    @Test
    @DisplayName("TC-06 替换候选：餐次不可让位，可选项排前、必去排最后")
    void replaceCandidatesRankedAndCapped() {
        // 一天挤满：早餐 09:00 开场（头段无空档），各项紧挨着（中段无空档），
        // 故宫拖到 19:00（末尾也接不下 120 分钟）→ 必然走 fits=false
        Map<String, Object> breakfast = act("早餐", 30, "09:00", "09:30");
        breakfast.put("activity_type", "meal");
        Map<String, Object> shopping = act("购物街", 30, "09:30", "10:00");
        shopping.put("priority", "optional");
        Map<String, Object> museum = act("博物馆", 120, "10:00", "12:00");
        Map<String, Object> must = act("故宫", 420, "12:00", "19:00");
        must.put("priority", "must");

        Map<String, Object> fit = DayFitRules.evaluate(List.of(breakfast, shopping, museum, must), 120);

        assertEquals(false, fit.get("fits"), "这个排法应放不下: " + fit);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) fit.get("replaceCandidates");
        assertNotNull(candidates);
        assertEquals(3, candidates.size(), "最多 3 个候选: " + candidates);
        assertEquals("购物街", candidates.get(0).get("name"), "可选项应排最前: " + candidates);
        assertEquals("博物馆", candidates.get(1).get("name"), "同级取时长短的: " + candidates);
        assertEquals("故宫", candidates.get(2).get("name"), "必去排最后: " + candidates);
        for (Map<String, Object> c : candidates) {
            assertFalse("早餐".equals(c.get("name")), "餐次不可替换: " + candidates);
            assertNotNull(c.get("label"), "候选要带人话标签");
        }
        assertTrue(String.valueOf(candidates.get(0).get("label")).contains("少排 30 分钟"),
                "标签要说清换掉能腾多少时间: " + candidates.get(0).get("label"));
    }

    @Test
    @DisplayName("TC-07 边界：空档恰好等于 时长+缓冲 时可以放；差一分钟就换末尾")
    void exactGapBoundary() {
        // 12:30 → 15:30 恰好 180 分钟：150 分钟的活动 + 30 分钟缓冲，刚好放得下
        List<Map<String, Object>> day = List.of(
                act("故宫", 180, "09:00", "12:00", 30),
                act("北海公园", 90, "15:30", "17:00"));

        Map<String, Object> exact = DayFitRules.evaluate(day, 150);
        assertEquals(true, exact.get("fits"));
        assertEquals("mid", exact.get("kind"), "恰好放得下就必须放，不能判成放不下: " + exact);

        Map<String, Object> oneMore = DayFitRules.evaluate(day, 151);
        assertEquals(true, oneMore.get("fits"), "中段差一分钟，但末尾 17:00 后接得下: " + oneMore);
        assertEquals("tail", oneMore.get("kind"), "中段放不下应退回末尾，而不是硬插: " + oneMore);
        assertEquals("17:30", oneMore.get("start"));
    }

    @Test
    @DisplayName("TC-08 老数据没有时间字段：judged 不了空档就静默退回接末尾，不打扰用户")
    void untimedLegacyActsFallBackToTail() {
        Map<String, Object> noTime = new LinkedHashMap<>();
        noTime.put("poi_name", "故宫");
        noTime.put("duration_min", 120);

        Map<String, Object> fit = DayFitRules.evaluate(List.of(noTime), 90);

        assertEquals(true, fit.get("fits"), "时间字段缺失时应保守放行（接末尾），而不是拒绝: " + fit);
        assertEquals("tail", fit.get("kind"));
        assertEquals("09:00", fit.get("start"));
    }

    @Test
    @DisplayName("TC-09 头段与中段都放得下：优先填更早的空档（确定性）")
    void earliestIdleWins() {
        // 头段 09:00→14:00 可放；中段 16:30→20:00 也可放 —— 固定选头段
        Map<String, Object> fit = DayFitRules.evaluate(List.of(
                act("故宫", 120, "14:00", "16:00", 30),
                act("什刹海", 120, "20:00", "22:00")), 60);

        assertEquals(true, fit.get("fits"));
        assertEquals("head", fit.get("kind"),
                "两处都放得下时判据必须确定（取更早的空档）: " + fit);
    }

    // ------------------------------------------------------------------ fixture

    /** 与 TripVersion JSON 同口径的一条活动；travel 缺省不写，让判定走默认缓冲 */
    private static Map<String, Object> act(String name, int duration, String start, String end) {
        return act(name, duration, start, end, null);
    }

    private static Map<String, Object> act(String name, int duration, String start, String end,
                                           Integer travel) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("poi_name", name);
        a.put("activity_type", "visit");
        a.put("duration_min", duration);
        a.put("scheduled_start", start);
        a.put("scheduled_end", end);
        if (travel != null) {
            a.put("travel_duration_min", travel);
        }
        return a;
    }
}
