package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.PlanServiceClient;
import com.tripplanner.trip.dto.request.ItineraryEditCommand;
import com.tripplanner.trip.dto.request.SuggestionPickRequest;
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
 * 「抱怨赶/满 → 诊断结论 → 点建议落地」编排守卫（v1.43.0 功能 2B）。
 *
 * <h3>这条链路在解决什么</h3>
 * 用户说「太赶了」，以前只能换回一句"请说清想要多长"。现在系统自己算负荷、
 * 给几条可执行建议；用户点一张卡片，改动就落地了。
 *
 * <p>四个关键契约：
 * <ol>
 *   <li>diagnose 意图要一路传到落地侧（不能在哪一层被吞掉）</li>
 *   <li>诊断轮<b>不算改动</b>：applied=false，回复就是诊断结论</li>
 *   <li>点建议只按 id 执行：命令以服务端存的建议为准，客户端拼不出来</li>
 *   <li>不是诊断结论的消息 / 瞎编的 id：明确拒绝，不静默改行程</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripChatDiagnosisTest {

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
    @DisplayName("TC-01 「太赶了」：诊断意图传到落地侧，回复是结论，不算改动")
    void diagnoseRoundIsNotAnEdit() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("action", "diagnose", "day", 2,
                        "summary", "看看第 2 天的安排合不合理")));
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(diagnosisResult());

        TripChatMessage reply = service.send("t1", "u1", "太赶了");

        // 意图一路传到落地侧，动作没被吞
        ArgumentCaptor<ItineraryEditCommand> cmdCaptor = ArgumentCaptor.forClass(ItineraryEditCommand.class);
        verify(alternativeService).applyEditIntent(eq("t1"), eq("u1"), cmdCaptor.capture());
        assertEquals("diagnose", cmdCaptor.getValue().getAction(), "diagnose 必须到达落地侧");
        assertEquals(2, cmdCaptor.getValue().getDay());

        // 诊断不改行程：applied=false，回复就是结论 + 下一步
        assertFalse(Boolean.TRUE.equals(reply.getApplied()), "诊断轮不能算改动行程");
        assertTrue(reply.getContent().contains("超出了"),
                "回复应复述诊断结论: " + reply.getContent());
        assertTrue(reply.getContent().contains("点下面一条建议"),
                "要提示用户点建议: " + reply.getContent());
        assertTrue(reply.getResultJson().contains("sg-1"), "建议要随回复返回，前端才有卡片可点");
    }

    @Test
    @DisplayName("TC-02 点删除建议：落地后景点真的没了")
    void pickingRemoveSuggestionLands() {
        TripChatMessage pending = diagnosisMessage();
        when(chatRepository.selectById("m1")).thenReturn(pending);
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(Map.of("success", true, "summary", "去掉了 恭王府"));

        SuggestionPickRequest pick = new SuggestionPickRequest();
        pick.setSuggestionId("sg-1");
        TripChatMessage reply = service.applySuggestion("t1", "u1", "m1", pick);

        ArgumentCaptor<ItineraryEditCommand> cmdCaptor = ArgumentCaptor.forClass(ItineraryEditCommand.class);
        verify(alternativeService).applyEditIntent(eq("t1"), eq("u1"), cmdCaptor.capture());
        ItineraryEditCommand cmd = cmdCaptor.getValue();
        assertEquals("remove", cmd.getAction(), "建议里的动作要原样执行");
        assertEquals("恭王府", cmd.getTargetName());
        assertEquals(2, cmd.getDay(), "天次要用诊断时的那天");
        assertTrue(Boolean.TRUE.equals(reply.getApplied()), "点完建议应真的落地");
        assertEquals("去掉了 恭王府。", reply.getContent());
    }

    @Test
    @DisplayName("TC-03 点缩时长建议：目标时长按建议值传")
    void pickingRetimeSuggestionPassesDuration() {
        when(chatRepository.selectById("m1")).thenReturn(diagnosisMessage());
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(Map.of("success", true, "summary", "把 圆明园 的时长调整为 150 分钟"));

        SuggestionPickRequest pick = new SuggestionPickRequest();
        pick.setSuggestionId("sg-2");
        service.applySuggestion("t1", "u1", "m1", pick);

        ArgumentCaptor<ItineraryEditCommand> cmdCaptor = ArgumentCaptor.forClass(ItineraryEditCommand.class);
        verify(alternativeService).applyEditIntent(eq("t1"), eq("u1"), cmdCaptor.capture());
        ItineraryEditCommand cmd = cmdCaptor.getValue();
        assertEquals("retime", cmd.getAction());
        assertEquals("圆明园", cmd.getTargetName());
        assertEquals(150, cmd.getDurationMin(), "时长要用建议里算好的值，不让客户端传");
    }

    @Test
    @DisplayName("TC-04 点建议也落两条消息：用户选了什么 + 落地结果")
    void applySuggestionPersistsPickAndResult() {
        when(chatRepository.selectById("m1")).thenReturn(diagnosisMessage());
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(Map.of("success", true, "summary", "去掉了 恭王府"));

        SuggestionPickRequest pick = new SuggestionPickRequest();
        pick.setSuggestionId("sg-1");
        service.applySuggestion("t1", "u1", "m1", pick);

        ArgumentCaptor<TripChatMessage> captor = ArgumentCaptor.forClass(TripChatMessage.class);
        verify(chatRepository, times(2)).insert(captor.capture());
        List<TripChatMessage> saved = captor.getAllValues();
        assertEquals("user", saved.get(0).getRole());
        assertTrue(saved.get(0).getContent().startsWith("选："),
                "用户选了什么要留在记录里: " + saved.get(0).getContent());
        assertTrue(saved.get(0).getContent().contains("恭王府"));
        assertEquals("assistant", saved.get(1).getRole());
        assertTrue(Boolean.TRUE.equals(saved.get(1).getApplied()));
    }

    @Test
    @DisplayName("TC-05 不是诊断结论的消息：拒绝执行，不静默改行程")
    void applySuggestionOnNonDiagnosisFails() {
        TripChatMessage notDiagnosis = new TripChatMessage();
        notDiagnosis.setId("m9");
        notDiagnosis.setTripId("t1");
        notDiagnosis.setRole("assistant");
        notDiagnosis.setContent("你好");
        notDiagnosis.setIntentJson(jsonUtils.toJson(Map.of("action", "add", "newName", "颐和园")));
        when(chatRepository.selectById("m9")).thenReturn(notDiagnosis);

        SuggestionPickRequest pick = new SuggestionPickRequest();
        pick.setSuggestionId("sg-1");
        assertThrows(IllegalArgumentException.class,
                () -> service.applySuggestion("t1", "u1", "m9", pick));

        verify(alternativeService, never()).applyEditIntent(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("TC-06 瞎编的建议 id：拒绝执行")
    void applySuggestionWithUnknownIdFails() {
        when(chatRepository.selectById("m1")).thenReturn(diagnosisMessage());

        SuggestionPickRequest pick = new SuggestionPickRequest();
        pick.setSuggestionId("sg-999");
        assertThrows(IllegalArgumentException.class,
                () -> service.applySuggestion("t1", "u1", "m1", pick));

        verify(alternativeService, never()).applyEditIntent(anyString(), anyString(), any());
        verify(chatRepository, never()).insert(any(TripChatMessage.class));
    }

    @Test
    @DisplayName("TC-07 正常改稿不会被误判成诊断轮")
    void normalEditIsNotDiagnosis() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("action", "replace",
                        "targetName", "故宫", "newName", "颐和园")));
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(Map.of("success", true, "summary", "把 故宫 换成了 颐和园"));

        TripChatMessage reply = service.send("t1", "u1", "把故宫换成颐和园");

        assertTrue(Boolean.TRUE.equals(reply.getApplied()), "正常改稿应标记已落地");
        assertEquals("把 故宫 换成了 颐和园。", reply.getContent());
        assertFalse(reply.getResultJson().contains("\"diagnosed\""),
                "普通改稿不该带诊断标记: " + reply.getResultJson());
    }

    // ------------------------------------------------------------------ fixture

    private static Map<String, Object> diagnosisResult() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("tripId", "t1");
        r.put("success", false);
        r.put("diagnosed", true);
        r.put("day", 2);
        r.put("level", "overload");
        r.put("diagnosis", "第 2 天安排了 4 项，游览 900 分钟、路上 90 分钟，从 08:00 排到 23:00，超出了一天能舒服安排的量");
        r.put("suggestions", List.of(
                Map.of("id", "sg-1", "action", "remove", "targetName", "恭王府",
                        "label", "删掉 恭王府，当天少排 60 分钟", "savesMin", 60),
                Map.of("id", "sg-2", "action", "retime", "targetName", "圆明园", "durationMin", 150,
                        "label", "把 圆明园 从 300 分钟缩到 150 分钟", "savesMin", 150)));
        r.put("message", "第 2 天安排了 4 项，游览 900 分钟、路上 90 分钟，从 08:00 排到 23:00，超出了一天能舒服安排的量。点下面一条建议，我就直接改。");
        return r;
    }

    private TripChatMessage diagnosisMessage() {
        TripChatMessage m = new TripChatMessage();
        m.setId("m1");
        m.setTripId("t1");
        m.setRole("assistant");
        m.setContent("第 2 天安排超了，点一条建议我就改");
        m.setApplied(false);
        m.setIntentJson(jsonUtils.toJson(Map.of("action", "diagnose", "day", 2)));
        m.setResultJson(jsonUtils.toJson(diagnosisResult()));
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
        acts.add(Map.of("day", 2, "poi_name", "恭王府"));
        v.setActivities(jsonUtils.toJson(acts));
        v.setRoutes("[]");
        return v;
    }
}
