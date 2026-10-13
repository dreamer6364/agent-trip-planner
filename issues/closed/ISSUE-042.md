# ISSUE-042 · TripMap 大行程下串行 POI 补全 + N-1 次路径规划，界面卡死并打爆后端

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-042 |
| 优先级 | **P1** |
| 模块 | frontend-new |
| 类型 | 前端-性能 |
| 状态 | **CLOSED**（已修复，v1.38.42） |
| 发现日期 | 2026-10-08 |
| 修复日期 | 2026-10-13 |
| 发现人 | 测试 |
| 修复人 | 开发 |

## 位置

frontend-new/src/components/map/TripMap.vue:240-285、287-340、865-881

## 问题描述

缺坐标的活动用 for + await 逐个串行调用高德 POI 搜索；每两个相邻活动发一次路径规划，N 个活动 = N-1 个并发请求；watch activities deep:true 一变就整套重跑（resolveGeo → loadRealRoutes + fillMissingCoordsByPlace）。

## 代码证据

```
TripMap.vue:256-277  for (const activity of missing) { await new Promise(...) }  // 串行
TripMap.vue:299-333  for (let i=0; i<acts.length-1; i++) pairs.push(...); await Promise.all(...)
TripMap.vue:865-881  watch(() => props.activities, async () => { await resolveGeo(); await fillMissingCoordsByPlace() }, { deep: true })
```

## 影响

大行程首屏数十秒加载、切换视图卡顿甚至短暂无响应；后端 /api/plan/map/route 被打爆（无限额流/并发控制）。

## 复现 / 触发条件

打开一个 5 天 30+ 活动且部分坐标缺失的行程详情，观察 Network 请求数与主线程阻塞

## 修复建议

1) POI 补全改为有限并发（如 p-limit 并发 3）+ 结果缓存；
2) 路径规划增加并发上限与请求去重/缓存；
3) watcher 改为防抖 + 只在 activities 引用/长度变化时重跑，避免 deep 触发；
4) 后端 /api/plan/map/route 增加限流与服务端缓存。

---

# 修复记录（v1.38.42）

前端三条建议全部采纳；第 4 条（后端限流/缓存）经核对**已存在**，无需新增，详见第五节。

## 一、POI 兜底补全：串行 → 有限并发 + 去重 + 缓存

`fillMissingCoordsByPlace` 原来是 `for (const activity of missing) { await new Promise(...) }`，
30 个缺坐标活动就是 30 次串行 RTT。现在分三步：

1. **按查询名聚合成 `jobs`**：同名活动（行程里重复出现的 POI）只发一次请求；
2. **缓存命中直接回填**：`poiCoordCache.get(key)` 命中就 `applyTo`，一次请求都不发；
3. **有限并发搜索**：`mapWithConcurrency(pending, POI_CONCURRENCY=3, job => searchPoiCoord(...))`，
   结果写回 `poiCoordCache` 并回填到该查询名下的**所有**活动。

顺带修掉一个 issue 未提及的挂死风险：高德 JS SDK 的 `PlaceSearch.search` 在鉴权失败 /
网络异常时**可能永不触发回调**，旧写法的 `new Promise` 会永久 pending，
整个补全流水线卡住（界面一直转圈，`.finally` 也不会执行）。新增 `searchPoiCoord`
包一层 8s 超时兜底，`done()` 幂等 + `clearTimeout`。

另外补了 `poiToken`：新一轮开始后旧一轮的搜索结果不再回填（`if (token !== poiToken) return false`），
避免快速切换行程时旧结果覆盖新行程。

## 二、路径规划：Promise.all 全发 → 并发上限 + 段去重 + 段缓存

`loadRealRoutes` 原来 `await Promise.all(pairs.map(...))`，N 个活动 = N-1 个并发请求。现在：

- 每段先算 `routeSegmentKey(a, b, mode)`（坐标量化到 1e-5 ≈ 1 米，出行方式归一
  `Walk/walking → walk`），命中 `routeLineCache` 就直接 `routePolylines.value.set(pair.key, cached)`；
- 未命中的按 `segKey` 去重（往返行程的 `A→B` 出现两次只请求一次），
  再交给 `mapWithConcurrency(pending, ROUTE_CONCURRENCY=3, ...)`；
- 拿到 polyline 后写回 `routeLineCache`，并回填到**所有相同 segKey 的下标**。

**量化是必要的**：不加量化时 `30.5728001` 与 `30.5728` 是两个键，
同一趟行程反复打开会 100% miss，缓存等于没有。

## 三、watcher：deep:true → 指纹比对 + 防抖

`watch(() => props.activities, ..., { deep: true })` 的问题是"引用变了"被当成"内容变了"：
父组件每次 `fetchTrip` 都是新数组、新对象，评分四舍五入也会触发整套重算。

改为 `watch(() => activitySignature(props.activities), ...)`：

