# ISSUE-028 · 修改密码不撤销其他会话，会话固化（revokeRefreshToken("", null) 是 no-op）

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-028 |
| 优先级 | **P1** |
| 模块 | auth-service |
| 类型 | 安全-会话 |
| 状态 | **CLOSED**（已修复 1.38.28） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复日期 | 2026-10-10 |
| 修复版本 | v1.38.28 |

## 位置

auth-service/.../controller/AuthController.java:126-136；auth-service/.../service/RefreshTokenService.java:86-93、112-126

## 问题描述

updatePassword 后调用 jwtTokenService.revokeRefreshToken("", null) 传入空字符串，findUserIdByToken 必然返回 null，此调用是 no-op；而正确实现 revokeAllUserTokens 已存在却未被调用。

## 代码证据

```
AuthController.java:131
  jwtTokenService.revokeRefreshToken("", null); // TODO: 实现撤销所有
RefreshTokenService.java:86-93  revokeAllUserTokens 已实现但未调用
```

## 影响

攻击者已控制某账号 → 受害者改密码后，攻击者原有会话（未过期 access token + refresh token）完全不受影响，密码重置作为补救手段失效。

## 复现 / 触发条件

A 设备登录 → B 设备改密码 → A 设备仍可正常调接口

## 修复方案（已实施，v1.38.28）

> 说明：第 1 点（改调 `revokeAllUserTokens`）在 ISSUE-026（1.38.26）里已经做掉了。
> 但只做第 1 点仍然不够 —— 撤销 refresh token 管不住**已经签发、尚未过期**的
> access token，而第 2 点"把所有 jti 加黑名单"在技术上不可行：服务端签发时
> 从未记录过每张 jti 属于谁，改密时根本列不出"该用户的所有 jti"。

改为**用户级令牌代次（token version）**：

1) common-module `TokenBlacklistKeys`：新增 `auth:user:token-ver:{userId}` 键、
   `tver` 声明名、`versionOf(Jwt)`、`isStale(tokenVersion, currentVersion)`。
   放在这里是为了和 jti 名单共用同一份契约，三个服务读到的必须是同一批键。
2) auth-service 新增 `UserTokenVersionService`：`current(userId)`（读，fail-open）、
   `bump(userId)`（自增，fail-closed）、`isStale(Jwt)`。
   `JwtTokenService.generateAccessToken` 写入当前代次；`validateToken` 校验代次；
   `AuthController.updatePassword` 在撤销 refresh + 吊销当前 token 之后自增代次。
3) gateway `RevocationAwareReactiveJwtDecoder`：解码后补一次代次查询，落后即抛
   `JwtException`（ISSUE-026 的 jti 名单判断保持独立一层）。
4) notification-service `TokenRevocationChecker.isStaleGeneration`：WS 握手同步判定，
   否则 HTTP 侧封了、推送通道还在给攻击者推数据。

设计取舍：
- **只判落后，不判超前**：Redis 代次数据回退时最多退回"改密前"的状态，
  不会把全体用户永久锁在门外（与 fail-open 口径一致）。
- **代次键不设 TTL**：它是长期状态，键过期会让改密前的旧令牌复活。
- **缺 `tver` 声明按第 0 代**：升级前签发的旧令牌在该用户改过密码后立即失效，
  正是升级时想要的效果。
- **读取 fail-open / 自增 fail-closed**：读不到宁可放过（避免全站 401）；
  自增失败必须抛出（改密却没踢掉会话不能静默报成功）。

## 修复前取证

一次性 `BeforeFixSessionFixationTest`（2 例，取证后删除，跑在 ISSUE-026 之后的代码上）：

- 复刻 `updatePassword` 的全部动作（撤销全部 refresh + 吊销当前 access token）之后，
  **另一台设备的 access token `validateToken` 仍为 true**（本机那张为 false）——
  会话固化实锤：改密码对已泄露的令牌毫无作用
- 令牌里没有任何代次声明（`tver` / `tokenVersion` / `pwdEpoch` 全为 null）

## 修复后验证

- common-module `TokenBlacklistKeysTest` 新增 2 例：代次键契约、声明取值（数字 / 数字串 /
  缺失 / 非法值）、只判落后。
- auth-service 新增 `UserTokenVersionServiceTest`（10 例）与 `SessionFixationTest`（4 例）：
  签发写入当前代次、改密后另一台设备的令牌一并失效、改密后新签发的令牌照常可用、
  未改过密码的用户不会被误杀；改密路径的代次自增失败必须抛出。
- gateway `RevocationAwareReactiveJwtDecoderTest` 新增 4 例：代次落后 → 拒绝、
  代次一致 → 放行、缺声明 + 已自增 → 拒绝、查的是共享键。
- notification-service 新增 `TokenRevocationCheckerTest`（6 例）。
- 真实冒烟（启动 auth-service，本机 MySQL + Redis）：A / B 两台设备分别登录 →
  改密 → `/api/auth/me` **A 401（jti 名单）、B 401（代次落后）**；
  改密前两者均为 200；新密码重新登录 200、旧密码 401。
- 回归：common 79、auth 94、gateway 74、notification 27、trip 149、plan 124、worker 45，
  全仓库 BUILD SUCCESS。

## 遗留技术债

- 代次键不设 TTL，长期占用（每个改过密码的用户一个键，量级可控）；
- 「退出所有设备」入口尚未在控制器层暴露，目前只有改密路径触发代次自增；
- 用户注销 / 长期禁用账号等场景同样应自增代次，尚未接入。
