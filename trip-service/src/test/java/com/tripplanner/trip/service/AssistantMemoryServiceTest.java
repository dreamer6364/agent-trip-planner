package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.entity.AssistantMemory;
import com.tripplanner.trip.repository.AssistantMemoryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 动作记忆的写入规则（v1.55.0）。
 */
@ExtendWith(MockitoExtension.class)
class AssistantMemoryServiceTest {

    @Mock
    private AssistantMemoryRepository memoryRepository;

    private AssistantMemoryService service;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        service = new AssistantMemoryService(memoryRepository, new JsonUtils(mapper));
    }

    @Test
    @DisplayName("TC-01 成功落地 → 用 summary 写一条 ACTION 记忆")
    void recordsSuccessfulSummary() {
        service.recordAction("u1", "t1", "msg1",
                Map.of("action", "replace", "targetName", "故宫"),
                Map.of("success", true, "summary", "把故宫换成了颐和园"));

        ArgumentCaptor<AssistantMemory> captor = ArgumentCaptor.forClass(AssistantMemory.class);
        verify(memoryRepository).insert(captor.capture());
        AssistantMemory memory = captor.getValue();
        assertEquals("u1", memory.getUserId());
        assertEquals("t1", memory.getTripId());
        assertEquals("ACTION", memory.getMemoryType());
        assertEquals("把故宫换成了颐和园", memory.getContent());
        assertEquals("msg1", memory.getSourceMessageId());
        assertTrue(memory.getIntentJson().contains("replace"));
    }

    @Test
    @DisplayName("TC-02 失败轮 / 诊断轮 / 待选择轮都不写记忆")
    void skipsNonAppliedResults() {
        service.recordAction("u1", "t1", "msg1",
                Map.of(), Map.of("success", false, "message", "没找到"));
        service.recordAction("u1", "t1", "msg2",
                Map.of(), Map.of("success", true, "diagnosed", true, "summary", "太赶了"));
        service.recordAction("u1", "t1", "msg3",
                Map.of(), Map.of("success", true, "needChoice", true, "summary", "加个咖啡馆"));
        service.recordAction("u1", "t1", "msg4",
                Map.of(), Map.of("success", true, "needFitDecision", true, "summary", "放不下"));

        verify(memoryRepository, never()).insert(any(AssistantMemory.class));
    }

    @Test
    @DisplayName("TC-03 同一条消息重复写入（唯一索引冲突）不影响本轮对话")
    void duplicateInsertIsIgnored() {
        doThrow(new org.springframework.dao.DuplicateKeyException("dup"))
                .when(memoryRepository).insert(any(AssistantMemory.class));

        assertDoesNotThrow(() -> service.recordAction("u1", "t1", "msg1",
                Map.of(), Map.of("success", true, "summary", "把故宫换成了颐和园")));
    }

    @Test
    @DisplayName("TC-04 提示词按时间正序返回，并去重")
    void promptLinesAreChronologicalAndUnique() {
        AssistantMemory newer = memory("把颐和园换成了天坛");
        AssistantMemory older = memory("把故宫换成了颐和园");
        AssistantMemory duplicate = memory("把颐和园换成了天坛");
        when(memoryRepository.findRecentByTrip("u1", "t1", AssistantMemoryService.PROMPT_LIMIT))
                .thenReturn(List.of(newer, older, duplicate));

        List<String> lines = service.promptLines("u1", "t1");

        assertEquals(List.of("把故宫换成了颐和园", "把颐和园换成了天坛"), lines);
    }

    @Test
    @DisplayName("TC-05 清除记忆委托软删除，返回条数")
    void clearDelegatesSoftDelete() {
        when(memoryRepository.softDeleteByTrip("u1", "t1")).thenReturn(3);

        assertEquals(3, service.clear("u1", "t1"));
    }

    private static AssistantMemory memory(String content) {
        AssistantMemory memory = new AssistantMemory();
        memory.setContent(content);
        return memory;
    }
}
