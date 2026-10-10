# ISSUE-026 · 登出后 access token 仍有效 + refresh token 不轮换，泄露后 30 天内无限可用

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-026 |
| 优先级 | **P1** |
| 模块 | auth-service |
| 类型 | 安全-会话 |
| 状态 | **CLOSED**（已修复并回归验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复日期 | 2026-10-10 |
| 修复版本 | 1.38.26 |
| 验证人 | 测试 |

## 位置

auth-service/.../controller/AuthController.java:70-102；auth-service/.../service/RefreshTokenService.java:60-68、86-93；auth-service/.../service/JwtTokenService.java:60

## 问题描述

logout 只 revoke refresh token，jti 声明已生成但全仓库无 jti 校验或黑名单查询，access token TTL 15 分钟内仍全权限可用。refresh 接口原样回传同一个 refresh token（不轮换），validateAndGetUserId 只读不删除，无重放检测。

## 代码证据

```
AuthController.java:83  .refreshToken(request.getRefreshToken())   // 原样返回同一个
RefreshTokenService.java:60-68  findUserIdByToken(...) 只读，不删除、不新发
JwtTokenService.java:60  .claim("jti", UUID.randomUUID().toString())  // 生成但从不校验
```

## 影响

用户登出后攻击者持有截获的 access token 仍可访问 15 分钟；持有 refresh token 可无限续期 30 天，且合法用户与攻击者共用同一 token 时系统无法察觉。

## 复现 / 触发条件

登录 → 登出 → 用登出前的 access token 调 /api/auth/me 观察仍返回 200

## 修复方案（已落地）

### 1. Access Token 吊销名单（jti → Redis）

新增 `common-module` `TokenBlacklistKeys`（键名 + TTL 契约，三个服务共用同一份口径）
与 auth-service `TokenBlacklistService`：

```
键      auth:jti:blacklist:{jti}
TTL     exp - now + 120s（clock skew 补偿，至少 60s）
写入    logout / 改密 / 风控
读取    auth-service 过滤器、gateway 解码器、notification WS 握手
```

TTL 只覆盖令牌原本的剩余寿命：过期之后 JWT 自己的时间戳校验就会拒绝它，
再留名单纯属浪费，因此到点自动消失、无需清理任务。

`JwtTokenService.validateToken` 在验签 + exp 之后补一次名单查询；
`revokeAccessToken(token)` 解码取 jti 后写入（令牌坏掉时静默跳过，不让登出接口失败）。

> **失败策略：fail-open**。名单是安全增益而非凭据本身 —— Redis 抖动时按"未吊销"放行
> 并打 ERROR。最坏情况只是回到修复前状态，全站 401 才是新的可用性事故。

### 2. 三处接收端同步（缺一处就是"这边登出、那边照收"）

| 服务 | 位置 | 改动 |
|---|---|---|
| auth-service | `JwtAuthenticationFilter` → `JwtTokenService.validateToken` | 验签后查名单 |
| gateway | 新增 `RevocationAwareReactiveJwtDecoder` | 装饰在 `NimbusReactiveJwtDecoder` 外层，命中名单抛 `JwtException` |
| notification-service | 新增 `TokenRevocationChecker`，握手拦截器调用 | 登出后 WS 也不能再连 |

### 3. 为什么名单要用一条独立的 Redis 连接

名单是"auth 写、gateway / notification 读"的共享数据，而三个服务现有的
`spring.data.redis.database` 分别是 **0 / 5 / 4**。复用主连接的结果就是
"auth 写进 db0、网关去 db5 查，永远查不到"——假修复。
因此给名单一条 `auth.token-blacklist.redis-database`（默认 0，可用
`TOKEN_BLACKLIST_REDIS_DB` 覆盖）的专用连接工厂，不动各服务既有用途（限流桶等）。

> 踩过的坑：bean 不能声明成 `StringRedisTemplate` / `ReactiveStringRedisTemplate`
> —— 那是自动配置 bean 的具体类型，再注册一个同类 bean 会让登录失败计数、
> Spring Cloud Gateway 的 `RedisRateLimiter` 变成**歧义注入，服务直接起不来**。
> 统一声明为父类型 `RedisTemplate<String, String>` / `ReactiveRedisTemplate<String, String>`
> + 字符串序列化器，取用处用 `@Qualifier("blacklistRedisTemplate")`。

