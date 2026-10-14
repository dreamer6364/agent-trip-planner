/**
 * ISSUE-052：规划完成后的「N 秒自动跳转」。
 *
 * 原状（PlanningPage.vue）：
 *   - 「行程已是完成态」这条分支只设 `taskStatus` / `progress` / `stage` 就 return，
 *     **没有排自动跳转定时器** —— 只有走 `handleProgressMessage` 的完成路径才有；
 *   - 模板却**无条件**展示「将在 3 秒后自动跳转」—— 于是用户看到的承诺永远不会兑现；
 *   - 倒计时文案里的 3 是**写死的常量**，跟定时器里那个 3000 各写各的。
 *
 * 把这个「倒计时 + 跳转」收成一个对象，组件只需要 `arm()` / `cancel()` 两个动作，
 * 并且**剩余秒数由它回传**（模板照着渲染，因此"文案显示 3"与"真的会跳"不可能不一致）。
 *
 * 刻意不 import vue：守卫脚本 `scripts/verify-auto-redirect.mjs` 会用 esbuild 把它
 * 单独打包后在 Node 里真实执行（真排定时器、真等到跳转时刻过去）。
 */

/** 完成后停留几秒再跳转 */
export const AUTO_REDIRECT_SECONDS = 3

/** 倒计时的步进（正常是 1 秒一跳；测试里可以调快） */
export const AUTO_REDIRECT_TICK_MS = 1_000

export interface AutoRedirectHost {
  /** 排一个延时任务（组件传 taskScope.schedule，卸载即作废） */
  schedule(task: () => void, delayMs: number): void
  /** 取消尚未触发的任务 */
  cancel(): void
  /** 组件是否还活着 */
  isActive(): boolean
  /** 真正执行跳转 */
  navigate(): void
}

export interface AutoRedirect {
  /** 起跳倒计时（完成态入口统一调用） */
  arm(): void
  /** 取消倒计时并收掉文案（用户主动点了按钮 / 组件卸载） */
  cancel(): void
  /** 剩余秒数；null = 当前没有倒计时（模板据此决定是否渲染文案） */
  remaining(): number | null
  /** 是否已起跳 */
  isArmed(): boolean
}

export interface AutoRedirectOptions {
  seconds?: number
  tickMs?: number
}

export function createAutoRedirect(
  host: AutoRedirectHost,
  onTick: (remaining: number | null) => void,
  options: AutoRedirectOptions = {},
): AutoRedirect {
  const seconds = options.seconds ?? AUTO_REDIRECT_SECONDS
  const tickMs = options.tickMs ?? AUTO_REDIRECT_TICK_MS

  let remaining: number | null = null

  function emit(value: number | null): void {
    remaining = value
    onTick(value)
  }

  function scheduleNext(): void {
    host.schedule(tick, tickMs)
  }

  function tick(): void {
    if (!host.isActive() || remaining === null) return
    const next = remaining - 1
    if (next > 0) {
      emit(next)
      scheduleNext()
      return
    }
    // 归零：先收掉文案，再跳转 —— 否则跳转那一刻页面上还挂着「1 秒后跳转」
    emit(null)
    host.navigate()
  }

  return {
    arm(): void {
      if (!host.isActive()) return
      if (remaining !== null) return // 已在倒计时中，重复 arm 不叠加
      emit(seconds)
      scheduleNext()
    },

    /**
     * 收掉倒计时。**不是**永久作废 —— 后面若再次进完成态还能重新 arm
     * （原状用 `clearTimeout` 后把 timer ref 置 null，同样是可再次排的）。
     * 「卸载后不得再跳」由 taskScope 作用域的 `isActive()` 兜住，不靠这个标志位。
     */
    cancel(): void {
      host.cancel()
      if (remaining !== null) emit(null)
    },

    remaining(): number | null {
      return remaining
    },

    isArmed(): boolean {
      return remaining !== null
    },
  }
}
