# ISSUE-020 · plan-service 规划彻底失败时，行程仍被标记为 completed（空行程）

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-020 |
| 优先级 | **P1** |
| 模块 | plan-service / trip-service |
| 类型 | 功能-正确性 |
| 状态 | **CLOSED**（已修复并验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复版本 | **1.38.20** |
| 修复日期 | 2026-10-10 |
| 提交 | ISSUE-020 修复（plan-service 失败不再伪装成功，空行程一律标记 failed） |
| 复核签字 | 测试（2026-10-10） |

## 位置

plan-service/.../controller/AgentController.java:152-155；plan-service/.../agent/TripPlanningAgent.java:3288、2158-2160、2217-2227；trip-service/.../service/TripService.java:164-168、225-236

## 问题描述

AgentController 无论成功失败都用 ApiResponse.success(result) 包装（恒 success=true），真实失败标志写在内层 result.put("success", !activities.isEmpty()) 被外层覆盖。trip-service 只看外层 success，永远为 true，于是照常 updateVersionResult(..., "completed") 并 setStatus("completed")。

## 代码证据

```
AgentController.java:152-155
  Map<String,Object> result = tripPlanningAgent.planDetailedItinerary(...);
  return ResponseEntity.ok(ApiResponse.success(result));   // 恒 success=true
TripService.java:164-168
  if (itineraryResult == null || !itineraryResult.isSuccess()) { throw ... }  // 永远不触发
```

## 影响

LLM 两次解析均失败 → 本地回退也返回空 → activities=[] → 仍然标记规划完成。用户看到『规划完成』的空行程。

## 复现 / 触发条件

断网或把 LLM key 置空后创建行程，观察行程状态

## 修复建议

1) AgentController 改为根据 result.success 返回不同 ApiResponse（或加 code 字段）；
2) trip-service 校验内层 success 与 activities 非空，为空则标记 failed 并给出可重试入口；
3) 前端对空结果给出明确失败提示。

---

## 修复记录（2026-10-10，v1.38.20）

同源的三处契约错位一次性修掉（失败被当成成功、以及成功结果从未被读出）：

1. **plan-service `AgentController`**（`plan-itinerary` / `parse`）
   - 新增 `itineraryEnvelope(result)`：`result == null` → `success=false` + `PLAN_FAILED`；
     `result.success != true` 或 `activities` 为空 → `success=false` + `PLAN_NO_ACTIVITIES`；
     仅当两者都成立才返回 `ApiResponse.success(result)`
   - 新增 `parseEnvelope(result)`：`result.success != true` → `success=false` + `PARSE_FAILED`，
     不再让下游带着空 places 继续"规划"
   - **HTTP 仍为 200**，失败由 `success=false` + `error.code` 表达（保持既有调用契约，
     不改变 Feign / WebClient 的错误处理路径）；`data` 保留原始 result，
     下游仍可读 `fallback` 等字段做诊断

2. **trip-service `TripService`**（创建 + 重规划两条路径）
   - 新增 `requireUsableItinerary(response, scene)`：外层 `isSuccess()` → 内层
     `data.success == true` → `data.activities` 非空，三级校验缺一不可，
     取代原先只看外层的 `if (itineraryResult == null || !itineraryResult.isSuccess())`
   - 内联回退（`inlinePlanner`）同样加了空校验：`activities` 为空抛
     `IllegalStateException`，落到既有 catch → `status=failed`，
     不再 writes `updateVersionResult(..., "completed")`

3. **planning-worker `InputParsingClient`**（连带发现，同属于"plan-itinerary 响应契约"）
   - plan-service 的 HTTP 包体是 `ApiResponse` 信封 `{success, data:{...}}`，
     而这里把外层 JSON 当业务体读：外层 `success` 恒 true、`activities` 根本不在外层，
     `getOrDefault("activities", List.of())` 恒为空 → `PlanningJobConsumer.llmSuccess`
     永远是 false，**LLM 结果从未被真正使用过**，每次都静默降级到启发式求解
   - 新增 `unwrap(response)`：剥掉信封返回 `data`（内层无 `success` 时才回落到外层，
     避免把内层 false 覆盖成 true）；无 `data` 的扁平结构原样返回以保持向后兼容

### 验证证据

| 项 | 修复前 | 修复后 |
|---|---|---|
| `AgentControllerPlanContractTest`（6 例） | 4 例失败：期望 false 实际 **true**（外层恒 success） | 6/6 通过 |
| `TripServiceEmptyItineraryTest`（4 例） | 3 例失败：`expected: <failed> but was: <completed>` | 4/4 通过 |
| `InputParsingClientEnvelopeTest`（5 例） | 3 失败 + 1 错误：`activities` 恒缺失导致 NPE、失败被判 true | 5/5 通过 |
| 全量回归 | — | trip-service 111/111、plan-service 124/124、planning-worker 45/45 |
| HTTP 冒烟（plan-service 8083） | — | 真实规划请求返回 `success=true` + 完整 activities；成功路径未被误判为失败 |

> 旧测试 `TripServiceCreateDraftTest.createTrip_withoutStatus_runsFullPlanning` 的桩
> 原本是 `Map.of("activities", List.of())`（空行程却断言 completed —— 正是本 issue 的 bug 语义），
> 已改为给出非空行程；该用例验证的是"缺省 status 会跑完整规划流程"，非空桩不影响其意图。
