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
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * ISSUE-011：任务超时补偿
 *
 * <p>此前卡在 running 的任务没有任何兜底 —— worker 不发事件（主问题）、进程被杀、
 * Kafka 消息丢失都会让任务永久停在 running，且没有恢复路径。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PlanningTaskTimeoutWatchdogTest {

    @Mock
    private PlanTaskRepository taskRepository;

    @Mock
    private PlanTaskService taskService;

    @InjectMocks
    private PlanningTaskTimeoutWatchdog watchdog;

    private static PlanTask task(String id, String status) {
        PlanTask task = new PlanTask();
        task.setId(id);
        task.setStatus(status);
        return task;
    }

    @Test
    @DisplayName("TC-01 扫描到卡死任务：逐个标记 failed")
    void stuckTasks_shouldBeMarkedFailed() {
        ReflectionTestUtils.setField(watchdog, "timeoutMinutes", 15);
        ReflectionTestUtils.setField(watchdog, "scanLimit", 100);
        given(taskRepository.findStuckTasks(15, 100))
                .willReturn(List.of(task("T1", "running"), task("T2", "pending")));

        watchdog.markStuckTasksAsFailed();

        verify(taskService).markFailed(org.mockito.ArgumentMatchers.eq("T1"), anyString());
        verify(taskService).markFailed(org.mockito.ArgumentMatchers.eq("T2"), anyString());
    }

    @Test
    @DisplayName("TC-02 没有卡死任务：不调用任何更新")
    void noStuckTasks_shouldDoNothing() {
        ReflectionTestUtils.setField(watchdog, "timeoutMinutes", 15);
        ReflectionTestUtils.setField(watchdog, "scanLimit", 100);
        given(taskRepository.findStuckTasks(15, 100)).willReturn(List.of());

        watchdog.markStuckTasksAsFailed();

        verifyNoInteractions(taskService);
    }

    @Test
    @DisplayName("TC-03 查询抛异常（数据库不可用）：只记录不抛出，调度线程不被打挂")
    void repositoryFailure_shouldNotPropagate() {
        ReflectionTestUtils.setField(watchdog, "timeoutMinutes", 15);
        ReflectionTestUtils.setField(watchdog, "scanLimit", 100);
        given(taskRepository.findStuckTasks(15, 100)).willThrow(new IllegalStateException("连接中断"));

        watchdog.markStuckTasksAsFailed();

        verifyNoInteractions(taskService);
    }

    @Test
    @DisplayName("TC-04 单个任务标记失败时抛异常：不中断整批扫描")
    void singleFailure_shouldNotStopBatch() {
        ReflectionTestUtils.setField(watchdog, "timeoutMinutes", 15);
        ReflectionTestUtils.setField(watchdog, "scanLimit", 100);
        given(taskRepository.findStuckTasks(15, 100))
                .willReturn(List.of(task("T1", "running"), task("T2", "running")));
        org.mockito.BDDMockito.willThrow(new IllegalStateException("更新失败"))
                .given(taskService).markFailed(org.mockito.ArgumentMatchers.eq("T1"), anyString());

        watchdog.markStuckTasksAsFailed();

        verify(taskService).markFailed(org.mockito.ArgumentMatchers.eq("T2"), anyString());
    }

    @Test
    @DisplayName("TC-05 终态任务（completed/failed）不参与扫描（由 SQL 的 status 条件保证）")
    void query_shouldOnlyTargetNonTerminalStatus() {
        ReflectionTestUtils.setField(watchdog, "timeoutMinutes", 30);
        ReflectionTestUtils.setField(watchdog, "scanLimit", 50);

        watchdog.markStuckTasksAsFailed();

        verify(taskRepository).findStuckTasks(30, 50);
        verify(taskService, never()).markFailed(anyString(), anyString());
    }
}
