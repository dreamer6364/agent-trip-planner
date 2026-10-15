# ISSUE-056 · Client IP 完全取自客户端可控头，导致审计日志投毒与限流可绕过

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-056 |
| 优先级 | **P2** |
| 模块 | gateway（+ auth-service 加固） |
| 类型 | 安全-可观测 |
| 状态 | **CLOSED**（已修复 · v1.38.56 · 2026-10-15） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发 |
| 复核 | 测试（守卫 36 项全绿 + 两级反向验证） |

## 位置（原）

- `gateway/.../config/RateLimiterConfig.java:170-180`
- `gateway/.../filter/JwtAuthenticationFilter.java:99-106, 149-159`
- `gateway/.../filter/RequestLoggingFilter.java:102-108`

## 问题描述（原始）

三处实现均优先信任 `X-Forwarded-For` 而无代理层数或可信代理校验，且网关还主动把取到的
值向下游传递（`builder.header("X-Forwarded-For", clientIp)`）。`RequestLoggingFilter`
会把该值写入 INFO 日志。

1) 攻击者可伪造任意源 IP 污染审计追踪，安全事件取证失效；
2) 即便修复 ISSUE-005 挂载限流器，攻击者轮换 `X-Forwarded-For` 即可无限刷新令牌桶。

复现：`curl -H 'X-Forwarded-For: 1.2.3.4'` 观察访问日志记录的 IP。

## 根因分析

### 1) 取"第一跳"是最错的选择

每一跳代理都把上一跳**追加到 XFF 的右端**，因此：

```
X-Forwarded-For: <客户端可任意填写>, <proxy1 所见>, <proxy2 所见>
                 ↑ 最左                              ↑ 最右（最近代理亲眼所见）
```

三处代码全都取 `xff.split(",")[0]` —— **最左恰恰是无人复核、客户端可任意填写的位置**。
正确做法是从右往左找第一个不在可信代理列表里的条目（同 Tomcat `RemoteIpValve`）。

### 2) 缺少"谁有资格指定来源 IP"的判断

XFF 只有在 **TCP 对端是可信代理**时才具备意义。客户端直连网关时它纯属噪声，却被赋予了
最高优先级 —— 相当于把"我是谁"的填写权交给了客户端。

### 3) 网关把未净化的值向下游传播

`JwtAuthenticationFilter` 原样写回，污染沿调用链扩散。这里有个**两难**：只删不写的话，
下游会因头缺失回落到 `remoteAddr`（= 网关地址），于是**所有人被算进同一个桶**，登录失败
计数会把全体用户一起锁死。所以必须是"**先删 + 写入认定值**"，而不是二选一。

### 4) 非法字面量从未被校验（最容易被忽略的一条）

XFF 的值会进 INFO 日志（日志注入）与 Redis key（限流桶 / 登录失败计数桶）。修复前任何
字符串都能长驱直入。且此处**不能用 `InetAddress.getByName` 做校验** —— 它遇到非字面量
会去做 DNS 查询，既是阻塞 reactor 线程的隐患，也让网关成了查询放大器。

## 修复内容

1. **新增 `gateway/util/ClientIpResolver`**（不可变、零框架依赖，可在纯单测里构造）：
   - 只有 TCP 对端落在 `gateway.client-ip.trusted-proxies`（默认 `127.0.0.1/32,::1/128`）
     时才解析转发头；否则直接用 TCP 对端；
   - 从右往左找第一个不可信的跳，最多回溯 `max-trust-depth`（默认 2）跳；
   - 多个同名 XFF 头 → 整条视为可疑不采信；
   - **手写 IPv4/IPv6 字面量解析器**（不做 DNS），非法条目直接丢弃；
   - IPv4-mapped IPv6（`::ffff:1.2.3.4`）归一化为 IPv4，避免同一来源落到两个桶；
   - `Builder` 支持 `trustForwardedHeaders(false)` 的最保守模式。
2. **`JwtAuthenticationFilter`**：把 `X-Forwarded-For` / `X-Real-IP` 加入「客户端可伪造」
   清单（先删），再写入认定结果，并新增 `X-Client-IP`。三个头同值 —— 下游习惯取左、取右
   或读 `X-Real-IP` 都拿到同一个答案。缺省构造（`new JwtAuthenticationFilter(decoder)`）
   退化为"只认 TCP 对端"，脱离 Spring 也安全。
