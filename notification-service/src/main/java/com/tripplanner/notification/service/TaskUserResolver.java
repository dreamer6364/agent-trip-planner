package com.tripplanner.notification.service;

import com.tripplanner.common.messaging.PlanningTaskKeys;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

/**
 * 按 taskId 反查任务归属用户（ISSUE-030 的兜底路径）。
 *
 * <p>进度消息里带着 userId 是<b>主路径</b>；本类是主路径失效时的兜底：
 * 上游某天漏传 userId 时，只要同一任务的任意一条消息曾经带上过它，后续消息就还能路由到正确的用户，
 * 不至于让整条推送链路再次静默归零。</p>
 *
 * <h3>为什么只在本服务的 Redis 里记，不去读 planning-worker 写的那份</h3>
 * <p>planning-worker 也会按同一个键写一份 {@code taskId → userId} 映射，但两个服务
 * 连的 Redis database 不同（worker 用 3，本服务实际用 0），跨库读取永远读不到 ——
 * 那是另一个独立缺陷，已另立 issue。这里只维护"本服务自己看到过的"映射：
 * 写入方与读取方是同一个库，闭环、可验证，不依赖任何跨服务配置对齐。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TaskUserResolver {

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 记下任务归属（收到带 userId 的消息时调用）。写失败只记日志 —— 兜底数据不该影响主流程。
     */
    public void remember(String taskId, String userId) {
        if (taskId == null || taskId.isBlank() || userId == null || userId.isBlank()) {
            return;
        }
        try {
            stringRedisTemplate.opsForValue().set(PlanningTaskKeys.taskUserKey(taskId), userId,
                    PlanningTaskKeys.TASK_USER_TTL_HOURS, TimeUnit.HOURS);
        } catch (Exception e) {
            log.warn("记录 taskId→userId 失败（不影响本次推送）: taskId={}, error={}", taskId, e.getMessage());
        }
    }

    /**
     * 反查归属用户。
     *
     * @return userId；查不到返回 null（调用方应显式记录并丢弃该消息）
     */
    public String resolve(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return null;
        }
        try {
            String userId = stringRedisTemplate.opsForValue().get(PlanningTaskKeys.taskUserKey(taskId));
            if (userId == null || userId.isBlank()) {
                return null;
            }
            return userId.trim();
        } catch (Exception e) {
            log.warn("反查 taskId→userId 失败: taskId={}, error={}", taskId, e.getMessage());
            return null;
        }
    }
}
