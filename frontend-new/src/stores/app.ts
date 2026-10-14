import { defineStore } from 'pinia'
import { ref } from 'vue'
import { applyLocale, normalizeLocale } from '@/i18n'
import {
  applyThemeClass,
  persistTheme,
  readStoredTheme,
  resolveInitialTheme,
  systemPrefersDark,
} from '@/utils/themeManager'

export const useAppStore = defineStore('app', () => {
  /**
   * ISSUE-049：初值就按「存储 → 系统偏好」解析好，而不是先给 false 再等
   * `initTheme()` 纠正 —— 后者意味着首帧（以及任何在 initTheme 之前读取
   * darkMode 的组件）拿到的是错误的浅色，用户会看到一下闪白。
   */
  const darkMode = ref(resolveInitialTheme())
  const locale = ref(normalizeLocale(localStorage.getItem('tf_locale')))
  const sidebarOpen = ref(false)
  const loading = ref(false)

  /**
   * 把当前状态落到 DOM 上。
   *
   * <p>幂等：重复调用结果与一次调用一致，所以 App.vue 的 `onMounted` 里再调一次
   * 也不会把状态改回去。它**不再重新解析**存储值 —— 解析已经在 `darkMode` 的
   * 初值里做过了，重解析会让"本次会话内手动切换过"的状态被旧存储覆盖。
   */
  function initTheme() {
    applyThemeClass(darkMode.value)
  }

  /** 切换主题：改状态 + 持久化 + 落 DOM，三步都在 store 内一次完成 */
  function toggleTheme() {
    setTheme(!darkMode.value)
  }

  /**
   * 幂等地设置主题。
   *
   * <p>给「设置页保存偏好」这类场景用：调用方不必先比较当前值再决定要不要
   * toggle —— 那种写法只要比较口径写反（比如拿存储值比当前值），就会把
   * 主题翻到相反方向，而这个 bug 正是 ISSUE-049 的表现之一。
   */
  function setTheme(isDark: boolean) {
    darkMode.value = isDark
    persistTheme(isDark)
    applyThemeClass(isDark)
  }

  /** 当前是"跟随系统"还是"用户显式选过"—— 仅供设置页展示，不参与决策 */
  function isThemePinned(): boolean {
    return readStoredTheme() !== null
  }

  /** 系统当前偏好（设置页可以用来提示"跟随系统"会是什么结果） */
  function prefersDark(): boolean {
    return systemPrefersDark()
  }

  function setLocale(lang: string) {
    locale.value = applyLocale(lang)
  }

  function toggleSidebar() {
    sidebarOpen.value = !sidebarOpen.value
  }

  function closeSidebar() {
    sidebarOpen.value = false
  }

  return {
    darkMode,
    locale,
    sidebarOpen,
    loading,
    initTheme,
    toggleTheme,
    setTheme,
    isThemePinned,
    prefersDark,
    setLocale,
    toggleSidebar,
    closeSidebar,
  }
})
