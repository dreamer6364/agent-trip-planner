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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 交换两个景点位置的落地守卫（v1.50.0）。
 *
 * <p>用户实测：「请你帮我交换颐和园和国家博物馆的位置」被误判成 replace，
 * 一条真活动被静默换成另一条的重复副本。断言一律指向<b>存进新版本的活动顺序、
 * 天次与时间</b>：交换只调先后（同天）或所在天（跨天），行程里有什么景点一个不多一个不少。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SwapPlacementTest {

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
    @DisplayName("TC-01 同一天交换相邻两项：顺序调换、时间跟着位置走，景点数量不变")
    void sameDaySwapKeepsOnlyOrder() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                cmd("swap", "颐和园", "国家博物馆"));

        assertTrue((Boolean) result.get("success"), "交换应直接落地: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        assertEquals(List.of("国家博物馆", "午餐·护国寺小吃", "颐和园"),
                namesOf(acts.subList(0, 3)),
                "第 1 天只调先后，不增不减: " + namesOf(acts));
        assertEquals("故宫", nameOf(acts.get(3)), "第 2 天原样不动");
        assertEquals(4, acts.size(), "交换绝不改变行程里有几个景点（replace 才会）");
        assertEquals("2026-11-01T08:00:00", acts.get(0).get("scheduledStart"),
                "时间跟着位置走：首项仍是原天最早开始时间，且沿用 ISO 格式");
        assertEquals("2026-11-01T12:00:00", acts.get(0).get("scheduledEnd"),
                "首项结束时间 = 开始 + 自身时长（240 分钟）");
        assertTrue(String.valueOf(acts.get(1).get("scheduledStart")).compareTo("2026-11-01T12:00:00") > 0,
                "后继按前项结束 + 路程顺延（具体分钟数随 Haversine 估算）: "
                        + acts.get(1).get("scheduledStart"));
        assertEquals(List.of(1, 2, 3, 4), seqsOf(acts), "seq 要按交换后的顺序重排");
    }

    @Test
    @DisplayName("TC-02 跨天交换：两个景点连所在天一起换，两天时间各自重排")
    void crossDaySwapMovesDayToo() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                cmd("swap", "颐和园", "故宫"));

        assertTrue((Boolean) result.get("success"), "跨天交换也要能落地: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        assertEquals("故宫", nameOf(acts.get(0)), "故宫换到第 1 天首位");
        assertEquals(1, ((Number) acts.get(0).get("day")).intValue(), "day 要跟着活动走");
        assertEquals("颐和园", nameOf(acts.get(3)), "颐和园换到第 2 天");
        assertEquals(2, ((Number) acts.get(3).get("day")).intValue());
        assertEquals("2026-11-01T08:00:00", acts.get(0).get("scheduledStart"),
                "第 1 天从原最早时间重排，不出现「第二项比第一项早」的穿越");
        assertEquals("2026-11-02T09:00:00", acts.get(3).get("scheduledStart"), "第 2 天也按原最早时间重排");
    }

    @Test
    @DisplayName("TC-03 目标不存在：如实说没找到，一个新版本都不落")
    void missingTargetDoesNotCommit() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                cmd("swap", "颐和园", "环球影城"));

        assertFalse((Boolean) result.get("success"));
        assertTrue(String.valueOf(result.get("message")).contains("环球影城"),
                "要说清没找到的是哪一个: " + result);
        verify(versionRepository, never()).insert(any(TripVersion.class));
        verify(tripRepository, never()).updateById(any(Trip.class));
    }

    @Test
    @DisplayName("TC-04 同一个景点换自己：明确拒绝，不落版本")
    void swappingItselfRejected() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                cmd("swap", "颐和园", "颐和园"));

        assertFalse((Boolean) result.get("success"));
        assertTrue(String.valueOf(result.get("message")).contains("同一个景点"),
                "换自己要给出可理解的拒绝: " + result);
        verify(versionRepository, never()).insert(any(TripVersion.class));
    }

    @Test
    @DisplayName("TC-05 真实 camelCase 数据：交换后不产生 snake/camel 双份字段")
    void swapDoesNotDuplicateFieldCasing() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                cmd("swap", "颐和园", "国家博物馆"));

        assertTrue((Boolean) result.get("success"), "交换应直接落地: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        for (Map<String, Object> a : acts) {
            assertFalse(a.containsKey("scheduled_start"), "不应写入 snake 时间: " + a);
            assertFalse(a.containsKey("scheduled_end"), "不应写入 snake 时间: " + a);
            assertFalse(a.containsKey("travel_duration_min"), "不应写入 snake 路程: " + a);
            assertFalse(a.containsKey("transport_mode"), "不应写入 snake 交通方式: " + a);
        }
        assertEquals("2026-11-01T08:00:00", acts.get(0).get("scheduledStart"));
        assertEquals("2026-11-01T12:00:00", acts.get(0).get("scheduledEnd"));
    }

    // ------------------------------------------------------------------ fixture

    private static ItineraryEditCommand cmd(String action, String target, String other) {
        ItineraryEditCommand c = new ItineraryEditCommand();
        c.setAction(action);
        c.setTargetName(target);
        c.setNewName(other);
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

    /**
     * 第 1 天：颐和园(08:00-11:00) → 午餐(11:30-13:00) → 国家博物馆(13:20-17:20)；第 2 天：故宫。
     *
     * <p>字段口径对齐真实 planner 输出：camelCase + ISO datetime，只有这一份，
     * 不是"camel 与 snake 并存"（并存的脏数据是旧版改稿链路写出来的）。
     */
    private TripVersion fixtureVersion() {
        List<Map<String, Object>> acts = new ArrayList<>();
        acts.add(act("颐和园", 1, 180, "2026-11-01T08:00:00", "2026-11-01T11:00:00", 39.999, 116.275));
        acts.add(act("午餐·护国寺小吃", 1, 90, "2026-11-01T11:30:00", "2026-11-01T13:00:00", 39.934, 116.377));
        acts.add(act("国家博物馆", 1, 240, "2026-11-01T13:20:00", "2026-11-01T17:20:00", 39.905, 116.402));
        acts.add(act("故宫", 2, 180, "2026-11-02T09:00:00", "2026-11-02T12:00:00", 39.916, 116.397));
        return versionOf(acts);
    }

    private TripVersion versionOf(List<Map<String, Object>> acts) {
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
                                           String start, String end, double lat, double lng) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("id", "act-" + name);
        a.put("poiName", name);
        a.put("activityType", "visit");
        a.put("durationMin", duration);
        a.put("day", day);
        a.put("scheduledStart", start);
        a.put("scheduledEnd", end);
        a.put("travelDurationMin", 20);
        a.put("transportMode", "transit");
        a.put("status", "scheduled");
        a.put("lat", lat);
        a.put("lng", lng);
        return a;
    }
}
