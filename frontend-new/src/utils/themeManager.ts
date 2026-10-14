/**
 * 主题（深色/浅色）管理的唯一落地点（ISSUE-049）。
 *
 * <p>刻意<b>不引用</b> vue / pinia —— 一是守卫脚本能用 esbuild 把它单独打成可执行
 * ESM 在 Node 里跑真实断言，二是主题状态要在 Pinia store 建立之前就能读到
 * （`darkMode` 的**初值**必须已经正确，否则首帧会闪一下浅色）。
 *
 * <p>这里收口三件事，此前它们散落在 `AppNavbar`（本地 ref + 直接改 classList）、
 * `stores/app.ts`（写 localStorage）、`App.vue`（wrapper div 上的 :class）三处，
 * 各自维护一份状态，于是「在设置里选深色 → 刷新 → 导航栏图标显示浅色 → 点一下
 * 反而切回浅色」这种图标与页面状态相反的问题。
 */

/** 与 stores/app.ts 历史写入的键保持一致，老用户的偏好才不会在升级后丢失 */
export const THEME_STORAGE_KEY = 'tf_theme'

export type ThemePreference = 'dark' | 'light'

/**
 * 读取持久化的主题偏好。
 *
 * <p>localStorage 在隐私模式 / 配额耗尽 / 被策略禁用时**访问即抛**，这里一律吞掉
 * 返回 null（等价于"没存过"，回退到系统偏好）—— 主题存不下只是小问题，
 * 不该让整个应用起不来。
 *
 * @returns 'dark' / 'light'；未存过、存了脏值、或存储不可用时返回 null
 */
export function readStoredTheme(): ThemePreference | null {
  try {
    const saved = safeStorage()?.getItem(THEME_STORAGE_KEY)
    if (saved === 'dark' || saved === 'light') return saved
    return null
  } catch {
    return null
  }
}

/**
 * 系统是否偏好深色。
 *
 * @returns `matchMedia` 不存在（老浏览器 / 非浏览器环境）或查询字符串不被支持时
 *          一律返回 false —— 拿不到系统偏好就退回浅色，**不要**顺手抛异常
 */
export function systemPrefersDark(): boolean {
  try {
    const mq = safeWindow()?.matchMedia?.('(prefers-color-scheme: dark)')
    if (mq && typeof mq.matches === 'boolean') return mq.matches
    return false
  } catch {
    return false
  }
}

/**
 * 解析初始主题：显式存储优先，其次跟随系统。
 *
 * <p>存过值就**完全**听存储的 —— 包括存的是 `light` 而系统偏好深色。
 * 用户手动选过一次就说明他不想要"跟随系统"，再让系统偏好盖过他的选择会更困惑。
 */
export function resolveInitialTheme(): boolean {
  const saved = readStoredTheme()
  if (saved !== null) return saved === 'dark'
  return systemPrefersDark()
}

/**
 * 持久化主题偏好。存储不可用时静默失败（见 {@link readStoredTheme} 的说明）。
 */
export function persistTheme(isDark: boolean): void {
  try {
    safeStorage()?.setItem(THEME_STORAGE_KEY, isDark ? 'dark' : 'light')
  } catch {
    // 存不下就算了，当前会话内仍然是生效的
  }
}

/**
 * 把主题落到 `<html>` 的 class 上。
 *
 * <p>用 `classList.toggle(name, force)` 的**两参**形式而不是
 * `toggle(name)`：后者依赖"当前是否有该类"来翻转，一旦别处误改过 class
 * （历史 bug 就是 AppNavbar 自己 toggle 过），翻转方向就会反。两参形式是
 * 幂等的 —— 传入什么状态就是什么状态。
 *
 * <p>Tailwind 配置的是 `darkMode: 'class'`，`dark:` 变体匹配任意带 `.dark` 的
 * 祖先节点；`App.vue` 的 wrapper div 上另有一份 `:class="{ dark }"`，两者
 * 冗余但互补：wrapper 覆盖 router-view 内容，这里覆盖 `<body>` 背景与弹层。
 */
export function applyThemeClass(isDark: boolean): void {
  try {
    safeDocument()?.documentElement?.classList?.toggle('dark', isDark)
  } catch {
    // 非浏览器环境（例如守卫脚本里打包执行）不需要落地 DOM
  }
}

/** 主题切换的完整动作：改持久化 + 改 DOM；返回新状态 */
export function commitTheme(isDark: boolean): boolean {
  persistTheme(isDark)
  applyThemeClass(isDark)
  return isDark
}

// ---------------- 内部：对宿主环境取值的统一容错 ----------------

function safeStorage() {
  try {
    return globalThis?.localStorage ?? null
  } catch {
    return null
  }
}

function safeWindow() {
  try {
    return globalThis?.window ?? null
  } catch {
    return null
  }
}

function safeDocument() {
  try {
    return globalThis?.document ?? null
  } catch {
    return null
  }
}
