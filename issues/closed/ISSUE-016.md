# ISSUE-016 · Kafka 重复消费无幂等，同一任务产生多份行程版本

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-016 |
| 优先级 | **P0** |
| 模块 | planning-worker / trip-service |
| 类型 | 数据-一致性 |
| 状态 | **CLOSED**（已修复） |
| 发现日期 | 2026-10-08 |
| 修复日期 | 2026-10-09 |
| 修复版本 | 1.38.16 |
| 提交 | 见 `git log --grep ISSUE-016` |

## 位置

planning-worker/.../consumer/PlanningJobConsumer.java:449-451、139；planning-worker/.../service/ResultPersistService.java:76-82；planning-worker/.../config/KafkaConsumerConfig.java:79-80

## 问题描述

每次转换都用 `UUID.randomUUID()` 生成全新活动 ID，落库侧每次都 POST 新建一个版本。`KafkaConsumerConfig` 为 `AckMode.MANUAL_IMMEDIATE`，消费者在 ack 前崩溃/重平衡时 Kafka 会重投同一条消息。全链路无任何 taskId 去重或幂等表。

```java
// PlanningJobConsumer.java:450（修复前）
.id(UUID.randomUUID().toString().replace("-", ""))   // 每次全新 ID
// ResultPersistService.java:77
webClient.post().uri(tripServiceUrl + "/api/internal/trips/{tripId}/versions", tripId)
// KafkaConsumerConfig.java:79-80  concurrency=4, AckMode.MANUAL_IMMEDIATE
```

## 影响

同一 trip 产生多个内容相同、ID 全异的版本；叠加并发消费与重平衡，重复版本持续累积，用户看到一堆重复行程版本。

---

## 根因

三处叠加，缺一不可：

1. **消费侧没有去重**：`manual immediate` ack 的语义就是"业务自己保证幂等"，但消费方法一进来就开工，从不问这个 taskId 是否处理过；
2. **落库侧没有幂等键**：`POST /api/internal/trips/{tripId}/versions` 是纯 INSERT，`version_num = max+1`，调几次就建几个版本；
3. **活动 ID 随机**：即使有去重逻辑，随机 ID 也让"两次结果是否同一份"无从判断，版本 diff / 增量重规划的对位关系全部失效。

## 修复

### 1) worker 侧：以 taskId 为幂等键的"租约 + 完成标记"（新增 `PlanningIdempotencyService`）

```
首次投递   SET planning:idem:{taskId} "RUNNING:{token}" NX EX 15min  → 开工
成功       SET planning:idem:{taskId} "DONE:{versionId}"  EX 24h
重投·已完成 读到 DONE:*     → 跳过 + ack，返回上次的 versionId（连 LLM 都不调）
重投·进行中 读到 RUNNING:*  → 跳过 + ack（卡死的由 PlanningTaskTimeoutWatchdog 兜底，
                              租约到期键自动消失后可再次领取）
失败且可重试 release(token) → 只删自己那把租约，保证 Kafka 重投能真正重试
```

- `PlanningJobConsumer` 与 `ReplanJobConsumer` 都接入（重规划同样是 ack 前崩溃即重投）；
- **Redis 不可用 → fail-open**：幂等降级为"可能重复"，绝不让幂等组件故障停摆整条规划链路。

### 2) 活动 ID 改为内容寻址（新增 `ActivityIds`）

```
id = SHA-256(tripId | day | startMin | name)[:16]  → 32 位十六进制
```

覆盖三处随机 ID：`convertLlmActivities`、`buildActivitiesFromParsed`、
`ItinerarySanitizer.buildMeal`（补出来的午/晚餐）。带 `tripId` 避免不同行程撞 ID。
同一种子两次转换得到同一批 ID，重复消费时的产物逐字节一致。

### 3) trip-service 侧：数据库级最后一道兜底

