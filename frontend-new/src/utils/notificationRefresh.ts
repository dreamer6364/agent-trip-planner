/**
 * ISSUE-051：通知未读数 / 列表的刷新策略。
 *
 * 原状（NotificationBell.vue）：
 *   - `onMounted` 只拉一次未读数，没有轮询、没有 store 订阅、没有路由变化监听；
 *   - `togglePanel` 里只有 `notifications.value.length === 0` 才拉列表 ——
 *     一旦列表非空就**永不再刷新**，面板内容永远定格在第一次打开时的样子；
 *   - `markAsRead` 只改本地 `read` 字段并本地减 1，重新拉取前从不与服务端对账。
 *
 * 这个文件**刻意不 import vue / pinia**：刷新策略是纯逻辑，守卫脚本
 * `scripts/verify-notification-refresh.mjs` 会用 esbuild 把它单独打包后在
 * Node 里真实执行（真排定时器、真等到本该触发的时刻过去再断言）。
 * 一旦这里 import 了 vue，就只能在浏览器里跑，守卫会退化成扫源码文本。
 */

/** 未读数轮询间隔：30 秒。长时间停在页面上也能看到新通知的红点。 */
export const UNREAD_POLL_INTERVAL_MS = 30_000

/**
 * 打开面板时刷新列表的**最小间隔**：
 * 每次打开都刷（修掉"列表非空永不刷新"），但连点铃铛不该每次都打接口。
 */
export const LIST_REFRESH_MIN_INTERVAL_MS = 2_000

/**
 * 距上次成功拉取是否已经超过 `intervalMs`。
 *
 * `lastAt` 为 null / undefined / NaN（从没拉过）时一律返回 true —— 这是
 * ISSUE-051 的核心：不能让"没有时间戳"退化成"永不刷新"。
 */
export function shouldRefresh(
  lastAt: number | null | undefined,
  now: number,
  intervalMs: number,
): boolean {
  if (lastAt === null || lastAt === undefined || !Number.isFinite(lastAt)) return true
  if (!Number.isFinite(now) || !Number.isFinite(intervalMs)) return true
  if (intervalMs <= 0) return true
  return now - lastAt >= intervalMs
}

/** 本地乐观地扣减未读数：绝不减成负数。 */
export function decrementUnread(count: number, by: number = 1): number {
  const safeCount = Number.isFinite(count) && count > 0 ? Math.floor(count) : 0
  const safeBy = Number.isFinite(by) && by > 0 ? Math.floor(by) : 0
  return Math.max(0, safeCount - safeBy)
}

/**
 * 页面当前是否不可见。
 *
 * 拿不到 document（SSR / 测试桩 / document 被 mock 成畸形对象）时**判定为可见**：
 * 宁可多打一次请求，也不要因为宿主环境探测失败而把轮询整体停掉。
 */
export function isDocumentHidden(doc?: { hidden?: unknown; visibilityState?: unknown } | null): boolean {
  if (!doc) return false
  if (typeof doc.hidden === 'boolean') return doc.hidden
  if (typeof doc.visibilityState === 'string') return doc.visibilityState !== 'visible'
  return false
}

/**
 * 轮询器依赖的宿主能力，全部由调用方注入 ——
 * 组件传 `taskScope`（卸载即作废），测试传计数器（能数出真实调用次数）。
 */
export interface UnreadPollerHost {
  /** 排一个延时任务 */
  schedule(task: () => void, delayMs: number): void
  /** 取消尚未触发的任务 */
  cancel(): void
  /** 组件是否还活着 */
  isActive(): boolean
  /** 页面当前是否不可见 */
  isHidden(): boolean
  /** 真正去取未读数 */
  fetch(): unknown
}

export interface UnreadPoller {
  /** 停止轮询并取消挂起的那一次（组件卸载时必须调用） */
  stop(): void
  /** 立刻取一次（首帧、路由变化、页面重新可见、打开面板时） */
  pollNow(): Promise<void>
}

/**
 * 未读数轮询器：每 `intervalMs` 取一次，页面不可见时跳过当次请求但**不停止**，
 * 单次失败被吞掉后继续排下一轮。
 */
export function createUnreadPoller(
  host: UnreadPollerHost,
  intervalMs: number = UNREAD_POLL_INTERVAL_MS,
): UnreadPoller {
  let stopped = false

  function arm(): void {
    if (stopped || !host.isActive()) return
    host.schedule(() => { void tick() }, intervalMs)
  }

  async function tick(): Promise<void> {
    if (stopped || !host.isActive()) return
    await runOnce()
    arm()
  }

  async function runOnce(): Promise<void> {
    // 后台标签页不打扰后端：跳过这一次，但轮询链条不断
    if (host.isHidden()) return
    try {
      await host.fetch()
    } catch {
      // 未读数不是关键路径：一轮失败不该让整个轮询停摆
    }
  }

  arm()

  return {
    stop(): void {
      stopped = true
      host.cancel()
    },

    async pollNow(): Promise<void> {
      if (stopped || !host.isActive()) return
      await runOnce()
      // 刚手动取过，就把下一轮重新排起，避免"手动刷完定时器紧接着又刷一次"
      if (stopped || !host.isActive()) return
      host.cancel()
      arm()
    },
  }
}
