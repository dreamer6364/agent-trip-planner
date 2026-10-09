package com.tripplanner.plan.service;

import com.tripplanner.plan.entity.PlanTask;
import com.tripplanner.plan.repository.PlanTaskRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.kafka.support.Acknowledgment;

import java.util.Map;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-011：plan-service 的事件消费必须覆盖重规划事件
 *
 * <p>worker 修好"真正发 Kafka"之后，若这里仍只认 {@code PLANNING_*}，
 * 重规划任务的完成/失败事件会落进 default 分支 —— 任务永远卡在 running，
 * 用户看不到重规划结果。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PlanEventConsumerReplanTest {

    @Mock
    private PlanTaskRepository taskRepository;

    @Mock
    private PlanTaskService taskService;

    @Mock
    private Acknowledgment ack;

    @InjectMocks
    private PlanEventConsumer consumer;

    private static PlanTask task(String id, int retryCount) {
        PlanTask task = new PlanTask();
        task.setId(id);
        task.setStatus("running");
        task.setRetryCount(retryCount);
        return task;
    }

    @Test
    @DisplayName("TC-01 REPLAN_COMPLETED 必须让任务进入 completed（修复前落进 default 分支）")
    void replanCompleted_shouldMarkCompleted() {
        given(taskRepository.selectById("T1")).willReturn(task("T1", 0));

        consumer.handlePlanningEvent(Map.of(
                "eventType", "REPLAN_COMPLETED",
                "taskId", "T1",
                "resultVersionId", "V9",
                "solverStats", Map.of("algorithm", "LLM")
        ), ack);

        verify(taskService).markCompleted(eq("T1"), eq("V9"), org.mockito.ArgumentMatchers.any());
        verify(ack).acknowledge();
    }

    @Test
    @DisplayName("TC-02 REPLAN_FAILED 必须让任务进入 failed")
    void replanFailed_shouldMarkFailed() {
        given(taskRepository.selectById("T2")).willReturn(task("T2", 0));

        consumer.handlePlanningEvent(Map.of(
                "eventType", "REPLAN_FAILED",
                "taskId", "T2",
                "errorMessage", "求解失败",
                "retryable", false
        ), ack);

        verify(taskService).markFailed("T2", "求解失败");
        verify(ack).acknowledge();
    }

    @Test
    @DisplayName("TC-03 PLANNING_COMPLETED 行为不变（回归）")
    void planningCompleted_shouldStillWork() {
        given(taskRepository.selectById("T3")).willReturn(task("T3", 0));

        consumer.handlePlanningEvent(Map.of(
                "eventType", "PLANNING_COMPLETED",
                "taskId", "T3",
                "resultVersionId", "V1"
        ), ack);

        verify(taskService).markCompleted(eq("T3"), eq("V1"), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("TC-04 事件对应的任务不存在：ack 且不抛异常")
    void missingTask_shouldAcknowledge() {
        given(taskRepository.selectById("NOT-EXIST")).willReturn(null);

        consumer.handlePlanningEvent(Map.of(
                "eventType", "REPLAN_COMPLETED",
                "taskId", "NOT-EXIST"
        ), ack);

        verify(taskService, never()).markCompleted(anyString(), anyString(), org.mockito.ArgumentMatchers.any());
        verify(ack).acknowledge();
    }

    @Test
    @DisplayName("TC-05 未知事件类型：ack，不改动任务状态")
    void unknownEventType_shouldAcknowledgeOnly() {
        given(taskRepository.selectById("T5")).willReturn(task("T5", 0));

        consumer.handlePlanningEvent(Map.of("eventType", "WHATEVER", "taskId", "T5"), ack);

        verify(taskService, never()).markCompleted(anyString(), anyString(), org.mockito.ArgumentMatchers.any());
        verify(taskService, never()).markFailed(anyString(), anyString());
        verify(ack).acknowledge();
    }
}
