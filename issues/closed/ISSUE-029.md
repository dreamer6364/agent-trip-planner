# ISSUE-029 · Kafka 无死信队列、无重试上限，非网络异常被静默 ack 丢弃

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-029 |
| 优先级 | **P1** |
| 模块 | planning-worker |
| 类型 | 可靠性 |
| 状态 | **CLOSED**（已修复 1.38.29） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复日期 | 2026-10-11 |
| 修复版本 | v1.38.29 |

## 位置

planning-worker/.../config/KafkaConsumerConfig.java:73-82；planning-worker/.../consumer/PlanningJobConsumer.java:147-154、484-489；notification-service/.../consumer/PlanningEventConsumer.java:56-59

## 问题描述

容器工厂未 setCommonErrorHandler、未配置 DLQ/重试模板。isRetryable 只对含 timeout/connection/unavailable 的异常抛给容器（无限重投，毒丸消息永久占满分区）；其余异常直接 ack.acknowledge()，消息彻底消失且无任何死信记录。PlanningEventConsumer 同样是 catch 后不 ack 且无次数上限。

## 代码证据

```
PlanningJobConsumer.java:147-154
  if (isRetryable(e)) { throw e; }     // 无限重投
  else { ack.acknowledge(); }          // 直接丢弃，无 DLQ
PlanningJobConsumer.java:488  msg.contains("timeout") || "connection" || "unavailable"
PlanningEventConsumer.java:57-58  log.error(...); // 不 ack，让 Kafka 重试
```

## 影响

规划任务静默消失（无告警、无记录）；或分区被毒丸消息永久占满，该分区后续任务全部阻塞。

## 复现 / 触发条件

构造一条 JSON 解析失败的消息投入 planning.jobs，观察消息被 ack 丢弃且无 DLQ 记录

## 修复记录（1.38.29）

1) common-module 新增 `KafkaDlqTopics`（`.DLT` 后缀，运维按 `*.DLT` 就能捞全）、
   `KafkaRetryBackOff`（指数退避 + 次数上限）、`MessageRetryClassifier` +
   `NonRetryableMessageException`（显式标记优先，未标记的默认重试 —— 宁可多试几次，
   不要错杀一条真任务）。三个服务共用，避免"一边重试 3 次、另一边无限重试"。
2) planning-worker `KafkaConsumerConfig`：`deadLetterPublishingRecoverer` +
   `kafkaCommonErrorHandler`（`DefaultErrorHandler`，`setBackOffFunction` 按异常分类
   返回"退避重投"或"一次都不等"），容器工厂 `setCommonErrorHandler`；
   重试次数/间隔走 `kafka.retry.*`，默认 3 次 × 1s/2s/4s。
3) notification-service 新增 `KafkaConsumerConfig`：只声明唯一的 `CommonErrorHandler`
   bean（Boot 的 `KafkaAnnotationDrivenConfiguration` 会自动装到自动配置的容器工厂上，
   yml 里的 ack 模式与并发度继续生效），并补上死信投递用生产者（`acks=all`）。
4) `PlanningJobConsumer` / `ReplanJobConsumer` / `PlanningEventConsumer` 的失败分支
   全部改为原样抛出，不再 `ack.acknowledge()` 丢弃；`job == null`（反序列化失败后
   value 为 null）显式抛 `NonRetryableMessageException`；`eventType` 为空、缺 `userId`
   同样进死信。顺带把 `Map.of("stats", event.get("solverStats"))` 改为 `getOrDefault`
   —— `Map.of` 不接受 null，缺字段会把一个能正常推送的完成事件变成 NPE。

## 验证

- 真实 broker 冒烟（进程内 EmbeddedKafka）：不可重试消息**投递 1 次**即进入 DLQ；
  可重试消息**共 4 次投递**（1 + 3 次重试）后进入 DLQ，不再是无限重投。
- 新增 34 例；common 89/89、auth 94/94、gateway 74/74、notification 36/36、
  trip 149/149、plan 124/124、worker 60/60，BUILD SUCCESS。

## 遗留

- plan-service `PlanEventConsumer` 同类缺陷未修 → **ISSUE-057**。
- 缺 `userId` 的根因在上游 `ProgressPublisher`（**ISSUE-030**），在它修复前
  `planning.events.DLT` 会持续积累事件。
