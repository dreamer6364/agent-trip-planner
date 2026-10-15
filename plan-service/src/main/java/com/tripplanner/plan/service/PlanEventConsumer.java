package com.tripplanner.plan.service;

import com.tripplanner.common.messaging.MessageRetryClassifier;
import com.tripplanner.common.messaging.NonRetryableMessageException;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.plan.entity.PlanTask;
import com.tripplanner.plan.repository.PlanTaskRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 规划事件消费者
 * 消费 planning.events (完成/失败事件)
 *
 * <p>ISSUE-057（1.38.57）：与 ISSUE-029 完全同类的缺陷，只是换了个服务 ——
 * ISSUE-029 修的是 planning-worker 与 notification-service，这条链路仍是原样：
 * {@code catch} 里只打一行日志、不 ack，注释写着“让 Kafka 重试”，
 * 而本服务当时<b>没有配任何容器错误处理器</b> —— 既没有重试次数上限也没有死信主题。
 * 结果只有两种：容器把消息无限重投（一条毒丸把分区堵死），
 * 或者异常被吞、offset 悬空，重平衡后又被捞一次，然后不了了之。
 * 无论哪种，{@code planning_tasks} 的状态机都停在 RUNNING，前端进度条一直转，
 * 失败原因只存在于一行日志里，无法重放。</p>
 *
 * <p>现在消费端只做三件事：判断这条消息值不值得重试、处理、ack。
 * 失败一律原样抛给容器错误处理器（见 {@code KafkaConsumerConfig#kafkaCommonErrorHandler}），
 * 由它决定退避重投（最多 {@code kafka.retry.max-retries} 次）还是投递
 * {@code planning.events.DLT}。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PlanEventConsumer {

    private final PlanTaskRepository taskRepository;
    private final PlanTaskService taskService;
    private final JsonUtils jsonUtils;

    @KafkaListener(topics = "planning.events", groupId = "plan-service-events-group")
    public void handlePlanningEvent(Map<String, Object> event, Acknowledgment ack) {
        try {
            // ISSUE-057：反序列化失败时 ErrorHandlingDeserializer 会把 value 置为 null；
            // eventType / taskId 缺失则无法路由、无法定位任务。三者重投多少次结果都一样，
            // 应当一步进死信 —— 修复前 switch(null) 直接 NPE，被下面的 catch 吞掉后无影无踪。
            if (event == null || event.isEmpty()) {
                throw new NonRetryableMessageException(
                        "规划事件为空或反序列化失败（topic=planning.events），无法处理，转入死信队列");
            }

            String eventType = (String) event.get("eventType"); // PLANNING_COMPLETED, PLANNING_FAILED
            if (eventType == null || eventType.isBlank()) {
                throw new NonRetryableMessageException(
                        "规划事件缺少 eventType，无法路由（taskId=" + event.get("taskId") + "），转入死信队列");
            }

            String taskId = (String) event.get("taskId");
            if (taskId == null || taskId.isBlank()) {
                throw new NonRetryableMessageException(
                        "规划事件缺少 taskId（eventType=" + eventType + "），无法定位任务，转入死信队列");
            }

            log.info("收到规划事件: eventType={}, taskId={}", eventType, taskId);

            PlanTask task = taskRepository.selectById(taskId);
            if (task == null) {
                log.warn("事件对应的任务不存在: taskId={}", taskId);
                ack.acknowledge();
                return;
            }

            // ISSUE-011：重规划事件此前未纳入处理 —— worker 修好真正发 Kafka 之后，
            // 若这里仍只认 PLANNING_*，重规划任务会一直卡在 running（终端收不到完成态）
            switch (eventType) {
                case "PLANNING_COMPLETED", "REPLAN_COMPLETED" -> {
                    String resultVersionId = (String) event.get("resultVersionId");
                    @SuppressWarnings("unchecked")
                    Map<String, Object> solverStats = (Map<String, Object>) event.get("solverStats");
                    taskService.markCompleted(taskId, resultVersionId, solverStats);
                }
                case "PLANNING_FAILED", "REPLAN_FAILED" -> {
                    String error = (String) event.get("errorMessage");
                    boolean retryable = Boolean.TRUE.equals(event.get("retryable"));
                    taskService.markFailed(taskId, error);
                    if (retryable && task.getRetryCount() < 3) {
                        taskService.incrementRetryAndReset(taskId);
                    }
                }
                default -> log.warn("未知事件类型: {}", eventType);
            }

            ack.acknowledge();
        } catch (Exception e) {
            // ISSUE-057：异常不再吞掉。抛给容器错误处理器后 —— 可重试的退避重投
            // 最多 kafka.retry.max-retries 次，不可重试的直接投 planning.events.DLT。
            // 修复前这里只有一行 log.error + “让 Kafka 重试”的注释：既无上限也无死信，
            // 消息等于消失。
            log.error("处理规划事件失败: retryable={}, error={}",
                    MessageRetryClassifier.isRetryable(e), e.getMessage(), e);
            throw e;
        }
    }

    @KafkaListener(topics = "planning.jobs", groupId = "plan-service-jobs-group")
    public void handlePlanningJob(Map<String, Object> job, Acknowledgment ack) {
        // 这个消费者主要由 Planning Worker 使用
        // Plan Service 这里不处理，仅作记录
        //
        // ISSUE-057：修复前无条件 job.get("taskId") —— 反序列化失败时 ErrorHandlingDeserializer
        // 把 value 置为 null，这里直接 NPE。而这个监听器当时没有错误处理器，
        // 容器记一行日志后就跳过：坏消息既没留痕、也没人知道，与事件消费者的病根同源
        // （一处主犯通常意味着同一写法还有别处，这里就是另一处）。
        // 现在先判空：坏消息一步进死信，正常消息照旧只记录 + ack。
        if (job == null) {
            throw new NonRetryableMessageException(
                    "规划任务为空或反序列化失败（topic=planning.jobs），无法记录，转入死信队列");
        }
        log.debug("Plan Service 收到规划任务 (仅记录): taskId={}", job.get("taskId"));
        ack.acknowledge();
    }
}
