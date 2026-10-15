# ISSUE-057 · plan-service 事件/任务消费同样是「catch 吞异常 + 无重试上限 + 无死信」

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-057 |
| 优先级 | **P1** |
| 模块 | plan-service |
| 类型 | 可靠性 |
| 状态 | **CLOSED**（已修复 · v1.38.57 · 2026-10-15） |
| 发现日期 | 2026-10-11 |
| 发现人 | 测试（修 ISSUE-029 时连带发现） |
| 修复人 | 开发 |
| 复核 | 测试（守卫 20 项全绿 + 两级反向验证） |

## 位置（原）

- `plan-service/.../service/PlanEventConsumer.java:62-66`（`handlePlanningEvent` 的 catch）、:44（`switch (eventType)`）、:73（`job.get("taskId")`）
- `plan-service/.../config/KafkaConsumerConfig.java:57-86`（两个容器工厂，均无错误处理器）

## 问题描述（原始）

与 ISSUE-029 完全同类的缺陷，只是换了个服务：

1. `handlePlanningEvent` 的 `catch (Exception e)` 里只有一行 `log.error`，注释写着
   "不 ack，让 Kafka 重试" —— 但 plan-service 没有配任何容器错误处理器，既没有重试次数
   上限也没有死信主题，失败的事件就此消失，任务状态机永远停在 RUNNING；
2. `switch (eventType)` 遇到 null 直接 NPE，同样被这个 catch 吞掉；
3. `handlePlanningJob` 在 `job` 为 null（反序列化失败）时 `job.get("taskId")` 直接 NPE ——
   规划任务的"记录"消费者自己会炸。

ISSUE-029 只修了 planning-worker 与 notification-service（按 issue 原文的范围），
plan-service 这条链路仍是原样。

## 根因分析

### 1) "让 Kafka 重试"是一句空话

注释假设了"抛回去就会被妥善重试"，但重试次数、退避间隔、失败终点这三件事都得由
**容器错误处理器**定义。没有它，容器默认行为是无限重投 —— 一条毒丸消息能把整个分区
堵死（该分区后续所有任务一起卡住）；而异常被 `catch` 吞掉后 offset 悬空，重平衡后又被
捞出来一次，然后不了了之。两种下场都没有死信，消息等于消失。

### 2) 定义了 bean 不等于装上了容器（本 issue 最关键的一条）

本服务的两个容器工厂都是自己 `new` 出来的：

```java
@Bean
public ConcurrentKafkaListenerContainerFactory<String, Object> kafkaListenerContainerFactory() {
    ...                                   // ← 没有 setCommonErrorHandler
}
```

工厂的 bean 名字与 Boot 自动配置的 `kafkaListenerContainerFactory` 同名，因此 Boot 的
`@ConditionalOnMissingBean(name = ...)` 会退让 —— 但也正因如此，**Boot 只会把
`CommonErrorHandler` bean 装配到它自己造的工厂上**，自定义工厂必须手动装配。

这是"配了一整套死信却依然无声无息"的典型成因：yml、bean 定义、死信投递器一应俱全，
少一行 `factory.setCommonErrorHandler(...)` 就全部落空。

### 3) 结构性坏消息被当成抖动

反序列化失败（`ErrorHandlingDeserializer` 把 value 置为 null）、`eventType` 缺失、
`taskId` 缺失 —— 这三类重投一万次还是同一句报错，却要走完三次指数退避才进死信，
白白占用分区。判定权在**抛出方**（谁抛出谁知道这次失败是不是永久性的），
由它抛 `NonRetryableMessageException` 说清楚。

### 4) 只消费不生产，就没有死信可投

本服务此前没有任何生产者配置（`grep KafkaTemplate plan-service/src/main` 为空集），
死信投递器连发送能力都没有。

### 5) 附带发现：bootstrap 地址读错了 key

yml 里配的是 `spring.kafka.bootstrap-servers`，而 `KafkaConsumerConfig` 读的是
`kafka.bootstrap-servers` —— 这个 key 从未被配置过，地址一直解析成兜底值
`localhost:9092`。消费端碰巧还能跑，但死信生产者一旦连到错误集群，失败消息就真的
查无此人了。

## 修复内容

**`plan-service/.../config/KafkaConsumerConfig.java`**

- 新增 `kafka.retry.*` 四个可配项（默认值与 `@Value` 兜底值、字段初始值三者一致，
  避免"配置漏了就变成 0 次重试"这种静默降级）；
- 新增 `producerFactory`（`acks=all` + `retries=3`）/ `kafkaTemplate` /
  `deadLetterPublishingRecoverer`，死信命名复用 `KafkaDlqTopics`（`planning.events` →
  `planning.events.DLT`，分区沿用原分区）；
- 新增 `kafkaCommonErrorHandler`：`DefaultErrorHandler` + 逐条退避判定
  （可重试 → 指数退避；不可重试 → `KafkaRetryBackOff.NO_RETRY`），`setCommitRecovered(true)`；
- **两个容器工厂都显式 `setCommonErrorHandler`**；
- `bootstrapServers` 改为 `${spring.kafka.bootstrap-servers:${kafka.bootstrap-servers:localhost:9092}}`；
- 三个消费者组字段补上与兜底值一致的字段初始值。

