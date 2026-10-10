# ISSUE-024 · 登录失败无限流、无失败计数、无账号锁定，可无门槛密码爆破

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-024 |
| 优先级 | **P1** |
| 模块 | auth-service |
| 类型 | 安全-认证 |
| 状态 | **CLOSED**（已修复并回归验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复日期 | 2026-10-10 |
| 修复版本 | 1.38.24 |
| 验证人 | 测试 |

## 位置

auth-service/.../service/UserService.java:83-101；auth-service/.../controller/AuthController.java:53-68

## 问题描述

authenticate 只做邮箱查找 + BCrypt 比对，无任何失败计数/退避/锁定。全仓库检索 lock|attempt|fail.count|brute 未命中任何鉴权相关实现。叠加 ISSUE-005（限流失效）风险放大。

## 代码证据

```
UserService.java:83-101
  User user = userRepository.findByEmail(email);
  if (user == null) throw AuthException.invalidCredentials();
  if (!passwordEncoder.matches(...)) throw AuthException.invalidCredentials();
  // 无任何失败计数 / 退避 / 锁定
```

## 影响

攻击者可对任意邮箱无限次提交密码而不产生任何阻断信号。

## 复现 / 触发条件

对 /api/auth/login 用脚本连续提交 10000 次错误密码，观察无锁定、无 429

## 修复方案（已落地）

### 1. 新增 `LoginAttemptService`（两级计数 + 临时锁定）

| 维度 | Redis key | 阈值 / 窗口 | 锁定时长 |
|---|---|---|---|
| 邮箱 + 来源 IP | `auth:login:fail:{email}\|{ip}` / `auth:login:lock:{email}\|{ip}` | 5 次 / 15 分钟 | 15 分钟 |
| 仅邮箱（跨 IP 聚合） | `auth:login:dfail:{email}` / `auth:login:dlock:{email}` | 20 次 / 30 分钟 | 15 分钟 |

- **为什么分两级**：只用 email 计数 → 攻击者拿任意 IP 就能把受害者账号反复锁死（二次 DoS）；
  只用 email+IP → 换 IP 轮换爆破即可绕过。两级并存，各自承担一半。
- **Redis 不可用 fail-open**：计数是防御增益而非唯一凭据，一次 Redis 抖动把全站登录打挂的代价
  远大于短暂失去计数能力；网关侧令牌桶（ISSUE-005 已挂到 `/api/auth/**`）仍是第一道闸。
- `getExpire` 返回值收敛：Spring Data Redis 对「键不存在」返回 `null` 或 `-2`、`键无过期时间` 返回 `-1`，
  任何一种都不能被解释成「还剩 -2 / -1 秒锁定期」，统一收敛为 `-1`（未锁定）。
- 全部阈值走 `@Value` 可配（`auth.login.max-attempts` / `lock-minutes` / `attempt-window-minutes` /
  `distributed-max-attempts` / `distributed-window-minutes`），字段带默认初值。

### 2. `UserService.authenticate` 接入计数

调用顺序刻意设计为 **先查锁定 → 再查库/比对**：

1. `assertNotLocked(email, clientIp)` —— 命中锁定直接抛 429，`**早于**任何查库与 BCrypt 比对`。
   BCrypt 是有意设计为慢的，被拿来持续攻击会白白烧 CPU。
2. 密码错误 **和邮箱不存在** 都记一次失败 —— 邮箱不存在同样计数，避免用「失败计数行为差异」
   做用户枚举。
3. 账号禁用/注销属终态，不记失败（也避免攻击者借此把账号进一步锁死）。
4. 校验通过 `resetOnSuccess` 清零两个维度的计数。

保留两参重载 `authenticate(email, password)`（无请求上下文时按 IP=unknown 兜底分桶），
并在 Javadoc 里标注 ISSUE-024 语义。

### 3. `AuthController` 取真实客户端 IP

`ClientIpResolver.resolve(request)` 逐级检查 `X-Forwarded-For`（取最左一跳）→ `X-Real-IP` →
`request.getRemoteAddr()`，未知返回常量 `unknown`（**而不是 `X-Forwarded-For` 原值** —— 该头可被伪造，
伪造者只会把自己的任何 slash 都锁到同一个 unknown 桶，反而更安全）。

### 4. `AuthException.tooManyAttempts(retryAfterSeconds)` → HTTP 429

details 带 `retryAfterSeconds` 供客户端展示倒计时；`TOO_MANY_ATTEMPTS` 是新错误码，
挂在既有 `GlobalExceptionHandler` 的 `BizException` 分支上。

### 5. `application.yml` 新增 `auth.login.*` 配置项（默认值即上述阈值）

## 验证证据

**修复前**（把 `UserService` / `AuthController` 还原到 HEAD，保留新增类，用反射构造 + 反射
调用两参 `authenticate` 的兼容用例跑同一份断言）—— 连续 20 次错误密码：

```
twentyWrongPasswords_mustLockAccount   expected: <ACCOUNT_LOCKED> but was: <INVALID_CREDENTIALS>
everyFailure_mustBeCounted             Wanted but not invoked: recordFailure(..)
beforePasswordCheck_mustAssertNotLocked Wanted but not invoked: assertNotLocked(..)
Tests run: 3, Failures: 3
```

**修复后**：新增 22 例 —— `LoginAttemptServiceTest` 9（两级计数 / 跨 IP 聚合 / 达到阈值触发锁定 /
成功清零 / 邮箱脱敏 / Redis 异常 fail-open / `getExpire` 返回 null 与 -1 均按未锁定处理）、
`UserServiceLoginLockoutTest` 7（锁定后不再走 BCrypt、邮箱不存在同样计数、禁用账号不计数、
成功后清零、_registration 不碰计数）、`ClientIpResolverTest` 6（XFF 取最左一跳 / 多跳截断 /
XFF 伪造超限回落 Real-IP / 无头回落 RemoteAddr / 未知常量 / null 不 NPE）。
auth-service **41/41** 通过，全仓库 `test-compile` BUILD SUCCESS。

**真实 HTTP 冒烟**（打包后启 auth-service 8081 + 本机 MySQL/Redis，注册临时账号后连续提交错误密码）：

```
attempt 1..5  → 401 INVALID_CREDENTIALS     「邮箱或密码错误」
attempt 6     → 429 TOO_MANY_ATTEMPTS       「登录失败次数过多，账号已被临时锁定，请稍后再试」
                 details: {"retryAfterSeconds": 900}
```

冒烟账号已从 `trip_planner.users` 删除（`remaining_smoke_users = 0`），服务进程已停止。

## 修复建议（原始）

1) 引入失败计数（Redis，key=email 或 email+IP），超过阈值锁定 N 分钟；
2) 成功登录清零计数；
3) 接入 ISSUE-005 修复后的网关限流；
4) 记录登录失败审计日志。
