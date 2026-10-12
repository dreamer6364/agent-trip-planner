# ISSUE-032 · GeocodeClient 无界缓存 + 高德调用无超时，worker 存在 OOM 与线程挂起风险

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-032 |
| 优先级 | **P1** |
| 模块 | planning-worker |
| 类型 | 稳定性-性能 |
| 状态 | **CLOSED**（已修复 1.38.32） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复日期 | 2026-10-12 |
| 修复版本 | v1.38.32 |

## 位置

planning-worker/.../client/GeocodeClient.java:35-36、64-70、134、331-337；planning-worker/.../config/KafkaConsumerConfig.java:67

## 问题描述

geocodeCache 与 matrixCache 都是无 TTL、无淘汰、无容量上限的 ConcurrentHashMap。matrixCache 的 key 拼接全部活动 ID，而每次规划都生成全新 UUID（见 ISSUE-016），因此每个任务都产生一个永不复用的新 key，只增不减。同时高德调用 .block() 前没有 .timeout()（对比 InputParsingClient 有 60s/120s 超时）。

## 代码证据

```
GeocodeClient.java:35-36
  private final Map<String, ActivityVar> geocodeCache = new ConcurrentHashMap<>();
  private final Map<String, TravelMatrix> matrixCache = new ConcurrentHashMap<>();
GeocodeClient.java:134  .bodyToMono(Map.class).block();   // 无 .timeout()
GeocodeClient.java:331-337  key 拼接全部活动 ID（每次全新 UUID）
```

## 影响

worker 长期运行内存持续增长直至 OOM；高德侧挂起时消费线程无限阻塞，超过 MAX_POLL_INTERVAL_MS=600000 触发反复重平衡，进而放大 ISSUE-016 的重复消费。

## 复现 / 触发条件

worker 连续处理 100 个任务后观察堆内存；或 mock 高德接口不响应观察线程挂起

## 修复记录（1.38.32）

1) **两个缓存换 Caffeine**（版本由父 pom 的 Spring Boot BOM 管理 ——
   `spring-boot-starter-cache` 只把 Caffeine 列为 optional，不会传递进来，需显式声明）。
   `geocodeCache` 用 `maximumSize`（默认 10000）+ `expireAfterWrite`（24h）；
   `matrixCache` 用 **`maximumWeight` + weigher（权重 = size²）** 按格子数限容
   （默认 25 万格 ≈ 5MB 上界）+ `expireAfterWrite`（6h）。

   为什么不按条目数：`TravelMatrix` 的内存是 O(n²)，一个 100×100 的矩阵和 10×10 的
   矩阵差两个数量级，按条目数限容等于没有上限。

2) **矩阵 key 改为"请求本身"的稳定哈希**（mode + city + 坐标序列，坐标取 6 位小数，
   整体 SHA-256）。此前拼的是活动 id，而 `PlanningOrchestrator:177` 里活动 id 默认是
   `pickStr(m, "id", UUID.randomUUID())` —— 每个任务都是全新 key。
   缓存 key 必须等于"请求的等价类"：决定距离矩阵的只有坐标 + 城市 + 出行方式，
   这些跨任务稳定，重规划同一批 POI 能真正命中。

3) **所有外部调用补 `.timeout()`**：`GeocodeClient` 三处（批量地理编码 15s /
   距离矩阵 30s / 路线详情 15s）+ `ResultPersistService` 三处（30s），
   均可用 `geocode.*` / `trip-service.timeout-seconds` 覆盖。
   降级分支是**既有**的（地理编码用本地估算、矩阵用直线距离、路线详情跳过），
   超时后走的就是它们，不需要新增 `onErrorResume`。

   `ResultPersistService` 的超时字段带默认值（`= 30L`）而非只靠 `@Value` ——
   否则脱离 Spring 直接 new 出来时是 0，一调用就立刻超时。

## 验证

新增 7 例（`GeocodeClientCacheTest`），planning-worker 73/73 通过。

- 用 `WebClient.builder().exchangeFunction(...)` 打桩：不需要网络，也不必 mock 一长串
  流式 API；返回 `Mono.never()` 即真实复现"下游不响应"。
- `matrixCacheHitsWhenOnlyActivityIdsDiffer`：同坐标、仅 id 不同的两个任务，
  下游只被调用 1 次（修复前必然是 2）—— 这条直接对应"命中率恒为 0"的根因。
- `matrixCacheIsBounded` / `geocodeCacheIsBounded`：30 / 40 次写入后条目数回到上限内
  （Caffeine 淘汰是异步的，断言需轮询等待收敛）。
- 三处超时用例在独立守护线程里跑并设截止时间，超时即断言失败。
  **直接在本线程调用的话，超时约束一旦被改坏，测试会永久挂住而不是失败 ——
  那种"红不起来"的守卫等于没有。**
- **已反向验证**：把 key 改回按 id、把 `.timeout()` 摘掉，两个用例立刻变红
  （且是 15 秒内失败，不是挂死）。

## 遗留

- 第 4 条"JVM 堆监控告警"属部署侧事项：actuator/health 已具备，
  堆使用率告警需在监控侧配置，代码侧未改动。
- `matrixCache` 的 TTL（6h）与格子上限（25 万格）是拍的默认值，
  上线后应结合真实堆占用再调。
