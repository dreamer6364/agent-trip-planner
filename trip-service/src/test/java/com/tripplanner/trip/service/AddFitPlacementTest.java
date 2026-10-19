package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.PlanMapClient;
import com.tripplanner.trip.dto.request.ItineraryEditCommand;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.entity.TripVersion;
import com.tripplanner.trip.repository.ActivityRepository;
import com.tripplanner.trip.repository.TripRepository;
import com.tripplanner.trip.repository.TripVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 新增活动的落位守卫（v1.48.0）。
 *
 * <p>断言一律指向<b>存进新版本的活动顺序与开始时间</b>和<b>返回给用户的成败</b>：
 * 有空档必须落空档、放不下必须不落版本、force 才允许接末尾。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AddFitPlacementTest {

    @Mock
    private TripRepository tripRepository;
    @Mock
    private TripVersionRepository versionRepository;
    @Mock
    private ActivityRepository activityRepository;
    @Mock
    private SloganService sloganService;
    @Mock
    private PlanMapClient planMapClient;

    private AlternativeService service;
    private JsonUtils jsonUtils;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        jsonUtils = new JsonUtils(mapper);
        service = new AlternativeService(tripRepository, versionRepository, activityRepository,
                jsonUtils, sloganService, planMapClient);
        when(sloganService.generateSlogan(anyString(), anyString(), anyString())).thenReturn("值得一去");
        when(tripRepository.selectById("t1")).thenReturn(fixtureTrip());
        when(versionRepository.findById("v1")).thenReturn(fixtureVersion());
    }

    @Test
    @DisplayName("TC-01 当天中午有空档：新活动插进空档，不接在末尾")
    void addLandsInIdleGap() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                cmd("add", "颐和园", 60, 1, false));

        assertTrue((Boolean) result.get("success"), "有空档应直接落地: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        assertEquals("故宫", nameOf(acts.get(0)), "原来的头一项不该被挪动: " + namesOf(acts));
        assertEquals("颐和园", nameOf(acts.get(1)),
                "空档在 10:00-15:00 之间，新活动应插在中间而不是末尾: " + namesOf(acts));
        assertEquals("天坛", nameOf(acts.get(2)), "原来的后一项应保持在最后: " + namesOf(acts));
        Object start = acts.get(1).get("scheduled_start");
        assertNotNull(start);
        assertTrue(String.valueOf(start).compareTo("10:00") > 0,
                "开始时间应在原头一项结束之后（含路程）: " + start);
        Object end = acts.get(1).get("scheduled_end");
        assertNotNull(end, "新活动也要带结束时间，否则卡片只显示开始点（v1.50.0 修复）");
        assertTrue(String.valueOf(end).compareTo(String.valueOf(start)) > 0,
                "结束时间必须晚于开始时间: " + start + "-" + end);
        assertEquals(1, ((Number) result.get("day")).intValue());
        assertEquals("16:00", result.get("dayEnd"), "当天最后一项仍是天坛");
        assertEquals(List.of(1, 2, 3), seqsOf(acts),
                "seq 必须按落位后的顺序重排：前端按 seq 渲染，不重排就会把新活动显示到当天末尾");
        assertEquals(2, ((Number) acts.get(1).get("seq")).intValue(),
                "新活动应拿到它在整表里的位置序号");
    }

    @Test
    @DisplayName("TC-02 一个位置都没有：needFitDecision，且一个新版本都不落")
    void tightDayDoesNotCommit() {
        when(versionRepository.findById("v1")).thenReturn(tightVersion());

        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                cmd("add", "天坛", 60, 2, false));

        assertFalse((Boolean) result.get("success"));
        assertEquals(Boolean.TRUE, result.get("needFitDecision"),
                "放不下必须交给用户选，而不是硬塞: " + result);
        @SuppressWarnings("unchecked")
        Map<String, Object> dayFit = (Map<String, Object>) result.get("dayFit");
        assertNotNull(dayFit);
        assertEquals(2, ((Number) dayFit.get("day")).intValue());
        assertEquals("天坛", dayFit.get("newName"));
        assertEquals(60, ((Number) dayFit.get("durationMin")).intValue());
        assertEquals("22:00", dayFit.get("projectedEnd"), "接末尾会排到 22:00");
        assertEquals(Boolean.TRUE, dayFit.get("overrun"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> candidates =
                (List<Map<String, Object>>) dayFit.get("replaceCandidates");
        assertEquals(2, candidates.size(), "候选要带回去给前端渲染: " + candidates);
        assertTrue(String.valueOf(dayFit.get("insertLabel")).contains("会排到 22:00"),
                "「仍要放入」按钮要预告后果: " + dayFit.get("insertLabel"));

        verify(versionRepository, never()).insert(any(TripVersion.class));
        verify(tripRepository, never()).updateById(any(Trip.class));
    }

    @Test
    @DisplayName("TC-03 用户选了仍要放入（force）：接在末尾，并返回实际落点与当天结束时间")
    void forcedInsertAppendsAndReports() {
        when(versionRepository.findById("v1")).thenReturn(tightVersion());

        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                cmd("add", "天坛", 60, 2, true));

        assertTrue((Boolean) result.get("success"), "force=true 应跳过拦截: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        assertEquals("天坛", nameOf(acts.get(acts.size() - 1)), "应接在当天末尾");
        Object start = result.get("placedStart");
        assertNotNull(start);
        assertTrue(String.valueOf(start).compareTo("20:30") > 0,
                "接末尾应晚于原最后一项结束: " + start);
        assertTrue(String.valueOf(result.get("dayEnd")).compareTo("21:00") > 0,
                "这一天会排到 21:00 之后，编排层要如实告知: " + result);
    }

    @Test
    @DisplayName("TC-04 没有中段空档但末尾接得上：接末尾（保留旧行为）")
    void tailStillWorks() {
        when(versionRepository.findById("v1")).thenReturn(noGapVersion());

        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                cmd("add", "颐和园", 60, 1, false));

        assertTrue((Boolean) result.get("success"), "末尾接得上就不该打断用户: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        assertEquals("颐和园", nameOf(acts.get(acts.size() - 1)));
        Object start = acts.get(acts.size() - 1).get("scheduled_start");
        assertTrue(String.valueOf(start).compareTo("14:30") >= 0,
                "应留 30 分钟路程缓冲后接在 14:00 之后（真实路程更长时顺延）: " + start);
        assertEquals(1, ((Number) result.get("day")).intValue());
    }

    // ------------------------------------------------------------------ fixture

    private static ItineraryEditCommand cmd(String action, String newName, Integer duration,
                                            Integer day, boolean force) {
        ItineraryEditCommand c = new ItineraryEditCommand();
        c.setAction(action);
        c.setNewName(newName);
        c.setDurationMin(duration);
        c.setDay(day);
        c.setForce(force);
        return c;
    }

    private List<Map<String, Object>> persistedActivities() {
        ArgumentCaptor<TripVersion> captor = ArgumentCaptor.forClass(TripVersion.class);
        verify(versionRepository).insert(captor.capture());
        List<Map<String, Object>> acts = jsonUtils.fromJson(captor.getValue().getActivities(), List.class);
        return acts == null ? new ArrayList<>() : acts;
    }

    private static String nameOf(Map<String, Object> act) {
        Object v = act.get("poi_name");
        if (v == null) {
            v = act.get("poiName");
        }
        if (v == null) {
            v = act.get("name");
        }
        return v == null ? "" : String.valueOf(v);
    }

    private static List<String> namesOf(List<Map<String, Object>> acts) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> a : acts) {
            out.add(nameOf(a));
        }
        return out;
    }

    private static List<Integer> seqsOf(List<Map<String, Object>> acts) {
        List<Integer> out = new ArrayList<>();
        for (Map<String, Object> a : acts) {
            out.add(((Number) a.get("seq")).intValue());
        }
        return out;
    }

    private Trip fixtureTrip() {
        Trip trip = new Trip();
        trip.setId("t1");
        trip.setUserId("u1");
        trip.setRawInput("北京三日游");
        trip.setCurrentVersionId("v1");
        return trip;
    }

    /** 第 1 天：09:00-10:00 故宫、15:00-16:00 天坛 —— 中间空着 5 小时 */
    private TripVersion fixtureVersion() {
        List<Map<String, Object>> acts = new ArrayList<>();
        acts.add(act("故宫", 1, 60, "09:00", "10:00", 30));
        acts.add(act("天坛", 1, 60, "15:00", "16:00", null));
        return versionOf(acts);
    }

    /** 第 2 天塞满：09:00-14:00 + 14:30-20:30，插不下 60 分钟 */
    private TripVersion tightVersion() {
        List<Map<String, Object>> acts = new ArrayList<>();
        acts.add(act("故宫", 2, 300, "09:00", "14:00", 30));
        acts.add(act("颐和园", 2, 360, "14:30", "20:30", null));
        return versionOf(acts);
    }

    /** 第 1 天：09:00-12:00 + 12:30-14:00 —— 没有中段空档，末尾还接得下 */
    private TripVersion noGapVersion() {
        List<Map<String, Object>> acts = new ArrayList<>();
        acts.add(act("故宫", 1, 180, "09:00", "12:00", 30));
        acts.add(act("天坛", 1, 90, "12:30", "14:00", null));
        return versionOf(acts);
    }

    private TripVersion versionOf(List<Map<String, Object>> acts) {
        // 与真实规划产物一致：seq 全局唯一且与列表顺序一致
        for (int i = 0; i < acts.size(); i++) {
            acts.get(i).put("seq", i + 1);
        }
        TripVersion v = new TripVersion();
        v.setId("v1");
        v.setTripId("t1");
        v.setVersionNum(1);
        v.setActivities(jsonUtils.toJson(acts));
        v.setRoutes("[]");
        v.setStatus("completed");
        return v;
    }

    private static Map<String, Object> act(String name, int day, int duration,
                                           String start, String end, Integer travel) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("id", "act-" + name);
        a.put("poi_name", name);
        a.put("activity_type", "visit");
        a.put("duration_min", duration);
        a.put("day", day);
        a.put("scheduled_start", start);
        a.put("scheduled_end", end);
        a.put("status", "scheduled");
        if (travel != null) {
            a.put("travel_duration_min", travel);
        }
        return a;
    }
}