3. **`RequestLoggingFilter` / `RateLimiterConfig`**：改用注入的 resolver；`RateLimiterConfig`
   因单测里被直接 `new`，字段默认给最保守值 + `@Autowired(required=false)` setter 覆盖。
4. **`auth-service` 的 `ClientIpResolver` 同步加固**：优先读网关写入的 `X-Client-IP`；
   XFF 由"取第一跳"改为"取最后一跳"，纵深防御绕过网关直连的情形（既有测试同步更新）。
5. **`application.yml`**：`gateway.client-ip.{trusted-proxies,max-trust-depth,
   trust-forwarded-headers}`，注释写明"不配的后果是所有来源 IP 记成代理自己的地址 ——
   宁可视野变小，也不让客户端自己说了算"。

## 守卫与反向验证

**正向**：gateway `ClientIpResolverTest` **15 项** + `ClientIpPropagationTest` **13 项**，
auth-service `ClientIpResolverTest` **8 项**（含 3 条新增），共 36 项全绿。

- 行为：伪造 XFF 时下游头 / 日志 `remoteAddr` / 限流 key 三处都取真实 TCP 对端；
  前置代理可信时取代理追加的那一跳（`FAKE, 203.0.113.9` → `203.0.113.9`）；
  注入载荷与主机名一律被拒；两个不同伪造头的请求落到同一个令牌桶；
  真实链路（先过 JWT 过滤器净化）下日志里连伪造的头值都不再出现。
- 契约：网关源码里不得再出现 `split(",")[0]` 或 `getFirst("X-Forwarded-For")` 式解析；
  三个使用点都必须调用 `clientIpResolver.resolve(...)`。

**反向验证 A**（三处使用点 + auth 解析器退回旧实现）→ 网关**红 12**、auth **红 3**：

- `expected: "ip:203.0.113.7:/api/trips/1" but was: "ip:1.2.3.4:/api/trips/1"`
- `X-Forwarded-For 实际 ["1.2.3.4"]`（下游收到的仍是伪造值）
- `spoofedLeadingHopIsIgnored expected <203.0.113.9> but was <1.2.3.4>`
- `RateLimiterConfig.java 仍在手写 XFF 解析（应统一走 ClientIpResolver）`

**反向验证 B**（新增文件用语义退化）：

| 退化 | 红 | 取证 |
|---|---|---|
| 取最左一跳 | 4 | `trustedProxyChainResolvesRealClient` / `depthLimitStopsBacktracking` |
| 信任所有对端（`0.0.0.0/0`） | 8 | `expected "203.0.113.7" but was "1.2.3.4"` |
| 去掉 IP 字面量校验 | 2 | `invalidTrailingHopIsDropped` / `injectionPayloadInTrailingHopIsDropped` |

恢复后 28/28（gateway）+ 8/8（auth）全绿；全仓 `mvn -B clean test` 通过。

## 一个值得记的教训：反向验证"全绿"时要先怀疑守卫漏了场景

首版做「去掉 IP 字面量校验」的退化时，**26 项全绿**。查下来是：XFF 只有一跳时会走
fallback 分支，而 fallback 里仍有 `IpLiterals.toBytes(...)` 校验兜底 —— 退化没覆盖到
真正危险的位置（**载荷写在最右一跳**）。补了两条用例（解析器 + 过滤器各一条）后，退化
才如实变红 2 项。

> 反向验证退化后仍然全绿，多半不是"代码没退化"，而是**守卫漏了某个场景**。

## 复核结论

"来源 IP 是谁"原本完全由请求头决定 —— 审计、限流、登录失败计数三条链路同时失真，且
污染还会被网关主动传播到下游。现在取值规则收敛到一个可单测的模块、下游只接收网关认定
值、非法字面量一律拒绝，并有契约断言防止有人再手写一份第一跳解析。**同意关闭。**

## 遗留

- IP 维度限流的 key 仍**只有 IP**：共享出口 NAT 下的正常用户会共用一个桶；认证用户理论
  上应叠加 userId 维度。本次只修"IP 怎么来的"，未改限流 key 语义（ISSUE-005 的
  `userKeyResolver` 已有 userId 分支，但默认路由走的是 `ipKeyResolver`）。
- 部署在前置反向代理后必须配 `TRUSTED_PROXIES`，否则来源 IP 一律记成代理自己的地址
  （行为安全但视野变小）。
- `RateLimiterConfig` 用 setter 注入而非构造注入，是为了兼容单测里直接 `new` 的写法；
  后续若重构测试可改为构造注入。
