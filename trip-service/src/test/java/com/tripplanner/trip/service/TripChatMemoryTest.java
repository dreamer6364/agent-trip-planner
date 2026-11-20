package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.PlanServiceClient;
import com.tripplanner.trip.entity.AssistantMemory;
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

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 行程助手记忆编排（v1.55.0）。
 *
 * <p>守住四条契约：
 * <ol>
 *   <li>「你记得我改过什么」走确定性记忆回复，不碰意图解析/LLM</li>
 *   <li>「清除记忆」软删除本行程记忆并如实报条数</li>
 *   <li>只有成功落地的改稿才记录动作，失败/诊断不记</li>
 *   <li>最近记忆同时进入改稿解析与闲聊提示词</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripChatMemoryTest {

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

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        service = new TripChatService(tripRepository, versionRepository, chatRepository,
                planServiceClient, alternativeService, assistantInsightService,
                assistantMemoryService, new JsonUtils(mapper));
        when(tripRepository.selectById("t1")).thenReturn(trip());
        when(versionRepository.findById("v1")).thenReturn(version());
        when(assistantMemoryService.promptLines("u1", "t1")).thenReturn(List.of());
    }

    @Test
    @DisplayName("TC-01 问「你记得我改过什么」→ 直接读记忆，不调意图解析/LLM")
    void memoryQuestionAnswersFromMemory() {
        AssistantMemory memory = new AssistantMemory();
        memory.setId("m1");
        memory.setContent("把故宫换成了颐和园");
        when(assistantMemoryService.list("u1", "t1")).thenReturn(List.of(memory));

        TripChatMessage reply = service.send("t1", "u1", "还记得我让你更改了几次行程吗");

        assertTrue(reply.getContent().contains("1 次改动"), reply.getContent());
        assertTrue(reply.getContent().contains("把故宫换成了颐和园"), reply.getContent());
        assertFalse(Boolean.TRUE.equals(reply.getApplied()), "记忆问答不改行程");
        verify(planServiceClient, never()).parseEditIntent(anyString(), anyMap());
        verify(planServiceClient, never()).chat(anyString(), anyMap());
        verify(assistantInsightService, never()).tryAnswer(any(), anyString(), any(), any());
    }

    @Test
    @DisplayName("TC-02 清除记忆 → 软删除并回报条数")
    void clearMemoryCommandClears() {
        when(assistantMemoryService.clear("u1", "t1")).thenReturn(2);

        TripChatMessage reply = service.send("t1", "u1", "清除记忆");

        assertTrue(reply.getContent().contains("2 条"), reply.getContent());
        verify(assistantMemoryService).clear("u1", "t1");
        verify(planServiceClient, never()).parseEditIntent(anyString(), anyMap());
    }

    @Test
    @DisplayName("TC-06 否定清除（不要清除记忆）→ 不软删除并明确告知保留")
    void negatedClearCommandDoesNotClear() {
        TripChatMessage reply = service.send("t1", "u1", "不要清除记忆");

        assertTrue(reply.getContent().contains("保留"), reply.getContent());
        verify(assistantMemoryService, never()).clear(any(), any());
        verify(planServiceClient, never()).parseEditIntent(anyString(), anyMap());
    }

    @Test
    @DisplayName("TC-03 成功改稿 → 记录动作摘要；失败轮不记录")
    void successfulEditRecordsMemory() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("action", "replace",
                        "targetName", "故宫", "newName", "颐和园")));
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(Map.of("success", true, "summary", "把故宫换成了颐和园"));

        service.send("t1", "u1", "把故宫换成颐和园");

        verify(assistantMemoryService).recordAction(
                eq("u1"), eq("t1"), any(), anyMap(),
                argThat(m -> Boolean.TRUE.equals(m.get("success"))));
    }

    @Test
    @DisplayName("TC-04 落地失败 → 不写记忆")
    void failedEditDoesNotRecordMemory() {
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("action", "remove", "targetName", "不存在")));
        when(alternativeService.applyEditIntent(anyString(), anyString(), any()))
                .thenReturn(Map.of("success", false, "message", "行程里没有找到「不存在」"));

        service.send("t1", "u1", "删掉不存在");

        verify(assistantMemoryService, never()).recordAction(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("TC-05 记忆同时进入意图解析与闲聊提示词")
    void memoriesGoIntoBothPrompts() {
        when(assistantMemoryService.promptLines("u1", "t1"))
                .thenReturn(List.of("把故宫换成了颐和园"));
        java.util.Map<String, Object> emptyIntent = new java.util.LinkedHashMap<>();
        emptyIntent.put("action", null);
        when(planServiceClient.parseEditIntent(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(emptyIntent));
        when(planServiceClient.chat(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("reply", "你好")));

        service.send("t1", "u1", "你好");

        ArgumentCaptor<Map> parseCaptor = ArgumentCaptor.forClass(Map.class);
        verify(planServiceClient).parseEditIntent(anyString(), parseCaptor.capture());
        assertTrue(parseCaptor.getValue().get("memories") instanceof List<?>);
        assertTrue(((List<?>) parseCaptor.getValue().get("memories"))
                .contains("把故宫换成了颐和园"));

        ArgumentCaptor<Map> chatCaptor = ArgumentCaptor.forClass(Map.class);
        verify(planServiceClient, times(1)).chat(anyString(), chatCaptor.capture());
        assertTrue(((List<?>) chatCaptor.getValue().get("memories"))
                .contains("把故宫换成了颐和园"));
    }

    private static Trip trip() {
        Trip trip = new Trip();
        trip.setId("t1");
        trip.setUserId("u1");
        trip.setRawInput("北京 3 日游");
        trip.setCurrentVersionId("v1");
        return trip;
    }

    private static TripVersion version() {
        TripVersion version = new TripVersion();
        version.setId("v1");
        version.setActivities("[]");
        return version;
    }
}
