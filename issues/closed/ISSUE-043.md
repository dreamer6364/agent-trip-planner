# ISSUE-043 · 行程列表 N+1 查询，每条行程额外查一次版本

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-043 |
| 优先级 | **P2** |
| 模块 | trip-service |
| 类型 | 性能 |
| 状态 | **CLOSED**（已修复，v1.38.43） |
| 发现日期 | 2026-10-08 |
| 修复日期 | 2026-10-14 |
| 发现人 | 测试 |
| 修复人 | 开发 |

## 位置

trip-service/.../service/TripService.java:314-317、864-898、772

## 问题描述

toResponse 对每条行程调用 enrichListMeta，内部用 versionRepository.findById(trip.getCurrentVersionId()) 查库，并解析大 JSON（activities）。listTrips 与 listPublicTrips 都命中，且 /api/trips/public 免登录。

## 代码证据

```
TripService.java:314-317  List<TripResponse> items = trips.stream().map(this::toResponse).toList();
TripService.java:870  TripVersion version = versionRepository.findById(trip.getCurrentVersionId());  // 循环内查库
```

## 影响

size=20 时 = 1 次列表查询 + 20 次版本查询 + 20 次大 JSON 解析；免登录接口可被放大利用。

## 复现 / 触发条件

GET /api/trips?size=50，观察 SQL 日志条数

## 修复建议

1) 批量查询版本（where id in (...)）后内存映射；
2) 列表响应不返回 activities 全量 JSON，改为仅返回摘要字段（天数/活动数/封面）。

---

# 修复记录（v1.38.43）

两条建议都采纳（第 2 条按"服务端不为列表解析全量 JSON"落地），另有 3 处附带发现。

## 一、批量加载当前版本

新增 `loadCurrentVersions(List<Trip>)`：收集去重后的 `current_version_id`，
一次 `where id in (...)` 拿回全部版本，按 id 建 Map 后传给新的
`toResponse(Trip, TripVersion)` 重载；`listTrips` 与 `listPublicTrips` 各调一次。

- **共享版本只查一次**：3 条行程指向同一版本时，in 参数去重为 1 个；
- **fail-open**：批量查询抛异常时返回空 Map，调用方回退逐条查询并记 WARN ——
  列表功能不能因为一次批量失败整体报错（这一条后来也成了发现实现缺陷的关键，见第四节）。

## 二、只取用得上的三列 + 摘要能不算就不算

- 批量查询显式 `select(id, stats, activities)`，不再 `select *` 把 `routes` /
  `conflicts` / `solver_meta` 一起拖进内存；
- **活动数优先取 `stats.totalActivities`**：列表卡片只要一个数字，
  不必为此把整个 `activities` 反序列化一遍；字段缺失时才回退按 activities 长度实算。
  为此新增 `toIntOrNull()` —— 既有的 `toIntQuiet()` 会把"字段不存在"一律兜成 0，
  用它就会覆盖掉实算出来的活动数；
- **超大行程跳过解析**：单个 `activities` 超过 `MAX_LIST_ACTIVITIES_CHARS`（512KB）
  时不再解析地标，只给活动数 —— 列表不该为一条超长行程付出整页变慢的代价。

关于建议 2「列表不返回全量 activities JSON」：核对后确认列表响应**本来就不含**
activities 字段（`TripResponse` 里只有 `latestVersion`，仅详情路径
`toResponseWithLatestVersion` 才设置），真正的开销在"服务端白白解析一遍"，已按上面两点消除。

## 三、附带发现并修掉的三处（issue 原文未提）

1. **单次详情请求对同一行查了两次**：`toResponseWithLatestVersion` 自己
   `findById(currentVersionId)` 一次，而它调用的 `toResponse` → `enrichListMeta`
   又查了一次同一个 id。现在详情路径先查一次，把结果传给 `toResponse` 复用。
2. **`Map.of().get(null)` 抛 NPE**：草稿行程的 `current_version_id` 为 null 时，
   批量 Map 的 `get(null)` 直接抛 NPE —— **整个列表接口 500**。
   这是写守卫测试时才暴露出来的（"无当前版本的行程"用例），改为调用处显式判空。
