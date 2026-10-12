# ISSUE-036 · 通知面板『查看全部』跳转到不存在的路由，且全站无 404 兜底

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-036 |
| 优先级 | **P1** |
| 模块 | frontend-new |
| 类型 | 前端-功能 |
| 状态 | **CLOSED**（已修复 1.38.36） |
| 修复人 | 开发 |
| 修复日期 | 2026-10-12 |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |

## 位置

frontend-new/src/components/notification/NotificationPanel.vue:37-40；frontend-new/src/router/index.ts:5-30

## 问题描述

handleViewAll 直接 router.push('/notifications')，但 router 表只定义了 landing/explore/dashboard/trip-create/trip-detail/planning/profile/login/register/share，没有 /notifications，也没有任何 catch-all 或 404 兜底路由。

## 代码证据

```
NotificationPanel.vue:37-40
  function handleViewAll() { emit('close'); router.push('/notifications') }
router/index.ts  routes 中无 notifications，且无 /:pathMatch(.*)* 兜底
```

## 影响

点击后 URL 变成 /notifications，router-view 匹配不到记录 → 渲染空白，用户无任何返回入口，只能手动改地址栏。任意非法 URL 都是白屏。

## 复现 / 触发条件

登录 → 打开通知面板 → 点击『查看全部』

## 修复建议

1) 新增通知中心页面与路由（或先隐藏该按钮）；
2) 增加 catch-all 路由重定向到 404 页面。

---

## 修复记录（1.38.36）

### 实际改动

| 文件 | 改动 |
|---|---|
| `frontend-new/src/views/NotificationPage.vue` | **新增**：通知中心页面（复用此前零引用的孤儿组件 `NotificationList.vue`） |
| `frontend-new/src/views/NotFoundPage.vue` | **新增**：404 页面（带返回首页 / 我的行程，未登录只显示返回首页） |
| `frontend-new/src/router/index.ts` | 加 `notifications` 路由（`requiresAuth`）与 catch-all `:pathMatch(.*)*` → `not-found` |
| `frontend-new/src/components/notification/NotificationPanel.vue` | `router.push({ name: 'notifications' })` |
| `frontend-new/src/components/layout/AppSidebar.vue` | 四个入口改按路由名跳；`:key` 改 `link.label` |
| `frontend-new/src/i18n/zh-CN.json`、`en-US.json` | 新增 `notFound.*`（code/title/desc/backHome/backDashboard） |
| `scripts/verify-route-404.mjs` | 新增校验脚本（14 项） |

commit 见 `docs/CHANGELOG.md` 1.38.36 / `docs/BUGFIX.md` 1.38.36。

### 比 issue 原文多一条：侧边栏四个入口坏了两个

`AppSidebar.navLinks` 里：

- `/trips/new` 会被 `/trips/:id` **吃掉**（id 的字面量就是 `"new"`）→ 打开的是
  「id 为 new 的行程详情」，后端 404，页面报错。**注意它不是白屏，所以更隐蔽**；
- `/trips` 压根没有对应记录 → 白屏。

与 issue 描述的是同一类缺陷（跳转到不存在的路由），一并修掉：四个入口改为按路由名跳
（`dashboard` / `trip-create` / `dashboard` / `profile`）。顺带把 `:key="link.to"`
改成 `:key="link.label"` —— 改完后有两项都指向 `dashboard`，原 key 会重复告警。

### 两个设计取舍

1. **404 挂在 `DefaultLayout` 的子路由里，而不是顶层独立页面**：这样就算用户是直接
   敲错 URL 进来的，导航栏依然在，一定有出路。放在顶层会得到一个连返回按钮都没有的
   孤立页面。
2. **catch-all 必须是最后一个子路由**：`:pathMatch(.*)*` 的匹配优先级最低，
   但只要它出现在某条静态路由之前就会把那条路由吃掉。脚本里专门有一条断言检查
   `profile < notifications < catch-all` 的行序。

### 为什么改成 `push({ name })`

裸字符串 `router.push('/notifications')` 在**运行时不会报错**（vue-router 匹配不到
就渲染空 router-view），类型检查更是一点都查不出来 —— 这是"点了没反应"类缺陷最难
发现的原因。改成按名字跳之后，路由一旦改名/删除，`push({ name })` 至少会在运行时
炸出来，而不是静默白屏。

### 验证

新增 `scripts/verify-route-404.mjs`（14 项，退出码即结论，`VERBOSE=1` 看细节）。
前端无测试框架（`package.json` 无 vitest/jest），故分两层：

- **行为测试 7 项**：用 esbuild 把 `src/router/index.ts` 打包（`.vue` 全部替换为桩件，
  只为拿到**真实**路由表；懒加载组件在 `resolve` 时不会执行），再补一套最小 DOM 桩
  让 `createWebHistory()` 能构造出来 —— 然后用**真实的 vue-router 匹配器**去 resolve：
  - `/notifications` 必须命中、且带 `requiresAuth`；
  - `/definitely-not-a-route`、`/a/b/c/d`、`/trips`、`/notificationssss`
    必须落到 `not-found`；
  - `/`、`/login`、`/register`、`/explore`、`/dashboard`、`/trips/create`、
    `/profile`、`/trips/abc`、`/trips/abc/planning`、`/s/some-token`
    10 条既有路由必须保持原样（catch-all 没抢走它们）；
  - **把源码里扫到的 18 个 `router.push('/xxx')` 字面量逐个 resolve**，
    断言没有一个会匹配不到组件 —— 这条是**本类缺陷的通用回归守卫**：
    以后谁再加一个坏跳转，它会立刻变红；
  - 3 个 `push({ name })` 的名字都真实存在。
- **契约测试 7 项**：`push({ name })`、catch-all 存在且位置正确、
  侧边栏不再出现 `/trips/new` 与 `/trips`、`:key="link.label"`、
  两个新视图存在、i18n 双语键齐全。

**反向验证**：5 个源文件 `git show HEAD:` 还原 + 删掉两个新视图后
**2/14 通过**（12 项变红），恢复修复版本后 **14/14**。

`npm run build`（vue-tsc 类型检查 + vite 构建）通过；产物已 robocopy 到
`gateway/src/main/resources/static`（exit 3）；全仓 `mvn -o test` **BUILD SUCCESS / 700**。

### 遗留

1. `NotificationList` 只拉第一页（`page: 0, size: 50`）且**没有分页控件**，
   通知超过 50 条时看不到更早的。后端 `GET /api/notifications` 已返回
   `totalPages` / `totalElements`，补一个"加载更多"即可（另开 issue）。
2. `404` 页面区分不了"地址写错"和"资源不存在" —— 例如 `/trips/不存在的id`
   会命中 `trip-detail`，由页面自己报错。若要统一，需要页面层把"资源不存在"
   转成 404 视图。
3. 未做真实浏览器回归（无前端测试框架、本机未起服务），建议上线前手工验证：
   通知 → 查看全部能打开通知中心；随便敲一个 `/xxx` 能看到 404 页且导航栏还在。
