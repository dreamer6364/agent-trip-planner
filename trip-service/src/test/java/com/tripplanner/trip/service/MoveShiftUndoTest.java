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
 * move / shift / undo 落地（v1.51.0）。
 *
 * <p>断言指向存进新版本的活动本身：move 换的是所在天与日期，
 * shift 改的是开始时刻而不是游览时长，undo 恢复的是历史版本的活动快照。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MoveShiftUndoTest {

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
        when(tripRepository.selectById("t1")).thenReturn(trip("v1"));
        when(versionRepository.findById("v1")).thenReturn(version("v1", 1, currentActs()));
        when(versionRepository.findLatestByTripId("t1")).thenReturn(version("v1", 1, currentActs()));
    }

    @Test
    @DisplayName("TC-01 move 跨天：换到第 2 天下午，日期跟着天走，原天只剩两项")
    void moveToAnotherDayAfternoon() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                move("颐和园", 2, "afternoon", null));

        assertTrue((Boolean) result.get("success"), "跨天移动应落地: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        assertEquals(4, acts.size(), "移动不能增减景点");
        assertEquals(2, dayOf(acts, "颐和园"), "颐和园应换到第 2 天");
        String start = String.valueOf(startOf(acts, "颐和园"));
        assertTrue(start.startsWith("2026-11-02T"), "ISO 日期要跟着天走: " + start);
        assertTrue(start.compareTo("2026-11-02T12:00:00") >= 0,
                "下午时段不能早于 12:00: " + start);
        assertEquals(2, countDay(acts, 1), "第 1 天应只剩午餐和国博");
        assertEquals(List.of(1, 2, 3, 4), seqsOf(acts), "seq 要全局重排");
    }

    @Test
    @DisplayName("TC-02 move 到全新一天：允许最后一天 +1，并按相邻天推算日期")
    void moveToNewDayUsesDerivedDate() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                move("故宫", 3, null, null));

        assertTrue((Boolean) result.get("success"), "移到最后一天之后应允许: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        assertEquals(3, dayOf(acts, "故宫"), "故宫应换到第 3 天");
        String start = String.valueOf(startOf(acts, "故宫"));
        assertTrue(start.startsWith("2026-11-03T"),
                "新一天没有原始日期，要按第 2 天 +1 推算: " + start);
    }

    @Test
    @DisplayName("TC-02b move 到全新一天并指定下午：按下午起点 13:00 落地")
    void moveToNewDayAfternoonStartsAt13() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                move("颐和园", 3, "afternoon", null));

        assertTrue((Boolean) result.get("success"), "应落地: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        assertEquals(3, dayOf(acts, "颐和园"));
        assertEquals("2026-11-03T13:00:00", startOf(acts, "颐和园"),
                "目的地当天没有活动时，下午应该从 13:00 开始而不是 09:00");
    }

    @Test
    @DisplayName("TC-02c move 不只看已排活动：行程 5 天时允许挪到第 4 天")
    void moveUsesTripDayCount() {
        Trip fiveDays = trip("v1");
        fiveDays.setTimeStart(java.time.LocalDateTime.of(2026, 11, 1, 0, 0));
        fiveDays.setTimeEnd(java.time.LocalDateTime.of(2026, 11, 5, 0, 0));
        when(tripRepository.selectById("t1")).thenReturn(fiveDays);

        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                move("故宫", 4, null, null));

        assertTrue((Boolean) result.get("success"), "行程 5 天，第 4 天是合法目的地: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        assertEquals(4, dayOf(acts, "故宫"));
        assertEquals("2026-11-04T09:00:00", startOf(acts, "故宫"));
    }

    @Test
    @DisplayName("TC-03 move 到不存在的更远天：拒绝并说明目前只有几天")
    void moveBeyondNextDayRejected() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                move("故宫", 5, null, null));

        assertFalse((Boolean) result.get("success"));
        assertTrue(String.valueOf(result.get("message")).contains("只有 2 天"),
                "要告诉用户行程实际有几天: " + result);
        verify(versionRepository, never()).insert(any(TripVersion.class));
    }

    @Test
    @DisplayName("TC-04 move 同一天又没说时段：拒绝，不产生空改稿")
    void moveSameDayWithoutSlotRejected() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                move("颐和园", 1, null, null));

        assertFalse((Boolean) result.get("success"));
        assertTrue(String.valueOf(result.get("message")).contains("已经在第 1 天"),
                "要说清为什么不改: " + result);
        verify(versionRepository, never()).insert(any(TripVersion.class));
    }

    @Test
    @DisplayName("TC-05 shift 单点提前：只改开始时刻，durationMin 保持 180 分钟")
    void shiftSingleEarlierKeepsDuration() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                shift("故宫", null, -60));

        assertTrue((Boolean) result.get("success"), "单点提前应落地: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        Map<String, Object> gugong = find(acts, "故宫");
        assertEquals("2026-11-02T08:00:00", gugong.get("scheduledStart"));
        assertEquals("2026-11-02T11:00:00", gugong.get("scheduledEnd"),
                "结束时间随开始时间平移");
        assertEquals(180, ((Number) gugong.get("durationMin")).intValue(),
                "提前不是缩短，游览时长必须保持");
    }

    @Test
    @DisplayName("TC-06 shift 整天推迟：当天所有活动一起后移，顺序不变")
    void shiftWholeDayLater() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                shift(null, 1, 60));

        assertTrue((Boolean) result.get("success"), "整天平移应落地: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        assertEquals("2026-11-01T09:00:00", startOf(acts, "颐和园"));
        assertEquals("2026-11-01T12:30:00", startOf(acts, "午餐·护国寺小吃"));
        assertEquals("2026-11-01T14:20:00", startOf(acts, "国家博物馆"));
        assertEquals("2026-11-02T09:00:00", startOf(acts, "故宫"), "另一天不受影响");
    }

    @Test
    @DisplayName("TC-07 shift 提前撞上前一项：压到「前项结束 + 路程」，避免时间重叠")
    void shiftEarlierClampedByPreviousEnd() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                shift("午餐·护国寺小吃", null, -120));

        assertTrue((Boolean) result.get("success"), "提前撞车应被兜底而不是失败: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        assertEquals("2026-11-01T11:20:00", startOf(acts, "午餐·护国寺小吃"),
                "颐和园 11:00 结束 + 20 分钟路程 = 11:20");
    }

    @Test
    @DisplayName("TC-08 shift 推迟会顺延后续活动，不出现重叠")
    void shiftLaterPushesFollowers() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1",
                shift("午餐·护国寺小吃", null, 60));

        assertTrue((Boolean) result.get("success"), "推迟应落地: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        assertEquals("2026-11-01T12:30:00", startOf(acts, "午餐·护国寺小吃"));
        assertEquals("2026-11-01T14:20:00", startOf(acts, "国家博物馆"),
                "国博原 13:20 撞上午餐 14:00 结束 + 20 分钟路程，应顺延到 14:20");
    }

    @Test
    @DisplayName("TC-09 undo 指定版本：恢复目标版本活动，并作为新版本继续增长")
    void undoToExplicitVersion() {
        List<Map<String, Object>> oldActs = new ArrayList<>();
        oldActs.add(act("天坛", 1, 120, "2026-11-01T09:00:00", "2026-11-01T11:00:00"));
        TripVersion v1 = version("v1", 1, oldActs);
        TripVersion v2 = version("v2", 2, currentActs());
        when(tripRepository.selectById("t1")).thenReturn(trip("v2"));
        when(versionRepository.findById("v2")).thenReturn(v2);
        when(versionRepository.findByTripId("t1", 0, 100)).thenReturn(List.of(v2, v1));
        when(versionRepository.findLatestByTripId("t1")).thenReturn(v2);

        ItineraryEditCommand cmd = new ItineraryEditCommand();
        cmd.setAction("undo");
        cmd.setVersionNum(1);
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd);

        assertTrue((Boolean) result.get("success"), "撤销应落地: " + result);
        TripVersion saved = savedVersion();
        assertEquals(3, saved.getVersionNum(), "撤销也生成新版本，不覆盖历史");
        assertEquals("v2", saved.getParentVersionId(), "父版本应是当前版本");
        List<Map<String, Object>> acts = jsonUtils.fromJson(saved.getActivities(), List.class);
        assertEquals(List.of("天坛"), namesOf(acts), "活动快照应回到 v1");
        assertTrue(String.valueOf(result.get("summary")).contains("已撤销上一步"),
                "摘要要说明撤销结果: " + result.get("summary"));
    }

    @Test
    @DisplayName("TC-10 undo 不带版本号：回到当前版本之前最近的一版")
    void undoWithoutVersionGoesToPrevious() {
        TripVersion v1 = version("v1", 1, currentActs());
        TripVersion v2 = version("v2", 2, List.of(act("天坛", 1, 120,
                "2026-11-01T09:00:00", "2026-11-01T11:00:00")));
        when(tripRepository.selectById("t1")).thenReturn(trip("v2"));
        when(versionRepository.findById("v2")).thenReturn(v2);
        when(versionRepository.findByTripId("t1", 0, 100)).thenReturn(List.of(v2, v1));
        when(versionRepository.findLatestByTripId("t1")).thenReturn(v2);

        ItineraryEditCommand cmd = new ItineraryEditCommand();
        cmd.setAction("undo");
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd);

        assertTrue((Boolean) result.get("success"), "撤销应落地: " + result);
        assertEquals("撤销到 v1", savedVersion().getFeedback());
        assertTrue(String.valueOf(result.get("summary")).contains("v1"));
    }

    @Test
    @DisplayName("TC-11 undo 已经是最早版本：明确拒绝，不落版本")
    void undoAtEarliestVersionRejected() {
        when(versionRepository.findByTripId("t1", 0, 100))
                .thenReturn(List.of(version("v1", 1, currentActs())));

        ItineraryEditCommand cmd = new ItineraryEditCommand();
        cmd.setAction("undo");
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd);

        assertFalse((Boolean) result.get("success"));
        assertTrue(String.valueOf(result.get("message")).contains("最早的版本"),
                "要说清为什么撤不了: " + result);
        verify(versionRepository, never()).insert(any(TripVersion.class));
    }

    @Test
    @DisplayName("TC-12 undo 指定不存在的版本：拒绝并回显版本号")
    void undoMissingVersionRejected() {
        when(versionRepository.findByTripId("t1", 0, 100))
                .thenReturn(List.of(version("v1", 1, currentActs())));

        ItineraryEditCommand cmd = new ItineraryEditCommand();
        cmd.setAction("undo");
        cmd.setVersionNum(9);
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd);

        assertFalse((Boolean) result.get("success"));
        assertTrue(String.valueOf(result.get("message")).contains("v9"), ": " + result);
        verify(versionRepository, never()).insert(any(TripVersion.class));
    }

    // ------------------------------------------------------------------ fixture

    private static ItineraryEditCommand move(String target, Integer day, String timeOfDay,
                                             Integer sourceDay) {
        ItineraryEditCommand c = new ItineraryEditCommand();
        c.setAction("move");
        c.setTargetName(target);
        c.setDay(day);
        c.setTimeOfDay(timeOfDay);
        c.setSourceDay(sourceDay);
        return c;
    }

    private static ItineraryEditCommand shift(String target, Integer day, int shiftMin) {
        ItineraryEditCommand c = new ItineraryEditCommand();
        c.setAction("shift");
        c.setTargetName(target);
        c.setDay(day);
        c.setShiftMin(shiftMin);
        return c;
    }

    private Trip trip(String currentVersionId) {
        Trip trip = new Trip();
        trip.setId("t1");
        trip.setUserId("u1");
        trip.setRawInput("北京三日游");
        trip.setCurrentVersionId(currentVersionId);
        return trip;
    }

    /** 第 1 天：颐和园(08:00-11:00) → 午餐(11:30-13:00) → 国博(13:20-17:20)；第 2 天：故宫。 */
    private List<Map<String, Object>> currentActs() {
        List<Map<String, Object>> acts = new ArrayList<>();
        acts.add(act("颐和园", 1, 180, "2026-11-01T08:00:00", "2026-11-01T11:00:00"));
        acts.add(act("午餐·护国寺小吃", 1, 90, "2026-11-01T11:30:00", "2026-11-01T13:00:00"));
        acts.add(act("国家博物馆", 1, 240, "2026-11-01T13:20:00", "2026-11-01T17:20:00"));
        acts.add(act("故宫", 2, 180, "2026-11-02T09:00:00", "2026-11-02T12:00:00"));
        return acts;
    }

    private TripVersion version(String id, int num, List<Map<String, Object>> acts) {
        List<Map<String, Object>> copy = new ArrayList<>(acts);
        for (int i = 0; i < copy.size(); i++) {
            copy.get(i).put("seq", i + 1);
        }
        TripVersion v = new TripVersion();
        v.setId(id);
        v.setTripId("t1");
        v.setVersionNum(num);
        v.setActivities(jsonUtils.toJson(copy));
        v.setRoutes("[]");
        v.setStatus("completed");
        v.setFeedback("v" + num);
        return v;
    }

    private static Map<String, Object> act(String name, int day, int duration,
                                           String start, String end) {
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
        a.put("lat", 39.9);
        a.put("lng", 116.3);
        return a;
    }

    private List<Map<String, Object>> persistedActivities() {
        return jsonUtils.fromJson(savedVersion().getActivities(), List.class);
    }

    private TripVersion savedVersion() {
        ArgumentCaptor<TripVersion> captor = ArgumentCaptor.forClass(TripVersion.class);
        verify(versionRepository).insert(captor.capture());
        return captor.getValue();
    }

    private static Map<String, Object> find(List<Map<String, Object>> acts, String name) {
        return acts.stream()
                .filter(a -> name.equals(a.get("poiName")) || name.equals(a.get("poi_name")))
                .findFirst()
                .orElseThrow();
    }

    private static Object startOf(List<Map<String, Object>> acts, String name) {
        Map<String, Object> a = find(acts, name);
        Object v = a.get("scheduledStart");
        return v != null ? v : a.get("scheduled_start");
    }

    private static int dayOf(List<Map<String, Object>> acts, String name) {
        return ((Number) find(acts, name).get("day")).intValue();
    }

    private static int countDay(List<Map<String, Object>> acts, int day) {
        return (int) acts.stream()
                .filter(a -> ((Number) a.get("day")).intValue() == day)
                .count();
    }

    private static List<String> namesOf(List<Map<String, Object>> acts) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> a : acts) {
            Object v = a.get("poiName");
            if (v == null) {
                v = a.get("poi_name");
            }
            out.add(v == null ? "" : String.valueOf(v));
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
}