- 指纹只含 `id / seq / poiName / lat / lng`，评分、临时字段变化**不触发**；
- 命中后 `if (sig === activitySig) return` 短路，`onMounted` 初始化基线指纹；
- 再经 `createDebouncedRunner(300ms)` 合并，连续变更只跑最后一次；
- 重算流水线抽成 `refreshForActivities()`（地理编码 → 重绘 → POI 兜底）；
- `onUnmounted` 调 `geoRunner.cancel()`，不留定时器（与 ISSUE-050 同类）。

## 四、新增 `frontend-new/src/utils/mapPerf.ts`

全部是不依赖 Vue 的纯函数，便于守卫脚本用 esbuild 直接构建执行：

| 导出 | 作用 |
|------|------|
| `mapWithConcurrency(items, limit, worker)` | 有限并发映射，**保序**返回，失败项为 `null`，单任务失败不影响其它 |
| `BoundedCache<V>` | FIFO 有界缓存（默认 500 条），防止跨行程无限膨胀 |
| `poiCacheKey` / `poiCoordCache` | POI 查询键（城市 + 查询名，trim + lower）与模块级缓存 |
| `routeSegmentKey` / `normalizeRouteMode` / `routeLineCache` | 路段键与 polyline 缓存 |
| `activitySignature` | 活动指纹，替代 `deep: true` |
| `createDebouncedRunner` | 防抖调度器，`cancel()` 可取消 |

## 五、关于建议 4（后端限流与服务端缓存）

核对 `plan-service` 后确认**已具备，不需要新增**：

- `RouteService.route()` 已有 Redis 缓存（`route:` 前缀，TTL 7 天，仅缓存成功结果）；
- `throttleAmap()` 已是实例级全局限速（每请求间隔 ≥ 200ms，`synchronized` 分配时间槽）。

反倒是这条限速解释了为什么前端的 29 并发请求特别致命：它们在后端被串行化成
≥ 5.8s，期间一直占着线程。因此**前端收敛并发才是本 issue 的正解**，
后端限速保持不变。

（另注：`MapTestController` 对 `body.get("originLat")` 直接强转 `Number`，
缺字段时会 NPE —— 属于 ISSUE-045 的"异常响应下 NPE"范畴，不在本 issue 处理。）

## 六、验证

新增 `scripts/verify-tripmap-throttle.mjs`（27 项）：

- **行为测试（16 项，构建真实 `utils/mapPerf.ts` 执行）**：30 任务峰值并发 ≤ 3 且 > 1
  （防退化成串行）、结果保序、失败隔离、limit 非法与空输入不崩、
  并发确实比串行快（30×20ms 任务 < 450ms 阈值）、段键量化/方向/出行方式归一、
  缓存有界淘汰、指纹对无关字段稳定、防抖合并与取消、POI 键区分城市忽略大小写、
  30 活动 POI 模拟（12 个缺坐标 → 4 次请求）、30 活动路径模拟（首轮 29 次 / 峰值 ≤ 3 → 二轮 0 次）。
- **契约测试（11 项，扫 `TripMap.vue` 源码）**：导入工具、POI 不再串行、
  POI 走 `mapWithConcurrency(pending, POI_CONCURRENCY`、POI 缓存双向、
  `searchPoiCoord` 有超时兜底、路径不再 `Promise.all(pairs.map`、
  路径有 segKey + unique + 双向缓存、watcher 无 `deep: true` 且有指纹短路、
  走 `geoRunner.schedule` 防抖、卸载 `cancel()`、并发常量为 1..8 的有限正整数。

**反向验证**：`git checkout HEAD -- TripMap.vue` 后 **10 项契约测试全部变红**
（`未引用 utils/mapPerf`、`仍在用 for + await new Promise 串行搜 POI`、
`仍在用 Promise.all(pairs.map(...))`、`未找到基于 activitySignature 的 watcher`、
`未创建防抖调度器` 等），行为测试 17 项仍绿（新模块不受影响）—— 说明红的是
TripMap 的修复本身而不是脚本写错。恢复后 **27/27 全绿**。

前端 `npm run build`（`vue-tsc --noEmit` + `vite build`）通过，产物已 robocopy 到
`gateway/src/main/resources/static`。全仓 `mvn -B clean test`：**BUILD SUCCESS，744 全绿**
（本次未改后端代码，基线不变）。

## 七、遗留

1. 并发上限（POI 3 / ROUTE 3）是按高德免费版 QPS 估的保守值，未做真实大行程压测标定；
   若后续发现首屏仍偏慢，应优先调这两个常量而不是绕过并发控制。
2. `poiCoordCache` / `routeLineCache` 是模块级（跨组件实例、跨行程）共享，
   容量 500 条 FIFO；同一会话内反复切换大量不同行程时会有淘汰，属预期行为。
3. 未做真实浏览器大行程演练（需要能访问高德 Web 服务的环境）；
   本轮验证是单元级（真实执行 `mapPerf.ts`）+ 源码契约级。
4. `props.routes` 的 watcher 仍是 `deep: true`，但它只调 `addPolylines()`（纯本地重绘、
   不发请求），暂不处理；若后续 routes 数组变大可一并收口。
