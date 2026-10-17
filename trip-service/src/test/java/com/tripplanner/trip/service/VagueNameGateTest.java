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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 泛指词硬闸门守卫（v1.42.0 功能 2A）。
 *
 * <h3>为什么这个守卫最关键</h3>
 * v1.41.x 会把「咖啡馆」「安静的地方」这种<b>需求</b>当成<b>地名</b>直接写进行程，
 * 行程里凭空多出一个没有坐标、没有营业时间的假活动，<b>而且全程不报错</b> ——
 * 用户只会觉得"这产品怎么乱七八糟的"。
 *
 * <p>闸门放在 {@link AlternativeService#applyEditIntent} 唯一入口，四类动作都过它。
 * 这组用例的职责就是：把闸门拆了，这些断言必须红。
 * 断言指向<b>新版本里的活动</b>与<b>返回给用户的成败</b>，不指向私有方法。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class VagueNameGateTest {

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
        // 每次落地都会把 trip.currentVersionId 改写成新 id，所以这里对任意 id 都返回一份新 fixture，
        // 否则同一用例里连续改第二次就查不到版本了
        when(versionRepository.findById(anyString())).thenAnswer(inv -> fixtureVersion());
    }

    @Test
    @DisplayName("TC-01 加「咖啡馆」：被拦下，不写新版本，明确告诉用户要先挑")
    void addVagueNameIsBlocked() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd("add", null, "咖啡馆", null));

        assertFalse((Boolean) result.get("success"), "泛指词绝不能落地: " + result);
        assertEquals(true, result.get("needChoice"), "被拦下要标记需要用户挑选: " + result);
        assertNotNull(result.get("message"), "要给用户一个可操作的提示");
        verify(versionRepository, never()).insert(any(TripVersion.class));
    }

    @Test
    @DisplayName("TC-02 把故宫换成「别的博物馆」：同样被拦下")
    void replaceWithVagueNameIsBlocked() {
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd("replace", "故宫", "别的博物馆", null));

        assertFalse((Boolean) result.get("success"), "泛指词绝不能落地: " + result);
        assertEquals(true, result.get("needChoice"), "被拦下要标记需要用户挑选: " + result);
        verify(versionRepository, never()).insert(any(TripVersion.class));
    }

    @Test
    @DisplayName("TC-03 「安静的地方」这类纯需求描述也被拦下")
    void addDescriptivePhraseIsBlocked() {
        for (String phrase : new String[]{"安静的地方", "附近好玩的地方", "有特色的"}) {
            Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd("add", null, phrase, null));
            assertFalse((Boolean) result.get("success"), "「" + phrase + "」是需求不是地名，应被拦下: " + result);
            assertEquals(true, result.get("needChoice"), "「" + phrase + "」应标记 needChoice");
        }
        verify(versionRepository, never()).insert(any(TripVersion.class));
    }

    @Test
    @DisplayName("TC-04 真地名照常落地：硬闸门不能误伤（故宫/中山公园/颐和园）")
    void realPlaceNamesStillLand() {
        for (String name : new String[]{"颐和园", "中山公园", "798艺术区"}) {
            // 每轮重新数 insert 次数，否则 verify 会把前几轮的调用也算进来
            org.mockito.Mockito.clearInvocations(versionRepository);
            Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd("add", null, name, null));
            assertTrue((Boolean) result.get("success"), "真地名「" + name + "」应能落地: " + result);
            List<Map<String, Object>> acts = persistedActivities();
            assertTrue(acts.stream().anyMatch(a -> name.equals(nameOf(a))),
                    "「" + name + "」应出现在新版本里；实际 " + namesOf(acts));
        }
    }

    @Test
    @DisplayName("TC-05 remove/retime 不写新地名，不受闸门影响")
    void removeAndRetimeUnaffected() {
        Map<String, Object> removed = service.applyEditIntent("t1", "u1", cmd("remove", "恭王府", null, null));
        assertTrue((Boolean) removed.get("success"), "删除不该被闸门挡住: " + removed);

        Map<String, Object> retimed = service.applyEditIntent("t1", "u1", cmd("retime", "故宫", null, 45));
        assertTrue((Boolean) retimed.get("success"), "调时长不该被闸门挡住: " + retimed);
    }

    @Test
    @DisplayName("TC-06 用户挑完真实地名再来：放行并写进新版本")
    void chosenRealNameLands() {
        // 模拟"用户从候选卡片点了颐和园"：同名但这次是真地名，必须放行
        Map<String, Object> result = service.applyEditIntent("t1", "u1", cmd("add", null, "颐和园", 60));

        assertTrue((Boolean) result.get("success"), "用户挑的真实地名应能落地: " + result);
        List<Map<String, Object>> acts = persistedActivities();
        assertTrue(acts.stream().anyMatch(a -> "颐和园".equals(nameOf(a))),
                "颐和园 应出现在新版本；实际 " + namesOf(acts));
    }

    // ------------------------------------------------------------------ fixture

    private static ItineraryEditCommand cmd(String action, String target, String newName, Integer duration) {
        ItineraryEditCommand c = new ItineraryEditCommand();
        c.setAction(action);
        c.setTargetName(target);
        c.setNewName(newName);
        c.setDurationMin(duration);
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
        v.setActivities(jsonUtils.toJson(List.of(
                Map.of("day", 1, "poi_name", "故宫", "duration_min", 120, "start_time", "09:00", "end_time", "11:00"),
                Map.of("day", 2, "poi_name", "恭王府", "duration_min", 90, "start_time", "09:00", "end_time", "10:30")
        )));
        return v;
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
        return acts.stream().map(VagueNameGateTest::nameOf).toList().toString();
    }
}
