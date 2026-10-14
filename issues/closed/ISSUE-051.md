# ISSUE-051 · 通知未读数只在挂载时取一次，且列表非空后永不再刷新

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-051 |
| 优先级 | **P2** |
| 模块 | frontend-new |
| 类型 | 前端-功能 |
| 状态 | **CLOSED**（已修复 · v1.38.51 · 2026-10-14） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发 |
| 复核 | 测试（守卫 25 项全绿 + 两级反向验证） |

## 位置

`frontend-new/src/components/layout/NotificationBell.vue:16-30`（原）；
`frontend-new/src/stores/notification.ts`

## 问题描述（原始）

`onMounted` 只拉一次未读数，无轮询、无 store 订阅、无路由变化监听；`togglePanel` 里
`notifications.value.length === 0` 才拉取，一旦列表非空就永不刷新。`markAsRead` 只改
本地 `read` 字段，重新拉取前不与服务端同步。

## 根因分析

### 表层：三处「一次性」

| # | 原写法 | 后果 |
|---|---|---|
| 1 | `onMounted` 里只调一次 `getUnreadCount()` | 停留多久都不会再取，新通知不点亮红点 |
| 2 | `if (notifications.value.length === 0) fetchNotifications()` | 列表非空 → **永不再刷新** |
| 3 | `markAsRead` 只本地 `read = true` 并 `unreadCount - 1` | 与服务端脱账，本地计数持续偏大 |

### 深层：没有时间戳，只能拿「列表是否为空」当代跑指标

第 2 条之所以写成这样，是因为组件里**根本没有「上次拉取时刻」**可以判断"距上次过了
多久"，于是作者拿"列表是不是空的"当代理指标 —— 语义上它等价于"从没拉过"，于是
"已经拉过（列表非空）"就被翻译成了"不需要再拉"。

这就是本 issue 的核心：**缺一个状态字段，逼出了一条永远为假的刷新条件。**

### 附带：数据源分裂

组件自己维护 `notifications` ref 与 `unreadCount` ref，与 `notificationStore`
（通知页在用）完全无关 —— 通知页标记已读后，铃铛上的红点不会变，反之亦然。

## 影响

长时间停留后新通知不显示红点；打开过一次面板后列表永远定格在第一次的内容，通知功能
几乎失效。

## 复现 / 触发条件

登录后停在 dashboard 等待规划完成通知 → 红点不变；打开面板一次后再来新通知 → 列表不更新。

## 修复方案

### 1. 新增 `frontend-new/src/utils/notificationRefresh.ts`

纯逻辑模块，**刻意不 import vue / pinia** —— 否则守卫脚本就只能靠扫源码文本做正则匹配，
无法真正执行「30 秒后还会再拉一次」「卸载后不再拉」这类**运行时性质**。

```ts
export const UNREAD_POLL_INTERVAL_MS = 30_000
export const LIST_REFRESH_MIN_INTERVAL_MS = 2_000

shouldRefresh(lastAt, now, intervalMs)   // 没时间戳 → 一律要刷（本 issue 的根因）
decrementUnread(count, by)               // 夹在 [0, +∞)
isDocumentHidden(doc)                    // 探测失败时判定为「可见」，不因探测失败停轮询
createUnreadPoller(host, intervalMs)     // 宿主能力全部注入
```

`createUnreadPoller` 的行为契约：

- 每轮结束后 **重新排下一轮**（链条自转，不是"取一次就完"）；
- 页面不可见时 **跳过当次请求但链条不断**（切回前台自然续上）；
- 单次失败被吞掉后 **继续排**（未读数接口抖一下不该永久断更）；
- `host.isActive()` 为 false 时既不取数也不再排程；
- `stop()` 之后 **连已排好的那一轮都不再执行**；
- `pollNow()` 立刻取一次并 **重新起算** 下一轮（手动刷完不会紧接着又刷一次）。

宿主能力（`schedule` / `cancel` / `isActive` / `isHidden` / `fetch`）全部由调用方注入：
组件传 `taskScope`（沿用 ISSUE-050，卸载即作废），测试传计数器（能数出真实调用次数）。

### 2. `NotificationBell.vue`：五个刷新时机

| 时机 | 动作 |
|---|---|
| 挂载 | `poller.pollNow()` |
| 每 30s | 轮询器自转（页面不可见时跳过当次） |
| 路由变化 | `watch(() => route.fullPath)` → `pollNow()` |
| 标签页重新可见 | `visibilitychange` → `!pageHidden()` → `pollNow()` |
| 每次打开面板 | `store.refreshList({ page: 0, size: 10 })` + `pollNow()` |

