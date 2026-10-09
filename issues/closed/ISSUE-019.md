# ISSUE-019 · 分享链接的过期时间与访问密码从未生效

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-019 |
| 优先级 | **P1** |
| 模块 | trip-service |
| 类型 | 功能-正确性 |
| 状态 | **CLOSED**（已修复并验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复版本 | **1.38.19** |
| 修复日期 | 2026-10-09 |
| 提交 | ISSUE-019 修复（分享访问统一走 validateShareAccess） |
| 复核签字 | 测试（2026-10-09） |

## 位置

`trip-service/.../service/TripService.java:811-823`；
`trip-service/.../service/TripShareService.java:130-149（validateShareAccess 无调用点）、158-167`；
`trip-service/.../controller/TripController.java:135-142`；
`trip-service/.../config/SecurityConfig.java:30`

## 问题描述

分享访问的主入口 `TripService#getByShareToken` **自己查库、只校验 `isPublic`**，
不校验 `expiresAt`、不校验 `password`、也不校验软删除状态；唯一实现了过期与密码校验的
`TripShareService#validateShareAccess` **全仓没有任何调用点**。此外 `getExpiresAt`
在 `preferences` 为 null 时必 NPE，而 NPE 被 `catch (Exception ignored)` 静默吞掉，
函数永远返回 null —— 即便把它接上也是失效的。

### 代码证据（修复前）

```java
// TripService.java:811-822
public TripResponse getByShareToken(String token) {
    Trip trip = tripRepository.findByShareToken(token);
    if (trip == null || !Boolean.TRUE.equals(trip.getIsPublic())) {
        throw BizException.notFound("分享链接无效或已过期");   // ← 只判了 isPublic
    }
    trip.setViewCount(trip.getViewCount() + 1);              // ← 校验前就写库
    tripRepository.updateById(trip);
    return toResponseWithLatestVersion(trip);
}

// TripShareService.java:158-167 —— preferences 为 null 时 prefs.get(...) 必 NPE，被吞掉
private String getExpiresAt(Trip trip) {
    try {
        Map<String, Object> prefs = jsonUtils.fromJson(trip.getPreferences(), Map.class);
        Map<String, Object> shareConfig = (Map<String, Object>) prefs.get("shareConfig");
        ...
    } catch (Exception ignored) {}
    return null;
}
```

**静态证据（修复前 HEAD = `d5597a0`）**

```
$ git grep -n "validateShareAccess" d5597a0 -- '*.java' | grep -v /test/
d5597a0:.../TripShareService.java:130:    public Trip validateShareAccess(String token, String password) {
```

只有**声明本身一行**，没有任何调用点。

## 影响

`POST /api/trips/{id}/share body {"expireDays":1,"password":"123"}` 生成的分享链接，
到期后 `GET /api/trips/shared/{token}` 仍返回完整行程 —— 链接一经生成永久可访问，
密码保护形同虚设。（`SecurityConfig` 对 `/api/trips/shared/**` 是 permitAll，匿名可达。）

## 修复方案

### 1. 访问入口统一走校验（`TripService`）

```java
public TripResponse getByShareToken(String token, String password) {
    Trip trip = tripShareService.validateShareAccess(token, password);   // 过期/密码/软删除全在这里
    Integer viewCount = trip.getViewCount();
    trip.setViewCount((viewCount == null ? 0 : viewCount) + 1);
    tripRepository.updateById(trip);                                     // 校验通过才累加
    return toResponseWithLatestVersion(trip);
}
```

`TripService` 因此新增 `TripShareService` 依赖（无循环依赖：`TripShareService`
只依赖 `TripRepository` 与 `JsonUtils`）；4 个已有测试的构造参数同步补齐。

### 2. 判定口径（`TripShareService#validateShareAccess`）

