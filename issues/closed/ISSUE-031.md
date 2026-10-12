# ISSUE-031 · 通知 markAsRead 存在 IDOR，任意用户可将他人通知置为已读

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-031 |
| 优先级 | **P1** |
| 模块 | notification-service |
| 类型 | 安全-越权 |
| 状态 | **CLOSED**（已修复 1.38.31） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复日期 | 2026-10-12 |
| 修复版本 | v1.38.31 |

## 位置

notification-service/.../repository/NotificationRepository.java:49-55；notification-service/.../service/NotificationService.java:120-128；notification-service/.../controller/WebSocketTestController.java:98-110

## 问题描述

UPDATE 语句只按 id IN (...) 更新，没有 AND user_id = #{userId} 条件；Service 只校验自身登录态，userId 未透传到 SQL。另 /api/ws-test/broadcast 允许任意登录用户向 /topic/system 广播系统公告。

## 代码证据

```
NotificationRepository.java:49-55
  UPDATE notifications SET `read` = #{read} WHERE id IN (...)   // 无 user_id 条件
NotificationService.java:124  notificationRepository.updateReadByIds(notificationIds, true);  // userId 未透传
WebSocketTestController.java:98-110  /api/ws-test/broadcast 无角色校验
```

## 影响

任意登录用户可将他人通知置为已读，造成告警丢失；并可伪造系统公告广播。

## 复现 / 触发条件

PUT /api/notifications/read，body 传入他人 notificationIds

## 修复记录（1.38.31）

1) **SQL 增加属主条件**。`updateReadByIds` 改为
   `UPDATE notifications SET \`read\` = #{read} WHERE user_id = #{userId} AND id IN (...)`，
   并把 `userId` 放在参数列表**首位** —— 新增调用点漏传会直接编译不过，
   而不是悄悄落到一条没有属主条件的 SQL 上。`markAsRead` / `markAllAsRead` 透传 userId
   并返回实际更新条数。

   值得注意的是：读路径（`findByUserId` / `findUnreadByUserId` / `deleteOldNotifications`）
   全都带了 `user_id = #{userId}`，**唯独写路径漏了** —— 于是"读得到自己的、改得了所有人的"。

2) **未命中的 id 一律忽略，只记 warn**。返回 403/404 会让这个接口变成
   "枚举任意通知 id 是否存在"的探测器；静默忽略 + 日志既能挡住越权，也保留排查线索。

3) **`/api/ws-test/**` 收口到 ADMIN**。两道闸：`SecurityConfig` 加 `hasRole("ADMIN")`，
   控制器方法入口 `requireAdmin(auth)` 再判一次 —— URL 规则会被路由配置、路径重写、
   新增端点绕过，权限判断不该只活在一处。

4) **调试端点默认不注册**。`@ConditionalOnProperty(name = "ws.test.enabled",
   havingValue = "true", matchIfMissing = false)`；需要时显式
   `ws.test.enabled=true`（或环境变量 `WS_TEST_ENABLED=true`）。
   `/broadcast` 能向 `/topic/system` 广播系统公告，即便收口到 ADMIN，
   也是一条不该在生产存在的攻击面。

5) **附带修掉一处 NPE**。该控制器原本用 `@AuthenticationPrincipal UserDetails`，
   而网关透传的认证对象是 `JwtAuthenticationToken`（其 `getPrincipal()` 返回自身），
   类型不匹配时 Spring 注入 null，`userDetails.getUsername()` 直接 NPE ——
   这些调试端点其实一直是 500。已改为 `JwtAuthenticationToken`，
   与 `NotificationController` 保持一致。

## 验证

- 新增 18 例，通知模块 83/83 通过。
- `NotificationRepositorySqlContractTest`：对所有 `@Update` 语句断言必须含
  `user_id = #{userId}`。本机没有可用内存数据库（H2 不在本地仓库且构建离线），
  于是直接守住缺陷所在的 SQL 文本。**已反向验证**：把该条件从 SQL 里删掉，
  用例立刻变红。
- `NotificationServiceMarkAsReadTest`：userId 必被透传到仓储层；传入他人通知 id 时
  命中 0 行（攻击改不动任何数据）；空列表 / null 不打到数据库。
- `WebSocketTestControllerSecurityTest`：普通用户 403、无任何角色的身份 403、
  未认证 401、管理员放行、整类默认不注册。

## 遗留

- `SecurityConfig` 里 `/api/ws-test/**` 的 URL 级规则没有自动化断言
  （控制器内的第二道闸已覆盖，且它才是绕过 URL 规则后的最后一道）。
- `getNotifications` 的分页 total 取的是未读数（`countUnreadByUserId`）而非总数，
  属既有缺陷，不在本 issue 范围。
