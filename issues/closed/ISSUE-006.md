# ISSUE-006 · 权限注解无切面消费 + 资源权限评估恒放行，RBAC 名存实亡

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-006 |
| 优先级 | **P0** |
| 模块 | common-module / auth-service |
| 类型 | 安全-授权 |
| 状态 | **CLOSED**（已修复，版本 1.38.6） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发 |
| 修复日期 | 2026-10-09 |
| 验证人 | 开发（待测试复核签字） |

## 位置

common-module/.../annotation/RequirePermission.java:8-28；common-module/.../service/PermissionEvaluationService.java:24-26、66-73；auth-service/.../security/CustomPermissionEvaluator.java:35、50；trip-service/.../service/TripService.java:54

## 问题描述

全仓库 grep @Aspect 只有 auth-service 的 CustomPermissionEvaluator，trip-service / plan-service / common-module 没有任何切面消费 @RequirePermission 注解，注解里的 resourceId SpEL 从未解析。PermissionEvaluationService.checkResourcePermission 直接 return true，isAdmin 恒 return false。TripService 注入的 permissionService 是从未调用的死字段。

## 代码证据

```
PermissionEvaluationService.java:66-73
  private boolean checkResourcePermission(...) { return true; }  // 暂时放行
  private boolean isAdmin(String userId) { return false; }        // TODO
USER_PERMISSIONS(:24-26) 已包含 trip:delete / trip:share —— 任何用户都被判定有删除/分享权限
```

## 影响

所有 Controller 上的 @RequirePermission 不产生任何拦截；权限实际只靠 Service 里手写的 userId 比对，一旦漏写即直接越权（见 ISSUE-007/008/009）。同时 ADMIN 角色永不生效。

## 复现 / 触发条件

任意已登录用户请求他人资源，观察是否通过

---

## 修复方案（原建议 → 实际落地）

| 原建议 | 实际做法 | 差异说明 |
|---|---|---|
| 1) 补一个 @RequirePermission 的 AOP 切面（解析 resourceId SpEL），并注册到 trip/plan 服务 | 新增 `RequirePermissionAspect`（common-module，`com.tripplanner.common.aspect`），同时支持方法级 `@annotation` 与类级 `@within` | 不做显式"注册到 trip/plan"：各服务 `scanBasePackages = "com.tripplanner"`，放在 common 包下自动装载，auth/notification 同样生效，避免以后新服务漏注册 |
| 2) checkResourcePermission 接上真实属主查询（按 resourceId 查 trip.user_id 比对） | 新增 SPI `ResourceAccessProvider` + `ResourceAccess`，trip-service 实现 `TripAccessProvider` | common-module 不能反向依赖业务表，必须由服务侧提供取数实现 |
| 3) isAdmin 从用户表 role 字段或 Redis 缓存实现 | 改读认证对象中的 `ROLE_ADMIN` | **`users` 表没有 role 字段**（实测 `DESCRIBE users` 无该列），原建议不可行；角色实际来源是 JWT 的 `roles` 声明 → 网关 `X-User-Roles` → `GatewayHeaderAuthFilter` 加 `ROLE_` 前缀 |
| 4) 复核 USER_PERMISSIONS 基线，trip:delete/trip:share 不应默认全体开放 | 保留在 USER_PERMISSIONS，但**角色命中不再短路放行**，必须再过资源属主校验 | 删除/分享"自己的"行程是正常功能，真正缺陷是资源校验被短路；现在这两项只在属主匹配时才生效 |
| — | 移除 `TripService` 的死字段 `permissionService` | 死代码；权限校验收敛到切面，Service 保留手写 userId 比对做纵深防御 |

## 实际改动清单

| 文件 | 变更 |
|---|---|
| `common-module/.../aspect/RequirePermissionAspect.java` | **新增**。方法级 + 类级两个 advice；取目标类真实方法解析参数名；SpEL 取 resourceId；匿名/解析失败/评估不通过一律抛 `AccessDeniedException` |
| `common-module/.../security/ResourceAccess.java` | **新增**。资源可访问性快照（ownerId + publicReadable） |
| `common-module/.../security/ResourceAccessProvider.java` | **新增**。按资源类型索引的属主查询 SPI |
| `common-module/.../service/PermissionEvaluationService.java` | **重写**。三段式判定（角色权限 → 管理员放行 → 资源级校验）；`isAdmin` 读 `ROLE_ADMIN`；查不到资源/查不到提供者一律拒绝；`ObjectProvider` 注入避免零实现时启动失败 |
| `trip-service/.../security/TripAccessProvider.java` | **新增**。`trip` 类型的属主查询器（读 `trips.user_id` / `is_public`） |
| `trip-service/.../service/TripService.java` | 移除从未调用的 `permissionService` 字段与 import |
| `trip-service/src/test/.../TripService{AuthorName,CreateDraft,DefaultTitle,VerifyCity}Test.java` | 同步去掉构造中的 `permissionService` 实参 |
| `common-module/src/test/.../PermissionEvaluationServiceTest.java` | **新增 17 例** |
| `common-module/src/test/.../RequirePermissionAspectTest.java` | **新增 9 例**（真实 `AspectJProxyFactory` 代理） |
| `trip-service/src/test/.../TripAccessProviderTest.java` | **新增 5 例** |
| `docs/CHANGELOG.md` / `docs/BUGFIX.md` | 1.38.6 |

