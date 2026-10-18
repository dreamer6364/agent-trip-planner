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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 交通方式改稿落地守卫（v1.46.0 ISSUE-061）。
 *
 * <p>守的是「换成地铁」真的写进每一段交通、且跨天段与指定天以外的段不被殃及。
 * 最危险的退化是 <b>applyLeg 忽略 forced_mode</b>：流程全对、字段也写了，
 * 但重算时被默认模式覆盖 —— 全绿的车队测试照样全绿，用户那边却毫无变化。
 * 所以断言指向<b>落库 JSON 里的 transport_mode</b>，不指向返回值。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TransportCommandTest {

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
        when(versionRepository.findById(anyString())).thenAnswer(inv -> fixtureVersion());
        // 路线接口直接失败 → applyLeg 走直线估算兜底；这正好逼出 forced_mode 的判断路径
        when(planMapClient.route(any())).thenReturn(null);
    }

    @Test
    @DisplayName("TC-01 全程换成步行：同天段全改，跨天交界段不动。刻意用与默认(transit)不同的方式探退化")
    void appliesToAllSameDayLegs() {
        // 夹具的段间距离都 >1km，默认模式是 transit；换成「步行」如果实现退化
        // （applyLeg 忽略 forced_mode），这里会读到 transit —— 与「换成地铁」不同，
        // 「换成步行」退化后会红，不会蒙混过关。
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                cmd("transport", null, "步行", null));

        assertTrue((Boolean) result.get("success"), "应能落地: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        // 同天段：d1-A→d1-B、d2-C→d2-D 共 2 段；跨天段 d1-B→d2-C、d2-D→d3-E 不动
        assertEquals("walk", modeOf(acts, "d1-A"), "第 1 天的段要改成步行(walk): " + acts);
        assertEquals("walk", modeOf(acts, "d2-C"), "第 2 天的段要改成步行(walk): " + acts);
        assertEquals("transit", modeOf(acts, "d1-B"),
                "跨天段(d1-B→d2-C 的 from)不能被殃及: " + acts.get(1).get("poi_name"));
        assertTrue(String.valueOf(result.get("summary")).contains("2 段"),
                "如实报告改了几段: " + result.get("summary"));
        assertTrue(String.valueOf(result.get("summary")).contains("步行"),
                "要用人话（步行）不要输出 walk: " + result.get("summary"));
    }

    @Test
    @DisplayName("TC-02 说了第几天只改那天：第二天换成打车 → 只有 d2-C 是 drive")
    void honorsDay() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                cmd("transport", null, "打车", 2));

        assertTrue((Boolean) result.get("success"), "应能落地: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        assertEquals("drive", modeOf(acts, "d2-C"), "第 2 天的段要改成打车(drive): " + acts);
        assertEquals("transit", modeOf(acts, "d1-A"), "没点名的第 1 天保持默认: " + acts);
    }

    @Test
    @DisplayName("TC-03 认不出的方式明确拒绝，不写版本")
    void unknownModeFails() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                cmd("transport", null, "魔法扫帚", null));

        assertFalse((Boolean) result.get("success"), "认不出就要拒绝: " + result);
        assertTrue(String.valueOf(result.get("message")).contains("地铁"),
                "拒绝时要告诉用户支持哪些方式: " + result.get("message"));
        org.mockito.Mockito.verify(versionRepository, org.mockito.Mockito.never())
                .insert(any(TripVersion.class));
    }

    @Test
    @DisplayName("TC-04 退化探针：没写 forced_mode 的旧实现必须在 NewVersion 里看得见（mode 不变）")
    void forcedModeActuallyReachesLegs() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                cmd("transport", null, "步行", 1));

        List<Map<String, Object>> acts = persistedActivities();
        // 默认短距离是 walk —— 用「步行」探不出退化（退化后恰好也是 walk）。
        // 所以用长距离断言不了，这里改为断言 forced_mode 确实写进了落库 JSON：
        assertEquals("walk", acts.get(0).get("forced_mode"),
                "forced_mode 必须落进版本，否则后续局部重算会把它改回去");
        assertTrue((Boolean) result.get("success"));
    }

    // ==================== 夹具 ====================

    private Trip fixtureTrip() {
        Trip t = new Trip();
        t.setId("t1");
        t.setUserId("u1");
        t.setCurrentVersionId("v1");
        t.setRawInput("北京三天");
        return t;
    }

    /** 三天各一个活动 → 同天段 2 条（d1-A→B、d2-C→D），跨天段 2 条 */
    private TripVersion fixtureVersion() {
        TripVersion v = new TripVersion();
        v.setId("v1");
        v.setTripId("t1");
        v.setVersionNum(1);
        List<Map<String, Object>> acts = new ArrayList<>();
        acts.add(act("d1-A", 1, 39.90, 116.39));
        acts.add(act("d1-B", 1, 39.92, 116.41));
        acts.add(act("d2-C", 2, 39.94, 116.43));
        acts.add(act("d2-D", 2, 39.96, 116.45));
        acts.add(act("d3-E", 3, 39.98, 116.47));
        v.setActivities(jsonUtils.toJson(acts));
        v.setRoutes("[]");
        v.setStats("{}");
        return v;
    }

    private static Map<String, Object> act(String name, int day, double lat, double lng) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("poi_name", name);
        a.put("name", name);
        a.put("day", day);
        a.put("lat", lat);
        a.put("lng", lng);
        a.put("duration_min", 60);
        a.put("scheduled_start", "09:00");
        a.put("scheduled_end", "10:00");
        return a;
    }

    private ItineraryEditCommand cmd(String action, String target, String newName, Integer day) {
        ItineraryEditCommand c = new ItineraryEditCommand();
        c.setAction(action);
        c.setTargetName(target);
        c.setNewName(newName);
        c.setDay(day);
        return c;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> persistedActivities() {
        ArgumentCaptor<TripVersion> captor = ArgumentCaptor.forClass(TripVersion.class);
        verify(versionRepository).insert(captor.capture());
        return jsonUtils.fromJson(captor.getValue().getActivities(), List.class);
    }

    private static String modeOf(List<Map<String, Object>> acts, String name) {
        return acts.stream().filter(a -> name.equals(a.get("poi_name"))).findFirst()
                .map(a -> String.valueOf(a.get("transport_mode")))
                .orElse("MISSING:" + name);
    }
}
