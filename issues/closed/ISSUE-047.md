# ISSUE-047 · 令牌明文存 localStorage，401 兜底用整页硬跳转

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-047 |
| 优先级 | **P2** |
| 模块 | frontend-new |
| 类型 | 前端-安全 |
| 状态 | **CLOSED**（已修复并验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复日期 | 2026-10-14 |
| 修复版本 | **1.38.47** |
| 修复提交 | 见 `git log --grep ISSUE-047` |

## 位置

- `frontend-new/src/stores/auth.ts:19-20`
- `frontend-new/src/api/index.ts:15、126、146`（原行号）
- `frontend-new/src/api/auth.ts:17、26、36-37、58`
- `frontend-new/src/router/index.ts:61-65`

## 问题描述

access 与 refresh token 都写入 localStorage（XSS 或恶意扩展可直接读取）；
401 时拦截器中执行 `window.location.href = '/login'` 整页刷新，丢失 SPA 状态，
且非根路径部署会 404。

## 代码证据（修复前）

```ts
// stores/auth.ts:16-21
function saveTokens(access: string, refresh: string) {
  token.value = access
  refreshToken.value = refresh
  localStorage.setItem('tf_token', access)
  localStorage.setItem('tf_refresh', refresh)     // refresh 与 access 同处存放
}

// api/index.ts:130-136
const refreshToken = localStorage.getItem('tf_refresh')
if (!refreshToken) {
  isRefreshing = false
  localStorage.removeItem('tf_token')
  localStorage.removeItem('tf_refresh')
  window.location.href = '/login'                  // 整页硬跳转，无并发去重
  return Promise.reject(toApiError(error))
}
```

## 影响

- **令牌可读**：`localStorage` 对所有同源脚本开放、跨标签页共享、长期留存。
  一次 XSS（或恶意浏览器扩展）执行 `localStorage.getItem('tf_token')` 即可取走两张票，
  refresh token 的存在把危害放大到"可长期换票续期"。
- **硬跳转**：整页刷新让未提交的表单、路由栈、滚动位置全部丢失；路径硬编码根，
  非根 base 部署（`/app/`）直接 404，Vue Router 的 history base 完全被绕过。
- **重复跳转**：一个页面 6 个请求同时 401 就是 6 次 `window.location` 赋值。

## 修复方案

### 1) 令牌介质分层（新增 `src/utils/tokenStorage.ts`）

| 令牌 | 存放 | 生命周期 | 理由 |
|------|------|----------|------|
| access token | `sessionStorage` | 标签页关闭即失效，标签页间不共享 | 短期凭证，把 XSS 可读窗口压到"一个标签页的一次会话" |
| refresh token | **仅内存**（模块级变量） | 页面刷新即失效 | 长期凭证，不落到任何可被脚本枚举的持久化介质 |

配套处理：

- Storage **不可用**时降级到内存副本 —— Safari 隐私模式下 `sessionStorage` 存在但
  `setItem` 抛异常，配额超限同理；探活结果缓存，避免每次都写探测键。
- `getAccessToken()` 的读取也包了 `try/catch`（写守卫时暴露：原来只给写路径加了保护，
  隐私模式下**读**照样抛 `SecurityError`，页面直接白屏）。

> 这不是 httpOnly Cookie 方案（那需要后端把 `/api/auth/login` 的响应改成 `Set-Cookie`
> 并配套 CSRF 防护）。彻底消除 XSS 窃取只能靠 httpOnly；此处在不依赖后端改动的前提下，
> 把"一次 XSS 拿走两张票并能长期续期"降级为"只能在当前标签页会话内窃取一张
> 30 分钟有效的 access token"。**已知副作用（已接受）**：刷新页面后内存里的 refresh token
> 丢失，此时若 access 也已过期会走重新登录 —— 但 401 已改为带 `redirect` 的 SPA 跳转，
> 登录后能回到原页面。

### 2) 旧令牌迁移（`migrateLegacyTokens()`）

