package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.PlanServiceClient;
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
 * 「对话助手」编排守卫（v1.44.0 功能 3）。
 *
 * <h3>这条链路在解决什么</h3>
 * 用户说「你好」「给我推荐一个博物馆」时改稿意图解析必然返回 {@code action=null}。
 * 以前这里只能回一句"没能理解这句改稿指令"——抽屉像个只听指令的机器人。
 * 现在这类话要走对话助手：拿一句人话回复，求推荐的轮次附真实候选，用户点卡片才落地。
 *
 * <p>四个关键契约：
 * <ol>
 *   <li><b>action=null 必须转交对话</b>，不能再回"没能理解"</li>
 *   <li><b>对话轮不落版本</b>：只是聊天，一行都不该写进行程</li>
 *   <li><b>对话失败也要给一句有用的话</b>，不能把异常抛成 500</li>
 *   <li><b>点推荐卡片 = 合成 add 指令</b>，加在最松的一天并如实告知</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripChatChatTest {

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
    @DisplayName("TC-01 不是改稿指令 → 转交对话助手，回复就是助手的话")
    void nonEditMessageGoesToChat() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap())).thenReturn(emptyIntent());
        when(planServiceClient.chat(anyString(), anyMap())).thenReturn(ApiResponse.success(Map.of(
                "reply", "你好！我是你的行程助手，这趟北京三天有什么想调整的尽管说。")));

        TripChatMessage reply = service.send("t1", "u1", "你好");

        assertNotNull(reply);
        assertTrue(reply.getContent().contains("行程助手"),
                "对话轮的内容必须是助手的话，不能再是'没能理解': " + reply.getContent());
        assertFalse(Boolean.TRUE.equals(reply.getApplied()), "只是聊天，不算落地");
        assertTrue(reply.getResultJson().contains("\"chat\":true"),
                "要标记这是对话轮，点选时才认得出: " + reply.getResultJson());
        // 关键：一行都没落地
        verify(alternativeService, never()).applyEditIntent(anyString(), anyString(), any());
        verify(planServiceClient, times(1)).chat(anyString(), anyMap());
    }

    @Test
    @DisplayName("TC-01b 本地技能命中：版本/交通问题直接答，不调用 LLM")
    void insightAnswerSkipsChat() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap())).thenReturn(emptyIntent());
        when(assistantInsightService.tryAnswer(any(), anyString(), any(), any()))
                .thenReturn(Map.of(
                        "kind", "transport",
                        "chat", true,
                        "reply", "第二天共 2 段交通，合计约 35 分钟。"));

        TripChatMessage reply = service.send("t1", "u1", "第二天交通要多久");

        assertNotNull(reply);
        assertTrue(reply.getContent().contains("35 分钟"), "回复就是本地技能算出的结果");
        assertFalse(Boolean.TRUE.equals(reply.getApplied()), "查询类问题不改行程");
        assertTrue(reply.getResultJson().contains("\"kind\":\"transport\""),
                "结构化结果要原样落库给前端卡片: " + reply.getResultJson());
        verify(planServiceClient, never()).chat(anyString(), anyMap());
        verify(alternativeService, never()).applyEditIntent(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("TC-01c 本地技能优先于意图解析：LLM 误判 diagnose 也不影响版本对比")
    void insightWinsOverMisclassifiedIntent() {
        when(assistantInsightService.tryAnswer(any(), anyString(), any(), any()))
                .thenReturn(Map.of(
                        "kind", "version_compare",
                        "chat", true,
                        "reply", "对比 v2 → v3：新增 1、移除 1。"));
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("action", "diagnose", "day", 1)));

        TripChatMessage reply = service.send("t1", "u1", "对比最近两个版本");

        assertNotNull(reply);
        assertTrue(reply.getContent().contains("v2 → v3"), "版本问题必须由本地技能回答");
        assertTrue(reply.getResultJson().contains("\"kind\":\"version_compare\""));
        verify(planServiceClient, never()).parseEditIntent(anyString(), anyMap());
        verify(alternativeService, never()).applyEditIntent(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("TC-02 求推荐的对话轮：候选要随回复返回（前端才有卡片可点）")
    void chatReplyCarriesCandidates() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap())).thenReturn(emptyIntent());
        when(planServiceClient.chat(anyString(), anyMap())).thenReturn(ApiResponse.success(Map.of(
                "reply", "国博和首博都值得一去，建议赶早。",
                "candidates", List.of(Map.of("name", "中国国家博物馆", "type", "博物馆")),
                "candidateSource", "amap")));

        TripChatMessage reply = service.send("t1", "u1", "给我推荐一个博物馆");

        assertTrue(reply.getResultJson().contains("中国国家博物馆"),
                "候选必须随助手回复返回: " + reply.getResultJson());
        assertTrue(reply.getResultJson().contains("amap"), "来源要如实带上");
        assertFalse(Boolean.TRUE.equals(reply.getApplied()));
        verify(alternativeService, never()).applyEditIntent(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("TC-03 对话服务挂了：降级文案也要有用，对话不崩")
    void chatFailureDegrades() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap())).thenReturn(emptyIntent());
        when(planServiceClient.chat(anyString(), anyMap()))
                .thenThrow(new RuntimeException("plan-service 抖了"));

        TripChatMessage reply = service.send("t1", "u1", "你好");

        assertNotNull(reply, "对话失败也不能让整轮崩掉");
        assertTrue(reply.getContent().contains("接不上大脑"),
                "要如实说这会儿接不上大脑: " + reply.getContent());
        assertTrue(reply.getContent().contains("稍后再试"),
                "要给出可操作的下一步: " + reply.getContent());
        assertFalse(Boolean.TRUE.equals(reply.getApplied()));
        verify(alternativeService, never()).applyEditIntent(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("TC-04 对话返回空回复：同样降级，不把空消息当回复")
    void emptyChatReplyDegrades() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap())).thenReturn(emptyIntent());
        when(planServiceClient.chat(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("reply", "  ")));

        TripChatMessage reply = service.send("t1", "u1", "你好");

        assertTrue(reply.getContent().contains("接不上大脑"),
                "空回复要走降级文案: " + reply.getContent());
    }

    @Test
    @DisplayName("TC-05 对话请求要带行程上下文与最近对话（否则助手只能瞎编）")
    void chatRequestCarriesContext() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap())).thenReturn(emptyIntent());
        when(chatRepository.findByTripIdOrderByCreatedAt("t1")).thenReturn(List.of(
                userMsg("你好"), assistantMsg("你好！有什么想调整的？")));
        when(planServiceClient.chat(anyString(), anyMap())).thenReturn(ApiResponse.success(Map.of(
                "reply", "第一天上午是故宫，下午是颐和园。")));

        service.send("t1", "u1", "第一天怎么样");

        ArgumentCaptor<Map<String, Object>> reqCaptor = ArgumentCaptor.forClass(Map.class);
        verify(planServiceClient).chat(anyString(), reqCaptor.capture());
        Map<String, Object> req = reqCaptor.getValue();
        assertEquals("第一天怎么样", req.get("message"));
        assertEquals("北京", req.get("city"), "城市要带上");
        assertNotNull(req.get("activities"), "当前行程要带上");
        Object history = req.get("history");
        assertTrue(history instanceof List<?> list && list.size() == 2,
                "最近对话要带上（已落库的那几轮）: " + history);
    }

    @Test
    @DisplayName("TC-06 正常改稿不走对话（对话是 action=null 的专属路径）")
    void normalEditDoesNotChat() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("action", "replace",
                        "targetName", "故宫", "newName", "颐和园")));
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(Map.of("success", true, "summary", "把 故宫 换成了 颐和园"));

        TripChatMessage reply = service.send("t1", "u1", "把故宫换成颐和园");

        verify(planServiceClient, never()).chat(anyString(), anyMap());
        assertTrue(Boolean.TRUE.equals(reply.getApplied()), "改稿轮照常落地");
        assertTrue(reply.getContent().contains("颐和园"), "回复要是落地结果: " + reply.getContent());
    }

    @Test
    @DisplayName("TC-07 点推荐卡片：合成 add 指令，加在最松的一天")
    void chooseOnChatMessageSynthesizesAdd() {
        when(chatRepository.selectById("m1")).thenReturn(chatPendingMessage());
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(Map.of("success", true, "summary", "新增了 中国国家博物馆"));

        PlaceChoiceRequest choice = new PlaceChoiceRequest();
        choice.setName("中国国家博物馆");
        choice.setLat(39.9);
        choice.setLng(116.4);
        TripChatMessage reply = service.choose("t1", "u1", "m1", choice);

        ArgumentCaptor<ItineraryEditCommand> cmdCaptor = ArgumentCaptor.forClass(ItineraryEditCommand.class);
        verify(alternativeService).applyEditIntent(eq("t1"), eq("u1"), cmdCaptor.capture());
        ItineraryEditCommand cmd = cmdCaptor.getValue();

        assertEquals("add", cmd.getAction(), "对话点选要合成新增指令");
        assertEquals("中国国家博物馆", cmd.getNewName(), "要用用户挑的真实地名");
        // 第 1 天 120 分钟最松；第 3 天只有一项却排了 480 分钟（项最少 ≠ 最松），
        // 第 2 天 900 分钟最满 —— 挑错任何一天这里都会红
        assertEquals(1, cmd.getDay(), "用户没说加哪天 → 加在游览时长最松的那天");
        assertEquals(39.9, cmd.getLat(), "候选坐标要带上");
        assertTrue(Boolean.TRUE.equals(reply.getApplied()), "点完应该真的落地");
        assertTrue(reply.getContent().contains("第 1 天"),
                "替他决定了加哪天就要如实告知: " + reply.getContent());
    }

    @Test
    @DisplayName("TC-08 点选也落两条消息：用户选了什么 + 落地结果")
    void chatChoosePersistsPickAndResult() {
        when(chatRepository.selectById("m1")).thenReturn(chatPendingMessage());
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(Map.of("success", true, "summary", "新增了 中国国家博物馆"));

        PlaceChoiceRequest choice = new PlaceChoiceRequest();
        choice.setName("中国国家博物馆");
        service.choose("t1", "u1", "m1", choice);

        ArgumentCaptor<TripChatMessage> captor = ArgumentCaptor.forClass(TripChatMessage.class);
        verify(chatRepository, times(2)).insert(captor.capture());
        List<TripChatMessage> saved = captor.getAllValues();
        assertEquals("user", saved.get(0).getRole());
        assertEquals("选：中国国家博物馆", saved.get(0).getContent());
        assertEquals("assistant", saved.get(1).getRole());
        assertTrue(Boolean.TRUE.equals(saved.get(1).getApplied()));
    }

    @Test
    @DisplayName("TC-09 点了一条既没意图也不是对话的消息：明确拒绝")
    void chooseOnPlainMessageFails() {
        TripChatMessage plain = new TripChatMessage();
        plain.setId("m9");
        plain.setTripId("t1");
        plain.setRole("assistant");
        plain.setContent("没能理解这句改稿指令");
        plain.setApplied(false);
        plain.setIntentJson(jsonUtils.toJson(new LinkedHashMap<>()));
        plain.setResultJson(jsonUtils.toJson(Map.of("success", false)));
        when(chatRepository.selectById("m9")).thenReturn(plain);

        PlaceChoiceRequest choice = new PlaceChoiceRequest();
        choice.setName("中国国家博物馆");
        assertThrows(IllegalArgumentException.class,
                () -> service.choose("t1", "u1", "m9", choice));

        verify(alternativeService, never()).applyEditIntent(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("TC-10 2A 的待选消息点选不受影响：仍按原意图落地（回归）")
    void chooseOnNeedChoiceMessageUnchanged() {
        TripChatMessage pending = new TripChatMessage();
        pending.setId("m1");
        pending.setTripId("t1");
        pending.setRole("assistant");
        pending.setContent("给你找了这几个地方，点一个就行");
        pending.setApplied(false);
        pending.setIntentJson(jsonUtils.toJson(Map.of("action", "add", "newName", "咖啡馆",
                "day", 2)));
        pending.setResultJson(jsonUtils.toJson(Map.of("needChoice", true, "candidates", List.of())));
        when(chatRepository.selectById("m1")).thenReturn(pending);
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(Map.of("success", true, "summary", "新增了 老舍茶馆咖啡"));

        PlaceChoiceRequest choice = new PlaceChoiceRequest();
        choice.setName("老舍茶馆咖啡");
        TripChatMessage reply = service.choose("t1", "u1", "m1", choice);

        ArgumentCaptor<ItineraryEditCommand> cmdCaptor = ArgumentCaptor.forClass(ItineraryEditCommand.class);
        verify(alternativeService).applyEditIntent(eq("t1"), eq("u1"), cmdCaptor.capture());
        ItineraryEditCommand cmd = cmdCaptor.getValue();
        assertEquals("add", cmd.getAction(), "动作要沿用原意图");
        assertEquals(2, cmd.getDay(), "天次要沿用原意图（不是最松的那天）");
        assertEquals("老舍茶馆咖啡", cmd.getNewName());
        assertFalse(reply.getContent().contains("这天安排最松"),
                "2A 的点选不该带对话轮的措辞: " + reply.getContent());
    }

    // ------------------------------------------------------------------ fixture

    /** 解析不出动作的意图（寒暄/提问/求推荐在改稿解析里的结果） */
    private ApiResponse<Map<String, Object>> emptyIntent() {
        Map<String, Object> intent = new LinkedHashMap<>();
        intent.put("action", null);
        intent.put("notice", "没能理解这句改稿指令");
        return ApiResponse.success(intent);
    }

    /** 一条对话轮的助手消息（没有改稿意图，但是对话轮） */
    private TripChatMessage chatPendingMessage() {
        TripChatMessage m = new TripChatMessage();
        m.setId("m1");
        m.setTripId("t1");
        m.setRole("assistant");
        m.setContent("国博和首博都值得一去，点一个我就加进行程。");
        m.setApplied(false);
        Map<String, Object> intent = new LinkedHashMap<>();
        intent.put("action", null);
        intent.put("kind", "chat");
        m.setIntentJson(jsonUtils.toJson(intent));
        m.setResultJson(jsonUtils.toJson(Map.of("chat", true, "candidates", List.of())));
        return m;
    }

    private static TripChatMessage userMsg(String content) {
        TripChatMessage m = new TripChatMessage();
        m.setRole("user");
        m.setContent(content);
        return m;
    }

    private static TripChatMessage assistantMsg(String content) {
        TripChatMessage m = new TripChatMessage();
        m.setRole("assistant");
        m.setContent(content);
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
        // 「项最少的那天」必须 ≠「最松的那天」，否则"按项数挑"这种退化会蒙对
        // （线上真出过：瘦身掉 duration 后每天算成一样重，于是挑了项最少的那天，
        //  而那天恰恰是游览时长最满的一天）：
        //   第 1 天：2 项但都短（60+60=120）
        //   第 2 天：3 项却很满（300+300+300=900）
        //   第 3 天：1 项但很长（480）—— 项最少，却比第 1 天重
        // 所以正确答案是第 1 天，而"挑项最少"会答第 3 天、"挑最后一天"也答第 3 天
        acts.add(act(1, "故宫", 60));
        acts.add(act(1, "景山公园", 60));
        acts.add(act(2, "颐和园", 300));
        acts.add(act(2, "圆明园", 300));
        acts.add(act(2, "北大未名湖", 300));
        acts.add(act(3, "长城一日", 480));
        v.setActivities(jsonUtils.toJson(acts));
        v.setRoutes("[]");
        return v;
    }

    private static Map<String, Object> act(int day, String name, int durationMin) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("day", day);
        a.put("poi_name", name);
        a.put("duration_min", durationMin);
        a.put("scheduled_start", "09:00");
        return a;
    }
}
