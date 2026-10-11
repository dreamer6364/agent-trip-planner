# ISSUE-057 · plan-service 事件/任务消费同样是「catch 吞异常 + 无重试上限 + 无死信」

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-057 |
| 优先级 | **P1** |
| 模块 | plan-service |
| 类型 | 可靠性 |
| 状态 | **OPEN**（待修复） |
| 发现日期 | 2026-10-11 |
| 发现人 | 测试（修 ISSUE-029 时连带发现） |

## 位置

plan-service/.../service/PlanEventConsumer.java:62-66（`handlePlanningEvent` 的 catch）、:69-75（`handlePlanningJob`）

## 问题描述

与 ISSUE-029 完全同类的缺陷，只是换了个服务：

1. `handlePlanningEvent` 的 `catch (Exception e)` 里只有一行 `log.error`，注释写着"不 ack，让 Kafka 重试"
   —— 但 plan-service 没有配任何容器错误处理器，既没有重试次数上限也没有死信主题，
   失败的事件就此消失，任务状态机永远停在 RUNNING；
2. `switch (eventType)` 遇到 null 直接 NPE，同样被这个 catch 吞掉；
3. `handlePlanningJob` 在 `job` 为 null（反序列化失败）时 `job.get("taskId")` 直接 NPE ——
   规划任务的"记录"消费者自己会炸。

ISSUE-029 只修了 planning-worker 与 notification-service（按 issue 原文的范围），
plan-service 这条链路仍是原样。

## 代码证据

```
PlanEventConsumer.java:62-66
  } catch (Exception e) {
      log.error("处理规划事件失败: {}", e.getMessage(), e);
      // 不 ack，让 Kafka 重试        ← 没有上限，也没有死信
  }
PlanEventConsumer.java:44   switch (eventType)  // null → NPE
PlanEventConsumer.java:73   job.get("taskId")   // null → NPE
```

## 影响

规划完成/失败事件在 plan-service 侧处理失败时无人知晓：任务卡在 RUNNING，
前端进度条一直转；失败原因只存在于一行日志里，无法重放。

## 复现 / 触发条件

向 planning.events 投一条 `eventType` 为 null 的事件，观察 plan-service 日志出现
NPE 后事件被丢弃、`planning_tasks` 状态不变

## 修复建议

1) 与 ISSUE-029 同构：定义 `CommonErrorHandler` bean（`DefaultErrorHandler` +
   `DeadLetterPublishingRecoverer`），Boot 会自动装到容器工厂上；退避与死信命名复用
   common-module 的 `KafkaRetryBackOff` / `KafkaDlqTopics`，别再各写一份；
2) 消费端不再吞异常：`catch` 里记录后原样抛出，由容器决定重试/死信；
3) `eventType` 为 null、消息体为 null 时抛 `NonRetryableMessageException`，一步进死信；
4) `handlePlanningJob` 先判空再取字段。