**`plan-service/.../service/PlanEventConsumer.java`**

- `catch` 由「只打一行日志」改为「记录后原样抛出」，日志里带上
  `retryable={}`（取 `MessageRetryClassifier.isRetryable(e)`）；
- 事件体为 null/空、`eventType` 缺失、`taskId` 缺失 → 抛 `NonRetryableMessageException`；
- `handlePlanningJob` 先判空再取字段（原先 `job` 为 null 时 NPE）。

**`plan-service/src/main/resources/application.yml`**：显式声明 `kafka.retry.*`，
让运维一眼看见这个开关存在。

## 守卫与反向验证

**正向**：`plan-service/.../config/KafkaConsumerConfigTest` **11 项** +
`PlanEventConsumerErrorHandlingTest` **9 项**（另 5 项既有重规划用例全部保持绿），共 20 项。

- 重试：默认 3 次后停止，间隔 1s / 2s / 4s；
- 判定：`NonRetryableMessageException` 一次都不等，普通异常退避 3 次；
- 死信：`planning.events` / `planning.jobs` → `*.DLT`，分区沿用；
  用 mock `KafkaTemplate` 真实投递一次并断言载荷原样转发；
- 装配：由工厂 `createListenerContainer(...)` 造出**真实容器**（不启动、不连 Kafka），
  断言 `container.getCommonErrorHandler()` 就是配置的那个 —— 主工厂与 geo 工厂各一条。

**反向验证 A**（`PlanEventConsumer.java` 退回 HEAD 旧实现）→ 消费端**红 6 项**，
配置侧 11 项不受影响：

- `nullEvent_isNonRetryable` / `emptyEvent_isNonRetryable` / `nullEventType_isNonRetryable` /
  `missingTaskId_isNonRetryable` / `retryableFailure_isRethrown` / `nullJob_isNonRetryable`

（配置类整体还原会导致测试编译失败 —— 新增的 `retryBackOff()` / `retryBackOffFunction()` /
`dlqDestinationResolver()` 在 HEAD 版本里不存在。因此配置侧改用语义退化验证。）

**反向验证 B**（配置类语义退化）：

| 退化 | 红 | 取证 |
|---|---|---|
| 两个工厂不装配错误处理器 | 2 | `mainFactoryCarriesErrorHandler` / `geoFactoryCarriesErrorHandler` |
| 忽略不可重试标记，一律退避 | 2 | `nonRetryableGoesStraightToDlq` / `handlerUsesOurBackOffFunction` |
| 死信主题名不套 `.DLT` | 3 | `dlqDestinationKeepsTopicAndPartition` / `jobTopicAlsoHasDlq` / `publishesToDeadLetterTopic` |
| 重试次数不设上限（改 99） | 4 | `retryBackOffIsBounded` / `retryBackOffIsExponential` / `retryableUsesBoundedBackOff` / `handlerUsesOurBackOffFunction` |

恢复后 25/25 全绿；全仓 `mvn -B clean test` **BUILD SUCCESS**。

## 一个值得记的坑

spring-kafka 3.x 移除了 `SimpleKafkaListenerEndpoint`，`DefaultErrorHandler` 也没有
`getBackOffFunction()` 这类 getter。想断言"错误处理器真的装到了容器上"，可行的办法是
用 `mock(KafkaListenerEndpoint.class)`（给 `getTopics()` 与 `getConcurrency()` 打桩）
交给工厂 `createListenerContainer(...)` 造一个真实容器，再断言
`container.getCommonErrorHandler()`。

而"退避函数是不是真挂上了"只能取 `FailedRecordProcessor#userBackOffFunction` 字段
（注意：字段名是 `userBackOffFunction`，不是 `backOffFunction`），然后**拿它重新判一遍
同样的消息**，比对结果 —— 比"是不是同一个对象"这种身份比较更有说服力，后者在装配漏了
的时候照样可能写出恒真的断言。

## 复核结论

"消费失败"原本在 plan-service 侧只有一种归宿：一行日志。现在与另两个服务同口径 ——
重试有上限、不可重试的一步进死信、失败消息本体与异常信息都留在 `*.DLT` 可查可重放；
两个容器工厂都显式装配了错误处理器，并有用例证明"装配"这件事真的发生了。**同意关闭。**

## 遗留

- `notification-service` / `planning-worker` 的 yml 里**没有**显式写 `kafka.retry.*`
  （只用默认值），plan-service 这次写了。三条链路的默认值一致，但显式程度不齐；
  若要统一，给另两个服务补上即可（纯配置，无代码改动）。
- 死信主题 `planning.events.DLT` / `planning.jobs.DLT` / `notification.*.DLT` 需要
  在 Kafka 侧预先创建或开启自动创建；本 issue 未涉及 broker 端配置。
- 目前没有任何消费死信的"人工重放工具"，`KafkaDlqTopics.isDeadLetter()` 是为它预留的。
- 三个消费者仍是 `Map<String, Object>` 入参，字段缺失只能在运行期发现；
  若要前移，需改为强类型 DTO（跨服务契约变更，另开 issue）。
