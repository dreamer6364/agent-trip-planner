# ISSUE-014 · LLM 规划结果零校验直接落库：空行程 / 超 21:00 / 无餐次 全部标记成功

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-014 |
| 优先级 | **P0** |
| 模块 | planning-worker |
| 类型 | 功能-正确性 |
| 状态 | **CLOSED**（已修复并验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发 |
| 修复日期 | 2026-10-09 |
| 修复版本 | 1.38.14 |

## 位置

planning-worker/.../consumer/PlanningJobConsumer.java:114-137；planning-worker/.../service/InputParsingClient.java:65-77；
planning-worker/.../solver/HeuristicSolver.java:367-373

## 问题描述

消费侧未检查 `itineraryResult.get("success")`，而 `InputParsingClient` 超时/异常时返回
`{success:false, activities:[]}`，此时仍 `persistResult` 并发布 COMPLETED 100%。
全程没有任何 21:00 闭园约束；餐次奖励用 `name.contains("breakfast"/"lunch"/"dinner")` 匹配，
而生成的餐次名是"午餐"，永远走 -300 惩罚分支。

## 实际改动

### 1. 落库前校验 + 降级（新增 `ItinerarySanitizer` + 降级求解）

```java
boolean llmSuccess = Boolean.TRUE.equals(itineraryResult.get("success")) && !llmActivities.isEmpty();
if (llmSuccess) {
    scheduledActivities = itinerarySanitizer.sanitize(
            llmActivities, convertLlmActivities(llmActivities, geocodedActivities, timeStart));
} else {
    log.warn("LLM 行程规划未返回可用结果: ...");
}
if (scheduledActivities.isEmpty()) {
    // 降级：启发式求解器把已地理编码的景点再排一遍
    scheduledActivities = solveWithHeuristic(problem, geocodedActivities, travelMatrix, taskId, tripId);
    plannerMethod = "heuristic-fallback";
}
if (scheduledActivities.isEmpty()) {
    throw new LlmPlanningException("行程规划结果为空：LLM 未返回可用行程且启发式降级无结果", true);
}
```

新增 `LlmPlanningException(retryable)`：LLM 超时/临时不可用大多是暂时性的，显式标记为可重试
（不再靠 `e.getMessage().contains("timeout")` 这种字符串判断），交给 Kafka 重投 / 重试链。

### 2. `ItinerarySanitizer`：去重 + 21:00 截断 + 餐次保底 + 重排 seq

- **同天同名去重**：LLM 常把同一景点排两次（或同一天排两次），按 `day#名称` 去重；
  不同天同名保留（第 1 天与第 2 天各去一次是合理行程）。
- **21:00 收尾硬约束**（`DAY_END_LIMIT_MIN = 21*60`）：结束时间超过 21:00 的活动压缩到 21:00；
  压完不足 30 分钟、或 21:00 之后才开始的活动直接剔除。时间取 `minuteOfDay = minutes % 1440`，
  因此对"塌缩到第 1 天"的旧表示与"跨天累加"的新表示都成立。
- **餐次保底**：每天缺午餐/晚餐就按餐窗补（午餐 11:30/90 分钟，晚餐 17:30/120 分钟）；
  已有中文餐次（"午餐"/"晚餐"）不会重复补。天基准从当天已有活动推导（`min - min % 1440`），
  不硬编码 `(day-1)*1440`，这样 ISSUE-015 修好跨天后自动对齐。
- **按时间重排 seq**，落库顺序与实际行程一致。

### 3. 修正 `HeuristicSolver` 的餐次奖励匹配

```java
boolean lunch = lower.contains("lunch") || name.contains("午餐") || name.contains("午饭") || name.contains("中餐");
...
else if (!breakfast && !lunch && !dinner && (落在任一餐窗)) delta += 200;   // 店名按时间窗兜底
```

修复前中文餐次名恒走 `else delta -= 300` —— "排餐次有罪"，餐次在求解里被系统性惩罚。

### 4. 进度事件带上实际使用的求解方式

`stats.method` 由写死的 `"llm-direct"` 改为实际的 `llm-direct` / `heuristic-fallback`，
便于事后统计"有多少行程是降级产物"。

## 验证

`mvn -o -pl planning-worker -am test` → worker 20/20、common-module 61/61 全通过，其中新增：

| 测试 | 例数 | 覆盖 |
|------|------|------|
| `ItinerarySanitizerTest` | 11 | 同天去重 / 跨天同名保留 / 21:00 压缩 / 21:00 后剔除 / 压不进则剔除 / 补午晚餐 / 已有中文餐次不重复补 / 多天各补一套 / 空输入返回空 / seq 重排 / 餐次种类识别（中英文 + 店名按时间窗） |
| `PlanningJobConsumerLlmFailureTest` | 3 | success=false → 降级落库（不再落空行程）/ 两边都空 → 不落库 + FAILED + 可重试不 ack / 21:00 约束筛空后同样降级 |

真实链路说明：本机没有 LLM（plan-service 的 agent 依赖外部模型），无法端到端跑一次"LLM 超时"，
证据为上述单测 —— 其中 `PlanningJobConsumerLlmFailureTest` 是真的走完 `handlePlanningJob`
全流程（parse → geocode → planItinerary → 降级 → persist → 事件），只是把 LLM 与求解器换成 mock。

## 踩坑记录

- **`assertThat(list).containsExactlyOnce(...)` 在本项目 AssertJ 版本里不存在**（编译报"找不到符号"），
  改用 `names.stream().filter(x::equals).count()` 断言。
- **餐次种类识别不能只靠名字**：生成的餐次名可能是店名（"老北京炸酱面"），
  所以名称无线索时回退到时间窗判定；`type != "meal"` 的活动一律返回 null，不参与保底判定。
- **21:00 判定不能用 `(day-1)*1440` 反推**：ISSUE-015 之前 LLM 结果是"塌缩"的（第 2 天的 10:00 也是 600），
  直接减会变成负数。用取模拿"当天内的分钟数"、用"当天最早活动"推天基准，两种表示都能兼容。

## 关联

- ISSUE-015（多天行程时间塌缩到第 1 天 —— 修好后本 issue 的餐次补位会自动对齐到各自的天）
- ISSUE-016（Kafka 重复消费无幂等 —— 本 issue 让失败可重试，重投次数会变多）
- ISSUE-011（失败事件真正投递 Kafka —— 本 issue 的 FAILED 事件依赖它）
