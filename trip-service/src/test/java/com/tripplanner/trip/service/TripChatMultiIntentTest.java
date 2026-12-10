package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.PlanServiceClient;
import com.tripplanner.trip.dto.request.ItineraryEditCommand;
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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 多意图顺序落地守卫（v1.60.0）。
 *
 * <p>一句话里三个动作：诊断只读、删除落地、添加要给候选。这里守的契约是
 * "三个都执行、按说的顺序执行、合成一条回复、待选择的那步仍能被点选落地"。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripChatMultiIntentTest {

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
    @DisplayName("TC-01 三意图按顺序执行，合成一条回复，待选候选仍可点")
    void threeIntentsRunInOrderAndShareOneReply() {
        Map<String, Object> parsed = new LinkedHashMap<>();
        parsed.put("action", "diagnose");
        parsed.put("intents", List.of(diagnose(), remove(), addVague()));
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(parsed));
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenAnswer(inv -> {
                    ItineraryEditCommand cmd = inv.getArgument(2);
                    return switch (cmd.getAction()) {
                        case "diagnose" -> Map.of("success", false, "diagnosed", true,
                                "day", 2, "diagnosis", "第2天偏满", "suggestions", List.of());
                        case "remove" -> Map.of("success", true, "summary", "去掉了 故宫");
                        default -> {
                            Map<String, Object> gate = new LinkedHashMap<>();
                            gate.put("success", false);
                            gate.put("needChoice", true);
                            gate.put("message", "「咖啡馆」是一类需求，先挑一个再落地");
                            yield gate;
                        }
                    };
                });
        when(planServiceClient.recommendPlaces(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("source", "amap",
                        "candidates", List.of(Map.of("name", "老舍茶馆咖啡")))));

        TripChatMessage reply = service.send("t1", "u1", "第二天太赶了，把故宫删了，再加个咖啡馆");

        ArgumentCaptor<ItineraryEditCommand> cmds = ArgumentCaptor.forClass(ItineraryEditCommand.class);
        verify(alternativeService, times(3)).applyEditIntent(anyString(), anyString(), cmds.capture());
        assertEquals(List.of("diagnose", "remove", "add"),
                cmds.getAllValues().stream().map(ItineraryEditCommand::getAction).toList(),
                "必须按用户说的顺序执行");

        Map<String, Object> result = jsonUtils.fromJson(reply.getResultJson(), Map.class);
        assertEquals(3, ((List<?>) result.get("steps")).size());
        assertEquals(true, result.get("needChoice"));
        assertTrue(reply.getResultJson().contains("老舍茶馆咖啡"), "候选要浮到顶层供前端渲染");
        assertTrue(reply.getContent().contains("去掉了 故宫"), "回复要说清哪一步成功了");
        assertTrue(reply.getContent().contains("点一个"), "回复要说清下一步");
        Map<String, Object> stored = jsonUtils.fromJson(reply.getIntentJson(), Map.class);
        assertEquals("add", stored.get("action"), "待选择时存可执行的那条意图，点选后要照它落地");
        assertTrue(Boolean.TRUE.equals(reply.getApplied()), "已经落地了一步，前端要刷新行程");
    }

    @Test
    @DisplayName("TC-02 一步失败不阻断后续步骤，回复如实报告")
    void failureDoesNotBlockLaterSteps() {
        Map<String, Object> parsed = new LinkedHashMap<>();
        parsed.put("action", "remove");
        parsed.put("intents", List.of(remove(), addReal()));
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(parsed));
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenAnswer(inv -> {
                    ItineraryEditCommand cmd = inv.getArgument(2);
                    if ("remove".equals(cmd.getAction())) {
                        return Map.of("success", false, "message", "行程里没有「恭王府」");
                    }
                    return Map.of("success", true, "summary", "新增了 天坛");
                });

        TripChatMessage reply = service.send("t1", "u1", "把恭王府删了，再加个天坛");

        verify(alternativeService, times(2)).applyEditIntent(anyString(), anyString(), any());
        assertTrue(reply.getContent().contains("没有「恭王府」"), "失败的那步不能假装成功");
        assertTrue(reply.getContent().contains("新增了 天坛"), "后面的步骤照常执行");
        assertTrue(Boolean.TRUE.equals(reply.getApplied()));
    }

    @Test
    @DisplayName("TC-04 六种动作都能顺序落地，落地侧不对动作类型设白名单")
    void allActionTypesRunInOrder() {
        Map<String, Object> parsed = new LinkedHashMap<>();
        parsed.put("action", "diagnose");
        parsed.put("intents", List.of(diagnose(), remove(), addReal(),
                action("move"), action("transport"), action("undo")));
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(parsed));
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenAnswer(inv -> {
                    ItineraryEditCommand cmd = inv.getArgument(2);
                    if ("diagnose".equals(cmd.getAction())) {
                        return Map.of("success", false, "diagnosed", true,
                                "diagnosis", "第2天偏满", "suggestions", List.of());
                    }
                    return Map.of("success", true, "summary", "完成了 " + cmd.getAction());
                });

        TripChatMessage reply = service.send("t1", "u1", "第二天太赶了，把故宫删了，加个天坛，把恭王府挪到第三天，把交通换成地铁，撤销上一步");

        ArgumentCaptor<ItineraryEditCommand> cmds = ArgumentCaptor.forClass(ItineraryEditCommand.class);
        verify(alternativeService, times(6)).applyEditIntent(anyString(), anyString(), cmds.capture());
        assertEquals(List.of("diagnose", "remove", "add", "move", "transport", "undo"),
                cmds.getAllValues().stream().map(ItineraryEditCommand::getAction).toList(),
                "任意类型的请求都要按用户说的顺序落地，不能只挑 remove/add");
        Map<String, Object> result = jsonUtils.fromJson(reply.getResultJson(), Map.class);
        assertEquals(6, ((List<?>) result.get("steps")).size());
    }

    @Test
    @DisplayName("TC-03 没有 intents 字段时只执行一次，老行为不变")
    void singleIntentUnchanged() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("action", "remove", "targetName", "故宫")));
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(Map.of("success", true, "summary", "去掉了 故宫"));

        TripChatMessage reply = service.send("t1", "u1", "把故宫删了");

        verify(alternativeService, times(1)).applyEditIntent(anyString(), anyString(), any());
        Map<String, Object> result = jsonUtils.fromJson(reply.getResultJson(), Map.class);
        assertFalse(result.containsKey("steps"), "单意图不该带多意图字段");
        assertTrue(reply.getContent().contains("去掉了 故宫"));
    }

    // ------------------------------------------------------------------ fixture

    private static Map<String, Object> diagnose() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", "diagnose");
        m.put("day", 2);
        m.put("summary", "看看第 2 天的安排合不合理");
        return m;
    }

    private static Map<String, Object> remove() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", "remove");
        m.put("targetName", "故宫");
        m.put("summary", "去掉 故宫");
        return m;
    }

    private static Map<String, Object> addVague() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", "add");
        m.put("newName", "咖啡馆");
        m.put("needChoice", true);
        m.put("placeQuery", "第二天太赶了，把故宫删了，再加个咖啡馆");
        m.put("summary", "新增 咖啡馆");
        return m;
    }

    private static Map<String, Object> addReal() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", "add");
        m.put("newName", "天坛");
        m.put("summary", "新增 天坛");
        return m;
    }

    private static Map<String, Object> action(String name) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", name);
        m.put("summary", "执行 " + name);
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
        acts.add(Map.of("day", 2, "poi_name", "故宫"));
        acts.add(Map.of("day", 3, "poi_name", "恭王府"));
        v.setActivities(jsonUtils.toJson(acts));
        v.setRoutes("[]");
        return v;
    }
}