`main.ts` 启动时执行：把 `localStorage` 里的旧键搬到新介质后 `removeItem` 擦除，
且**不会用旧值覆盖已存在的新令牌**。这一步是升级路径上最容易漏的 —— 不清理的话，
老用户登录过一次，两张票就永远躺在 localStorage，这次等于没修。

### 3) 401 兜底改 SPA 跳转（新增 `src/utils/authRedirect.ts`）

拦截器只负责"通知"，处理器由路由层注入。该模块刻意**不依赖** axios / vue-router /
i18n —— 既满足分层要求，也让守卫脚本能把它直接打包执行。

- `setUnauthorizedHandler(fn)`：`router/index.ts` 在模块加载时注册，
  执行 `router.push({ name: 'login', query: { redirect: current.fullPath } })`，
  当前已在 login/register 时直接返回（避免"跳了等于没跳"的死循环）；
- `notifyUnauthorized(reason)`：`'no-refresh-token'` / `'refresh-failed'` 两条路径都走它，
  内部带**并发去重闸门**；
- `resetUnauthorizedGuard()`：`router.afterEach` 与 `stores/auth.ts` 拿到新令牌时解锁。

### 4) 登录后回跳

`AuthPage.redirectTarget()` 按 `redirect` query 回到被 401 打断的页面，安全校验：

```ts
if (!raw.startsWith('/') || raw.startsWith('//')) return '/dashboard'   // 协议相对地址是开放重定向
if (raw === '/login' || raw === '/register') return '/dashboard'        // 别把自己当回跳目标
```

`router/index.ts` 的全局守卫访问受保护路由时同步带上 `redirect`，两处口径一致。

## 守卫测试

新增 `scripts/verify-token-storage.mjs`（与其他 issue 的 `verify-*.mjs` 同一套写法，
因为前端没有测试框架）：

| 类别 | 项数 | 说明 |
|------|------|------|
| 行为测试 | **10** | esbuild 打包**真实** `tokenStorage.ts` / `authRedirect.ts`，在 Node 里配假 Storage 执行：access 落 sessionStorage 且 localStorage 干净、refresh 在两个 Storage 里都读不到、`saveRefreshedTokens` 同样分层、`clearAuthTokens` 三介质全空、`migrateLegacyTokens` 擦除旧键且不覆盖新令牌、Storage 抛异常时不崩、5 次并发 401 只触发 1 次跳转且 `reset` 后可再次触发、handler 未注册不抛异常 |
| 契约测试 | **10** | 扫 86 个 `.ts/.vue`：全源码不再从 localStorage 读写令牌、拦截器里没有 `window.location`、`api/auth.ts` 与 `stores/auth.ts` 已收口、路由层带 redirect、`main.ts` 执行迁移等 |

**踩坑**：第一版 `stripComments` 用 `[^:]\/\/.*$` 全局替换行注释，会把
`raw.startsWith('//')` 这种**字符串里的双斜杠**当成注释起点删掉 —— 守卫自己骗自己。
改为只处理"整行注释"与"行尾注释（后面不再出现引号）"两种形态。

## 验证

- 修复后：**20/20 全绿**。
- **反向验证**：6 个源文件（`api/index.ts`、`api/auth.ts`、`stores/auth.ts`、
  `router/index.ts`、`views/AuthPage.vue`、`main.ts`）还原到 HEAD 后 **10 项契约全红**：
  - `仍在 localStorage 读写令牌：src/api/auth.ts, src/api/index.ts, src/router/index.ts, src/stores/auth.ts`
  - `仍有 window.location 赋值/取址`
  - `守卫重定向未带 redirect` / `AuthPage 未读取 redirect`
  - `main.ts 未调用 migrateLegacyTokens`
  - 行为测试 10 项仍绿（它们是新增模块的自身契约，不因调用方还原而变）；
- `npm run build`（`vue-tsc --noEmit` + vite）通过，产物 robocopy 同步到 gateway static。
