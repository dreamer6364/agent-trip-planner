# ISSUE-030 · WebSocket 推送链路整体不可用：会话从不注册 + 进度消息无 userId

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-030 |
| 优先级 | **P1** |
| 模块 | notification-service / planning-worker |
| 类型 | 功能-阻塞 |
| 状态 | **CLOSED**（已修复 1.38.30） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复日期 | 2026-10-12 |
| 修复版本 | v1.38.30 |

## 位置

notification-service/.../websocket/WebSocketSessionManager.java:32、37；notification-service/.../listener/ProgressEventListener.java:46-52；notification-service/.../service/NotificationService.java:57；planning-worker/.../service/ProgressPublisher.java:39-46

## 问题描述

WebSocketSessionManager.registerSession 全仓 grep 从未被调用（无 SessionConnectEvent/DisconnectEvent 监听器）。ProgressEventListener 取 progress.getData().get("userId")，而 ProgressPublisher 发布的 Map 只有 taskId/tripId/percent/stage/message/timestamp，既无 data 也无 userId，于是在 null 分支 return 丢弃。

## 代码证据

```
WebSocketSessionManager.java:37  public void registerSession(...)  // 死代码，无调用点
ProgressEventListener.java:46-51
  String userId = progress.getData() != null ? (String) progress.getData().get("userId") : null;
  if (userId == null) { log.warn(...); return; }   // 100% 命中
ProgressPublisher.java:39-46  发布体无 userId
```

## 影响

userSessions 恒空 → isUserOnline() 恒 false → 实时推送分支永不执行；进度消息 100% 被丢弃。WebSocket 实时推送功能等于未上线（因不注册，也不存在连接泄漏）。

## 复现 / 触发条件

登录并进入规划页，观察 WebSocket 是否收到任何进度消息

## 修复记录（1.38.30）

排查下来这条链路上断着**四处**，issue 原始描述只点出了其中两处：

1) **`ProgressEventListener` 是死代码**。它实现了 `MessageListener`，却从未被挂到任何
   `RedisMessageListenerContainer` 上 —— `onMessage` 一次都没被调用过。新增
   `RedisProgressListenerConfig` 完成挂载。
2) **发布体里没有 userId**。common-module 新增 `PlanningTaskKeys` 统一字段名与
   `taskId→userId` 映射键；`ProgressPublisher` 的进度 / 完成 / 失败事件一律带上 userId；
   源头是 trip-service —— `TripEventPublisher` 下发任务时写入，
   `TripVersionService` 发布重规划任务时带上归属用户；planning-worker 两个消费端透传。
3) **`registerSession` 无调用点**。新增 `WebSocketSessionLifecycleListener`，在
   `SessionConnectEvent` / `SessionDisconnectEvent` 上登记 / 注销。
4) **`/user` 被注册成了 broker 目标前缀**（`enableSimpleBroker("/queue","/topic","/user")`）。
   `/user` 是用户目标前缀，应由 `UserDestinationMessageHandler` 解析；被 broker 抢先认领后，
   订阅注册在 `/user/queue/progress`、推送却发往 `/queue/progress-user{sessionId}`，
   消息全部落进空订阅。**这条不抛异常、不写日志** —— broker 只是"没有订阅者"，
   连接正常、用户在线，客户端一条消息都收不到。它是整条链路里最隐蔽的一环，
   也是靠端到端冒烟才挖出来的：服务端日志一路显示
   `Processing MESSAGE ... /queue/progress-user{sessionId}`，看上去完全正常。

顺带修掉同一类"静默归零"：握手 handler 改为以已验签的 userId 作为 Principal。
`/user/**` 按会话 Principal 名字路由，名为空即静默丢弃 —— 此前 Principal 全靠
Spring Security 恰好设好，绕过网关直连、网关漏转发、`/ws` 被改成 permitAll 时都会设不上。

兜底映射必须由**推送侧**写：planning-worker 用 Redis db 3、notification-service 用 db 4，
发布方写的映射消费方根本看不到。

## 验证

- 端到端冒烟（真实 Redis + 真实 STOMP 客户端，走生产端点 `/ws/notify` 的 SockJS 传输）：
  客户端连上 → 会话登记进在线表 → 往真实频道发进度 → **客户端收到含 taskId 与 userId 的
  推送**；断开后在线数归零。反例：消息里没有 `userId` 时客户端一条都收不到。
- 全仓库回归 BUILD SUCCESS：common 94 / auth 94 / trip 153 / plan 124 /
  worker 66 / notification 65 / gateway 74。

## 遗留

- `PlanningEventConsumer` 里"事件缺 userId 就进死信"的分支仍成立，但现在事件已带 userId，
  该分支只在真正漏传时触发。
- 冒烟用例依赖本机 Redis（127.0.0.1:6379），按要求跑完即删；`WebSocketConfig` 里已就
  "不要把 `/user` 加回 `enableSimpleBroker`"留下注释与回归说明。
