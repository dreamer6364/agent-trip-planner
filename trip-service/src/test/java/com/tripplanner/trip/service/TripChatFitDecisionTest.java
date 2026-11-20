package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.PlanServiceClient;
import com.tripplanner.trip.dto.request.FitChoiceRequest;
import com.tripplanner.trip.dto.request.ItineraryEditCommand;
import com.tripplanner.trip.dto.request.PlaceChoiceRequest;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.entity.TripChatMessage;
import com.tripplanner.trip.entity.TripVersion;
import com.tripplanner.trip.repository.TripChatMessageRepository;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 「放不下 → 问用户：替换还是仍要放入」编排守卫（v1.48.0）。
 *
 * <h3>这条链路在解决什么</h3>
 * 加景点时当天没有空档、末尾也接不上，落地侧不会硬塞，而是返回
 * {@code needFitDecision} + 可替换候选。编排层要负责：
 * 把询问原样抛给用户 → 用户点选后回读服务端存的 {@code dayFit} → 合成指令再落地。
 *
 * <p>三条关键契约：
 * <ol>
 *   <li>询问轮<b>不落地</b>（applied=false），且文案不能被拼上"换个说法再试试？"</li>
 *   <li>替换目标<b>必须命中服务端候选</b>，客户端传瞎编的名字要拒绝</li>
 *   <li>「仍要放入」必须带 {@code force=true}，回复如实报告当天排到几点</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripChatFitDecisionTest {

    @Mock
    private TripRepository tripRepository;
    @Mock
    private TripVersionRepository versionRepository;
    @Mock
    private TripChatMessageRepository chatRepository;
    @Mock
    private PlanServiceClient planServiceClient;
    @Mock
    private AlternativeService alternativeService;
    @Mock
    private AssistantInsightService assistantInsightService;
    @Mock
    private AssistantMemoryService assistantMemoryService;

    private TripChatService service;
    private JsonUtils jsonUtils;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        jsonUtils = new JsonUtils(mapper);
        service = new TripChatService(tripRepository, versionRepository, chatRepository,
                planServiceClient, alternativeService, assistantInsightService,
                assistantMemoryService, jsonUtils);
        when(tripRepository.selectById("t1")).thenReturn(trip());
        when(versionRepository.findById("v1")).thenReturn(version());
    }

    @Test
    @DisplayName("TC-01 放不下：询问原样抛给用户，不落版本、不拼「换个说法」")
    void fitDecisionReachesUser() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("action", "add",
                        "newName", "天坛", "durationMin", 90)));
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(fitDecisionResult());

        TripChatMessage reply = service.send("t1", "u1", "加个天坛");

        assertFalse(Boolean.TRUE.equals(reply.getApplied()), "还没选怎么处理，不能算落地");
        assertTrue(reply.getResultJson().contains("needFitDecision"),
                "标记要传给前端，否则卡片渲染不出来: " + reply.getResultJson());
        assertTrue(reply.getResultJson().contains("恭王府"),
                "候选要随消息返回: " + reply.getResultJson());
        assertTrue(reply.getContent().contains("仍要放入"),
                "要把两条出路说清楚: " + reply.getContent());
        assertFalse(reply.getContent().contains("换个说法"),
                "询问本身就是可操作的下一步，不能再拼病句: " + reply.getContent());
    }

    @Test
    @DisplayName("TC-02 选替换：目标命中服务端候选，用 dayFit 里的新地名/坐标落地")
    void replaceChoiceLandsFromStoredFit() {
        when(chatRepository.selectById("m1")).thenReturn(pendingFitMessage());
        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("success", true);
        applied.put("summary", "把 恭王府 换成了 天坛");
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(applied);

        FitChoiceRequest pick = new FitChoiceRequest();
        pick.setChoice("replace");
        pick.setTargetName("恭王府");
        TripChatMessage reply = service.fitChoice("t1", "u1", "m1", pick);

        ArgumentCaptor<ItineraryEditCommand> cmdCaptor =
                ArgumentCaptor.forClass(ItineraryEditCommand.class);
        verify(alternativeService).applyEditIntent(eq("t1"), eq("u1"), cmdCaptor.capture());
        ItineraryEditCommand cmd = cmdCaptor.getValue();
        assertEquals("replace", cmd.getAction());
        assertEquals("恭王府", cmd.getTargetName(), "替换目标用服务端候选里的名字");
        assertEquals("天坛", cmd.getNewName(), "新地点名从 dayFit 回读，客户端不用传");
        assertEquals(2, cmd.getDay(), "天次沿用当时算好的那天");
        assertEquals(39.88, cmd.getLat(), "坐标要带上，省一次地理编码");
        assertEquals(116.41, cmd.getLng());
        assertTrue(Boolean.TRUE.equals(reply.getApplied()), "选完应该真的落地");
        assertEquals("把 恭王府 换成了 天坛。", reply.getContent());
    }

    @Test
    @DisplayName("TC-03 替换目标不在候选里：明确拒绝，绝不按客户端名字去改")
    void replaceRejectsUnknownTarget() {
        when(chatRepository.selectById("m1")).thenReturn(pendingFitMessage());

        FitChoiceRequest pick = new FitChoiceRequest();
        pick.setChoice("replace");
        pick.setTargetName("故宫");

        assertThrows(IllegalArgumentException.class,
                () -> service.fitChoice("t1", "u1", "m1", pick));
        verify(alternativeService, never()).applyEditIntent(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("TC-04 仍要放入：指令带 force=true，回复如实报告排到几点")
    void insertChoiceForcesAndReportsOverrun() {
        when(chatRepository.selectById("m1")).thenReturn(pendingFitMessage());
        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("success", true);
        applied.put("summary", "新增了 天坛，放在第 2 天 21:00");
        applied.put("day", 2);
        applied.put("placedStart", "21:00");
        applied.put("dayEnd", "22:00");
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(applied);

        FitChoiceRequest pick = new FitChoiceRequest();
        pick.setChoice("insert");
        TripChatMessage reply = service.fitChoice("t1", "u1", "m1", pick);

        ArgumentCaptor<ItineraryEditCommand> cmdCaptor =
                ArgumentCaptor.forClass(ItineraryEditCommand.class);
        verify(alternativeService).applyEditIntent(eq("t1"), eq("u1"), cmdCaptor.capture());
        ItineraryEditCommand cmd = cmdCaptor.getValue();
        assertEquals("add", cmd.getAction());
        assertEquals("天坛", cmd.getNewName());
        assertEquals(90, cmd.getDurationMin(), "时长用 dayFit 里存的那份");
        assertEquals(2, cmd.getDay());
        assertEquals(Boolean.TRUE, cmd.getForce(), "用户明确选了仍要放入，必须带 force");

        assertTrue(Boolean.TRUE.equals(reply.getApplied()));
        assertTrue(reply.getContent().contains("22:00"),
                "要如实告知当天排到几点: " + reply.getContent());
        assertTrue(reply.getContent().contains("舒适上限"),
                "超过 21:00 必须提醒: " + reply.getContent());
    }

    @Test
    @DisplayName("TC-05 仍要放入但没超上限：不加「超上限」提醒（不吓用户）")
    void insertWithinWindowHasNoOverrunNote() {
        when(chatRepository.selectById("m1")).thenReturn(pendingFitMessage());
        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("success", true);
        applied.put("summary", "新增了 天坛，放在第 2 天 19:30");
        applied.put("day", 2);
        applied.put("dayEnd", "20:00");
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(applied);

        FitChoiceRequest pick = new FitChoiceRequest();
        pick.setChoice("insert");
        TripChatMessage reply = service.fitChoice("t1", "u1", "m1", pick);

        assertTrue(Boolean.TRUE.equals(reply.getApplied()));
        assertFalse(reply.getContent().contains("舒适上限"),
                "20:00 还在窗口内，别吓用户: " + reply.getContent());
    }

    @Test
    @DisplayName("TC-06 点选也落两条消息：用户选了什么 + 落地结果")
    void fitChoicePersistsPickAndResult() {
        when(chatRepository.selectById("m1")).thenReturn(pendingFitMessage());
        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("success", true);
        applied.put("summary", "把 恭王府 换成了 天坛");
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(applied);

        FitChoiceRequest pick = new FitChoiceRequest();
        pick.setChoice("replace");
        pick.setTargetName("恭王府");
        service.fitChoice("t1", "u1", "m1", pick);

        ArgumentCaptor<TripChatMessage> captor = ArgumentCaptor.forClass(TripChatMessage.class);
        verify(chatRepository, times(2)).insert(captor.capture());
        List<TripChatMessage> saved = captor.getAllValues();
        assertEquals("user", saved.get(0).getRole());
        assertEquals("选：替换「恭王府」（少排 90 分钟）", saved.get(0).getContent(),
                "用户选了什么要留在记录里，翻历史时看得见");
        assertEquals("assistant", saved.get(1).getRole());
        assertTrue(Boolean.TRUE.equals(saved.get(1).getApplied()));
    }

    @Test
    @DisplayName("TC-07 在不该选择的回复上做选择：明确拒绝，不静默改行程")
    void fitChoiceOnPlainMessageFails() {
        TripChatMessage plain = new TripChatMessage();
        plain.setId("m9");
        plain.setTripId("t1");
        plain.setRole("assistant");
        plain.setContent("你好");
        plain.setResultJson(jsonUtils.toJson(Map.of("success", false)));
        when(chatRepository.selectById("m9")).thenReturn(plain);

        FitChoiceRequest pick = new FitChoiceRequest();
        pick.setChoice("insert");
        assertThrows(IllegalArgumentException.class,
                () -> service.fitChoice("t1", "u1", "m9", pick));

        verify(alternativeService, never()).applyEditIntent(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("TC-08 对话推荐点选后也会走到询问：卡片能接上，不吞掉选择")
    void chatPickCanReachFitDecision() {
        TripChatMessage pending = new TripChatMessage();
        pending.setId("m1");
        pending.setTripId("t1");
        pending.setRole("assistant");
        pending.setContent("国博值得一去，点一个我就加进行程。");
        pending.setApplied(false);
        Map<String, Object> intent = new LinkedHashMap<>();
        intent.put("action", null);
        intent.put("kind", "chat");
        pending.setIntentJson(jsonUtils.toJson(intent));
        pending.setResultJson(jsonUtils.toJson(Map.of("chat", true, "candidates", List.of())));
        when(chatRepository.selectById("m1")).thenReturn(pending);
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(fitDecisionResult());

        PlaceChoiceRequest choice = new PlaceChoiceRequest();
        choice.setName("国家博物馆");
        TripChatMessage reply = service.choose("t1", "u1", "m1", choice);

        assertFalse(Boolean.TRUE.equals(reply.getApplied()));
        assertTrue(reply.getResultJson().contains("needFitDecision"),
                "点选后放不下，询问标记必须继续传给前端: " + reply.getResultJson());
        assertTrue(reply.getContent().contains("仍要放入"),
                "用户要继续看得到两条出路: " + reply.getContent());
    }

    // ------------------------------------------------------------------ fixture

    /** 落地侧"放不下"时的返回值：候选 + 仍要放入的落点预告 */
    private Map<String, Object> fitDecisionResult() {
        Map<String, Object> dayFit = new LinkedHashMap<>();
        dayFit.put("day", 2);
        dayFit.put("newName", "天坛");
        dayFit.put("durationMin", 90);
        dayFit.put("lat", 39.88);
        dayFit.put("lng", 116.41);
        dayFit.put("dayEnd", "20:30");
        dayFit.put("projectedEnd", "22:30");
        dayFit.put("overrun", true);
        dayFit.put("replaceCandidates", List.of(
                Map.of("name", "恭王府", "durationMin", 90,
                        "label", "替换「恭王府」（少排 90 分钟）"),
                Map.of("name", "颐和园", "durationMin", 180,
                        "label", "替换「颐和园」（少排 180 分钟）")));
        dayFit.put("insertLabel", "仍要放入第 2 天（会排到 22:30）");

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("tripId", "t1");
        r.put("success", false);
        r.put("needFitDecision", true);
        r.put("dayFit", dayFit);
        r.put("message", "第 2 天已经排到 20:30，没有能整段放下「天坛」（90 分钟）的空档。"
                + "可以替换一个安排，或直接仍要放入。");
        return r;
    }

    /** 一条待决定的助手消息（结果里存着 dayFit） */
    private TripChatMessage pendingFitMessage() {
        TripChatMessage m = new TripChatMessage();
        m.setId("m1");
        m.setTripId("t1");
        m.setRole("assistant");
        m.setContent("第 2 天已经排到 20:30，没有能整段放下「天坛」（90 分钟）的空档。"
                + "可以替换一个安排，或直接仍要放入。");
        m.setApplied(false);
        m.setIntentJson(jsonUtils.toJson(Map.of("action", "add", "newName", "天坛")));
        m.setResultJson(jsonUtils.toJson(fitDecisionResult()));
        return m;
    }

    private Trip trip() {
        Trip t = new Trip();
        t.setId("t1");
        t.setUserId("u1");
        t.setCurrentVersionId("v1");
        t.setRawInput("北京三天");
        return t;
    }

    private TripVersion version() {
        TripVersion v = new TripVersion();
        v.setId("v1");
        v.setTripId("t1");
        v.setVersionNum(1);
        List<Map<String, Object>> acts = new ArrayList<>();
        acts.add(Map.of("day", 1, "poi_name", "故宫"));
        acts.add(Map.of("day", 2, "poi_name", "恭王府"));
        v.setActivities(jsonUtils.toJson(acts));
        v.setRoutes("[]");
        return v;
    }
}
