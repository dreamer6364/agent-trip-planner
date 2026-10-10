# ISSUE-023 · @Transactional 内做两次同步 LLM 远程调用，长事务占满连接

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-023 |
| 优先级 | **P1** |
| 模块 | trip-service |
| 类型 | 性能-稳定性 |
| 状态 | **CLOSED**（已修复 v1.38.23） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复日期 | 2026-10-10 |
| 修复人 | 开发 |
| 验证人 | 测试 |

## 位置

trip-service/.../service/TripService.java:46、97-282；trip-service/.../config/FeignConfig.java:25-29

## 问题描述

TripService 类级 @Transactional，createTrip 在 tripRepository.insert 时就开启事务，随后串行等待两次 LLM 调用（parseInput + planItinerary），Feign readTimeout 配置为 300s。最坏情况持有数据库连接 10 分钟；网关默认超时 10s 会先熔断，但服务端事务仍在跑。另：catch 分支还往当前工作目录写 agent-fallback-debug.txt，只读文件系统会失败（虽被 catch 吞掉）。

## 代码证据

```
TripService.java:46   @Transactional  // 类级
TripService.java:114  planServiceClient.parseInput(...)
TripService.java:164  planServiceClient.planItinerary(...)
FeignConfig.java:25-29  new Request.Options(10s, 300s, true)
```

## 影响

高并发下数据库连接被长事务占满，其他请求排队超时；整体吞吐随 LLM 延迟线性劣化。

## 复现 / 触发条件

并发 20 个创建行程请求，观察 HikariCP 连接占用与后续请求响应时间

## 修复方案（v1.38.23）

1) **事务边界收窄**（主改动，`TripService`）——移除类级 `@Transactional`，改为按需标注：

| 方法 | 事务 | 理由 |
|------|------|------|
| `createTrip` | **无** | 内含 parseInput + planItinerary 两次串行 LLM 调用 |
| `triggerPlanning` | **无** | 同上（重规划/换版） |
| `listTrips` / `listPublicTrips` | **无** | `enrichAuthorNames` 会调 auth-service Feign |
| `getTrip` / `getByShareToken` | 有 | 纯本地读写（含 viewCount 累加） |
| `updateTrip` / `deleteTrip` | 有 | 单条本地写 |
| `saveActivities` | 有 | 多条语句（版本行 + N 条活动行 + trip 更新）必须原子 |

   每次写操作各自提交：创建行程后 trip 行立刻可见为 `planning`，不再被一个跨越整段 LLM 等待
   的事务锁住连接。附带收益：列表查询不再在事务里等待 auth-service（原先也得持有连接）。

2) **终态不再依赖回滚** —— 新增 `markFailed(trip, cause)`：兜底写 `failed` 状态自身失败时只记
   ERROR 日志，不外抛。原先由类级事务兜底，失败时把最开始插入的 trip 行一并回滚 ——
   用户点了"创建行程"，库里什么都不剩，连失败记录都查不到，也没法重试。

3) **去掉本地调试文件写入** —— `agent-fallback-debug.txt` 一律改为结构化日志
   （`log.error(..., e)` 打完整栈）。原先：只读文件系统必失败且被 `catch(Exception ignored)` 吞掉；
   容器多副本互相看不到；并发写同一文件还会互相截断。同时删除随之失效的 `getStackTrace` 助手。

4) **Feign 超时 300s → 60s，并配置化** —— `FeignConfig` 改为 `@Value`
   （`trip.feign.connect-timeout-ms` / `trip.feign.read-timeout-ms`，默认 10s / 60s，
   字段初始化保证脱离 Spring 容器单测也有安全值），`application.yml` 的 `readTimeout`
   由 180000 同步为 60000，避免 properties 与 `@Bean` 两处配置打架。

## 验证证据

**修复前**（把 `TripService.java` 还原到 HEAD 跑同一批用例，实跑失败）：

```
TripServiceTransactionBoundaryTest.createTrip_llmCallsRunOutsideTransaction
  parseInput 执行时存在活动事务 ==> expected: <false> but was: <true>
TripServiceTransactionBoundaryTest.triggerPlanning_llmCallsRunOutsideTransaction
  重新规划的 parseInput 执行时存在活动事务 ==> expected: <false> but was: <true>
TripServiceTransactionBoundaryTest.listTrips_doesNotWrapAuthFeignCallInTransaction
  列表查询不得在事务里等待 auth-service 远程调用 ==> expected: <false> but was: <true>
TripServiceTransactionBoundaryTest.annotations_areNarrowedDown
  TripService 不得再使用类级 @Transactional ==> was: <@Transactional(propagation=REQUIRED,…)>
FeignTimeoutGuardTest.defaultReadTimeoutIsBounded
  读超时过大（300000ms） ==> expected: <true> but was: <false>
FeignTimeoutGuardTest.timeoutsAreConfigurable
  Could not find field 'connectTimeoutMs'
```

`TripServiceFallbackTerminalStateTest` 修复前 2 例失败，且跑完一次单测就在
`trip-service/` 目录留下 **8311 字节的 `agent-fallback-debug.txt`**（铁证）；
终态写入报错时会 `Unexpected exception thrown: java.lang.RuntimeException: db connection down`
直接变成 500 并回滚掉 trip 行。

**修复后**：新增 11 例全通过（事务边界 5 / Feign 超时 3 / 终态兜底 3），
trip-service **149/149**，全仓库 `test-compile` BUILD SUCCESS。

**运行时冒烟**：真实打包启动 trip-service（8082，连本机 MySQL）——
无 ERROR/Exception 日志，`Started TripServiceApplication in 11.5s`，
`/actuator/health` 返回 `{"status":"UP","components":{"db":{"status":"UP"…}}}`，
`/api/trips/public?page=1&size=5` 正常返回数据（确认移出事务后列表链路仍工作）。

**未做的部分（记技术债）**：建议 2「异步化、创建行程即返回、规划走 Kafka」属于架构改动，
本次未做——`planning-worker` + `planning_tasks` 已具备，可作为后续 ISSUE 单独排期。
网关 10s 熔断先于服务端返回的行为本次也未调整。
