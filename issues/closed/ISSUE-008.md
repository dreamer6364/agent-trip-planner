# ISSUE-008 · forkFromVersion 缺属主校验，任意用户可复制他人私有行程全部内容

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-008 |
| 优先级 | **P0** |
| 模块 | trip-service |
| 类型 | 安全-越权 |
| 状态 | **CLOSED**（已修复并验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发 |
| 修复日期 | 2026-10-09 |
| 修复版本 | 1.38.8 |

## 位置

trip-service/.../service/TripVersionService.java:157-209；trip-service/.../controller/TripVersionController.java:99-113

## 问题描述

forkFromVersion 只校验 trip 与 version 是否存在，没有比对 originalTrip.getUserId() 与入参 userId。同文件 createVersionFromFeedback:69 与 rollbackToVersion:118 都做了属主校验，唯独这个漏了。新行程会完整拷贝 rawInput / parsedInput / activities / routes / stats。

## 代码证据（修复前）

```
TripVersionService.java:157-163
  Trip originalTrip = tripRepository.selectById(tripId);
  if (originalTrip == null) { throw BizException.notFound(...) }
  // ← 缺少 if (!originalTrip.getUserId().equals(userId)) throw forbidden
TripVersionService.java:173、190-201
  newTrip.setRawInput(originalTrip.getRawInput());
  newVersion.setActivities(sourceVersion.getActivities());
  copyActivities(versionId, newVersion.getId());
```

## 影响

调用 POST /api/trips/{他人id}/versions/1/fork，新行程落到自己名下，他人私有行程内容被完整外泄（读+写双重越权）。

## 实际改动

### 1. `TripVersionService#forkFromVersion` —— 补属主校验

```java
// ISSUE-008
if (userId == null
        || (!userId.equals(originalTrip.getUserId()) && !Boolean.TRUE.equals(originalTrip.getIsPublic()))) {
    log.warn("越权分支被拒绝: tripId={}, owner={}, requester={}", tripId, originalTrip.getUserId(), userId);
    throw BizException.forbidden("无权访问该行程");
}
```

口径与 `TripService#getTripById` 一致：本人，或行程已公开；匿名（userId 为空）拒绝。

### 2. 补版本归属校验（原 issue 未提及的附带缺口）

```java
if (!tripId.equals(sourceVersion.getTripId())) {
    log.warn("版本与行程不匹配，拒绝分支: tripId={}, versionId={}, versionTripId={}",
            tripId, versionId, sourceVersion.getTripId());
    throw BizException.notFound("版本", versionId);
}
```

否则可用"自己/公开行程的 tripId + 他人行程的 versionId"套取任意版本内容，属主校验被绕过。
controller 路径因 `getVersionByNum(tripId, num)` 天然同属一个 trip 而暂时安全，但直接调 Service 的路径不安全。

### 3. `TripVersionController#forkVersion` —— 权限声明 `trip:write` → `trip:read`

fork 不修改原行程任何字段，只是读其内容生成一份属于调用者的新行程，语义上是"读"。
ISSUE-006 的切面按 `trip:write` 判定，导致**公开行程也无法被他人克隆**（功能误伤）。改回 `trip:read` 后：
公开行程可 fork、私有行程仍拒绝。

## 验证

### 单元测试（新增 `TripVersionServiceForkOwnershipTest`，6/6）

| 用例 | 断言 |
|---|---|
| TC-01 属主 fork 自己的私有行程 | 放行，新行程归属本人且继承 rawInput |
| TC-02 他人 fork 私有行程 | `BizException` 无权访问 |
| TC-03 他人 fork 公开行程 | 放行（克隆公开行程） |
| TC-04 版本不属于该行程 | 拒绝（防跨行程套取） |
| TC-05 匿名 fork | 拒绝 |
| TC-06 行程不存在 | 404 |

### 真实服务 before/after（`logs/issue008/`）

| 探针 | 修复前 | 修复后 |
|---|---|---|
| B fork A 的私有行程 | 403（切面拦） | **403** |
| B fork A 的**公开**行程 | **403（功能被误伤）** | **201 恢复** |
| A fork 自己的私有行程 | 201 | **201** |
| 匿名 fork | 403 | **403** |

## 重要说明：为什么修复前 HTTP 入口就已经是 403

本 issue 在 **ISSUE-006（补 `@RequirePermission` 切面）之后**验证。控制器层的 `@RequirePermission("trip:write", resourceId="#id")` 已由切面接管，非属主请求在进入 Service 之前就被 403 —— 因此真实链路**看不到"200 泄露"**。

这并不意味着 issue 失效：

1. 切面只保护**标了注解的入口**。`forkFromVersion` 是 Service 方法，任何绕过控制器直接调用的路径（内部调用、未来新增的未标注入口）都会越权。本次补的是这层结构性防御。
2. 顺带修好了切面带来的**功能误伤**：公开行程本应可被克隆，却被 `trip:write` 一并拒掉。

## 关联

- ISSUE-006（`@RequirePermission` 切面与资源属主 SPI）
- ISSUE-009（版本历史/版本详情 Service 层同样缺属主校验，同类问题）
