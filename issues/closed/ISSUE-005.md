# ISSUE-005 · 限流体系从未挂载，RedisRateLimiter 与 KeyResolver 全部是死代码

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-005 |
| 优先级 | **P0** |
| 模块 | gateway |
| 类型 | 安全-可用性 |
| 状态 | **CLOSED**（已修复） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发（TripForge Dev Agent） |
| 修复日期 | 2026-10-09 |
| 验证版本 | 1.38.5 |

## 实际改动

**一句话摘要**：`RouteConfig` 5 条路由逐条挂载 `requestRateLimiter`（三档令牌桶，覆盖认证 / 业务 / AI 规划 / WebSocket），并把限流器从 Spring Cloud Gateway 自带 `RedisRateLimiter` 换成自实现的 `RedisTokenBucketRateLimiter` —— 因为前者在 Redis 3.x 上**静默 fail-open**，挂上了也永不生效。

- 提交信息：`fix(gateway): 路由逐条挂载限流并自实现 Redis 令牌桶，修复限流静默失效`

### 改动清单

| 文件 | 动作 | 要点 |
|---|---|---|
| `gateway/.../config/RouteConfig.java` | 修改 | 5 条路由逐条挂 `requestRateLimiter`：auth→auth 档 + authKeyResolver；trip/plan（含 `/api/agent/**`）→api 档 + userKeyResolver；notification 与 `/ws/**`→默认档 + ipKeyResolver；拒绝码 429 |
| `gateway/.../config/RateLimiterConfig.java` | 修改 | 三档限流器改为 `RedisTokenBucketRateLimiter`；新增 `tokenBucketScript()` bean 指向 `scripts/token_bucket.lua` |
| `gateway/.../config/RedisTokenBucketRateLimiter.java` | 新增 | 自实现令牌桶：键名 `request_rate_limiter.{key:routeId}`、`now` 由应用侧传入、异常不吞直接上抛 |
| `gateway/src/main/resources/scripts/token_bucket.lua` | 新增 | 上游脚本的 Redis 3.x 兼容版：去掉 `replicate_commands()`，不再回退 `redis.call('TIME')` |
| `gateway/.../config/ResilientRateLimiter.java` | 修改 | fail-open 包装保持不变；异常统一在此降频告警（30s 一条），使"限流失效"可见 |
| `gateway/src/test/.../RedisTokenBucketRateLimiterTest.java` | 新增 | 7 例（放行/拒绝响应头、now 非空、异常上抛、键名作用域、配置可见性、入参校验） |
| `gateway/src/test/.../RateLimiterMountTest.java` | 新增 | 7 例（各路由拒绝即 429、fail-open、按路由分档不串桶） |
| `gateway/src/test/.../RateLimiterConfigTest.java` | 新增 | 10 例（KeyResolver 三种键格式、容错放行、脚本不含版本受限调用） |

### 踩坑记录（值得记住）

1. **`default-filters` 只对 YAML 路由生效**：本项目的 5 条路由全部由 Java DSL（`RouteLocatorBuilder`）定义，`application.yml` 里的 `default-filters` 对它们没有任何作用。限流必须逐条 `.filters(f -> f.requestRateLimiter(...))`。
2. **SCG `RedisRateLimiter` 在 Redis 3.x 上必然失效，而且是静默的**：
   - 内置脚本首行 `redis.replicate_commands()` 是 Redis 3.2+ 的函数，3.0.x 报 `attempt to call field 'replicate_commands' (a nil value)`；
   - `isAllowed()` 固定把 `now` 传成空串，脚本只能回退 `redis.call('TIME')`，而 Redis 3.0 禁止脚本调用非确定性命令 —— `Write commands not allowed after non deterministic commands`；
   - **最要命的是失败方式**：SCG 内部 `onErrorResume` 成 `allowed=true, remaining=-1`，异常不冒泡、不打 WARN。现象是"路由挂了、响头有了、429 一个没有、日志一片安静"。
   - 排查抓手：响应头 `X-RateLimit-Remaining=-1` 就是这个兜底哨兵值，看到它即可断定脚本执行失败。
3. **本机连不上 Redis 的假象**：Java 解析 `localhost` 优先走 IPv6 `::1`，而本机 Redis 3.0.504 只监听 IPv4，表现为 `Unable to connect to localhost/<unresolved>:6379`。验证时须显式 `-Dspring.redis.host=127.0.0.1`（与代码改动无关）。
4. **`Flux` 没有 `block()`**：`ReactiveRedisTemplate.execute(script, ...)` 返回 `Flux<T>`，取首个结果要用 `next()` + `Mono` 链，别顺手写 `.block()`。

### 保留事项（有意不做）

- **限流失败取向为 fail-open**：Redis 不可用时放行并记录告警，而不是拒绝全部流量。用一个可用性组件把"Redis 抖动"放大成"全站不可用"不可接受；这与认证类组件（JWT 验签、内部令牌）的 fail-closed 取向相反 —— 限流失效只是降低防护强度，认证失效等于失守。
- **时间源取应用侧时钟**：换来每请求只一次 Redis 往返。多节点时钟偏移会影响令牌补充速率，令牌桶为近似语义故可接受；若将来要严格对齐，可改为先取 Redis `TIME` 再执行脚本。
- **未给 `/actuator/**` 或健康检查单独设限流**：探活流量与限流耦合会放大故障，不引入。

## 位置

gateway/src/main/resources/application.yml:19-21、48-57；gateway/.../config/RouteConfig.java:22-46；gateway/.../config/RateLimiterConfig.java:44-108

## 问题描述

application.yml 的 default-filters 为空数组；RouteConfig 中 5 条路由均只有 addRequestHeader，没有任何 requestRateLimiter 过滤器；RateLimiterConfig 里 defaultRateLimiter/authRateLimiter/ipKeyResolver/userKeyResolver/authKeyResolver 定义完整但从未被注入消费。

## 代码证据

```
application.yml:19-21   default-filters: []
RateLimiterConfig.java:44-64
  @Bean @Primary public RedisRateLimiter defaultRateLimiter() { ... }   // 无消费者
RouteConfig.java:22-46  五条路由仅 .filters(f -> f.addRequestHeader(...))
```

## 影响

application.yml 中精心配置的 auth 10/s 限制完全不生效。叠加 ISSUE-024（登录无失败计数）形成无节制的密码爆破面；/api/agent/** 未限流意味着 AI 规划接口可被无限调用造成成本放大。

## 复现 / 触发条件

对 /api/auth/login 连续发起 1000 次请求，无任何 429

## 修复建议

1) RouteConfig 每条路由挂载 requestRateLimiter；或 default-filters 增加限流过滤器；
2) 按路由选用已有 authKeyResolver（认证类）/ userKeyResolver（业务类）；
3) 补集成测试断言限流生效。

## 验证记录（2026-10-09）

| 验证项 | 修复前 | 修复后 |
|---|---|---|
| `POST /api/auth/login`（auth 10/s，并发 20 × 260） | 429=**0** ❌ | 429=**240** ✅ |
| `GET /api/trips/1`（api 50/s） | 429=**0** ❌ | 429=**219** ✅ |
| `GET /api/notifications/unread`（default 100/s） | 429=**0** ❌ | 429=**168** ✅ |
| 降级告警条数 | — | **0**（脚本在 Redis 3.0.504 上正常执行）✅ |
| `mvn -o -pl gateway -am test` | — | gateway **39/39**、common-module **21/21** ✅ |

证据日志：`logs/issue005/before.log`、`logs/issue005/after.log`（对照实例均由 HEAD `564f090` 与修复后源码分别打包，端口 8096）。