3. **空白 id 也会被拿去查库**：`enrichListMeta` 的回退路径只判 `!= null`，
   而 `loadCurrentVersions` 判的是"null 或空白"。口径不一致时，`"  "` 这种脏数据会
   既不在批量结果里、又单独去查一次库。两处统一为"null 或空白"。

## 四、关键实现选择：不用 LambdaQueryWrapper

第一版批量查询写的是：

```java
versionRepository.selectList(new LambdaQueryWrapper<TripVersion>()
        .in(TripVersion::getId, ids)
        .select(TripVersion::getId, TripVersion::getStats, TripVersion::getActivities));
```

**这是错的**，而且是"能编译、能过 code review、只在运行时悄悄失效"的那种错：
方法引用要靠 MyBatis-Plus 的 lambda 缓存（`TableInfo`）解析 `SFunction`，而该缓存
只在 Spring 上下文里由 `MybatisPlusAutoConfiguration` 初始化。拿不到时抛
`can not find lambda cache for this entity [TripVersion]`，**恰好被 fail-open 的
catch 兜住**，于是静默退回逐条查询 —— 这条 N+1 修复就变成了"看环境心情"的行为，
而且没有任何日志说明修复失效了。

第一次跑守卫测试时 7 项失败、`selectList` 一次都没被调用，正是这个原因
（surefire 报告里能看到对应的 WARN）。改为 `QueryWrapper` + 列名常量后，
不再依赖任何运行时元数据，行为在所有环境一致。

列名常量（`VERSION_COL_ID` / `VERSION_COL_STATS` / `VERSION_COL_ACTIVITIES`）
配套加了**对账用例**：反射读取 `TripVersion` 字段上的 `@TableField` / `@TableId`，
断言真实列名与常量一致 —— 手写列名一旦与实体漂移，列表会静默拿到一堆 null，
必须让它在测试里报红。

## 五、验证

新增 `trip-service` 守卫 `TripServiceListQueryCountTest`（**12 项**），
用 Mockito 直接数 repository 的调用次数 —— 断言的是"查询次数"这个事实本身，
而不是某个实现细节：

| 分组 | 用例 |
|------|------|
| 列表不再 N+1 | 20 条行程 = 1 次 `selectList` + 0 次 `findById`（`listTrips` 与 `listPublicTrips` 各一条） |
| 映射正确性 | 两条行程的 city / 活动数 / 地标各自正确，不串味 |
| 去重 | 3 条行程共享 1 个版本 → in 参数为 1 个、SQL 段含 IN |
| fail-open | 批量查询抛异常 → 回退 5 次 `findById`，列表照样返回 5 条 |
| 详情 | 单次 `getTrip` 只查版本 1 次（原先 2 次） |
| 摘要 | stats 优先；stats 缺失回退实算；512KB 以上跳过解析 |
| 不该查时不查 | 无版本 / 空白版本 / 空列表 → 零次版本查询 |
| 列名对账 | 常量与实体 `@TableField` 一致 |

**反向验证**：`TripService.java` 还原到 HEAD 后 **9/12 变红**
（20 条行程仍逐条 `findById`、公开列表同样 N+1、活动数退回 0、
超大行程仍被解析、详情查 2 次），3 项仍绿（批量失败回退、空列表、列名对账 ——
这三条在旧代码下本就成立）。恢复后 12/12 全绿。

全仓 `mvn -B clean test`：**BUILD SUCCESS，756 全绿**（744 + 新增 12）。

## 六、遗留

1. 未做真实数据库下的 SQL 条数对比（需要 MySQL + 数据），
   本轮是 mock 层的调用次数验证 —— 足以证明 N+1 消失，但 SQL 执行计划的变化未实测。
2. `MAX_LIST_ACTIVITIES_CHARS = 512KB` 是经验阈值，未做压测标定；
   若后续发现超长行程的地标确实需要，可考虑把地标冗余成版本表的一列。
3. `stats.totalActivities` 由规划侧写入；若某些历史版本缺该字段，
   会回退解析 activities（功能正确，只是慢一点）。可用一次性脚本回填 stats。
4. 其它服务的列表接口（如 notification-service 的通知列表）尚未做同类排查。
