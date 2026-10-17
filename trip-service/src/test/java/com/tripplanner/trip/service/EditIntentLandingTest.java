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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 改稿意图落地守卫（v1.41.0 功能 2）。
 *
 * <p>断言一律指向<b>存进新版本的活动列表</b>与<b>返回给用户的成败</b>，
 * 不指向内部调用了哪个私有方法 —— 重构实现不该让用例失败，改错行程才该失败。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class EditIntentLandingTest {

    @Mock
    private TripRepository tripRepository;
    @Mock
    private TripVersionRepository versionRepository;
    @Mock
    private ActivityRepository activityRepository;
    @Mock
    private TripVersionService versionService;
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

    // ==================== remove ====================

    @Test
    @DisplayName("TC-01 删除：目标景点从新版本里消失，且生成了新版本")
    void removeDropsTargetFromNewVersion() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd("remove", "恭王府", null, null));

        assertTrue((Boolean) result.get("success"), "删除应成功: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        assertTrue(acts.stream().noneMatch(a -> "恭王府".equals(nameOf(a))),
                "恭王府 应已被删除；实际 " + namesOf(acts));
        assertEquals(2, acts.size(), "删掉一个应只剩两个；实际 " + namesOf(acts));
    }

    @Test
    @DisplayName("TC-02 删除不存在的景点：返回失败并说明原因，不抛异常")
    void removeMissingTargetFailsGracefully() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd("remove", "不存在的景点", null, null));

        assertFalse((Boolean) result.get("success"));
        assertNotNull(result.get("message"), "失败要给用户一个说法");
    }

    // ==================== add ====================

    @Test
    @DisplayName("TC-03 新增：目标景点出现在新版本里，且标为 must（用户点名要加的）")
    void addPutsNewActivityIntoVersion() {
        // 用真实地名：泛指词（咖啡馆/安静的地方）会被硬闸门拦下走候选流程，
        // 那是 VagueNameGateTest 的职责，这里验的是"点名一个真地方时该怎么落地"
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd("add", null, "天坛", 60));

        assertTrue((Boolean) result.get("success"), "新增应成功: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        Map<String, Object> added = acts.stream()
                .filter(a -> "天坛".equals(nameOf(a))).findFirst().orElse(null);
        assertNotNull(added, "天坛 未出现在新版本；实际 " + namesOf(acts));
        assertEquals("must", String.valueOf(added.get("priority")),
                "用户点名新增的应标 must");
        assertEquals(60, ((Number) added.get("duration_min")).intValue());
    }

    @Test
    @DisplayName("TC-04 新增不指定天：落到最后一天")
    void addWithoutDayGoesToLastDay() {
        service.applyEditIntent("t1", "u1", cmd("add", null, "天坛", null));

        List<Map<String, Object>> acts = persistedActivities();
        Map<String, Object> added = acts.stream()
                .filter(a -> "天坛".equals(nameOf(a))).findFirst().orElse(null);
        assertNotNull(added);
        assertEquals(2, ((Number) added.get("day")).intValue(), "未指定天时应落到最后一天");
    }

    @Test
    @DisplayName("TC-05 新增没说加什么：返回失败，不造一个空活动出来")
    void addWithoutNameFails() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd("add", null, null, null));

        assertFalse((Boolean) result.get("success"));
        assertNotNull(result.get("message"));
    }

    // ==================== retime ====================

    @Test
    @DisplayName("TC-06 调时长：目标景点时长被改成指定分钟数")
    void retimeChangesDuration() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd("retime", "故宫", null, 90));

        assertTrue((Boolean) result.get("success"), "调时长应成功: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        Map<String, Object> target = acts.stream()
                .filter(a -> "故宫".equals(nameOf(a))).findFirst().orElse(null);
        assertNotNull(target);
        assertEquals(90, ((Number) target.get("duration_min")).intValue());
    }

    @Test
    @DisplayName("TC-07 调时长但没给具体时长：拒绝瞎猜，返回失败并请用户说清楚")
    void retimeWithoutDurationIsRejected() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd("retime", "故宫", null, null));

        assertFalse((Boolean) result.get("success"),
                "「太赶了」这种没给时长的说法不该被翻译成某个魔法比例");
        assertTrue(String.valueOf(result.get("message")).contains("时长"),
                "应提示用户给出具体时长；实际 " + result.get("message"));
    }

    // ==================== 边界 ====================

    @Test
    @DisplayName("TC-08 未知动作：拒绝落地，不产生新版本")
    void unknownActionIsRejected() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd("nuke", "故宫", null, null));

        assertFalse((Boolean) result.get("success"));
        assertTrue(String.valueOf(result.get("message")).contains("不支持"));
    }

    @Test
    @DisplayName("TC-09 空指令：返回失败而不是 NPE")
    void nullCommandFails() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1", null);

        assertFalse((Boolean) result.get("success"));
        assertNotNull(result.get("message"));
    }

    @Test
    @DisplayName("TC-10 删除后必须重建 routes：段数与端点要跟着新活动列表走")
    void removeRebuildsRoutes() {
        service.applyEditIntent("t1", "u1", cmd("remove", "恭王府", null, null));

        ArgumentCaptor<TripVersion> captor = ArgumentCaptor.forClass(TripVersion.class);
        verify(versionRepository).insert(captor.capture());
        TripVersion saved = captor.getValue();

        // 只断言"routes 不是空串"是不够的：`[]` 也非空，
        // 于是「压根没重建 routes」这种退化会全绿 —— 这条用例会退化成空测。
        // 必须断言段数与端点真的对应删完之后的活动列表。
        List<Map<String, Object>> acts = jsonUtils.fromJson(saved.getActivities(), List.class);
        List<Map<String, Object>> routes = jsonUtils.fromJson(saved.getRoutes(), List.class);
        assertNotNull(routes, "新版本必须带 routes");
        assertEquals(acts.size() - 1, routes.size(),
                "routes 段数应等于活动数-1；实际活动 " + namesOf(acts) + "，routes=" + routes);
        assertEquals(1, routes.size(), "删掉一个后剩 2 个活动 → 应 1 段路程；实际 " + routes.size());
        assertEquals("故宫", String.valueOf(routes.get(0).get("from")),
                "routes 的端点应来自删除后的活动列表");
    }

    // ==================== 工具 ====================

    private static ItineraryEditCommand cmd(String action, String target, String newName, Integer duration) {
        ItineraryEditCommand c = new ItineraryEditCommand();
        c.setAction(action);
        c.setTargetName(target);
        c.setNewName(newName);
        c.setDurationMin(duration);
        return c;
    }

    /** 拿到真正被 insert 的新版本里的活动列表 */
    private List<Map<String, Object>> persistedActivities() {
        ArgumentCaptor<TripVersion> captor = ArgumentCaptor.forClass(TripVersion.class);
        verify(versionRepository).insert(captor.capture());
        String json = captor.getValue().getActivities();
        assertNotNull(json, "新版本没有活动 JSON");
        List<Map<String, Object>> acts = jsonUtils.fromJson(json, List.class);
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

    // ---- 夹具：一个「北京三日游」两天、三个景点的版本 ----

    private Trip fixtureTrip() {
        Trip trip = new Trip();
        trip.setId("t1");
        trip.setUserId("u1");
        trip.setRawInput("北京三日游，想看历史文化");
        trip.setCurrentVersionId("v1");
        return trip;
    }

    private TripVersion fixtureVersion() {
        List<Map<String, Object>> acts = new ArrayList<>();
        acts.add(act("故宫", 1, 240, "09:00", "13:00"));
        acts.add(act("恭王府", 2, 90, "09:00", "10:30"));
        acts.add(act("颐和园", 2, 180, "11:00", "14:00"));
        TripVersion v = new TripVersion();
        v.setId("v1");
        v.setTripId("t1");
        v.setVersionNum(1);
        v.setActivities(JsonUtilsHolder.toJson(acts));
        v.setRoutes("[]");
        v.setStatus("completed");
        return v;
    }

    private static Map<String, Object> act(String name, int day, int duration, String start, String end) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("id", "act-" + name);
        a.put("seq", day * 10);
        a.put("poi_name", name);
        a.put("activity_type", "visit");
        a.put("duration_min", duration);
        a.put("day", day);
        a.put("scheduled_start", start);
        a.put("scheduled_end", end);
        a.put("status", "scheduled");
        return a;
    }

    /** 夹具里的活动要能被 service 读回，序列化必须与生产同一套 ObjectMapper */
    private static final class JsonUtilsHolder {
        static String toJson(Object o) {
            ObjectMapper mapper = new ObjectMapper()
                    .registerModule(new JavaTimeModule())
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
            try {
                return mapper.writeValueAsString(o);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