`ResultPersistService` 把 `taskId` 写进 `solverMeta`；`InternalController.createVersion`
落库前先按 `solver_meta.$.taskId` 查一遍：

```java
String taskId = taskIdOf(body);                       // solverMeta.taskId
if (taskId != null && targetVersionId == null) {      // 原地更新的重规划本就幂等，不走这里
    TripVersion existing = versionRepository.findLatestByTaskId(tripId, taskId);
    if (existing != null) return ok(Map.of("versionId", existing.getId(), ..., "idempotent", true));
}
```

```sql
SELECT * FROM trip_versions
WHERE trip_id = #{tripId}
  AND JSON_UNQUOTE(JSON_EXTRACT(solver_meta, '$.taskId')) = #{taskId}
ORDER BY version_num DESC LIMIT 1
```

无新增列、无迁移（复用既有的 `solver_meta` JSON 列）；`solver_meta` 为 NULL 时
`JSON_EXTRACT` 返回 NULL，不会报错。

**三层防御的关系**：Redis 守卫挡住绝大多数重投（且能省掉一次昂贵的 LLM 调用）；
DB 兜底覆盖 Redis 过期/不可用；确定性 ID 保证即便真的重跑一次，产物也与上次完全相同。

---

## 验证

| 项 | 结果 |
|---|---|
| `PlanningIdempotencyServiceTest` | 9/9（首次领取 / DUPLICATE 带回 versionId / IN_FLIGHT / 只释放自己租约 / **Redis 宕机 fail-open** / taskId 为空放行 / 异常不外抛） |
| `PlanningJobConsumerIdempotencyTest` | 5/5（重复投递不落库、不发完成事件、**连 LLM 都不调用**；IN_FLIGHT 跳过；活动 ID 两次一致且跨行程不撞；补的餐次 ID 同样稳定） |
| `InternalControllerIdempotencyTest` | 4/4（首次新建 / 重投返回已有版本且 `insert` 从未调用 / 无 taskId 行为不变 / 空串 taskId 忽略） |
| 既有回归 | `PlanningJobConsumerLlmFailureTest` 3/3、`PlanningJobConsumerMultiDayTest` 4/4、`ItinerarySanitizerTest` 13/13、`ProgressPublisherEventTest` 6/6 |
| 模块汇总 | planning-worker 40/40、common-module 61/61、trip-service 82/82；全 8 模块 `compile` BUILD SUCCESS |
| 真实库验证 | 造一条 `solver_meta={"taskId":"ISS016-DEMO"}` 的版本 → `findLatestByTaskId` 命中（`matched_version_id` 返回同一行），验证数据已删除；`solver_meta` 为 NULL 时查询返回 0 行且不报错 |

**验证边界（本机不具备的条件）**：无 Kafka、无 Redis 实例，`kill -9` 后重投的完整端到端
（issue 描述的原始复现路径）无法在本机跑；以上为单元级 + 真实 MySQL 上的 SQL 级验证。

## 遗留 / 技术债（未擅自修改，留待确认）

1. **IN_FLIGHT 分支目前是"跳过 + ack"**：若持有租约的实例真的挂了，要等 15 分钟租约到期
   或看门狗（ISSUE-011，15 分钟超时置 failed）才会被处理，不会自动重跑。改成立即重跑需要
   先解决"如何判定原持有者已死"（如心跳续约），本次不做。
2. **`InternalController.updateTaskStatus` 是空实现**（只打日志就 200）：任务状态回写实际
   没有落到任何地方，与本次幂等无关但会让 `planning_tasks.status` 失真，建议单开 issue。
3. **trip-service 的 `createVersion` 幂等依赖 JSON_EXTRACT 全量扫描**（按 trip_id 扫该行程
   全部版本，量级很小）。若将来单行程版本数上量，应改为给 `trip_versions` 加 `task_id` 列 +
   唯一索引（MySQL 唯一索引允许多个 NULL，不影响历史数据）。
