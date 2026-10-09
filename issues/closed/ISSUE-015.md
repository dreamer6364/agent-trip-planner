# ISSUE-015 · 多天行程时间全部塌缩到第 1 天，第 2 天起为空

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-015 |
| 优先级 | **P0** |
| 模块 | planning-worker |
| 类型 | 功能-正确性 |
| 状态 | **CLOSED**（已修复并验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发 |
| 修复日期 | 2026-10-09 |
| 修复版本 | 1.38.15 |

## 位置

planning-worker/.../consumer/PlanningJobConsumer.java:410-482（convertLlmActivities / parseTimeToMinutes）；
planning-worker/.../service/ResultPersistService.java:191-196（toIsoTime）

## 问题描述

`parseTimeToMinutes` 把 "HH:mm" 纯转成当日分钟数，没有任何 day 偏移；`toIsoTime` 直接
`tripStart.plusMinutes(minutesFromStart)`，所以第 3 天 10:00 的活动会被算成第 1 天 10:00。
`convertLlmActivities` 的 `tripStart` 形参完全未被使用。

## 实际改动

### 1. 时间口径统一为「相对行程起点的分钟数 + 跨天偏移」

落库侧（`ResultPersistService.toIsoTime`）的语义是 `tripStart.plusMinutes(x)`，
所以 `x` 必须是"相对行程起点"的分钟数，而 LLM 给的是"第 N 天 HH:mm"。修复前两头都没算：

```java
// PlanningJobConsumer.convertLlmActivities
int tripStartAbsMin = tripStart.getHour() * 60 + tripStart.getMinute();   // 形参终于被用上
int day = toDayIndex(llmAct.get("day"));
int dayOffset = (day - 1) * ItinerarySanitizer.MINUTES_PER_DAY;
int startMin = dayOffset + parseTimeToMinutes(startTime) - tripStartAbsMin;
int endMin   = dayOffset + parseTimeToMinutes(endTime)   - tripStartAbsMin;
if (endMin < startMin) {
    endMin += ItinerarySanitizer.MINUTES_PER_DAY;   // 跨午夜（23:30 -> 00:30）
}
```

- `parseTimeToMinutes` 去掉没用到的 `tripStart` 形参，只做 "HH:mm" → 当天分钟数；
- 新增 `parseTripStart`（空值/非法值回退到今天 0 点）与 `toDayIndex`（day 可能是数字或字符串，缺失按第 1 天）；
- 行程起点偏移 `tripStartAbsMin` 同时传给 `ItinerarySanitizer`，让 21:00 约束与补餐次
  仍按"当天中的时刻"判断（sanitizer 内部折算成绝对分钟再折算回去，对外接口不变）。

### 2. 降级路径同样按天处理

启发式降级结果没有 day 字段，新增 `ItinerarySanitizer.sanitizeByDay(activities, tripStartMinOfDay)`
按分钟数反推所属天（`day = 1 + (minutes + tripStartMinOfDay) / 1440`），
因此降级产物也享受 21:00 截断与每日餐次保底。

## 验证

`mvn -o -pl planning-worker -am test` → worker 26/26、common-module 61/61 全通过，其中本 issue 新增：

| 测试 | 例数 | 覆盖 |
|------|------|------|
| `PlanningJobConsumerMultiDayTest` | 4 | 3 天行程的 day 偏移与起点基准（第 1/2/3 天分别 = 0 / 1440 / 2940 分钟）；换算回 ISO 后第 3 天的活动确实落在 2026-05-03；day 缺失或非法回退第 1 天；跨午夜不产生负时长 |
| `ItinerarySanitizerTest`（新增 2 例） | 2 | 行程 09:00 出发时 21:00 约束按当天时刻判定（内部折算往返正确）；`sanitizeByDay` 按分钟反推天并为多天各补一套餐次 |

关键断言（相对行程起点 2026-05-01T09:00）：

```
第 1 天 09:00-11:00 -> [0, 120]
第 2 天 09:00-12:00 -> [1440, 1620]
第 3 天 10:00-12:00 -> [2940, 3060]   // 修复前是 [600, 720]，即第 1 天 10:00
TRIP_START.plusMinutes(2940) == 2026-05-03T10:00
```

真实链路说明：本机没有 LLM，`planning_tasks` 表为空，无法端到端跑一次三日游；
证据为上述单测（真实的 `convertLlmActivities` 代码路径，只把 LLM 结果换成构造数据）。

## 踩坑记录

- **两条链路的时间口径本来就不一致**：`PlanningOrchestrator.minutesFromStart` 对 "HH:mm" 返回
  "相对 day1 00:00"，对 ISO 时间却返回"相对行程起点"。本次没有去动编排器（重规划链路），
  只在 LLM 主链路内统一 —— 后续若要动 replan，必须先统一这两处的基准，否则会越改越乱。
- **不能只加 day 偏移不减行程起点**：只加 `dayOffset` 会让第 1 天 10:00 变成
  `09:00 + 600min = 19:00`，偏移 9 小时。两个基准必须一起算。
- **sanitizer 的 21:00 判定依赖"当天时刻"**：改成相对分钟数后，sanitizer 内部必须先加回
  `tripStartMinOfDay` 再取模，否则 20:00 出发的行程会把 21:00 判成 01:00。

## 关联

- ISSUE-014（本 issue 让餐次补位与 21:00 约束在多天行程下真正按天生效）
- ISSUE-016（Kafka 重复消费无幂等）
