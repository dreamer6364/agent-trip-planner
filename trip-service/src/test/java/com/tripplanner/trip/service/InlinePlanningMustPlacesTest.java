package com.tripplanner.trip.service;

import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.dto.request.CreateTripRequest;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 内联回退规划的「必去景点不得丢失」守卫（v1.40.2）。
 *
 * <p><b>背景</b>：本机 LLM 不稳时，{@code createTrip} 实际走的是 {@link InlinePlanningService}。
 * 而它原先只从一张写死的每城 10 个景点表里取、每天限 3–5 个 —— 用户在澄清弹窗里勾的
 * 「故宫博物院/八达岭长城/恭王府」要么不在表里、要么字面不同，于是被整批丢掉，
 * 出来的永远是一份千篇一律的模板行程。这就是用户看到的「要求景点丢失」。
 *
 * <p><b>约定</b>：用户在澄清阶段勾的景点（priority=must）是<b>硬约束</b>：
 * 优先排、且全部排进；按节奏算出的「每天 N 个」装不下时，把每天容量撑到装得下为止。
 * 排完必去，剩余空位才用静态表补位。
 *
 * <p>断言一律指向<b>用户能看见的事实</b>（行程里有没有这个景点、有没有重复一条），
 * 而不是内部队列怎么排的。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class InlinePlanningMustPlacesTest {

    @Mock
    private TripVersionService versionService;

    @Mock
    private JsonUtils jsonUtils;

    private InlinePlanningService planner;

    @BeforeEach
    void setUp() {
        planner = new InlinePlanningService(versionService, jsonUtils);
    }

    // ==================== 用例 ====================

    @Test
    @DisplayName("TC-01 必去全部排进：1 天塞 6 个必去（超出默认每日上限）也不许丢")
    void mustPlacesAllScheduled_evenWhenExceedingDailyCap() {
        List<CreateTripRequest.PlaceInput> musts = musts(
                "故宫博物院", "八达岭长城", "恭王府", "慕田峪长城", "明十三陵", "颐和园");

        Map<String, Object> result = planner.planTrip(
                trip("北京一日游，想看历史文化", 1), musts);

        List<String> names = poiNames(result);
        for (String m : List.of("故宫博物院", "八达岭长城", "恭王府", "慕田峪长城", "明十三陵", "颐和园")) {
            assertTrue(names.contains(m),
                    "用户点名的必去景点丢失: " + m + "；行程里只有 " + names);
        }
    }

    @Test
    @DisplayName("TC-02 必去与静态表近义重名时只排一次（故宫博物院 覆盖 故宫）")
    void mustPlaceDoesNotDuplicateStaticCounterpart() {
        List<CreateTripRequest.PlaceInput> musts = musts("故宫博物院", "颐和园");

        Map<String, Object> result = planner.planTrip(
                trip("北京两日游，想看历史文化", 2), musts);

        List<String> names = poiNames(result);
        // 先确认必去真的排进来了：否则「无视用户勾选」的退化下这条用例会因为
        // 「静态表里的故宫本来就只有一次」而全绿 —— 退化变成 no-op，守卫等于没有
        assertTrue(names.contains("故宫博物院"),
                "必去未排进行程（该用例会因此退化成空测）；行程为 " + names);
        // 静态表里是「故宫」，用户勾的是「故宫博物院」：同一个地方，只该出现一次
        long gutong = names.stream().filter(n -> n.startsWith("故宫")).count();
        assertEquals(1, gutong, "故宫/故宫博物院 重复排了 " + gutong + " 次；行程为 " + names);
        assertEquals(1, names.stream().filter("颐和园"::equals).count(),
                "颐和园 应只出现一次；行程为 " + names);
    }

    @Test
    @DisplayName("TC-03 没勾的（priority≠must）只是建议，不该被当成硬约束塞进行程")
    void nonMustPlacesAreNotForcedIntoItinerary() {
        List<CreateTripRequest.PlaceInput> places = new ArrayList<>();
        places.add(place("八达岭长城", "must"));
        places.add(place("某个不存在的冷门馆", "recommended"));

        Map<String, Object> result = planner.planTrip(trip("北京一日游", 1), places);

        List<String> names = poiNames(result);
        assertTrue(names.contains("八达岭长城"), "勾了的必去丢失；行程为 " + names);
        assertFalse(names.contains("某个不存在的冷门馆"),
                "没勾的推荐项不该被强行排进行程；行程为 " + names);
    }

    @Test
    @DisplayName("TC-04 必去自带坐标时落到活动上（前端地图才打得准）")
    void mustPlaceCoordinatesAreCarriedIntoActivity() {
        CreateTripRequest.PlaceInput p = place("八达岭长城", "must");
        p.setLat(40.3565);
        p.setLng(116.0169);

        Map<String, Object> result = planner.planTrip(trip("北京一日游", 1), List.of(p));

        Map<String, Object> act = activityNamed(result, "八达岭长城");
        assertNotNull(act, "必去景点未排进行程");
        assertEquals(40.3565, ((Number) act.get("lat")).doubleValue(), 1e-6,
                "自带坐标未落到活动上");
        assertEquals(116.0169, ((Number) act.get("lng")).doubleValue(), 1e-6,
                "自带坐标未落到活动上");
    }

    @Test
    @DisplayName("TC-05 必去优先排：第一天的前几个就是用户点名的")
    void mustPlacesAreScheduledBeforeFillers() {
        List<CreateTripRequest.PlaceInput> musts = musts("恭王府", "慕田峪长城");

        Map<String, Object> result = planner.planTrip(trip("北京一日游", 1), musts);

        List<String> dayOne = poiNamesOfDay(result, 1);
        // 第 0 个是交通（xx站/机场），之后紧跟着的应当就是必去
        assertTrue(dayOne.size() > 2, "第一天活动过少: " + dayOne);
        assertEquals("恭王府", dayOne.get(1), "第一个景点应是必去（恭王府），实际 " + dayOne);
        assertEquals("慕田峪长城", dayOne.get(2), "第二个景点应是必去（慕田峪长城），实际 " + dayOne);
    }

    @Test
    @DisplayName("TC-06 跨 3 天 8 个必去：全部排进，且分散覆盖 3 天")
    void mustPlacesSpreadAcrossDays() {
        List<CreateTripRequest.PlaceInput> musts = musts(
                "故宫博物院", "八达岭长城", "恭王府", "慕田峪长城",
                "明十三陵", "颐和园", "圆明园", "雍和宫");

        Map<String, Object> result = planner.planTrip(trip("北京三日游", 3), musts);

        List<String> names = poiNames(result);
        for (String m : List.of("故宫博物院", "八达岭长城", "恭王府", "慕田峪长城",
                "明十三陵", "颐和园", "圆明园", "雍和宫")) {
            assertTrue(names.contains(m), "必去景点丢失: " + m + "；行程为 " + names);
        }
        for (int d = 1; d <= 3; d++) {
            assertFalse(poiNamesOfDay(result, d).isEmpty(), "第 " + d + " 天没有任何景点");
        }
    }

    @Test
    @DisplayName("TC-07 没澄清/跳过时退化为纯静态表规划：不崩、行程非空、且没有凭空冒出 must")
    void withoutUserPlacesFallsBackToStaticPool() {
        Map<String, Object> result = planner.planTrip(trip("北京两日游", 2), List.of());

        List<Map<String, Object>> acts = activitiesOf(result);
        assertFalse(acts.isEmpty(), "无用户输入时也应产出行程");
        // 没有用户勾选，就不该有 priority=must 的景点（交通与餐次除外）
        long mustScenic = acts.stream()
                .filter(a -> "must".equals(String.valueOf(a.get("priority"))))
                .filter(a -> !"transit".equals(String.valueOf(a.get("activity_type"))))
                .filter(a -> !"meal".equals(String.valueOf(a.get("activity_type"))))
                .count();
        assertEquals(0, mustScenic, "没有用户勾选却冒出了 must 景点，等于没让用户选");
    }

    @Test
    @DisplayName("TC-08 重复勾选同一个地方只排一次")
    void duplicateMustPlacesCollapsed() {
        List<CreateTripRequest.PlaceInput> musts = new ArrayList<>();
        musts.add(place("八达岭长城", "must"));
        musts.add(place("八达岭长城 ", "must")); // 带空格
        musts.add(place("八达岭长城景区", "must")); // 行政后缀

        Map<String, Object> result = planner.planTrip(trip("北京一日游", 1), musts);

        long count = poiNames(result).stream().filter(n -> n.startsWith("八达岭")).count();
        assertEquals(1, count, "同一处被重复排了 " + count + " 次；行程为 " + poiNames(result));
    }

    // ==================== 工具 ====================

    private static Trip trip(String rawInput, int days) {
        Trip t = new Trip();
        t.setId("trip-must-test");
        t.setRawInput(rawInput);
        t.setTimeStart(LocalDateTime.of(2026, 5, 1, 9, 0));
        t.setTimeEnd(LocalDateTime.of(2026, 5, 1 + days - 1, 18, 0));
        t.setPace("moderate");
        return t;
    }

    private static CreateTripRequest.PlaceInput place(String name, String priority) {
        CreateTripRequest.PlaceInput p = new CreateTripRequest.PlaceInput();
        p.setName(name);
        p.setPriority(priority);
        p.setType("scenic");
        return p;
    }

    private static List<CreateTripRequest.PlaceInput> musts(String... names) {
        List<CreateTripRequest.PlaceInput> out = new ArrayList<>();
        for (String n : names) {
            out.add(place(n, "must"));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> activitiesOf(Map<String, Object> result) {
        return (List<Map<String, Object>>) result.get("activities");
    }

    /** 全部活动的 poi_name */
    private static List<String> poiNames(Map<String, Object> result) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> a : activitiesOf(result)) {
            out.add(String.valueOf(a.getOrDefault("poi_name", "")));
        }
        return out;
    }

    /** 指定天的 poi_name（保持顺序） */
    private static List<String> poiNamesOfDay(Map<String, Object> result, int day) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> a : activitiesOf(result)) {
            if (a.get("day") instanceof Number n && n.intValue() == day) {
                out.add(String.valueOf(a.getOrDefault("poi_name", "")));
            }
        }
        return out;
    }

    private static Map<String, Object> activityNamed(Map<String, Object> result, String name) {
        for (Map<String, Object> a : activitiesOf(result)) {
            if (name.equals(String.valueOf(a.getOrDefault("poi_name", "")))) {
                return a;
            }
        }
        return null;
    }
}