### 4. Refresh Token 轮换 + 重放检测

`RefreshTokenService` 重写刷新路径：

```
rotate(token, deviceId):
  索引命中  → 校验设备 → 与本体交叉校验 → consume(删本体 + 删索引 + 写墓碑) → 签发新 token
  索引不在、墓碑在 → 重放 → revokeAllUserTokens(userId) → 抛 REFRESH_TOKEN_REPLAY
  都不在 → 抛 REFRESH_TOKEN_REVOKED
```

墓碑 TTL 与令牌有效期一致：重放窗口必须覆盖整张 token 的寿命，
否则 30 天有效期的后半个月就成了"随便重放"的盲区。

`revokeRefreshToken`（登出）同样写墓碑 —— 用户已明确表示下线，
之后任何残留使用都按异常处理。新增 `TokenException.refreshTokenReplayDetected()`（401）。

### 5. 反向索引取代 KEYS 全表扫描

新增 `auth:refresh:idx:{token} → userId|deviceId`，刷新一次 GET 定位；
`revokeAllUserTokens` 改为遍历 `device:{userId}` 集合逐个删除（顺带清索引），
生产环境不再出现 `KEYS refresh_token:*:device`（单线程 Redis 会被阻塞）。

### 6. 改密路径的空实现补上

`jwtTokenService.revokeRefreshToken("", null)`（挂了很久的 TODO，空串匹配不到任何 token）
→ `revokeAllRefreshTokens(userId)`，并吊销当前这张 access token。

## 验证证据

**修复前**（主代码还原到 HEAD，临时取证用例 8 例全通过，取证后删除）：

```
logout_neverTouchesAccessToken        verifyNoMoreInteractions 通过 → access token 零处理
refresh_returnsSameRefreshToken       响应 refreshToken == 请求值（原样回传）
oldRefreshToken_isReusableForever     同一张 token 连续 validateAndGetUserId 5 次次次成功
oldServiceHasNoRotationApi            RefreshTokenService.rotate 不存在
findUserIdByToken_usesKeysScan        verify(redis).keys("refresh_token:*:device-A")
jwtTokenServiceHasNoRevocation        无 revokeAccessToken / rotateTokens / tokenBlacklistService
updatePassword_callsEmptyStringRevoke verify(jwtTokenService).revokeRefreshToken("", null)
```

**真实冒烟**（本机 MySQL + Redis，auth-service 实际启动）：

```
POST /api/auth/register          → 200（access + refresh）
GET  /api/auth/me（登出前）      → 200
POST /api/auth/logout            → 200
GET  /api/auth/me（登出后）      → 401 UNAUTHORIZED        ← 核心证据
POST /api/auth/refresh（第 1 次）→ 200，refresh token 与旧的不同
POST /api/auth/refresh（用旧的） → 401 REFRESH_TOKEN_REPLAY ← 重放检测生效
```

**回归**：新增 41 例（`TokenBlacklistKeysTest` 6 / `TokenBlacklistServiceTest` 10 /
`JwtTokenServiceRevocationTest` 8 / `RefreshTokenRotationTest` 12 /
`AuthControllerLogoutTest` 4 / `RevocationAwareReactiveJwtDecoderTest` 6 /
握手拦截器 Revocation 2）；common 77/77、auth 79/79、notification 21/21、gateway 51/51，
连带 trip 149/149、plan 124/124、worker 45/45，全仓库 BUILD SUCCESS。

## 遗留技术债

- 名单依赖 Redis，Redis 不可用时 fail-open（见上）；
- access token 仍无"按用户全部下线"的能力（只能吊销已知的 jti），
  真正需要时应引入 `token_version` 或缩短 TTL + 强制刷新；
- 设备绑定校验较严格：登录未带 `X-Device-Id`（记为 `default`）而刷新带了别的 deviceId 会被拒绝，
  与修复前口径一致，但前端需要保证两端传值一致。

## 修复建议（原始）

1) 引入 Redis 黑名单，logout 时把 jti 加入黑名单（TTL=剩余有效期）；
2) 网关/资源服务校验 jti 不在黑名单；
3) refresh token 改为轮换（每次换新并作废旧），增加重放检测（旧 token 二次使用即吊销整个家族）。
