# ISSUE-004 · 网关 Actuator 完全开放，可枚举内部拓扑并动态注入恶意路由

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-004 |
| 优先级 | **P0** |
| 模块 | gateway |
| 类型 | 安全-配置 |
| 状态 | **CLOSED**（已修复） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发（TripForge Dev Agent） |
| 修复日期 | 2026-10-09 |
| 验证版本 | 1.38.4 |

## 实际改动

**一句话摘要**：网关 `/actuator/**` 由整体 `permitAll()` 收敛为「仅 `/actuator/health` 匿名 + 其余要求 ROLE_ADMIN」，并同步关闭 `gateway` / `circuitbreakers` / `ratelimiters` 端点、`health.show-details` 改 `when_authorized`；修复中发现默认 JWT 转换器不认 `roles` 声明（会让 ADMIN 判断恒 false），一并补上角色映射。

- 提交信息：`fix(gateway): Actuator 收敛为 health 匿名 + 其余 ADMIN，并关闭 gateway 路由读写端点`

### 改动清单

| 文件 | 动作 | 要点 |
|---|---|---|
| `gateway/.../config/SecurityConfig.java` | 修改 | `/actuator/health`（含 `/actuator/health/**`）permitAll，其余 `/actuator/**` `.hasRole("ADMIN")`；新增 `jwtAuthenticationConverter()`（roles → ROLE_*） |
| `gateway/src/main/resources/application.yml` | 修改 | exposure 移除 gateway/circuitbreakers/ratelimiters 并 `enabled: false`；`show-details: always` → `when_authorized` |
| `gateway/src/test/.../ActuatorSecurityTest.java` | 新增 | 10 例（拓扑枚举 / 路由注入 / refresh / info / metrics / health 明细 / 业务路径回归） |

### 踩坑记录（值得记住）

Spring Security 默认的 `JwtGrantedAuthoritiesConverter` 只认 `scope` / `scp` 声明且前缀为 `SCOPE_`。本项目角色写在 `roles` 声明里 —— **只把规则改成 `hasRole("ADMIN")` 是不够的**，不配转换器则所有人都不是 ADMIN（要么全 403、要么被迫退回 permitAll）。因此本次必须同时装配 `JwtAuthenticationConverter` + `ReactiveJwtAuthenticationConverterAdapter`；TC-07/TC-08（USER 403 / ADMIN 200）专门锁定这一点。

### 保留事项（有意不做）

- `metrics` / `prometheus` 仍保留暴露，但需 ADMIN 认证。若将来要接 Prometheus 匿名抓取，正确做法是另开 `management.server.port` 并限制来源网络，而不是重新放开 `/actuator/**`。
- `/actuator/health` 必须保持匿名：`start-all.ps1` 的 `Test-HttpUp` 用它做启动探活（只判断 2xx/3xx，`when_authorized` 下匿名返回 `{"status":"UP"}` 仍满足）。

## 位置

gateway/.../config/SecurityConfig.java:47；gateway/src/main/resources/application.yml:141-154

## 问题描述

SecurityConfig 对 /actuator/** 全量 permitAll，而 management 暴露了 health,info,metrics,prometheus,gateway,circuitbreakers,ratelimiters，其中 gateway 端点启用后 Spring Cloud Gateway 会暴露POST /actuator/gateway/routes/{id} 路由写入与 /actuator/gateway/refresh。health 还配了 show-details: always。

## 代码证据

```
SecurityConfig.java:47   .pathMatchers("/actuator/**").permitAll()
application.yml:145-154
  exposure.include: health,info,metrics,prometheus,gateway,circuitbreakers,ratelimiters
  endpoint.gateway.enabled: true
  endpoint.health.show-details: always
```

## 影响

1) GET /actuator/gateway/routes 可枚举全部内部微服务拓扑与下游 URI（localhost:8081~8085），为直连攻击提供情报；
2) 可动态注入一条把任意路径转发到攻击者服务器的路由，持续窃取所有经网关用户的 Authorization 头与个人数据；
3) health 详情泄露 MySQL/Redis/Kafka 组件状态。

## 复现 / 触发条件

curl http://gateway:8086/actuator/gateway/routes（无需任何认证）

## 修复建议

1) ~~SecurityConfig 改为仅放行 /actuator/health，其余需 ADMIN 认证~~ ✅ 已实现（含 `/actuator/health/**` 子路径）
2) ~~management exposure 移除 gateway、circuitbreakers、ratelimiters~~ ✅ 已实现（并额外 `enabled: false` 双保险）
3) ~~health show-details 改为 when_authorized~~ ✅ 已实现
4) 补充（issue 未列出但必需）：配置 `jwtAuthenticationConverter()` 把 `roles` 声明映射为 `ROLE_*`，否则 `hasRole("ADMIN")` 恒为 false

## 修复后验证（2026-10-09）

| 验证项 | 结果 |
|--------|------|
| `mvn -o -pl gateway -am test` | BUILD SUCCESS：gateway **15/15**（`ActuatorSecurityTest` 10 + `JwtAuthenticationFilterTest` 5）、common-module **21/21** ✅ |
| 修复前复现（HEAD `85ada89` 打包对照实例，端口 8096） | 匿名 / USER / ADMIN 访问 `/actuator/gateway/routes` **全部 200**（响应含 route_id、Predicates，**并回显 `X-Internal-Token` 明文**）；`POST /actuator/gateway/routes/evil` 匿名 **201**；`POST /actuator/gateway/refresh` 匿名 200；`/actuator/health` 匿名含 `components` ❌ 漏洞成立 |
| 修复后同脚本对照 | `gateway/routes`：匿名 **401** / USER **403** / ADMIN **404**（端点已禁用）；注入 POST **401**、refresh **401**、info 匿名 **401**；metrics USER **403** / ADMIN **200**；health 匿名 **200** 仅 `{"status":"UP"}` ✅ |
| 业务链路回归 | `/` 匿名 200、`/api/trips` 匿名 401 / USER 200、`/ws/notify` 匿名 401 —— 与修复前一致 ✅ |
| 改动面 | 仅 gateway（SecurityConfig + application.yml + 1 新测试），未触碰其它服务 ✅ |

> 验证实例需 `-Djwt.public-key=<PEM>` 启动：`*.pem` 已被 `.gitignore` 排除，从 HEAD 拉起的工作树不含密钥，属既有部署约定（`JWT_PUBLIC_KEY` 注入），非本次改动问题。

- **验证人**：开发（自测，证据见上表）
- **测试复核签字**：⏳ 待测试复核后签字关闭
