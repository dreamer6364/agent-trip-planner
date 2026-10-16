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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 改稿对话落库守卫（v1.41.0 功能 2）。
 *
 * <p>核心要守住的一条：<b>用户说过的话一定会留下</b>。解析会失败、落地会失败、
 * plan-service 会抖，但聊天记录不能因为这些就少一条 —— 用户会遇到
 * "我明明发了，记录里却没有"。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripChatServiceTest {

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

    private TripChatService service;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        service = new TripChatService(tripRepository, versionRepository, chatRepository,
                planServiceClient, alternativeService, new JsonUtils(mapper));
        when(tripRepository.selectById("t1")).thenReturn(trip());
        when(versionRepository.findById("v1")).thenReturn(version());
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(Map.of("success", true, "summary", "把 故宫 换成了 颐和园"));
    }

    @Test
    @DisplayName("TC-01 一轮对话落两条：用户的话 + 助手的回复")
    void sendPersistsBothSides() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("action", "replace",
                        "targetName", "故宫", "newName", "颐和园")));

        service.send("t1", "u1", "把故宫换成颐和园");

        ArgumentCaptor<TripChatMessage> captor = ArgumentCaptor.forClass(TripChatMessage.class);
        verify(chatRepository, times(2)).insert(captor.capture());
        List<TripChatMessage> saved = captor.getAllValues();

        assertEquals("user", saved.get(0).getRole());
        assertEquals("把故宫换成颐和园", saved.get(0).getContent());
        assertEquals("assistant", saved.get(1).getRole());
        assertTrue(saved.get(1).getApplied(), "落地成功应标 applied=true");
        assertNotNull(saved.get(1).getIntentJson(), "意图要留痕，否则排障时看不出是解析错还是落地错");
        assertNotNull(saved.get(1).getResultJson());
    }

    @Test
    @DisplayName("TC-02 解析服务挂了：用户的话照样落库，且不臆造动作去改行程")
    void parseFailureStillPersistsUserMessage() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenThrow(new RuntimeException("plan-service 500"));

        TripChatMessage reply = service.send("t1", "u1", "把故宫换成颐和园");

        assertNotNull(reply, "不能抛异常，要回一条话给用户");
        ArgumentCaptor<TripChatMessage> captor = ArgumentCaptor.forClass(TripChatMessage.class);
        verify(chatRepository, times(2)).insert(captor.capture());
        assertEquals("user", captor.getAllValues().get(0).getRole());
        assertEquals("把故宫换成颐和园", captor.getAllValues().get(0).getContent());

        // 真正属于本服务的契约：解析不出来就别拿一个瞎猜的动作去落地
        ArgumentCaptor<ItineraryEditCommand> cmdCaptor = ArgumentCaptor.forClass(ItineraryEditCommand.class);
        verify(alternativeService).applyEditIntent(anyString(), anyString(), cmdCaptor.capture());
        org.junit.jupiter.api.Assertions.assertNull(cmdCaptor.getValue().getAction(),
                "解析失败时不应臆造一个动作去改行程");
        // 意图里要如实记下"解析服务不可用"
        assertTrue(reply.getIntentJson().contains("不可用"),
                "意图留痕要说清为什么没解析出来: " + reply.getIntentJson());
    }

    @Test
    @DisplayName("TC-03 落地失败（景点不存在）：applied=false 且带原因")
    void applyFailureMarksNotApplied() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("action", "remove", "targetName", "不存在的景点")));
        when(alternativeService.applyEditIntent(anyString(), anyString(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(Map.of("success", false, "message", "行程里没有找到「不存在的景点」"));

        TripChatMessage reply = service.send("t1", "u1", "去掉不存在的景点");

        assertFalse(reply.getApplied());
        assertEquals("行程里没有找到「不存在的景点」", reply.getErrorMsg());
        assertTrue(reply.getContent().contains("换个说法"), "失败时要给用户下一步: " + reply.getContent());
    }

    @Test
    @DisplayName("TC-04 空消息直接拒绝，不落库")
    void blankMessageIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> service.send("t1", "u1", "   "));
        verify(chatRepository, times(0)).insert(any(TripChatMessage.class));
    }

    @Test
    @DisplayName("TC-05 解析请求带上当前活动清单（否则只能靠猜名字定位）")
    void parseRequestCarriesActivities() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("action", "remove", "targetName", "故宫")));

        service.send("t1", "u1", "去掉故宫");

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(planServiceClient).parseEditIntent(anyString(), captor.capture());
        Object acts = captor.getValue().get("activities");
        assertTrue(acts instanceof List, "必须把当前活动清单带给解析服务");
        assertFalse(((List<?>) acts).isEmpty(), "活动清单不能是空的");
        assertEquals("去掉故宫", captor.getValue().get("rawInput"));
    }

    @Test
    @DisplayName("TC-06 历史回放：原样返回仓储的时间正序结果")
    void historyDelegatesToRepository() {
        when(chatRepository.findByTripIdOrderByCreatedAt("t1")).thenReturn(List.of());

        List<TripChatMessage> history = service.history("t1");

        assertNotNull(history);
        verify(chatRepository).findByTripIdOrderByCreatedAt("t1");
    }

    // ==================== 夹具 ====================

    private static Trip trip() {
        Trip t = new Trip();
        t.setId("t1");
        t.setUserId("u1");
        t.setRawInput("北京三日游，想看历史文化");
        t.setCurrentVersionId("v1");
        return t;
    }

    private static TripVersion version() {
        List<Map<String, Object>> acts = new ArrayList<>();
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("poi_name", "故宫");
        a.put("day", 1);
        acts.add(a);
        TripVersion v = new TripVersion();
        v.setId("v1");
        v.setTripId("t1");
        v.setActivities("[{\"poi_name\":\"故宫\",\"day\":1}]");
        return v;
    }
}
