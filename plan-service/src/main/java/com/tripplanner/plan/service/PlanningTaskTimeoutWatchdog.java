package com.tripplanner.plan.service;

import com.tripplanner.plan.entity.PlanTask;
import com.tripplanner.plan.repository.PlanTaskRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 规划任务超时补偿（ISSUE-011）
 *
 * <p>任务卡死在 running 此前没有任何兜底：worker 成功/失败事件都不发 Kafka（本 issue 的主问题），
 * worker 进程被杀、Kafka 消息丢失、或下游长时间无响应时，任务会永远停在 running，
 * 前端进度条不动且没有任何恢复路径。这里做最后一道补偿。</p>
 *
 * <p>判定口径：状态为 pending / running，且 {@code COALESCE(updated_at, created_at)} 早于
 * {@code now - timeoutMinutes}。ISSUE-013 补上 updated_at 后改用最后更新时间 —— 仍在推进的任务
 * 每次 updateProgress 都会刷新它，不会被误判；pending 任务的 updated_at 等于 created_at，
 * 因此"消息丢失、连 running 都进不去"的场景照样能扫到（这也是不能只看 started_at 的原因）。</p>
 *
 * @author TripForge Team
 * @since 1.38.11
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PlanningTaskTimeoutWatchdog {

    private final PlanTaskRepository taskRepository;
    private final PlanTaskService taskService;

    /** 超过该分钟数仍未终态即判定为卡死 */
    @Value("${planning.task.timeout-minutes:15}")
    private int timeoutMinutes;

    /** 单次扫描处理上限，避免大批量更新拖慢调度线程 */
    @Value("${planning.task.timeout-scan-limit:100}")
    private int scanLimit;

    @Scheduled(fixedDelayString = "${planning.task.timeout-scan-delay-ms:300000}")
    public void markStuckTasksAsFailed() {
        List<PlanTask> stuck;
        try {
            stuck = taskRepository.findStuckTasks(timeoutMinutes, scanLimit);
        } catch (Exception e) {
            log.error("扫描超时任务失败（数据库不可用？）: {}", e.getMessage());
            return;
        }
        if (stuck == null || stuck.isEmpty()) {
            return;
        }

        int marked = 0;
        for (PlanTask task : stuck) {
            try {
                taskService.markFailed(task.getId(),
                        "规划超时：任务在 " + timeoutMinutes + " 分钟内未进入终态，已由超时补偿标记为失败");
                marked++;
                log.warn("超时任务已标记失败: taskId={}, tripId={}, status={}, createdAt={}",
                        task.getId(), task.getTripId(), task.getStatus(), task.getCreatedAt());
            } catch (Exception e) {
                log.error("标记超时任务失败: taskId={}, error={}", task.getId(), e.getMessage());
            }
        }
        if (marked > 0) {
            log.warn("超时补偿完成: 扫描到 {} 个卡死任务，成功标记 {} 个", stuck.size(), marked);
        }
    }
}
