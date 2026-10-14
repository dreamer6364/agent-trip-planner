/**
 * 401 兜底重定向（ISSUE-047）
 *
 * 修复前 `api/index.ts` 在令牌不可恢复时直接执行 `window.location.href = '/login'`：
 *
 *  1. 整页刷新 —— SPA 状态全丢，正在填的表单、路由栈、滚动位置一起没了；
 *  2. 硬编码根路径 —— 非根路径部署（`/app/` 之类）直接 404，且 Vue Router 的
 *     history base 完全被绕过；
 *  3. 并发去重缺失 —— 一个页面 6 个请求同时 401 就是 6 次重复跳转，
 *     还会连带重复清理令牌。
 *
 * 现在改成：拦截器只负责"通知"，由路由层注入处理器。这个模块刻意**不依赖** axios、
 * vue-router、i18n —— 既是分层的要求，也让守卫脚本可以直接把它打包起来跑。
 */

export type UnauthorizedReason = 'no-refresh-token' | 'refresh-failed'

export type UnauthorizedHandler = (reason: UnauthorizedReason) => void

let handler: UnauthorizedHandler | null = null
/** 同一轮失效只触发一次跳转；登录成功或路由推进后再解锁 */
let fired = false

export function setUnauthorizedHandler(fn: UnauthorizedHandler | null): void {
  handler = fn
}

export function resetUnauthorizedGuard(): void {
  fired = false
}

export function hasUnauthorizedGuardFired(): boolean {
  return fired
}

/**
 * 通知"令牌彻底不可用了"。
 *
 * @returns 是否真正触发了跳转 —— `false` 表示这一轮已经有了，调用方照常 reject 即可
 */
export function notifyUnauthorized(reason: UnauthorizedReason): boolean {
  if (fired) return false
  fired = true
  const fn = handler
  if (fn) fn(reason)
  return true
}
