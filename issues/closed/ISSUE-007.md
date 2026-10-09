# ISSUE-007 · 换景点 / 备选景点接口零属主校验，任意用户可改写他人行程

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-007 |
| 优先级 | **P0** |
| 模块 | trip-service |
| 类型 | 安全-越权 |
| 状态 | **CLOSED**（已修复并验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发 |
| 修复日期 | 2026-10-09 |
| 修复版本 | 1.38.7 |

## 位置

trip-service/.../controller/AlternativeController.java:34-59；trip-service/.../service/AlternativeService.java:477-641、408

## 问题描述

replaceActivity 接口既没有 @AuthenticationPrincipal 也没有 userId 参数，Service 全文没有任何属主判断，只查 trip 是否存在。对比 TripService.updateTrip:361 / deleteTrip:404 / saveActivities:425 都有属主校验，唯独这两个接口没有。

## 代码证据（修复前）

```
AlternativeController.java:49-59
  public ... replaceActivity(@PathVariable String tripId, @RequestBody ReplaceActivityRequest request) {
      request.setTripId(tripId);
      alternativeService.replaceActivity(request);   // 无 userId
AlternativeService.java:481-494
  Trip trip = tripRepository.selectById(request.getTripId());
  if (trip == null) { throw notFound }   // ← 缺少 userId 属主校验
```

## 影响

用户 A 只要拿到 B 的 tripId，即可篡改 B 的行程活动、插入新版本并把 trip.current_version_id 指向自己造的版本。/api/trips/{tripId}/alternatives 同样可读取他人行程活动明细。

## 实际改动

### 1. `AlternativeService` —— 新增 `loadOwnedTrip`（核心修复）

```java
private Trip loadOwnedTrip(String tripId, String userId, boolean requireOwnership) {
    Trip trip = tripRepository.selectById(tripId);
    if (trip == null) {
        throw BizException.notFound("行程", tripId);
    }
    // 匿名一律拒绝：网关要求所有 /api/** 携带 JWT，这里再兜一层
    if (!StringUtils.hasText(userId)) {
        throw BizException.forbidden("该操作需要登录");
    }
    if (userId.equals(trip.getUserId())) {
        return trip;
    }
    if (requireOwnership) {
        throw BizException.forbidden("无权修改该行程");
    }
    if (!Boolean.TRUE.equals(trip.getIsPublic())) {
        throw BizException.forbidden("无权访问该行程");
    }
    return trip;
}
```

- `getAlternatives(request, userId)` → `loadOwnedTrip(..., false)`：本人或已公开
- `replaceActivity(request, userId)` → `loadOwnedTrip(..., true)`：必须本人（**公开行程也不允许被他人改写**）

### 2. `AlternativeController` —— 取身份 + 声明权限

```java
@PostMapping("/{tripId}/alternatives")
@RequirePermission(value = "trip:read", resourceId = "#tripId")
public ... getAlternatives(@AuthenticationPrincipal JwtAuthenticationToken auth,
                           @PathVariable String tripId, @RequestBody GetAlternativesRequest request) {
    ... alternativeService.getAlternatives(request, auth.getUserId());
}

@PostMapping("/{tripId}/replace")
@RequirePermission(value = "trip:write", resourceId = "#tripId")
public ... replaceActivity(@AuthenticationPrincipal JwtAuthenticationToken auth, ...) {
    ... alternativeService.replaceActivity(request, auth.getUserId());
}
```

控制器层由 ISSUE-006 的切面拦第一层，Service 层属主校验作为第二道防线 —— 未标注注解的内部调用也不会失控。

### 3. 版本号不再撞号（附带修复）

```java
int nextVersionNum(TripVersion currentVersion, TripVersion latestVersion) {
    int currentNum = currentVersion != null && currentVersion.getVersionNum() != null ? currentVersion.getVersionNum() : 0;
    int latestNum  = latestVersion  != null && latestVersion.getVersionNum()  != null ? latestVersion.getVersionNum()  : 0;
    return Math.max(currentNum, latestNum) + 1;
}
```

原来直接用 `currentVersion.getVersionNum() + 1`：行程回退到历史版本或并发替换写入更大版本号后，`current_version_id` 不再是最大号，新版本会撞号。

## 验证

### 单元测试（新增 `AlternativeServiceOwnershipTest`，9/9）

| 用例 | 断言 |
|---|---|
| TC-01 属主读自己的私有行程 | 放行 |
| TC-02 他人读私有行程 | `BizException` 无权访问 |
| TC-03 他人读公开行程 | 放行（只读） |
| TC-04 他人改私有行程 | `BizException` 无权修改 |
| TC-05 他人改公开行程 | `BizException` 无权修改 |
| TC-06 属主改自己的行程 | 放行（进入业务逻辑，因活动不存在抛 notFound） |
| TC-07 匿名读 / 匿名改 | 一律拒绝 |
| TC-08 行程不存在 | 404 而非 403 |
| TC-09 nextVersionNum | `max(current, latest) + 1`，含 null 边界 |

### 真实服务 before/after（`logs/issue007/`，同库两组真实用户身份）

| 探针 | 修复前 | 修复后 |
|---|---|---|
| B 读 A 私有行程备选项 `POST /{id}/alternatives` | **200 泄露活动明细** | **403** |
| B 改 A 私有行程 `POST /{id}/replace` | **200 改写成功（v2…v7）** | **403** |
| B 读 A 公开行程备选项 | 200 | 200 |
| B 改 A 公开行程 | 404（无版本） | **403** |
| A 读 / 改自己的私有行程 | 200 / 200 | **200 / 200** |
| 匿名读 / 匿名改 | **200 / 200** | **403 / 403** |

## 踩坑记录

- **403 全部由切面产生，Service 层校验在真实链路里"看不到"**：因为 ISSUE-006 的切面先拦。这不代表 Service 层校验多余 —— 它对未标注注解的内部调用路径仍然有效，且单元测试已独立覆盖。
- **Mockito 无法直接 mock 的 `JsonUtils` 是 final 类**：测试里改用真实 `new JsonUtils(new ObjectMapper())`，比开 inline mock maker 更简单可靠。
- **多模块按 `-Dtest` 过滤时要用 `-Dsurefire.failIfNoSpecifiedTests=false`**，否则 common-module 因为匹配不到测试类直接 BUILD FAILURE。

## 关联

- ISSUE-006（切面与资源属主 SPI，本次复用）
- ISSUE-033（版本号并发问题，本次只做了 `max + 1` 的取值修正，唯一约束仍待该 issue 处理）
