package com.tripplanner.plan.service;

import com.tripplanner.common.messaging.MessageRetryClassifier;
import com.tripplanner.common.messaging.NonRetryableMessageException;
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

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-057：plan-service 的消费端不得再吞异常，坏消息必须一步进死信。
 *
 * <p>修复前 {@code catch (Exception e)} 里只有一行 {@code log.error} 加一句
 * “让 Kafka 重试”的注释 —— 而本服务当时没有容器错误处理器，这条消息既没有重试上限
 * 也没有死信，等于消失；{@code planning_tasks} 状态机停在 RUNNING，前端进度条一直转。</p>
 *
 * <p>断言口径：消费端抛出的异常会被容器错误处理器接走，因此这里断言的是
 * “异常有没有被抛出去”以及“标注为不可重试的坏消息有没有被正确标记”，
 * 而不是断言日志内容 —— 日志证明不了消息有没有归宿。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PlanEventConsumerErrorHandlingTest {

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

    private static Map<String, Object> event(String eventType, String taskId) {
        Map<String, Object> event = new HashMap<>();
        if (eventType != null) {
            event.put("eventType", eventType);
        }
        if (taskId != null) {
            event.put("taskId", taskId);
        }
        return event;
    }

    // ---------------- 事件消费者：坏消息 ----------------

    @Test
    @DisplayName("TC-01 事件体为 null（反序列化失败）→ 抛不可重试异常，且未 ack")
    void nullEvent_isNonRetryable() {
        assertThatThrownBy(() -> consumer.handlePlanningEvent(null, ack))
                .isInstanceOf(NonRetryableMessageException.class)
                .hasMessageContaining("planning.events");

        assertThat(MessageRetryClassifier.isRetryable(new NonRetryableMessageException("x"))).isFalse();
        verify(ack, never()).acknowledge();
    }

    @Test
    @DisplayName("TC-02 事件体为空 Map → 抛不可重试异常")
    void emptyEvent_isNonRetryable() {
        assertThatThrownBy(() -> consumer.handlePlanningEvent(Map.of(), ack))
                .isInstanceOf(NonRetryableMessageException.class);

        verify(ack, never()).acknowledge();
    }

    @Test
    @DisplayName("TC-03 eventType 为 null → 抛不可重试异常（修复前 switch(null) 抛 NPE 被吞掉）")
    void nullEventType_isNonRetryable() {
        given(taskRepository.selectById("T1")).willReturn(task("T1", 0));

        assertThatThrownBy(() -> consumer.handlePlanningEvent(event(null, "T1"), ack))
                .isInstanceOf(NonRetryableMessageException.class)
                .hasMessageContaining("eventType");

        // 坏消息不能落到状态机上
        verify(taskService, never()).markCompleted(anyString(), anyString(), org.mockito.ArgumentMatchers.any());
        verify(taskService, never()).markFailed(anyString(), anyString());
        verify(ack, never()).acknowledge();
    }

    @Test
    @DisplayName("TC-04 taskId 缺失 → 抛不可重试异常，不拿 null 去查库")
    void missingTaskId_isNonRetryable() {
        assertThatThrownBy(() -> consumer.handlePlanningEvent(event("PLANNING_COMPLETED", null), ack))
                .isInstanceOf(NonRetryableMessageException.class)
                .hasMessageContaining("taskId");

        verify(taskRepository, never()).selectById(anyString());
        verify(ack, never()).acknowledge();
    }

    // ---------------- 事件消费者：可重试的失败 ----------------

    @Test
    @DisplayName("TC-05 处理过程中抛出可重试异常 → 原样抛给容器（修复前被 catch 吞掉）")
    void retryableFailure_isRethrown() {
        given(taskRepository.selectById("T1")).willReturn(task("T1", 0));
        IllegalStateException boom = new IllegalStateException("数据库抖动");
        org.mockito.BDDMockito.willThrow(boom).given(taskService)
                .markCompleted(anyString(), anyString(), org.mockito.ArgumentMatchers.any());

        Map<String, Object> evt = event("PLANNING_COMPLETED", "T1");
        evt.put("resultVersionId", "V1");

        assertThatThrownBy(() -> consumer.handlePlanningEvent(evt, ack)).isSameAs(boom);

        assertThat(MessageRetryClassifier.isRetryable(boom)).isTrue();
        verify(ack, never()).acknowledge();
    }

    @Test
    @DisplayName("TC-06 事件对应的任务不存在：ack 且不抛异常（回归，保持原行为）")
    void missingTask_acknowledges() {
        given(taskRepository.selectById("NOT-EXIST")).willReturn(null);

        consumer.handlePlanningEvent(event("PLANNING_COMPLETED", "NOT-EXIST"), ack);

        verify(taskService, never()).markCompleted(anyString(), anyString(), org.mockito.ArgumentMatchers.any());
        verify(ack).acknowledge();
    }

    @Test
    @DisplayName("TC-07 正常完成事件：写状态机并 ack（回归）")
    void happyPath_acknowledges() {
        given(taskRepository.selectById("T7")).willReturn(task("T7", 0));

        Map<String, Object> evt = event("PLANNING_COMPLETED", "T7");
        evt.put("resultVersionId", "V7");

        consumer.handlePlanningEvent(evt, ack);

        verify(taskService).markCompleted(org.mockito.ArgumentMatchers.eq("T7"),
                org.mockito.ArgumentMatchers.eq("V7"), org.mockito.ArgumentMatchers.any());
        verify(ack).acknowledge();
    }

    // ---------------- 任务消费者：先判空 ----------------

    @Test
    @DisplayName("TC-08 job 为 null（反序列化失败）→ 抛不可重试异常（修复前 NPE 后无声无息）")
    void nullJob_isNonRetryable() {
        assertThatThrownBy(() -> consumer.handlePlanningJob(null, ack))
                .isInstanceOf(NonRetryableMessageException.class)
                .hasMessageContaining("planning.jobs");

        verify(ack, never()).acknowledge();
    }

    @Test
    @DisplayName("TC-09 正常任务消息：仅记录 + ack（回归，行为不变）")
    void normalJob_acknowledges() {
        consumer.handlePlanningJob(Map.of("taskId", "T9"), ack);

        verify(ack).acknowledge();
    }
}
