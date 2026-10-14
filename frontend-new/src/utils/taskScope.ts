/**
 * ISSUE-050：组件卸载后的「幽灵任务」收口。
 *
 * <h3>为什么需要它</h3>
 * 项目里有两处防抖搜索（`ExplorePage` 的 300ms、`SwapPanel` 的 500ms），都是
 * 「`setTimeout` 存进一个模块级 `let`」的手写写法。这种写法要在四个地方同时写对
 * 才算正确：
 * <ol>
 *   <li>排新任务前先清掉旧的（否则连打 10 个字发 10 个请求）</li>
 *   <li>`onUnmounted` 里清掉（否则卸载后照样发请求、照样弹 toast）</li>
 *   <li>异步请求 `await` 回来之后判断「我还活着吗」再写状态</li>
 *   <li>`catch` 分支同样要判断，否则在已关闭的面板上弹出全局错误提示</li>
 * </ol>
 * 四处里漏一处就是一个 bug，而且第 2、3 条在开发环境几乎看不出来 ——
 * 请求确实发出去了、状态确实写了，只是没人再看那个组件了。
 *
 * <p>本模块把这四件事收成一个作用域对象，让「漏一处」变成「不可能」：
 * <pre>
 *   const scope = createTaskScope()
 *   onUnmounted(() =&gt; scope.dispose())          // 一次，之后所有任务自动失效
 *
 *   scope.schedule(() =&gt; doSearch(), 500)        // 防抖：自动清掉上一次
 *   await scope.run(() =&gt; api.list(), {          // 异步：回来后自动判活再回调
 *     onSuccess: (data) =&gt; { items.value = data },
 *     onError:   (e)    =&gt; { toast.error(...) },
 *   })
 * </pre>
 *
 * <h3>为什么不放进 composables（不 import vue）</h3>
 * 「还活着吗」这个判断必须能在**任何**上下文里得到答案，包括 Pinia store 建立之前、
 * 以及普通工具函数里。更重要的是：一旦 import 了 `vue` 的 `onUnmounted`，这个模块
 * 就没法脱离组件实例单独打包执行，守卫脚本也就只能靠扫源码文本做正则匹配，
 * 无法真正跑一遍「卸载后回调不会被调用」这条断言。
 * 代价是 `dispose()` 要调用方在 `onUnmounted` 里手动挂一下 —— 由守卫脚本
 * 用契约扫描兜住（见 `scripts/verify-task-disposal.mjs`）。
 */

/** 异步任务的成功/失败回调。两者都只在作用域仍然存活时被调用。 */
export interface TaskHandlers<R> {
  onSuccess?: (result: R) => void
  onError?: (error: unknown) => void
}

export interface ScheduleOptions {
  /**
   * 是否先清掉尚未触发的任务。默认 `true`（防抖语义：只有最后一次生效）。
   *
   * <p>需要「多个定时器并存」的场景要显式传 `false` —— 例如给时间线里多个
   * 活动各加一个高亮环，后一次的 `schedule` 不能把前一次的取消掉，
   * 否则前一个活动的高亮就永久留在那儿了。
   */
  replace?: boolean
}

export interface TaskScope {
  /** 作用域是否仍然存活（尚未 `dispose()`） */
  isActive(): boolean

  /**
   * 释放作用域：清掉所有未触发的定时器，并让之后到达的异步结果全部作废。
   * 幂等 —— 重复调用无副作用。
   */
  dispose(): void

  /**
   * 执行异步任务。已释放则**不启动任务**，直接返回 `undefined`。
   *
   * <p>任务进行中被释放时：结果照常返回给 `await` 处（调用方可能还需要它），
   * 但 `onSuccess` / `onError` 都不会被调用 —— 那就是「卸载后写状态 / 弹 toast」
   * 的入口，必须堵住。未提供 `onError` 且仍存活时，异常照原样向上抛，
   * 不会静默吞掉。
   */
  run<R>(task: () => Promise<R>, handlers?: TaskHandlers<R>): Promise<R | undefined>

  /**
   * 延时执行。已释放则不排程；触发时若已释放则直接丢弃。
   *
   * <p>默认会先清掉尚未触发的任务（防抖）。传 `{ replace: false }` 可让多个
   * 定时器并存，`cancel()` / `dispose()` 仍然会一次性清干净。
   */
  schedule(task: () => void, delayMs: number, options?: ScheduleOptions): void

  /** 清掉所有尚未触发的定时器。与 `dispose()` 的区别是**仍然存活**，后续还能排新任务。 */
  cancel(): void

  /** 当前挂起的定时器数量（测试与诊断用） */
  pendingCount(): number
}

/** 取计时器宿主。SSR / 测试环境下 `setTimeout` 可能不存在，退化成永不触发的哑实现。 */
function timers() {
  const g = globalThis as { setTimeout?: typeof setTimeout; clearTimeout?: typeof clearTimeout }
  if (typeof g.setTimeout === 'function' && typeof g.clearTimeout === 'function') {
    return { set: g.setTimeout, clear: g.clearTimeout }
  }
  return { set: () => 0 as unknown as ReturnType<typeof setTimeout>, clear: () => {} }
}

export function createTaskScope(): TaskScope {
  let disposed = false
  const pending = new Set<ReturnType<typeof setTimeout>>()

  function clearPending(): void {
    if (pending.size === 0) return
    const { clear } = timers()
    for (const handle of pending) {
      clear(handle)
    }
    pending.clear()
  }

  return {
    isActive() {
      return !disposed
    },

    dispose() {
      if (disposed) return
      disposed = true
      clearPending()
    },

    async run(task, handlers = {}) {
      // 已卸载：连请求都不发。这是本模块最省流量的一条分支 ——
      // 「输入关键词后 300ms 内跳走」正是它拦下的场景。
      if (disposed) return undefined

      try {
        const result = await task()
        // 请求已经发出去了，结果照常交回 `await` 处（调用方可能还要用）；
        // 但 onSuccess 是「写组件状态」的入口，卸载后就绝不能再进
        if (disposed) return result
        handlers.onSuccess?.(result)
        return result
      } catch (error) {
        // 卸载后连错误提示都不弹 —— 那就是「幽灵 toast」的入口
        if (disposed) return undefined
        // 未提供 onError 且仍存活时不静默吞掉，照原样向上抛
        if (!handlers.onError) throw error
        handlers.onError(error)
        return undefined
      }
    },

    schedule(task, delayMs, options) {
      if (disposed) return
      if (options?.replace !== false) {
        clearPending()
      }
      const { set } = timers()
      const handle = set(() => {
        pending.delete(handle)
        if (disposed) return
        task()
      }, delayMs)
      pending.add(handle)
    },

    cancel() {
      clearPending()
    },

    pendingCount() {
      return pending.size
    },
  }
}
