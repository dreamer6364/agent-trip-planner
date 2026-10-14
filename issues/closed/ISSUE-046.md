# ISSUE-046 · 落库活动时长可为负，且被剔除的活动仍以 0 时长写入

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-046 |
| 优先级 | **P2** |
| 模块 | planning-worker |
| 类型 | 数据-正确性 |
| 状态 | **CLOSED**（已修复并验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复日期 | 2026-10-14 |
| 修复版本 | **1.38.46** |
| 修复提交 | 见 `git log --grep ISSUE-046` |

## 位置

- `planning-worker/.../service/ResultPersistService.java:139-210`（`toActivityMap` / `buildStats` / `doPersist`）
- `planning-worker/.../consumer/PlanningJobConsumer.java:497-589`（`convertLlmActivities` / `parseTimeToMinutes`）
- `planning-worker/.../solver/IncrementalReplanner.java:275-278`（剔除标记，语义保留）

## 问题描述

1) LLM 返回活动缺 `endTime` 时 `parseTimeToMinutes` 返回 0，`durationMin = end - start` 可为负，
且 `scheduledEnd` 早于 `scheduledStart`；
2) `mergeSolutions` 把被剔除活动标记为 `earliestMin = -1, latestMin = -1`，落库侧仍一并持久化；
3) `buildStats` 用 `mapToLong` 累加差值，负值直接进统计。

## 代码证据（修复前）

```java
// ResultPersistService.java:155-157
map.put("scheduledStart", toIsoTime(act.getEarliestMin(), tripStart));
map.put("scheduledEnd", toIsoTime(act.getLatestMin(), tripStart));       // 直接用 latest
map.put("durationMin", act.getLatestMin() - act.getEarliestMin());       // 无下限保护
map.put("status", act.getEarliestMin() >= 0 ? "scheduled" : "removed");  // removed 照样写库

// ResultPersistService.java:179-181
long totalDuration = scheduled.stream()
        .mapToLong(a -> a.getLatestMin() - a.getEarliestMin()).sum();     // 负时长累加

// PlanningJobConsumer.java:579-588
private int parseTimeToMinutes(String timeStr) {
    if (timeStr == null || timeStr.isEmpty()) return 0;                   // 缺失与 00:00 无法区分
    ...
}
```

## 影响

前端渲染出倒序/负时长卡片（被剔除的活动甚至带着 1970 年的时间落库）；
`buildStats` 累加负值导致 `stats.totalDurationMin` 为负。
最典型的触发是 LLM 少给一个 `endTime`：该活动拿到 `endMin = 0`，再被"跨午夜"
逻辑回绕 `+1440`，09:00 开始的活动被算成 **900 分钟**。

## 修复方案

### 1) `resolveDurationMin(act)` —— 时长恒为正

时间窗合法取 `latest - earliest`；被剔除（任一为 -1）返回 0；倒挂/零长时依次回退
`minDurationMin` → `preferredDurationMin` → `DEFAULT_DURATION_MIN`（60）。
`toActivityMap` 的 `scheduledEnd` 改由 `earliest + duration` 推出，
结构上保证结束不早于开始。

### 2) `isPersistable(act)` —— 剔除活动不落库

`doPersist` 落库前与 `buildStats` 统计前用**同一口径**过滤：被剔除的活动不再出现在
发往 trip-service 的请求载荷里，丢弃数量记 WARN 日志。

### 3) `PlanningJobConsumer` 时间解析

`parseTimeToMinutes` 返回类型改 `Integer`，缺失/非法返回 `null`（并新增
`hour ∈ [0,23]`、`minute ∈ [0,59]` 范围校验）；`convertLlmActivities` 中
`endTime` 缺失时按声明的 `durationMin` 补齐，不再走"跨午夜回绕"分支；
`durationMin <= 0` 兜底成 60，`travelTimeMin` 取 `Math.max(0, ...)`。

> `IncrementalReplanner` 的 `-1` 标记本身是"未排上"的语义（`SolverResult` 的
> `unscheduled` 列表要用），保留不动，由落库侧统一兜住。

## 守卫测试

| 测试 | 项数 | 说明 |
|------|------|------|
| `ResultPersistServiceDurationGuardTest` | **16** | 时长/可落库判定、`toActivityMap`、`buildStats`，以及起一个 JDK `HttpServer` 假 trip-service 直接检查**发出去的 JSON 载荷**：每个活动 `durationMin > 0`、结束晚于开始、被剔除的活动不在 `activities` 中、`stats.totalDurationMin` 为正 |
| `PlanningJobConsumerTimeParseGuardTest` | **6** | 缺 `endTime`、起止都缺、负时长、跨午夜、跨天偏移、解析返回值（缺失/非法 → `null`） |

## 验证

- 修复后：**22/22 全绿**（planning-worker 模块共 99 项全绿）。
- **反向验证**（把实现语义还原到修复前、保留方法签名以便编译）：**22 项变红 14 项**
  - 载荷里活动数 `3 vs 1`（被剔除的 removed 活动旧代码照样写库）；
  - `stats.totalDurationMin` 为 `-740`（应为 120）—— 一条倒挂活动就能把总时长拉负；
  - 缺 `endTime` 的活动 `endMin` 为 `1440`（应为 630）—— 回绕出一整天；
  - `resolveDurationMin` 对倒挂活动返回 `-300` / `-601`，对零长返回 `0`；
  - `parseTimeToMinutes(null)` 返回 `0` 而非 `null`。
