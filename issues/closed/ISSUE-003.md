# ISSUE-003 · WebSocket 握手不验签 + Origin 通配 + 订阅零鉴权，可订阅他人推送频道

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-003 |
| 优先级 | **P0** |
| 模块 | notification-service |
| 类型 | 安全-越权 |
| 状态 | **CLOSED**（已修复） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发（TripForge Dev Agent） |
| 修复日期 | 2026-10-08 |
| 验证版本 | 1.38.3 |

## 实际改动

**一句话摘要**：`notification-service` 的 WebSocket 从「三无」（握手不验签、Origin 通配、订阅无拦截器）改为握手 `JwtDecoder` 强验签（RSA + 强制 exp、fail-closed）+ Origin 白名单（`*` 显式拒绝并告警）+ 入站拦截器真正注册并按目的地白名单鉴权订阅；6/6 与 7/7 两组真实链路对照用例由「攻击全部放行」转为「全部拒绝」。

- 提交信息：`fix(notification): WebSocket 握手强制 JWT 验签 + Origin 白名单 + STOMP 订阅鉴权`

### 改动清单

| 文件 | 动作 | 要点 |
|---|---|---|
| `notification-service/.../config/JwtConfig.java` | 新增 | 读 `jwt.public-key` 构造强校验 `JwtDecoder`（`JwtValidators.createDefault()` + 强制 exp），与 auth-service 1.38.2 同口径；不加载私钥 |
| `notification-service/.../config/JwtHandshakeInterceptor.java` | 修改 | 删除手写 base64 payload 解析，改 `jwtDecoder.decode()`；userId 写入会话属性（不存令牌）；`preSend` 实现 CONNECT / SUBSCRIBE / SEND 鉴权；不再 `setUser()`（见下踩坑） |
| `notification-service/.../config/WebSocketConfig.java` | 修改 | `setAllowedOriginPatterns` 读白名单；新增 `parseAllowedOrigins()` 拒绝 `*` 通配；`configureClientInboundChannel` 真正注册拦截器（原 `interceptors()` 为无参取值器调用） |
| `notification-service/src/main/resources/application.yml` | 修改 | `websocket.allowed-origins` 由 `*` 改为 6 个来源（3000/5173/8086 × localhost/127.0.0.1），支持 `WEBSOCKET_ALLOWED_ORIGINS` 覆盖 |
| `notification-service/pom.xml` | 修改 | 新增 `spring-security-oauth2-jose` / `nimbus-jose-jwt` |
| `notification-service/src/test/.../JwtHandshakeInterceptorTest.java` | 新增 | 17 例（握手验签 8 + 订阅鉴权 9） |

### 踩坑记录

初版在 `preSend` 里 `accessor.setUser(new StompPrincipal(userId))`，真实运行时抛 `IllegalStateException: Already immutable`。反汇编 `spring-websocket-6.0.13` 的 `StompSubProtocolHandler` 确认：项目未注册 Spring Security 的 `ImmutableMessageChannelInterceptor`，入站消息在进入拦截器链之前已 `setImmutable()`。改为**只读**握手阶段写入的会话属性取身份，不改写消息头；TC-17 专门锁定该形态。

### 后续建议（本轮未做）

- 任务维度目的地（如未来的 `/topic/tasks/{taskId}`）必须在 JwtHandshakeInterceptor#isDestinationAllowed 内加入「按 plan-service 校验 taskId 归属」分支，不得直接放行（已在方法 javadoc 用警告固化）；
- ISSUE-030（推送链路会话从不注册 + 进度消息无 userId）与本题相邻，修复 ISSUE-030 时请同步复核 `/user/queue/progress` 的 UserDestinationResolver 解析链路；
- 验证脚本 `verify-issue003-ws-auth.js` / `verify-issue003-stomp.js` 取证完成后删除，等价场景已由 17 个单元测试永久覆盖。

## 位置

notification-service/.../config/JwtHandshakeInterceptor.java:172-198；notification-service/.../config/WebSocketConfig.java:40、46-49；notification-service/src/main/resources/application.yml:73

