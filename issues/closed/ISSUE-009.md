# ISSUE-009 · 版本历史 / 版本详情接口无属主校验，可读取他人行程全部版本内容

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-009 |
| 优先级 | **P0** |
| 模块 | trip-service |
| 类型 | 安全-越权 |
| 状态 | **CLOSED**（已修复并验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发 |
| 修复日期 | 2026-10-09 |
| 修复版本 | 1.38.9 |

## 位置

trip-service/.../service/TripVersionService.java:214-219、242-248；trip-service/.../repository/TripVersionRepository.java:20-26、43-44；trip-service/.../controller/TripVersionController.java:43、64、91、107

## 问题描述

getVersionHistory / getVersionByNum 入参只有 tripId，没有 userId；SQL 也只带 trip_id 不带 user_id。而 GET /api/trips/{id}（TripService.getTrip:338）明明做了『本人或公开』校验，版本接口完全绕过它。

## 代码证据（修复前）

```
TripVersionService.java:214-219
  public List<TripVersion> getVersionHistory(String tripId, int page, int size) {
      return versionRepository.findByTripId(tripId, offset, safeSize);   // 无 userId
TripVersionService.java:242-248  getVersionByNum(String tripId, int versionNum) 同样无 userId
```

## 影响

只要知道 tripId，就能拿到 activities / routes / stats 全量 JSON，读取他人行程的完整版本历史。

## 实际改动

### 1. 新增 `AccessGuards`（common-module）—— 把可见性口径收敛到一处（issue 建议第 3 点）

ISSUE-007 / 008 / 009 的共同根因是**每个 Service 各写一遍属主校验**：`TripService` 写了、`AlternativeService` 没写、`forkFromVersion` 没写、版本查询没写 —— 漏写一处就是一个越权口子。因此按 issue 建议抽成统一判定：

```java
public final class AccessGuards {
    /** 读：本人，或资源已公开；匿名一律拒绝 */
    public static void requireReadable(String resourceType, String resourceId,
                                       String ownerId, boolean isPublic, String userId) { ... }

    /** 写：必须本人（公开资源也不可被他人改写） */
    public static void requireOwnership(String resourceType, String resourceId,
                                        String ownerId, String userId) { ... }
}
```

### 2. `TripVersionService` —— 两个查询方法增加 userId 并校验

```java
public List<TripVersion> getVersionHistory(String userId, String tripId, int page, int size) {
    requireReadableTrip(userId, tripId);
    ...
}

public TripVersion getVersionByNum(String userId, String tripId, int versionNum) {
    requireReadableTrip(userId, tripId);
    ...
}

private void requireReadableTrip(String userId, String tripId) {
    Trip trip = tripRepository.selectById(tripId);
    if (trip == null) {
        throw BizException.notFound("行程", tripId);
    }
    AccessGuards.requireReadable("行程", tripId, trip.getUserId(),
            Boolean.TRUE.equals(trip.getIsPublic()), userId);
}
```

### 3. `TripVersionController` —— 三处调用同步传身份

`listVersions`、`getVersion`、`rollbackVersion`、`forkVersion` 中的
`getVersionHistory` / `getVersionByNum` 均改为传 `auth.getUserId()`。

### 4. `AlternativeService#loadOwnedTrip` 改为委托 `AccessGuards`

行为完全不变（ISSUE-007 的 9 个用例仍然通过），但不再各写一份判定实现。

## 验证

### 单元测试

| 测试类 | 用例数 | 覆盖 |
|---|---|---|
| `AccessGuardsTest` | 8 | 属主读 / 他人读私有 / 他人读公开 / 匿名读（含空串）/ 属主写 / 他人写公开 / 匿名写 / 异常文案带资源类型 |
| `TripVersionServiceVisibilityTest` | 7 | 属主读版本历史 / 他人读私有版本历史 / 他人读公开版本历史 / 他人读私有版本详情 / 属主读版本详情 / 匿名 / 行程不存在 404 |

### 真实服务回归（`logs/issue009/`）

| 探针 | 结果 |
|---|---|
| B 读 A 私有行程版本历史 `GET /{id}/versions` | **403** |
| B 读 A 私有行程版本详情 `GET /{id}/versions/1` | **403** |
| B 读 A 公开行程版本历史 / 版本详情 | 200 / 200 |
| A 读自己的版本历史 / 版本详情 / 行程详情 | 200 / 200 / 200 |
| A 回滚 `POST /{id}/versions/1/rollback`（验证签名改动未破坏链路） | **201** |
| 匿名读版本历史 | **403** |

## 重要说明：为什么修复前 HTTP 入口就已经是 403

与 ISSUE-008 同理：本 issue 在 **ISSUE-006（补 `@RequirePermission` 切面）之后**验证，
`TripVersionController` 上的 `@RequirePermission("trip:read", resourceId="#id")` 已由切面接管，
非属主请求在进入 Service 之前就被 403，因此真实链路看不到"200 泄露"。

本次修的是 **Service 层结构性缺口**：切面只保护标了注解的入口，而 `getVersionHistory` /
`getVersionByNum` 是 Service 方法，任何绕过控制器的调用路径都会越权。ISSUE-006 那一轮的
before/after 对照中（无切面构建）已观察到"B 用户读他人私有行程版本历史 200 泄露全部版本"，
修复后为 403。

## 关联

- ISSUE-006（`@RequirePermission` 切面）
- ISSUE-007（`AlternativeService` 同类漏写，本次统一为 `AccessGuards`）
- ISSUE-008（`forkFromVersion` 同类漏写）
