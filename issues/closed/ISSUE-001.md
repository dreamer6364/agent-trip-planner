# ISSUE-001 · 网关身份头注入链：客户端 X-User-Id 未清洗 + 自身不验签，可冒充任意用户

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-001 |
| 优先级 | **P0** |
| 模块 | gateway / common-module |
| 类型 | 安全-越权 |
| 状态 | **CLOSED**（已修复） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发（TripForge Dev Agent） |
| 修复日期 | 2026-10-08 |
| 验证版本 | 1.38.1 |

## 实际改动

**一句话摘要**：网关入口无条件剥离客户端身份头（过滤器内为主 + `default-filters` 防御）+ `JwtAuthenticationFilter` 改用已配置的 `ReactiveJwtDecoder` 验签后再注入 + 下游 `GatewayHeaderAuthFilter` 增加 `X-Internal-Token` 来源可信校验（fail-closed），三道防线补齐身份头注入链。

- 提交信息：`fix(gateway): 清洗客户端身份头并改用 JwtDecoder 验签`
- 改动文件：
  - `gateway/src/main/resources/application.yml` — `default-filters` 由 `[]` 改为 `RemoveRequestHeader=X-User-Id / X-User-Roles / X-User-Email / X-User-Name / X-Internal-Token`；新增 `gateway.internal-token: ${GATEWAY_INTERNAL_TOKEN:}`
  - `gateway/.../filter/JwtAuthenticationFilter.java` — 注入 `ReactiveJwtDecoder`，`decode().flatMap(...).onErrorResume(...)` 验签后注入（无 `.block()`）；删除手写 `token.split("\\.")` + base64 解析与误导性注释；过滤器内**先剥离 5 个客户端可伪造头**（4 个 `X-User-*` + `X-Internal-Token`）再注入验签结果；`getOrder()` 保持 `HIGHEST_PRECEDENCE+10`
  - `gateway/.../config/RouteConfig.java` — 5 条路由统一注入 `X-Internal-Token`（值取自 `${GATEWAY_INTERNAL_TOKEN}`）
  - `common-module/.../security/GatewayHeaderAuthFilter.java` — 新增内部令牌定长比对（`MessageDigest.isEqual`），未配置/缺失/不匹配则忽略全部 `X-User-*` 按匿名处理
  - `trip-service` / `plan-service` / `notification-service` 的 `SecurityConfig.java` — 注册过滤器时传入 `@Value("${gateway.internal-token:}")`
  - `trip-service` / `plan-service` / `notification-service` 的 `application.yml` — 新增 `gateway.internal-token: ${GATEWAY_INTERNAL_TOKEN:}`
  - `start-all.ps1` — `.env` 白名单新增 `GATEWAY_INTERNAL_TOKEN`，缺失时输出告警
  - `.env.example` — 登记 `GATEWAY_INTERNAL_TOKEN` 及 `openssl rand -hex 32` 生成命令
  - 新增测试：`gateway/.../filter/JwtAuthenticationFilterTest.java`（5 例）、`common-module/.../security/GatewayHeaderAuthFilterTest.java`（6 例）
- 设计要点（与任务单描述的差异已说明）：
  - **`default-filters` 对 Java DSL 路由不生效**：经对 gateway 4.0.9 字节码核对，`getDefaultFilters` 仅被 `GatewayProperties` 与 `RouteDefinitionRouteLocator` 引用，5 条 DSL 路由不会套用该配置 → 真正生效的清洗在 `JwtAuthenticationFilter` 内（任务单第一道防线保留作为 YAML 路由的防御层）；
  - `AddRequestHeader` 网关过滤器使用 `HttpHeaders.add`（**追加**而非覆盖），因此客户端的 `X-Internal-Token` 必须在路由过滤器之前剥离 —— 这是 `getOrder()` 保持 `HIGHEST_PRECEDENCE+10`（早于路由过滤器 index ≥ 0 与 `RouteToRequestUrlFilter(10000)`）的原因；
  - fail-closed 选型：未配置内部令牌时**拒绝信任身份头**，而非启动失败 —— 密钥缺失只造成「401 功能不可用」，可由启动告警发现；启动失败会在 IDE / 控制台等未注入 `GATEWAY_INTERNAL_TOKEN` 的场景阻断全部服务，且无法保证所有运行方式都注入成功。
- 验证结果（2026-10-08）：

| 项 | 结果 |
|----|------|
| `mvn -o -pl gateway,common-module -am test` | BUILD SUCCESS：gateway **5/5**、common-module **21/21**，合计 **26/26** |
| `mvn -o -DskipTests compile`（全 8 模块） | BUILD SUCCESS |
| 复现 curl 静态复核 | 伪造 `X-User-Id` / `X-User-Roles` / `X-Internal-Token` 在 `JwtAuthenticationFilter` 被剥离；下游仅在内部令牌匹配时才认 `X-User-*` → 匿名请求无法携带伪造身份 |
| 服务实测 | 按任务单 §六要求**未启动服务**，仅静态修改 + 编译/单测验证 |

- 文档：`docs/CHANGELOG.md` / `docs/BUGFIX.md` 已登记 1.38.1

## 位置

gateway/.../filter/JwtAuthenticationFilter.java:52-94；gateway/.../config/RouteConfig.java:22-46；gateway/src/main/resources/application.yml:19-21；common-module/.../security/GatewayHeaderAuthFilter.java:42-62

## 问题描述

整条链路没有任何一处删除客户端传入的身份头。网关 JwtAuthenticationFilter 只做 mutate().header() 追加身份头，且解析 JWT 时不验签（注释写『网关已验签』但该前提在 permitAll 路径上不成立）；下游 GatewayHeaderAuthFilter 只要看到 X-User-Id 就无条件写入 SecurityContext，roles 直接转成 ROLE_*。

## 代码证据

```
JwtAuthenticationFilter.java:56-73
  // 简化：解析 JWT payload (不验签，网关已验签)
  String[] parts = token.split("\\.");
  ... payload 直接 base64 解码取 sub/roles，无任何 RSA 验签
GatewayHeaderAuthFilter.java:42-53
  String userId = request.getHeader("X-User-Id");
  if (StringUtils.hasText(userId)) { ... rolesStr.split(",") -> ROLE_* }
```

## 影响

匿名攻击者可在所有网关白名单路径上冒充任意用户（含 ROLE_ADMIN），读写他人行程、触发 AI 规划消耗配额、篡改偏好。绕过全部认证，不需要任何密钥或合法 token。

## 复现 / 触发条件

curl http://gateway:8086/api/agent/stream -H 'X-User-Id: 8a7f1c2e-<受害用户UUID>' -H 'X-User-Roles: ADMIN'（无需 Authorization 头）

## 修复建议

1) gateway application.yml 的 default-filters 增加 RemoveRequestHeader=X-User-Id / X-User-Roles / X-User-Email / X-User-Name；
2) JwtAuthenticationFilter 改为使用已配置的 ReactiveJwtDecoder 验签后注入，删除手写 base64 解析；
3) GatewayHeaderAuthFilter 增加『请求来自可信内部来源』校验（内部 token 或 mTLS），非网关来源一律忽略这些头。