未读数与列表改为读 `notificationStore`（与通知页共享同一份计数）。卸载顺序固定：
`poller.stop()` → `scope.dispose()` → `removeEventListener('visibilitychange', ...)`。
轮询定时器挂在 `taskScope` 上，因此不落在 ISSUE-050 守卫的裸定时器白名单外。

### 3. `stores/notification.ts`

- 新增 `lastListFetchAt`，**仅在成功拉取后写入**（失败的请求不冒充新鲜）；
- 新增 `refreshList(params, minIntervalMs)`：每次开面板都刷，2s 内不重复打接口；
  返回 `boolean` 表示这次是否真拉了；
- `markAsRead` / `markAllAsRead`：本地乐观更新后调用 `fetchUnreadCount()` **回服务端对账**；
  本地扣减走 `decrementUnread()`，不再裸写 `Math.max(0, ...)`；
- `fetchUnreadCount` 对空响应兜底为 0（`data?.count ?? 0`）。

## 遗留 / 取舍

- **仍是轮询而非 WebSocket 推送**：issue 建议的第 1 条（接入 WS）依赖 ISSUE-030，
  当前后端没有通知推送通道。轮询期间隔 30s 且后台标签页不请求，成本可控；ISSUE-030
  落地后只需把 `host.fetch` 换成"收到推送即 `pollNow()`"，本模块无需改动。
- **面板列表取 10 条会写回 store**：若通知页（取 50 条）与铃铛在同一会话内交替打开，
  以后打开的为准。通知页 `onMounted` 每次都会重新拉 50 条，实测路径无回归；更彻底的
  做法是给 store 分「分页列表」与「铃铛摘要」两份缓存，留待后续。
- 后端与后端测试未受影响（本 issue 纯前端）。

## 验证

新增 `scripts/verify-notification-refresh.mjs` **25 项**（13 行为 + 12 契约）：

- **13 项行为测试**：esbuild 打包真实 `utils/notificationRefresh.ts`，在 Node 里
  **真排定时器、真等它本该触发的时刻过去**，再断言取数次数；含"后台标签页不请求但
  切回前台会补上""失败后继续轮询""失效后不取数也不排程""stop 后彻底静默"等用例。
- **12 项契约测试**：扫全仓源码 —— 组件不再直连 `notificationApi`、不再有
  `notifications.value.length === 0` 条件、无裸定时器、卸载三件事齐全且顺序正确、
  路由与可见性监听成对注册/摘除、store 有时间戳节流与服务端对账、全仓无第二处
  "只取一次"的写法。

**反向验证 A**（组件层）：`NotificationBell.vue` + `stores/notification.ts`
`git checkout HEAD --` → **红 11 项**。取证：

```
NotificationBell：仍在组件里直接调 notificationApi
NotificationBell：仍残留 notifications.value.length === 0 的刷新条件
NotificationBell：未接入轮询器
NotificationBell：卸载时没有停轮询
NotificationBell：没有 watch 路由变化
NotificationBell：没有监听可见性变化
NotificationBell：打开面板没有刷列表
store：缺少 lastListFetchAt
store：fetchNotifications 里没有写入时间戳
store：markAsRead 后没有向服务端对账
store：未读数取值没有兜底，data 为空会抛错
```

**反向验证 B**（纯模块层，新文件无法 `checkout` 还原，改用语义退化）：
`shouldRefresh` 退回"有时间戳就永不刷"、减法不夹取、去掉 `visibilityState` 兜底、
`tick` 不再重排、不再看可见性、失败即中断链条 → **红 6 项**；单独退化 `tick` 的
存活判定 → "组件已释放后既不取数也不再排程"变红。取证：

```
120ms / 10ms 间隔至少应取 3 次，实际 1 次
不可见期间不该请求，实际 1 次
失败后应继续轮询，实际尝试 1 次
invalid：shouldRefresh 刚刷过不刷 / decrementUnread / isDocumentHidden 三组
```

恢复后 **25/25 全绿**；`npm run build` 通过并 robocopy 同步 gateway static；
全仓 `mvn -B clean test` 通过。

## 复核结论

未读数从"只取一次"变成"五个时机都会取"，面板从"列表非空即永不刷新"变成"每次打开都刷
（2s 节流）"，已读动作会回服务端对账。守卫的两级反向验证均能复现修复前的失效模式。
**同意关闭。**
