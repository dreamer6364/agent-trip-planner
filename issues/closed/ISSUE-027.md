# ISSUE-027 · CORS 反射任意 Origin 且允许携带凭证，等同关闭同源策略

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-027 |
| 优先级 | **P1** |
| 模块 | gateway |
| 类型 | 安全-配置 |
| 状态 | **CLOSED**（已修复 1.38.27，commit 见 CHANGELOG） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复日期 | 2026-10-10 |
| 修复版本 | v1.38.27 |

## 位置

gateway/.../config/StaticResourceConfig.java:59-81；gateway/.../config/SecurityConfig.java:37

## 问题描述

corsWebFilter 把请求里的 Origin 原样回写为 Access-Control-Allow-Origin，同时设 Allow-Credentials: true 与 Allow-Headers: *。此外 SecurityConfig 对所有 OPTIONS 请求无条件放行，任何受保护 API 的预检都会成功。

## 代码证据

```
StaticResourceConfig.java:63-73
  if (origin != null) response.getHeaders().add(ACCESS_CONTROL_ALLOW_ORIGIN, origin);
  response.getHeaders().add(ACCESS_CONTROL_ALLOW_HEADERS, "*");
  response.getHeaders().add(ACCESS_CONTROL_ALLOW_CREDENTIALS, "true");
SecurityConfig.java:37  .pathMatchers(HttpMethod.OPTIONS, "/**").permitAll()
```

## 影响

任意站点 evil.com 可用 fetch(..., {credentials:'include'}) 读取本域响应，配合身份头注入可完成完整攻击。

## 复现 / 触发条件

从 evil.com 发起带 credentials 的跨域请求，观察响应头 Origin 被反射

## 修复方案（已实施，v1.38.27）

1) **删除手写过滤器**：`StaticResourceConfig.corsWebFilter` 整体移除，改由新增的
   `CorsPolicyConfig` 提供 `CorsConfigurationSource`，在 `SecurityConfig` 里通过
   `ServerHttpSecurity.cors(...)` 挂到安全链最前面 —— 预检由 Spring 的
   `CorsWebFilter` / `DefaultCorsProcessor` 短路应答，scheme/host 校验、`Vary` 头
   等细节全部交给官方实现，不再自己拼字符串。
2) **Origin 白名单**：`gateway.cors.allowed-origins`（逗号分隔精确值，支持
   `GATEWAY_CORS_ALLOWED_ORIGINS` 覆盖）。默认空 = 不允许任何跨域来源；未命中
   → 403 且一个 CORS 头都不给。配置中出现 `*` 直接抛 `IllegalStateException`
   启动失败：`*` 与 `Allow-Credentials: true` 浏览器静默拒绝，服务端却毫无察觉。
3) **Allow-Headers 收敛**：`Authorization / Content-Type / Accept / X-Device-Id /
   X-Refresh-Token / X-Requested-With`；内部身份头（`X-User-Id` / `X-User-Roles` /
   `X-Internal-Token`）不在其中，预检声明它们会被拒。
4) **移除 `OPTIONS /** → permitAll`**：预检放行改由 CORS 过滤器按白名单决定，
   受保护端点（如 `/actuator/**`）对非白名单来源的预检同样 403。

## 修复前取证

把网关三个文件还原到 HEAD 后运行一次性 `BeforeFixCorsTest`（4 例全过，取证后删除）：

- `OPTIONS /api/trips` + `Origin: http://evil.com` → **200**，
  `Access-Control-Allow-Origin: http://evil.com`、
  `Access-Control-Allow-Credentials: true`、`Access-Control-Allow-Headers: *`
- 匿名路径 `GET /index.html` + `Origin: http://evil.com` → 响应同样反射该 Origin
- 不带 Origin 的请求 → 响应回写 `Access-Control-Allow-Origin: null`
- `OPTIONS /actuator/metrics`（需 ROLE_ADMIN）→ **200** + 反射 Origin

## 修复后验证

- 新增 `CorsPolicyConfigTest`（12 例，跑真实 `CorsWebFilter`）：白名单回写、非白名单
  403 且无 CORS 头、空白名单连 localhost 都拒、预检声明 `x-user-id` 被拒、
  通配 `*` 抛错、无 Origin 不加头。
- 新增 `CorsOriginReflectionTest`（7 例，`@SpringBootTest` 端到端）：evil.com
  预检 403、白名单预检 200、`/actuator/metrics` 预检 403、匿名路径 evil 403、
  白名单放行、`https://localhost:3000`（白名单只有 http）不命中。
- 真实冒烟（启动网关 jar，`GATEWAY_CORS_ALLOWED_ORIGINS=http://localhost:3000`）：
  evil.com 预检 **403** 无 CORS 头；白名单预检 **200** 且
  `ACAO: http://localhost:3000`、`Allow-Headers: authorization, content-type`；
  `/actuator/metrics` 预检 **403**；无 Origin 请求无 ACAO；evil.com 普通请求 **403**。
- 回归：gateway 70/70、common 77/77、auth 79/79、trip 149/149、plan 124/124、
  worker 45/45、notification 21/21，BUILD SUCCESS。

## 遗留技术债

- 白名单只接受精确值，不支持 `*.example.com` 通配（有意不做：通配 + 凭证最易配错）；
- 前端 dev 走 vite proxy、生产由网关同源托管，均不依赖 CORS，白名单默认为空即可；
  确有第三方域名接入时需显式配置并同步到三处接收端。
