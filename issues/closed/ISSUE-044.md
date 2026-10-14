# ISSUE-044 · 内联回退规划天数少算一天，且存在一行恒等的死分支

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-044 |
| 优先级 | **P2** |
| 模块 | trip-service（连带 plan-service） |
| 类型 | 功能-正确性 |
| 状态 | **CLOSED**（已修复并验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复日期 | 2026-10-14 |
| 修复版本 | **1.38.44** |
| 修复提交 | 见 `git log --grep ISSUE-044` |

## 位置

- `trip-service/.../service/InlinePlanningService.java:350-357`（`planTrip` 天数计算）
- `trip-service/.../service/TripService.java:1557`（`calculateDays`，正确口径的一方）
- `plan-service/.../agent/TripPlanningAgent.java:5060`（`generateLocalItinerary`，同族缺陷）

## 问题描述

用 `Duration.toDays()` 按时长折算整天数，而正确口径是 `TripService.calculateDays` 用的
`ChronoUnit.DAYS.between(start.toLocalDate(), end.toLocalDate()) + 1`（起止各算一天）。
且 `hours >= 4 ? 1 : 1` 两个分支都是 1，等价死代码。

## 代码证据（修复前）

```java
// InlinePlanningService.java:350-357
totalDays = (int) Math.max(1, Duration.between(trip.getTimeStart(), trip.getTimeEnd()).toDays());
if (totalDays <= 0) {
    long hours = Duration.between(trip.getTimeStart(), trip.getTimeEnd()).toHours();
    totalDays = hours >= 4 ? 1 : 1;   // 两个分支都是 1
}
```

## 影响

| 起止 | 正确 | 修复前 |
|------|------|--------|
| 5/1 10:00 → 5/3 18:00 | 3 天 | **2 天** |
| 5/1 22:00 → 5/2 10:00 | 2 天 | **1 天** |
| 1/31 09:00 → 2/2 21:00 | 3 天 | **2 天** |
| 12/30 09:00 → 次年 1/2 21:00 | 4 天 | **3 天** |

LLM / 网络不可用走内联回退时，行程**整整少一天甚至少两天** —— 最后一天的所有活动
（景点、餐食、交通）直接不生成。回退本就是异常路径，用户看到的是"断网后行程莫名少了一天"。

## 根因

同一份天数口径在三个地方各自实现（trip-service 内联规划、trip-service 详情统计、
plan-service 本地回退），其中两处用时长折算。口径分散在跨服务、跨入口的位置，
改一处不会想起另一处。

## 修复方案

### 1) 新增公共工具统一口径

`common-module/.../util/TripDateUtils.java`：

- `calculateDays(LocalDateTime, LocalDateTime)` / `calculateDays(LocalDate, LocalDate)`
  —— 日历日口径，`DAYS.between(start, end) + 1`；起止为 null 或结束早于开始时兜底 `MIN_DAYS=1`；
  结果超过 int 范围时截断到 `Integer.MAX_VALUE`（`ChronoUnit.DAYS.between` 返回 long，
  `LocalDate` 支持 ±10 亿年，直接强转会溢出成负数）。
- `planningDays(LocalDateTime, LocalDateTime)` —— 日历日口径 **+ 截断到 `MAX_PLANNING_DAYS=60`**，
  只给「按天循环生成活动」的规划路径用；统计 / 展示口径仍用 `calculateDays` 返回真实天数。

### 2) 三处调用点收敛

- `TripService.calculateDays` → 委托 `TripDateUtils.calculateDays`
- `InlinePlanningService.planTrip` → 改用 `TripDateUtils.planningDays`，删掉恒等分支与
  不再需要的 `Duration` 导入
- plan-service `generateLocalItinerary`（原 `ceil(Duration.toHours() / 24)`，与同文件
  `calcTotalDays` 的日历日口径不一致）与 `calcTotalDays` 一并收敛到 `TripDateUtils`

### 3) 附带修掉的隐患：规划天数没有上限

起止时间由用户提交，服务端只校验非空（`CreateTripRequest` 仅 `@NotNull`），
而规划路径是 `for (int day = 1; day <= totalDays; day++)` 按天循环生成活动的。
**反向验证时实测旧代码对"100 年后"的跨度产出 `totalDays = 36524`**，
即循环生成约 3.6 万天的活动，足以撑爆内存。现由 `planningDays()` 截断到 60 天。

## 守卫测试

| 测试 | 位置 | 项数 | 说明 |
|------|------|------|------|
| `TripDateUtilsTest` | common-module | **14** | 跨天、跨日不足 24h、同一天、跨月、跨年、闰年 2 月、结束早于开始、起止 null、日期版一致性、`LocalDate.MIN→MAX` 不溢出、规划截断、常量自洽 |
| `InlinePlanningDaysTest` | trip-service | **9** | **真实调用** `planTrip(Trip)`，断言 `stats.totalDays` **且**「活动里 `day` 从 1 连续覆盖到期望天数」——少算一天时最后一天的活动会整个消失，这是用户能直接看见的后果 |

## 验证

- 修复后：**23/23 全绿**（14 + 9）。
- **反向验证**：`InlinePlanningService.java` 还原到 HEAD 后 **9 项变红 6 项**

  ```
  planTrip_threeCalendarDays_shouldPlan3Days      3 天 → 实际 2
  planTrip_crossMidnightLessThan24h_shouldPlan2Days  2 天 → 实际 1
  planTrip_acrossMonth_shouldPlan3Days            3 天 → 实际 2
  planTrip_acrossYear_shouldPlan4Days             4 天 → 实际 3
  planTrip_noCityHint_shouldStillCountDays        3 天 → 实际 1
  planTrip_hugeRange_shouldClamp                  60 → 实际 36524
  ```

  3 项仍绿的是「同一天 / 结束早于开始 / 起止为 null」——旧代码下本就兜底成 1 天。
- 全仓 `mvn -B clean test`：**BUILD SUCCESS，779 全绿**（756 + 14 + 9）。
