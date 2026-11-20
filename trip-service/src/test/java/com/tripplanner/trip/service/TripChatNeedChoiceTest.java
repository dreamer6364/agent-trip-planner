package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.PlanServiceClient;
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
 * 「泛指词 → 候选 → 点选落地」编排守卫（v1.42.0 功能 2A）。
 *
 * <h3>这条链路在解决什么</h3>
 * 用户说「加个咖啡馆」时给的是需求不是地名。落地侧硬闸门拦住之后，
 * 编排层要负责：拉一批真实候选 → 塞进助手回复让用户点 → 用户点完拿真实地名落地。
 *
 * <p>三个关键契约：
 * <ol>
 *   <li>被拦下时<b>一定要去拉候选</b>，不能只回一句"换个说法"</li>
 *   <li>拉候选失败要能降级（对话本身不能崩）</li>
 *   <li>用户点完之后，{@code newName} 必须换成真实地名再落地</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripChatNeedChoiceTest {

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
    @DisplayName("TC-01 泛指词被拦下：去拉候选，并塞进助手回复里")
    void needChoiceTriggersRecommendation() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("action", "add", "newName", "咖啡馆",
                        "placeQuery", "加个咖啡馆")));
        // 硬闸门的返回值
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(gateResult(true));
        when(planServiceClient.recommendPlaces(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of(
                        "source", "amap",
                        "candidates", List.of(Map.of("name", "老舍茶馆咖啡", "type", "咖啡馆", "rating", 4.6)))));

        TripChatMessage reply = service.send("t1", "u1", "加个咖啡馆");

        // 一定去拉了候选
        ArgumentCaptor<Map<String, Object>> reqCaptor = ArgumentCaptor.forClass(Map.class);
        verify(planServiceClient).recommendPlaces(anyString(), reqCaptor.capture());
        assertEquals("加个咖啡馆", reqCaptor.getValue().get("query"),
                "推荐查询要用解析侧给的原话，信息量最大");

        // 候选进了助手回复，前端才能渲染卡片
        assertTrue(reply.getResultJson().contains("老舍茶馆咖啡"),
                "候选要随助手回复返回，前端才有东西可点: " + reply.getResultJson());
        assertTrue(reply.getResultJson().contains("amap"), "来源要如实带上");
        assertFalse(Boolean.TRUE.equals(reply.getApplied()), "还没选具体地点，不算落地");
        assertTrue(reply.getContent().contains("点一个"), "要提示用户去点: " + reply.getContent());
    }

    @Test
    @DisplayName("TC-02 拉候选失败：降级为'直接说名字'，对话不崩")
    void recommendationFailureDegrades() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("action", "add", "newName", "咖啡馆")));
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(gateResult(false));
        when(planServiceClient.recommendPlaces(anyString(), anyMap()))
                .thenThrow(new RuntimeException("plan-service 抖了"));

        TripChatMessage reply = service.send("t1", "u1", "加个咖啡馆");

        assertNotNull(reply, "拉候选失败也不能让整轮对话崩掉");
        assertTrue(reply.getContent().contains("直接说出想去的名字"),
                "要引导用户换个说法: " + reply.getContent());
        assertFalse(Boolean.TRUE.equals(reply.getApplied()));
    }

    @Test
    @DisplayName("TC-03 拉到的候选是空的：同样引导用户说名字")
    void emptyCandidatesGuidesUser() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("action", "add", "newName", "咖啡馆")));
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(gateResult(true));
        when(planServiceClient.recommendPlaces(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("source", "builtin", "candidates", List.of())));

        TripChatMessage reply = service.send("t1", "u1", "加个咖啡馆");

        assertTrue(reply.getContent().contains("直接说出想去的名字"),
                "一个候选都没有时要说清下一步: " + reply.getContent());
    }

    @Test
    @DisplayName("TC-04 用户点选：newName 换成真实地名再落地，坐标一起带上")
    void chosenPlaceLandsWithRealName() {
        TripChatMessage pending = pendingMessage();
        when(chatRepository.selectById("m1")).thenReturn(pending);
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(Map.of("success", true, "summary", "新增了 老舍茶馆咖啡"));

        PlaceChoiceRequest choice = new PlaceChoiceRequest();
        choice.setName("老舍茶馆咖啡");
        choice.setLat(39.9);
        choice.setLng(116.4);
        TripChatMessage reply = service.choose("t1", "u1", "m1", choice);

        ArgumentCaptor<com.tripplanner.trip.dto.request.ItineraryEditCommand> cmdCaptor =
                ArgumentCaptor.forClass(com.tripplanner.trip.dto.request.ItineraryEditCommand.class);
        verify(alternativeService).applyEditIntent(eq("t1"), eq("u1"), cmdCaptor.capture());
        com.tripplanner.trip.dto.request.ItineraryEditCommand cmd = cmdCaptor.getValue();

        assertEquals("add", cmd.getAction(), "动作要沿用原意图");
        assertEquals("老舍茶馆咖啡", cmd.getNewName(), "必须换成用户挑的真实地名");
        assertEquals(39.9, cmd.getLat(), "候选坐标要带上，省得再地理编码");
        assertEquals(116.4, cmd.getLng());
        assertTrue(Boolean.TRUE.equals(reply.getApplied()), "点完应该真的落地");
    }

    @Test
    @DisplayName("TC-05 点选也落两条消息：用户选了什么 + 落地结果")
    void choosePersistsPickAndResult() {
        when(chatRepository.selectById("m1")).thenReturn(pendingMessage());
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(Map.of("success", true, "summary", "新增了 老舍茶馆咖啡"));

        PlaceChoiceRequest choice = new PlaceChoiceRequest();
        choice.setName("老舍茶馆咖啡");
        service.choose("t1", "u1", "m1", choice);

        ArgumentCaptor<TripChatMessage> captor = ArgumentCaptor.forClass(TripChatMessage.class);
        verify(chatRepository, times(2)).insert(captor.capture());
        List<TripChatMessage> saved = captor.getAllValues();
        assertEquals("user", saved.get(0).getRole());
        assertEquals("选：老舍茶馆咖啡", saved.get(0).getContent(),
                "用户选了什么要留在记录里，翻历史时看得见");
        assertEquals("assistant", saved.get(1).getRole());
        assertTrue(Boolean.TRUE.equals(saved.get(1).getApplied()));
    }

    @Test
    @DisplayName("TC-06 点了一条没有意图的消息：明确拒绝，不静默改行程")
    void chooseOnMessageWithoutIntentFails() {
        TripChatMessage noIntent = new TripChatMessage();
        noIntent.setId("m9");
        noIntent.setTripId("t1");
        noIntent.setRole("assistant");
        noIntent.setContent("你好");
        when(chatRepository.selectById("m9")).thenReturn(noIntent);

        PlaceChoiceRequest choice = new PlaceChoiceRequest();
        choice.setName("老舍茶馆咖啡");
        assertThrows(IllegalArgumentException.class,
                () -> service.choose("t1", "u1", "m9", choice));

        verify(alternativeService, never()).applyEditIntent(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("TC-07 没有 needChoice 的正常改稿：不去拉候选")
    void normalEditDoesNotRecommend() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("action", "replace",
                        "targetName", "故宫", "newName", "颐和园")));
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(Map.of("success", true, "summary", "把 故宫 换成了 颐和园"));

        service.send("t1", "u1", "把故宫换成颐和园");

        verify(planServiceClient, never()).recommendPlaces(anyString(), anyMap());
    }

    @Test
    @DisplayName("TC-08 多城市行程：第一个城市搜不到时，依次试后面的城市")
    void multiCityFallsThroughToLaterCity() {
        // 跨城行程：第一个城市是出发地，真正的目的地在后面
        Trip crossCity = trip();
        crossCity.setRawInput("三亚出发，最后去昆明");
        when(tripRepository.selectById("t1")).thenReturn(crossCity);

        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("action", "add", "newName", "咖啡馆",
                        "placeQuery", "加个咖啡馆")));
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(gateResult(true));
        // 按城市分流：三亚搜不到，昆明能搜到
        when(planServiceClient.recommendPlaces(anyString(), anyMap())).thenAnswer(inv -> {
            Map<String, Object> r = inv.getArgument(1);
            if ("昆明".equals(r.get("city"))) {
                return ApiResponse.success(Map.of("source", "amap",
                        "candidates", List.of(Map.of("name", "昆明老街咖啡", "type", "咖啡馆"))));
            }
            return ApiResponse.success(Map.of("source", "amap", "candidates", List.of()));
        });

        TripChatMessage reply = service.send("t1", "u1", "加个咖啡馆");

        assertTrue(reply.getResultJson().contains("昆明老街咖啡"),
                "第一个城市搜不到时要能落到后面的城市: " + reply.getResultJson());
        assertTrue(reply.getContent().contains("点一个"), "要提示用户去点: " + reply.getContent());
        // 两个城市都试了，且昆明那次拿到了结果就该停
        verify(planServiceClient, times(2)).recommendPlaces(anyString(), anyMap());
    }

    @Test
    @DisplayName("TC-09 城市名压根识别不出：仍按无城市检索一次，不静默放弃")
    void unknownCityStillTriesOnce() {
        Trip noCity = trip();
        noCity.setRawInput("三天两夜随便玩玩");
        when(tripRepository.selectById("t1")).thenReturn(noCity);

        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("action", "add", "newName", "咖啡馆")));
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(gateResult(true));
        when(planServiceClient.recommendPlaces(anyString(), anyMap())).thenAnswer(inv -> {
            Map<String, Object> r = inv.getArgument(1);
            assertEquals(null, r.get("city"), "识别不出城市时要传 null 让上游自行处理");
            return ApiResponse.success(Map.of("source", "amap", "candidates", List.of()));
        });

        service.send("t1", "u1", "加个咖啡馆");

        verify(planServiceClient, times(1)).recommendPlaces(anyString(), anyMap());
    }

    @Test
    @DisplayName("TC-10 成功回复用落地侧摘要（避免「已用户想…」这种病句）")
    void successReplyUsesLandingSummary() {
        when(chatRepository.selectById("m1")).thenReturn(pendingMessage());
        // 落地侧的 summary 本身就是完成态；解析侧的 summary 是「用户想…」的意图描述
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(Map.of("success", true, "summary", "新增了 老舍茶馆咖啡"));

        PlaceChoiceRequest choice = new PlaceChoiceRequest();
        choice.setName("老舍茶馆咖啡");
        TripChatMessage reply = service.choose("t1", "u1", "m1", choice);

        assertEquals("新增了 老舍茶馆咖啡。", reply.getContent(),
                "成功回复要用落地侧摘要: " + reply.getContent());
    }

    @Test
    @DisplayName("TC-11 落地侧没给摘要时才退回解析侧（并加「已」前缀）")
    void fallsBackToIntentSummary() {
        when(chatRepository.selectById("m1")).thenReturn(pendingMessage());
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(Map.of("success", true));

        PlaceChoiceRequest choice = new PlaceChoiceRequest();
        choice.setName("老舍茶馆咖啡");
        TripChatMessage reply = service.choose("t1", "u1", "m1", choice);

        // pendingMessage 的 intentJson 里 summary 为空 → 走通用兜底文案
        assertEquals("已更新行程。", reply.getContent(), "两侧都没有摘要时用通用文案: " + reply.getContent());
    }

    // ------------------------------------------------------------------ fixture

    /** 硬闸门拦下时的返回值 */
    private static Map<String, Object> gateResult(boolean withCandidates) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("tripId", "t1");
        r.put("success", false);
        r.put("needChoice", true);
        r.put("message", "「咖啡馆」是一类需求而不是具体地点");
        if (!withCandidates) {
            r.put("candidates", List.of());
        }
        return r;
    }

    /** 一条待选择的助手消息（带了原意图） */
    private TripChatMessage pendingMessage() {
        TripChatMessage m = new TripChatMessage();
        m.setId("m1");
        m.setTripId("t1");
        m.setRole("assistant");
        m.setContent("给你找了这几个地方，点一个就行");
        m.setApplied(false);
        m.setIntentJson(jsonUtils.toJson(Map.of("action", "add", "newName", "咖啡馆")));
        m.setResultJson(jsonUtils.toJson(Map.of("needChoice", true, "candidates", List.of())));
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
