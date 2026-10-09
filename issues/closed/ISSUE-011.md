# ISSUE-011 · 规划完成/失败事件只打日志从不发 Kafka，任务永久卡在 RUNNING

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-011 |
| 优先级 | **P0** |
| 模块 | planning-worker（含 plan-service 配套） |
| 类型 | 功能-阻塞 |
| 状态 | **CLOSED**（已修复并验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发 |
| 修复日期 | 2026-10-09 |
| 修复版本 | 1.38.11 |

## 位置

planning-worker/.../consumer/PlanningJobConsumer.java:499-511；planning-worker/.../consumer/ReplanJobConsumer.java:290-301；
planning-worker/.../service/ProgressPublisher.java:66-87；planning-worker/.../service/ResultPersistService.java:97

## 问题描述

publishCompletedEvent / publishFailedEvent 构造好 event Map 后只执行 log.info，注释写『这里简化』，从未调用 kafkaTemplate。真正会发 Kafka 的是 ProgressPublisher.publishCompletedEvent，但全仓库 grep 确认无人调用；ResultPersistService.updateTaskStatus 同样是未调用的死代码。

## 代码证据（修复前）

```java
// PlanningJobConsumer.java:499-511
private void publishCompletedEvent(String taskId, String tripId, String versionId,
                                   String resultVersionId, Map<String, Object> stats) {
    Map<String, Object> event = Map.of("eventType", "PLANNING_COMPLETED", ...);
    // 发送到 planning.events (通过 KafkaTemplate，这里简化)
    log.info("发布完成事件: {}", event);        // ← 仅日志，kafkaTemplate 从未出现
}
```

## 影响

planning.events 永远为空 → notification-service 收不到完成通知、任务状态机永远停留在 RUNNING，前端进度条不动，且无任何超时补偿机制。这是任务卡死的根因。

## 实际改动

### 1. worker：私有空实现改为委托真实的发布器

```java
// PlanningJobConsumer
private void publishCompletedEvent(String taskId, String tripId, String versionId,
                                   String resultVersionId, Map<String, Object> stats) {
    progressPublisher.publishCompletedEvent(taskId, tripId, versionId, resultVersionId, stats);
}

// ReplanJobConsumer —— 必须显式带 REPLAN_* 类型
private void publishCompletedEvent(String taskId, String tripId, String versionId,
                                   String resultVersionId, Map<String, Object> stats) {
    progressPublisher.publishCompletedEvent(
            ProgressPublisher.REPLAN_COMPLETED, taskId, tripId, versionId, resultVersionId, stats);
}
```

### 2. `ProgressPublisher`：支持事件类型 + 失败不静默

- 新增 `publishCompletedEvent(String eventType, ...)` / `publishFailedEvent(String eventType, ...)` 重载，
  原签名委托到 `PLANNING_COMPLETED` / `PLANNING_FAILED`
- 4 个事件类型常量：`PLANNING_COMPLETED` / `PLANNING_FAILED` / `REPLAN_COMPLETED` / `REPLAN_FAILED`
- `stats` / `error` 为 null 时兜底为空值（`Map.of` 不接受 null，原实现会直接 NPE）
- `kafkaTemplate.send` 抛异常时只记录、不中断主流程 —— 结果已落库，不该因事件发送失败回滚；
  但**失败必须显式打 ERROR 日志**，静默失败正是本 issue 此前"看起来发了、实际没发"的表现形式

### 3. plan-service：补消费 REPLAN_* 事件（原 issue 未提及的连带缺口）

```java
switch (eventType) {
    case "PLANNING_COMPLETED", "REPLAN_COMPLETED" -> { ... markCompleted ... }
    case "PLANNING_FAILED", "REPLAN_FAILED" -> { ... markFailed ... }
    default -> log.warn("未知事件类型: {}", eventType);
}
```

worker 修好"真正发 Kafka"之后，若这里仍只认 `PLANNING_*`，重规划事件会落进 default 分支 —— 任务照样卡在 running。

### 4. 超时补偿 `PlanningTaskTimeoutWatchdog`（issue 建议第 3 点）

- plan-service 新增定时任务，`@EnableScheduling`
- 每 5 分钟扫描 `status IN ('pending','running')` 且 `created_at < now - 15 分钟` 的任务，逐个 `markFailed`
- 阈值 `planning.task.timeout-minutes`、扫描间隔 `planning.task.timeout-scan-delay-ms`、批量上限 `planning.task.timeout-scan-limit` 均可配置
- 查询异常 / 单个任务更新异常都只记录不抛出，避免打挂调度线程

### 未采纳：issue 建议第 2 点"同时调用 updateTaskStatus 落库终态"

`ResultPersistService.updateTaskStatus` 是 HTTP 调 trip-service 的 `/api/internal/planning-tasks/{taskId}/status`，
而该接口是空实现（只 `log.info` 后 return 200）。而 plan-service 的 `PlanEventConsumer` 已经消费事件后
`markCompleted` / `markFailed` 落库 —— **事件一通，终态即通**，再引入 HTTP 双写只会多一个不一致源。

## 验证

| 测试类 | 用例数 | 覆盖 |
|---|---|---|
| `ProgressPublisherEventTest`（worker） | 6 | 完成事件真的进 planning.events / 失败事件同样 / REPLAN_COMPLETED / REPLAN_FAILED / null 参数不 NPE / Kafka 抛异常不中断主流程 |
| `PlanEventConsumerReplanTest`（plan） | 5 | REPLAN_COMPLETED → completed / REPLAN_FAILED → failed / PLANNING_* 回归 / 任务不存在只 ack / 未知类型只 ack |
| `PlanningTaskTimeoutWatchdogTest`（plan） | 5 | 卡死逐个标记 / 无卡死不更新 / 查询异常不抛出 / 单条失败不中断整批 / 只扫非终态 |

合计 **16/16 通过**。

### 端到端说明

本机没有 Kafka 与 LLM 依赖，`planning_tasks` 表为空（`SELECT COUNT(*)` → 0，规划链路从未真正跑通），
因此**无法给出真实链路的 before/after 对照**。证据为：

1. 单元测试断言事件真的 `send` 到了 `planning.events`（修复前的实现连 `kafkaTemplate` 都没引用）；
2. 代码路径审计 —— `grep kafkaTemplate` 现在只有 `ProgressPublisher.send` 一处投递点，
   两个 consumer 的私有实现已全部委托给它，不存在第二条"只打日志"的路径。

## 踩坑记录

- **Spring Kafka 3.x 的 `KafkaTemplate.send` 返回 `CompletableFuture` 而非 `ListenableFuture`**：测试里 stub 时不能用 `SettableListenableFuture`。且 `whenComplete` 里会读 `result.getRecordMetadata()`，stub 必须给真实的 `SendResult`（含 mock 的 `RecordMetadata`），否则 NPE。
- **重规划不能复用 `PLANNING_COMPLETED`**：notification-service 与 plan-service 都按事件类型 switch，混用会让终端通知与状态落库对不上 —— 这是修 worker 时容易顺手改错的地方。
- **`planning_tasks` 没有 `updated_at` 列**（见 ISSUE-013）：超时判定只能用 `created_at`；pending 任务连 `started_at` 都不写，所以 pending 一并纳入扫描。

## 关联

- ISSUE-013（`planning_tasks` 缺 `updated_at` / `retry_count` / `version` 三列）
- ISSUE-016（Kafka 重复消费无幂等 —— 事件真正开始投递后，重复消费问题才会暴露）
