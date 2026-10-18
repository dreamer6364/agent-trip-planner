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
 * 「太赶了 → 算负荷 → 给可执行建议」守卫（v1.43.0 功能 2B）。
 *
 * <h3>这组用例在守什么</h3>
 * <ol>
 *   <li>诊断<b>不改行程</b>：用户还没挑建议，一行都不能写进新版本</li>
 *   <li>建议<b>可执行</b>：每条建议拿起来当改稿指令就能落地（删得掉、缩得动）</li>
 *   <li>选天口径确定：用户说了听用户的；没说就挑最满的那天，且如实告知</li>
 *   <li>安排合理时<b>不劝删</b>：没抱怨满就不要主动让人家删景点</li>
 * </ol>
 * 断言全部指向新版本里的活动与返回给用户的结果，不指向私有方法。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DayLoadDiagnosisTest {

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
        // 每次落地都会把 currentVersionId 改写成新 id，所以对任意 id 都返回一份新 fixture
        when(versionRepository.findById(anyString())).thenAnswer(inv -> fixtureVersion());
    }

    @Test
    @DisplayName("TC-01 「太赶了」：算最满那天，不改行程，给可执行建议")
    void diagnosePicksMostLoadedDayWithoutWriting() {
        ItineraryEditCommand cmd = cmd("diagnose", null, null, null);

        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd);

        assertEquals(true, result.get("diagnosed"), "要标记这是诊断轮: " + result);
        assertFalse((Boolean) result.get("success"), "诊断不能算改动行程: " + result);
        assertEquals(2, ((Number) result.get("day")).intValue(),
                "没说哪天时应挑最满的第 2 天: " + result);
        assertEquals("overload", result.get("level"));
        verify(versionRepository, never()).insert(any(TripVersion.class));

        List<?> suggestions = (List<?>) result.get("suggestions");
        assertEquals(3, suggestions.size(), "超载日应给删+缩+再删: " + suggestions);
        assertTrue(String.valueOf(result.get("message")).contains("点下面一条建议"),
                "要告诉用户下一步怎么点: " + result.get("message"));
        assertTrue(String.valueOf(result.get("message")).contains("你没说哪天"),
                "自动选天要如实告知: " + result.get("message"));
    }

    @Test
    @DisplayName("TC-02 说了第几天就诊断那天（哪怕是轻量的那天，只给结论不劝删）")
    void diagnoseHonorsUserPickedDay() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd("diagnose", null, null, 1));

        assertEquals(1, ((Number) result.get("day")).intValue());
        assertEquals("ok", result.get("level"), "第 1 天只占四成多，应判 ok: " + result);
        List<?> suggestions = (List<?>) result.get("suggestions");
        assertTrue(suggestions.isEmpty(), "安排合理时不该劝删: " + suggestions);
        assertTrue(String.valueOf(result.get("message")).contains("还有余量"),
                "结论要说明还有余量: " + result.get("message"));
        assertFalse(String.valueOf(result.get("message")).contains("你没说哪天"),
                "用户说了哪天就不该再提示自动选天");
        verify(versionRepository, never()).insert(any(TripVersion.class));
    }

    @Test
    @DisplayName("TC-03 说了时段只算那段的账：全天超载，下午单独看只是偏满")
    void diagnoseFiltersByTimeOfDay() {
        ItineraryEditCommand cmd = cmd("diagnose", null, null, 2);
        cmd.setTimeOfDay("afternoon");

        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd);

        // 下午两段合计 300+300 游览 + 30 路上 = 630，占 88% → busy（全天是 overload）
        assertEquals("busy", result.get("level"), "时段过滤后应只算下午的账: " + result);
        List<?> suggestions = (List<?>) result.get("suggestions");
        assertEquals(1, suggestions.size(),
                "下午只有两项：不给删建议，只该给缩时长一条（全天会给三条）: " + suggestions);
        assertTrue(String.valueOf(result.get("message")).contains("只算下午这一段的账"),
                "要说明只算了下下午: " + result.get("message"));
    }

    @Test
    @DisplayName("TC-04 诊断建议可执行：删建议落地后景点真的没了")
    void removeSuggestionLands() {
        Map<String, Object> diagnosis = service.applyEditIntent("t1", "u1", cmd("diagnose", null, null, null));
        Map<String, Object> first = ((List<Map<String, Object>>) diagnosis.get("suggestions")).get(0);

        assertEquals("remove", first.get("action"));
        assertEquals("恭王府", first.get("targetName"), "最短的可删项是恭王府(60 分钟): " + first);

        // 把建议原样当成改稿指令执行
        ItineraryEditCommand cmd = cmd("remove", String.valueOf(first.get("targetName")), null, null);
        cmd.setDay(((Number) diagnosis.get("day")).intValue());
        Map<String, Object> applied = service.applyEditIntent("t1", "u1", cmd);

        assertTrue((Boolean) applied.get("success"), "删除建议应能落地: " + applied);
        List<Map<String, Object>> acts = persistedActivities();
        assertTrue(acts.stream().noneMatch(a -> "恭王府".equals(nameOf(a))),
                "恭王府应已被删掉；实际 " + namesOf(acts));
    }

    @Test
    @DisplayName("TC-05 缩时长建议可执行：目标景点时长被改成建议值")
    void retimeSuggestionLands() {
        Map<String, Object> diagnosis = service.applyEditIntent("t1", "u1", cmd("diagnose", null, null, null));
        Map<String, Object> shrink = ((List<Map<String, Object>>) diagnosis.get("suggestions")).stream()
                .filter(s -> "retime".equals(s.get("action"))).findFirst().orElseThrow();

        assertEquals("圆明园", shrink.get("targetName"), "最长项是圆明园(300 分钟，并列取先): " + shrink);
        assertEquals(150, ((Number) shrink.get("durationMin")).intValue(), "300 应缩到 150");

        ItineraryEditCommand cmd = cmd("retime", String.valueOf(shrink.get("targetName")), null, null);
        cmd.setDurationMin(((Number) shrink.get("durationMin")).intValue());
        cmd.setDay(((Number) diagnosis.get("day")).intValue());
        Map<String, Object> applied = service.applyEditIntent("t1", "u1", cmd);

        assertTrue((Boolean) applied.get("success"), "缩时长建议应能落地: " + applied);
        Map<String, Object> target = persistedActivities().stream()
                .filter(a -> "圆明园".equals(nameOf(a))).findFirst().orElseThrow();
        assertEquals(150, ((Number) target.get("duration_min")).intValue());
    }

    @Test
    @DisplayName("TC-06 诊断那一天没有活动：明确失败，不抛异常")
    void diagnoseEmptyDayFails() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd("diagnose", null, null, 9));

        assertFalse((Boolean) result.get("success"));
        assertTrue(String.valueOf(result.get("message")).contains("还没有安排"),
                "要告诉用户那天没有安排: " + result.get("message"));
        verify(versionRepository, never()).insert(any(TripVersion.class));
    }

    @Test
    @DisplayName("TC-07 诊断不写新版本：整轮只读不写")
    void diagnoseNeverCommits() {
        service.applyEditIntent("t1", "u1", cmd("diagnose", null, null, null));
        service.applyEditIntent("t1", "u1", cmd("diagnose", null, null, 1));
        service.applyEditIntent("t1", "u1", cmd("diagnose", null, null, 9));

        verify(versionRepository, never()).insert(any(TripVersion.class));
        verify(tripRepository, never()).updateById(any(Trip.class));
    }

    @Test
    @DisplayName("TC-08 点名说了景点就诊断它所在那天（v1.45.0：「故宫太赶了」≠ 最满那天）")
    void diagnoseHonorsNamedTarget() {
        // fixture 里最满的是第 2 天，而故宫在第 1 天 ——
        // 实现若只认"挑最满"，这条会红
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd("diagnose", "故宫", null, null));

        assertEquals(1, ((Number) result.get("day")).intValue(),
                "点名故宫就该看第 1 天: " + result);
        assertTrue(String.valueOf(result.get("message")).contains("故宫"),
                "要说明看的是哪个景点所在的那天: " + result.get("message"));
        assertFalse(String.valueOf(result.get("message")).contains("你没说哪天"),
                "用户点名了就不该再说「你没说哪天」: " + result.get("message"));
        verify(versionRepository, never()).insert(any(TripVersion.class));
    }

    @Test
    @DisplayName("TC-09 点名的景点行程里没有：如实说，再退回落最满那天")
    void diagnoseFallsBackWhenTargetMissing() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd("diagnose", "环球影城", null, null));

        assertEquals(2, ((Number) result.get("day")).intValue(),
                "找不到就退回最满的第 2 天: " + result);
        assertTrue(String.valueOf(result.get("message")).contains("环球影城"),
                "要点名说「行程里没有它」，别假装在看最满那天: " + result.get("message"));
    }

    @Test
    @DisplayName("TC-10 又说了第几天又点名了景点：听第几天的，但不能说景点不存在")
    void diagnoseHonorsDayWhenTargetAlsoNamed() {
        // E2E 抓到的缺陷：day 已给时早先的写法压根不去按名字找，
        // 于是「第二天灵隐寺太赶了」会回「行程里没有「灵隐寺」」—— 明明排着
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd("diagnose", "故宫", null, 2));

        assertEquals(2, ((Number) result.get("day")).intValue(), "用户说了第 2 天就该看第 2 天: " + result);
        assertFalse(String.valueOf(result.get("message")).contains("行程里没有"),
                "景点排在第 1 天但确实存在，不能报「行程里没有」: " + result.get("message"));
    }

    // ------------------------------------------------------------------ fixture

    private static ItineraryEditCommand cmd(String action, String target, String newName, Integer day) {
        ItineraryEditCommand c = new ItineraryEditCommand();
        c.setAction(action);
        c.setTargetName(target);
        c.setNewName(newName);
        c.setDay(day);
        return c;
    }

    private Trip fixtureTrip() {
        Trip t = new Trip();
        t.setId("t1");
        t.setUserId("u1");
        t.setCurrentVersionId("v1");
        t.setRawInput("北京三天");
        return t;
    }

    private TripVersion fixtureVersion() {
        TripVersion v = new TripVersion();
        v.setId("v1");
        v.setTripId("t1");
        v.setVersionNum(1);
        List<Map<String, Object>> acts = new ArrayList<>();
        // 第 1 天：270 游览 + 60 路上 = 330，占比 46% → ok
        acts.add(act("故宫", 120, "09:00", "11:00", 30, 1));
        acts.add(act("北海公园", 90, "11:30", "13:00", 30, 1));
        acts.add(act("景山公园", 60, "13:30", "14:30", null, 1));
        // 第 2 天：900 游览 + 90 路上 = 990，占比 138% → overload
        acts.add(act("颐和园", 240, "08:00", "12:00", 30, 2));
        acts.add(act("圆明园", 300, "12:00", "17:00", 30, 2));
        acts.add(act("天坛", 300, "17:30", "22:30", 30, 2));
        acts.add(act("恭王府", 60, "23:00", "00:00", null, 2));
        v.setActivities(jsonUtils.toJson(acts));
        v.setRoutes("[]");
        return v;
    }

    private static Map<String, Object> act(String name, int durationMin, String start, String end,
                                           Integer travelMin, int day) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("poi_name", name);
        a.put("duration_min", durationMin);
        a.put("scheduled_start", start);
        a.put("scheduled_end", end);
        if (travelMin != null) {
            a.put("travel_duration_min", travelMin);
        }
        a.put("day", day);
        return a;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> persistedActivities() {
        ArgumentCaptor<TripVersion> captor = ArgumentCaptor.forClass(TripVersion.class);
        verify(versionRepository).insert(captor.capture());
        return jsonUtils.fromJson(captor.getValue().getActivities(), List.class);
    }

    private static String nameOf(Map<String, Object> a) {
        Object n = a.get("poi_name");
        return n == null ? String.valueOf(a.get("name")) : String.valueOf(n);
    }

    private static String namesOf(List<Map<String, Object>> acts) {
        return acts.stream().map(DayLoadDiagnosisTest::nameOf).toList().toString();
    }
}