| 顺序 | 条件 | 结果 |
|---|---|---|
| 1 | trip 不存在 / `isPublic != true` / `status` 为 `deleted` 或 `archived` | **404** |
| 2 | `expiresAt` 已过（含解析失败 fail-closed） | **404** |
| 3 | 设了密码而未提供或不正确 | **401**（恒定时间比较） |

- 过期判定**先于**密码：链接过期时即使密码正确也不放行
- 密码比较改 `MessageDigest.isEqual`（`String#equals` 在首个不同字节即返回，可被计时侧信道利用）

### 3. 修掉吞异常的 `getExpiresAt`

抽出 `shareConfigOf(trip)`：`preferences` 为 null / 空串 / 非 JSON / `shareConfig` 不是对象时
统一返回 null 并打 WARN，不再依赖 `catch (Exception ignored)`。
`createShare` 的 `expiresAt` 显式序列化为 **ISO 字符串**（不依赖 ObjectMapper 是否注册
`JavaTimeModule` / 是否关闭 `WRITE_DATES_AS_TIMESTAMPS`），并拒绝 `expireDays <= 0`。

> **fail-closed 的取舍**：`expiresAt` 解析失败时按**已过期**处理。本 issue 的病灶正是
> 「过期从未生效」，宁可误杀一批格式异常的老链接，也不能继续放行 —— 已在代码注释里写明。

### 4. Controller

`/api/trips/shared/{token}` 支持两种传法：`?password=` 与请求头 `X-Share-Password`
（query 优先），后者给不想让密码进网关日志/浏览器历史的场景留一条通道。

## 验证

### 新增测试（18 例）

| 测试类 | 例数 | 覆盖 |
|---|---|---|
| `TripShareServiceAccessPolicyTest` | 13 | 过期 404 / 未过期放行 / `preferences` 为 null 不崩 / 格式异常 fail-closed / 密码缺失 401 / 错误 401（含前缀相同）/ 中文密码放行 / 软删除·归档 404 / 未公开·token 不存在 404 / 过期先于密码 / createShare 落盘 ISO 过期时间且 Response 一致 / getShareInfo 不靠吞异常 |
| `TripServiceShareTokenDelegationTest` | 5 | 密码原样透传 / 校验通过才累加浏览量 / 校验失败原样抛出且不累加 / `viewCount` 为 null 不 NPE / 不再二次查库绕过校验 |

| 项 | 结果 |
|---|---|
| `TripShareServiceAccessPolicyTest` | 13/13 通过 |
| `TripServiceShareTokenDelegationTest` | 5/5 通过 |
| trip-service 全量 | **107/107**（修复前 89） |
| common-module 全量 | **61/61** |
| 8 模块 `mvn -o -DskipTests compile` | **BUILD SUCCESS** |

### 验证边界

- 端到端 HTTP（真实 401/404 响应）未实测：需启动 trip-service + MySQL + 网关与鉴权链路。
  401/404 的落地由 `BizException.unauthorized/notFound` + `GlobalExceptionHandler`
  （`ResponseEntity.status(e.getHttpStatus())`）保证，属静态确认
- 恒定时间比较只验证**语义正确**，未做计时侧信道实测

## 遗留 / 后续

1. **分享密码仍是明文**存于 `trips.preferences`（代码中以 `TODO(ISSUE-019 follow-up)` 标注）。
   本次只做到"比较过程恒定时间"，建议下一步改 BCrypt 存储后用 `matches()` 比较 ——
   当前库里没有任何 share 密码（3 条分享记录的 `shareConfig` 只有 `createdAt`/`allowExport`），
   改造无需迁移。建议单开 issue。
2. 已软删除/归档的行程本次已在分享链路拦住；`revokeShare` 只置 `isPublic=false` 与清 token，
   与之一致，无需改动
3. `/api/trips/public` 列表接口仍可能把 `status=deleted` 的行程列出（另一口径），未纳入本次改动

## 关闭

已按 P1 修复标准完成：定位 → 修复 → 回归测试 → 全量验证 → 文档同步 → 归档签字（2026-10-09）。
