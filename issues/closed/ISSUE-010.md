# ISSUE-010 · /api/internal/** 全放行且 InternalController 无任何鉴权

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-010 |
| 优先级 | **P0** |
| 模块 | trip-service（含 gateway / planning-worker 配套改动） |
| 类型 | 安全-越权 |
| 状态 | **CLOSED**（已修复并验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发 |
| 修复日期 | 2026-10-09 |
| 修复版本 | 1.38.10 |

## 位置

trip-service/.../config/SecurityConfig.java:28；trip-service/.../controller/InternalController.java:33-47、92-175；
gateway/.../config/RouteConfig.java:51

## 问题描述

SecurityConfig 把 /api/internal/** 整体 permitAll，而 InternalController 的 getTrip 与 createVersion 均无 @AuthenticationPrincipal、无 token 校验，直接按 tripId 读写，包括修改 current_version_id 与 status。

## 代码证据（修复前）

```
SecurityConfig.java:30   .requestMatchers("/api/internal/**").permitAll()
InternalController.java:155-161
  Trip trip = tripRepository.selectById(tripId);
  trip.setCurrentVersionId(version.getId());
  if ("completed".equals(status)) { trip.setStatus("planned"); }
  tripRepository.updateById(trip);
RouteConfig.java:51      .path("/api/trips/**", "/api/internal/**")   // 网关对外转发
```

## 影响

任何能直达 trip-service:8082 的来源（容器内网、端口泄露）或从公网经网关（带合法 JWT）可覆盖他人行程当前版本与状态。

## 实际改动

### 1. 新增 `InternalServiceAuthFilter`（common-module）

```java
if (!isInternalPath(request)) { filterChain.doFilter(...); return; }      // 只管 /api/internal/**
if (!isTrustedInternalCaller(request)) { writeUnauthorized(response); return; }  // 401，不进入后续链路
SecurityContextHolder.getContext().setAuthentication(
        new JwtAuthenticationToken("internal-service", "", "", List.of(new SimpleGrantedAuthority("ROLE_INTERNAL"))));
try { filterChain.doFilter(request, response); }
finally { SecurityContextHolder.clearContext(); }
```

- 令牌比较用 `MessageDigest.isEqual`（定长比较，避免时序侧信道），且不打印令牌明文
- **服务端未配置令牌时一律 401**（fail-closed）：配置缺失只造成"功能不可用"，而不是"越权"
- 与 `GatewayHeaderAuthFilter` 分工：后者管"是否信任 `X-User-*` 身份头"，本过滤器管"是否有权调内部接口"。内部服务调用不带用户身份头，不能复用后者

### 2. trip-service `SecurityConfig`

```java
.addFilterBefore(new InternalServiceAuthFilter(internalToken), UsernamePasswordAuthenticationFilter.class)
.addFilterBefore(new GatewayHeaderAuthFilter(internalToken), UsernamePasswordAuthenticationFilter.class)
...
.requestMatchers("/api/internal/**").hasRole("INTERNAL")   // 原为 permitAll()
```

### 3. planning-worker 内部调用补令牌

`ResultPersistService`（POST versions / PATCH task status / GET trip）与 `TripServiceClient`（GET version detail）共 4 处请求头加 `X-Internal-Token`，取值 `${gateway.internal-token:}`。

> **部署注意**：worker 未注入 `GATEWAY_INTERNAL_TOKEN` 时该值为空，内部调用会被 401 拒绝（fail-closed）。这是刻意的 —— 宁可"功能不可用"也不要"无鉴权"。

### 4. 网关侧拒绝转发（原 issue 建议第 2 点）

```java
// 必须排在 trip-service 路由之前：Spring Cloud Gateway 按定义顺序匹配
.route("internal-deny", r -> r
        .path("/api/internal/**")
        .filters(f -> f.setStatus(HttpStatus.NOT_FOUND))
        .uri("no://op")
)
.route("trip-service", r -> r.path("/api/trips/**") ...)
```

### 未采纳的建议

建议第 3 点「createVersion 校验 taskId」暂未实现：`planning_tasks` 表归属 plan-service（见 ISSUE-013），trip-service 侧没有可校验的任务来源。令牌鉴权已把攻击面收敛到"持有内部令牌的来源"，进一步收敛需要跨服务任务表，超出本 issue 范围。

## 验证

### 单元测试

| 测试类 | 用例数 | 覆盖 |
|---|---|---|
| `InternalServiceAuthFilterTest` | 6 | 正确令牌放行 / 无令牌 401 / 错误令牌 401 / 未配置令牌 401 / 非内部路径放行且不设身份 / 授予 ROLE_INTERNAL 且结束后清理 SecurityContext |
| `InternalRouteDenyTest`（gateway） | 3 | 带合法 JWT 访问内部接口 404 / 内部版本接口 404 / 普通 `/api/trips/**` 不受影响 |

### 真实服务 before/after（`logs/issue010/`）

| 探针 | 修复前 | 修复后 |
|---|---|---|
| 无令牌 `GET /api/internal/trips/{id}` | **200 泄露 rawInput/时间/状态** | **401** |
| 无令牌 `GET versions/latest` | **200** | **401** |
| 无令牌 `GET versions/{versionId}` | **200 泄露 activities/routes/stats** | **401** |
| 无令牌 `POST versions` | **200 建版成功并改写行程** | **401** |
| 错误令牌 `GET trips/{id}` | **200** | **401** |
| 正确令牌（worker 正常路径） | 200 | **200** |
| 普通业务接口 `GET /api/trips/{id}` | 200 | **200** |

修复前实测细节：无令牌 POST 成功插入新版本，行程活动被替换为「攻击者插入的景点」，`current_version_id` 与 `status`（published → planned）一并被改写。

## 踩坑记录

- **worker 原本不带任何凭据**：改鉴权前必须先把调用方改造完，否则会把规划结果落库链路打断。改造点在 4 处（两个 Service 类），容易漏。
- **路由顺序敏感**：`internal-deny` 必须定义在 `trip-service` 路由之前，否则 `/api/internal/**` 会先被后者匹配。
- **`uri("no://op")`**：SetStatus 过滤器的惯用占位 URI，网关不会真的发起请求。

## 关联

- ISSUE-001（`GatewayHeaderAuthFilter`，同源信任校验；本 issue 新增的是内部接口专用鉴权）
- ISSUE-013（`planning_tasks` 表归属，本 issue 未做 taskId 校验的原因）