## 权限判定新语义

```
1. 角色权限：动作必须在角色权限集内（ADMIN 含 admin:* 通配）
2. ADMIN    ：角色权限通过后直接放行，不做资源级校验
3. 资源级   ：声明了 resourceId 就必须查属主
              ├ 属主匹配            → 放行
              ├ 已公开 + 读动作     → 放行
              ├ 资源不存在          → 拒绝
              ├ 无属主查询器        → 拒绝
              └ 属主不匹配          → 拒绝
4. 未声明 resourceId（如"创建行程"）→ 角色级放行即为通过
```

## 验证

### 单元测试

`mvn -o -pl common-module,trip-service -am test`

| 模块 | 结果 |
|---|---|
| common-module | **47/47**（新增 26：`PermissionEvaluationServiceTest` 17 + `RequirePermissionAspectTest` 9） |
| trip-service | **56/56**（新增 5：`TripAccessProviderTest`） |

关键用例：非属主 delete/share 他人行程拒绝（TC-03）、公开行程只读放行但写入拒绝（TC-04/05）、管理员绕过资源校验（TC-06）、查询器缺失/异常 fail-closed（TC-08/13）、`isAdmin` 读 ROLE_ADMIN 回归锁（TC-14）、切片真实代理拦截（切面 TC-01~09）、零实现时上下文仍可启动（TC-17）。

### 真实服务 before/after 对照

同库同数据（种子行程 `ISS006A1` 私有 / `ISS006A2` 公开 / `ISS006B1`，属主 A=`0905f34a…`，无关用户 B=`12f805a8…`），日志见 `logs/issue006/{before,after}.log`，脚本 `logs/issue006/verify.sh`。

| 探针 | 修复前 | 修复后 |
|---|---|---|
| B → A 私有行程 `GET /api/trips/{id}/versions` | **200 泄露全部版本** | **403** |
| B → A 私有行程 `GET /api/trips/{id}/versions/1` | **200 泄露版本详情** | **403** |
| 匿名 → A 私有行程版本历史 | **200 泄露** | **403** |
| B → A 私有行程 `GET` / `export` / `share` / `DELETE` | 403（Service 手写比对兜住） | 403 |
| B → A **公开**行程 `GET /{id}` | 200 | 200（口径保持） |
| B → A 公开行程 `PUT /{id}` | 403 | 403 |
| 属主 A 的 5 条正常路径（版本历史/版本详情/详情/列表/分享信息） | 200/200/200/200/404 | **完全一致，无误伤** |

## 踩坑记录

1. **零实现时 `List<T>` 注入会抛异常**：`PermissionEvaluationService(List<ResourceAccessProvider>)` 在 auth-service / plan-service（无任何实现）会被判定依赖不满足而启动失败。改用 `ObjectProvider<ResourceAccessProvider>.orderedStream()`，并用 TC-17 锁住。
2. **CGLIB 代理下参数名取不到**：`MethodSignature#getMethod()` 可能指向代理类，反射参数名元数据缺失 → SpEL `#id` 解析失败 → 被 fail-closed 拒绝（表现为"全都 403"，很容易误判成权限配置错）。用 `AopUtils.getMostSpecificMethod(method, target.getClass())` 回退到目标类真实方法。
3. **包级私有构造器跨包不可用**：测试在 `com.tripplanner.common.aspect`，服务在 `…common.service`，varargs 构造必须 `public`。
4. **`users` 表无 role 列**：原 issue 建议"从用户表 role 字段实现 isAdmin"不可行，改为读认证对象权限。
5. **验证数据准备**：`trips.user_id` 有外键 `fk_trips_user`，种子数据必须用真实存在的 user id；mysql 客户端走 stdin 时中文会触发 `Incorrect string value`，脚本里的 title 改用 ASCII。

## 相关 / 后续

- ISSUE-007 / 008 / 009：本次切面在**控制器层**统一兜住了"漏写属主校验"，但对**未标注 `@RequirePermission` 的接口**无效，Service 层仍须补防御（如版本历史/详情的 Service 方法本身没有 userId 入参）。三者不与本次修复重复，仍需按队列推进。
- ISSUE-010：`/api/internal/**` 全放行，`SecurityConfig` 里位于 `anyRequest().authenticated()` 之前的 permitAll 分支不受切面影响（切面只对带 `@RequirePermission` 的方法生效）。