## 问题描述

validateAndExtractUserId 注释即写明『不验证签名，仅作演示』，base64 解 payload 取 sub 直接作为身份。application.yml 已配好 jwt.public-key 但拦截器从未加载。WebSocketConfig 设 setAllowedOriginPatterns("*")，且 configureClientInboundChannel 里 registration.interceptors() 是无参取值器调用，等于没注册任何订阅拦截器。

## 代码证据

```
JwtHandshakeInterceptor.java:172-194
  // 简化实现：解析 JWT claims (不验证签名，仅作演示)
  ... return sub != null ? sub.toString() : null;
WebSocketConfig.java:40  .setAllowedOriginPatterns("*")
WebSocketConfig.java:48  registration.interceptors();   // 未注册拦截器
JwtHandshakeInterceptor.java:115-119  preSend 对 SUBSCRIBE 只打日志，不做授权判断
```

## 影响

攻击者可自造 JWT 冒充任意用户建立连接，接收其 /user/queue/progress 私有推送（泄露他人行程与规划进度）；或诱导受害者访问恶意页面发起跨站 WebSocket（Origin 通配放行）。

## 复现 / 触发条件

构造 {"sub":"<受害者userId>"} 的无签名 JWT，ws://gateway/ws/planning/<任意taskId> 握手即可订阅

## 修复建议

1) ~~握手拦截器改用 JwtDecoder 验签（复用 application.yml 已配置的 public-key）~~ ✅ 已实现（`JwtConfig` + `jwtDecoder.decode()`）
2) ~~setAllowedOriginPatterns 收敛为本站域名白名单~~ ✅ 已实现（`websocket.allowed-origins`，`*` 显式拒绝并 log.error 告警）
3) ~~configureClientInboundChannel 真正注册入站拦截器，校验 SUBSCRIBE 的 /user/ 前缀与当前认证 userId 一致~~ ✅ 已实现（CONNECT/SUBSCRIBE/SEND 三段鉴权，见「实际改动」）
4) 服务端绑定 taskId 归属，禁止订阅他人任务 —— ⏸ 延后：当前不存在任务维度目的地，已在 `isDestinationAllowed` javadoc 固化为「将来引入必须补归属校验」；一并见 ISSUE-030

## 修复后验证（2026-10-08）

| 验证项 | 结果 |
|--------|------|
| `mvn -o -pl notification-service -am test` | BUILD SUCCESS：notification-service **17/17**（`HandshakeAuthentication` 8 + `SubscribeAuthorization` 9）、common-module **21/21** ✅ |
| 修复前复现（HEAD `3b1f39f` 打包，端口 8097） | 握手 **3/6**、STOMP **3/7**：alg=none 伪造令牌 **101**、篡改 payload 保留真签名 **101**、恶意 Origin **101**；他人会话私有队列 / `/topic/tasks/{他人taskId}` / 裸 `/queue/progress` / SEND 全部无 ERROR（放行） ❌ 漏洞成立 |
| 修复后同脚本对照（端口 8095） | 握手 **6/6**：伪造 401、篡改 401、无令牌 401、恶意 Origin **403**、白名单 Origin 101；STOMP **7/7**：四类越权订阅与 SEND 全部返回 ERROR FRAME ✅ |
| 服务端日志 | `Already immutable` 0 条；拒绝动作落 WARN（`订阅被拒绝: userId=… sessionId=… destination=…`、`STOMP SEND 被拒绝`），日志不打令牌 ✅ |
| 回归 | `mvn -o compile -DskipTests` 全 8 模块 BUILD SUCCESS ✅ |
| 改动面 | 仅 notification-service（3 主类含 1 新增 + application.yml + pom.xml + 1 新测试），未触碰其它服务 ✅ |

> `/actuator/health` 503 为验证机未启 MySQL / Redis 所致（`show-details=always` 下指示器 DOWN），与本次改动无关。

- **验证人**：开发（自测，证据见上表）
- **测试复核签字**：⏳ 待测试复核后签字关闭
