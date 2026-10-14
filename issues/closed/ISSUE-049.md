# ISSUE-049 · 深色模式用组件本地 ref，与 store 不同步且不持久化

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-049 |
| 优先级 | **P2** |
| 模块 | frontend-new |
| 类型 | 前端-功能 |
| 状态 | **CLOSED**（已修复） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复日期 | 2026-10-14 |
| 修复版本 | **1.38.49** |
| 提交 | 见 `git log --grep ISSUE-049` |

## 位置

frontend-new/src/components/layout/AppNavbar.vue:18、31-34
frontend-new/src/stores/app.ts:6、11-37
frontend-new/src/views/ProfilePage.vue:106-109

## 问题描述

AppNavbar 的 darkMode 是独立本地 ref，与 `appStore.darkMode` 完全无关；
`toggleDarkMode` 只改 classList，既不写 store 也不写 localStorage。

## 代码证据（修复前）

```ts
// AppNavbar.vue:18  与 store 无关的另一份状态
const darkMode = ref(false)
// AppNavbar.vue:31-34  只翻转 <html> 上的 class
function toggleDarkMode() {
  darkMode.value = !darkMode.value
  document.documentElement.classList.toggle('dark')
}
// stores/app.ts:28-37  toggleTheme 会写 tf_theme，但导航栏从来不读它
```

## 影响

在偏好设置设深色 → 刷新后页面是深色但导航栏图标显示『浅色』→ 点击一次反而把页面切回浅色，
与图标语义相反。

## 复现 / 触发条件

1) 个人资料设深色 → 刷新 → 观察导航栏图标 → 点击一次

## 根因

同一个「当前是否深色」的事实存在**三份**状态：`AppNavbar` 的本地 ref、`appStore.darkMode`、
`document.documentElement.classList`。刷新后 `initTheme()` 按存储值把页面设成深色，
图标却从本地 ref 的 `false` 起算显示浅色；此时点击一次，`classList.toggle` 把深色页面
翻回浅色 —— **图标说的是"切到深色"，实际做的是切到浅色**。

顺带发现三个同源问题：

1. `darkMode` 初值是 `ref(false)`，正确值要等 `onMounted` 的 `initTheme()` 才补上，
   深色用户每次刷新都能看到一帧浅色闪白；
2. `initTheme()` 会**重新解析**存储值，不是幂等操作 —— 若会话内改过主题再调它，
   旧存储值会把新状态覆盖回去；
3. `ProfilePage.savePreferences` 用「先比较当前值、不同才 `toggle()`」，正确性依赖
   比较口径与翻转方向严格互补，写反就等于反向切换。

## 修复方案

### 1. 新增 `frontend-new/src/utils/themeManager.ts`（不依赖 vue / pinia）

选它做收口点的两个理由：一是可被 esbuild 单独打包后在 Node 里跑真实断言；
二是主题状态必须在 Pinia store 建立之前就能读到（`darkMode` 初值就得是对的）。

| 导出 | 说明 |
|------|------|
| `readStoredTheme()` | 读 `tf_theme`；脏值（`'DARK'`/`'blue'`/空串）与存储不可用一律返回 `null` |
| `systemPrefersDark()` | `matchMedia` 缺失 / 抛异常 / 返回畸形结果时返回 `false` |
| `resolveInitialTheme()` | 存储优先，其次跟随系统 |
| `persistTheme(isDark)` | 写 `tf_theme`，异常静默 |
| `applyThemeClass(isDark)` | `classList.toggle('dark', isDark)` —— **两参**形式 |
| `commitTheme(isDark)` | 持久化 + 落 DOM 一次做完 |

三个关键取舍：

- **两参 `toggle`**：不带 `force` 的 `toggle` 依赖「当前是否已带该类」来翻转。
  历史 bug 正是导航栏自己翻转过一次之后方向就反了；两参形式是幂等的，
  传什么状态就是什么状态，重复调用不会累积翻转。
- **宿主环境全线容错**：`localStorage` 在隐私模式下**访问即抛**、`matchMedia` 在老浏览器
  里可能不存在 —— 主题是锦上添花，不该拖垮整个应用启动。
- **键名沿用 `tf_theme`**，老用户升级后偏好不丢。

### 2. AppNavbar.vue

删掉本地 `ref(false)`；图标 `v-if="!appStore.darkMode"`；点击 `appStore.toggleTheme()`。

### 3. stores/app.ts

- `const darkMode = ref(resolveInitialTheme())` —— 消除首帧闪白；
- `initTheme()` 幂等化：只 `applyThemeClass(darkMode.value)`，**不再重解析存储值**；
- 新增幂等 `setTheme(isDark)`（状态 + 持久化 + DOM 三步一次完成），
  `toggleTheme()` 建立在它之上，避免两条路径走偏；
- 附带 `isThemePinned()` / `prefersDark()` 供设置页查询（不参与决策）。

### 4. ProfilePage.vue

`appStore.setTheme(prefsForm.theme === 'dark')`，按表单值直设，去掉「比较 + toggle」。

## 回归守卫

新增 `scripts/verify-theme-sync.mjs`，**19 项**：

- **行为测试 10 项**：esbuild 打包真实 `themeManager.ts` 后，在构造出来的
  「会抛 SecurityError 的 Storage」「缺失 / 抛异常 / 返回畸形的 matchMedia」「缺失的 document」
  上执行 —— 存储优先于系统（含"选 light 但系统要 dark"）、脏值退化、
  四种异常宿主环境安全、键名与取值正确、`commitTheme` 两步都生效、
  两参 toggle 重复调用不翻转、document 缺失不抛。
- **契约测试 9 项**：扫全仓源码 —— 无本地 dark ref、无绕过收口直接改 `<html>` class、
  store 初值不再硬编码 `false`、`initTheme` 幂等、`toggleTheme ⟵ setTheme`、ProfilePage
  不再「比较 + toggle」、App.vue 的 wrapper 仍绑定 store、**不存在第二套主题持久化键**。

### 反向验证

**A. 三个文件还原到 HEAD**（`AppNavbar.vue` / `stores/app.ts` / `ProfilePage.vue`）：
19 项中 **7 项红** —— 取证：`AppNavbar 仍在维护本地 darkMode ref`、
`仍有绕过收口的直接 DOM 操作：AppNavbar.vue, stores/app.ts`、
`darkMode 初值仍是硬编码 false（首帧会闪一下浅色）`、`initTheme 仍在重解析存储值`、
`缺少幂等的 setTheme`、`仍在用「比较当前值再决定要不要 toggle」的脆弱写法`。

**B. `themeManager.ts` 语义退化**（去掉两处 try/catch、`toggle` 退回单参、脏值不退化）：
**4 项行为红** —— 取证：`"DARK" 被当成了合法偏好`、
`safeWindow(...).matchMedia is not a function`、`SecurityError: get is denied` 抛给调用方、
`toggle 调用应为两参形式，实际 ["toggle","dark",null]`。

恢复后 **19/19 全绿**。

## 验证结论

- `node scripts/verify-theme-sync.mjs` → **19/19 通过**
- `npm run build`（`vue-tsc --noEmit` + vite）通过，产物 robocopy 同步到
  `gateway/src/main/resources/static`
- 全仓 `mvn -B clean test` 通过（本次只改前端源码与脚本，后端测试数不变）

## 遗留 / 未覆盖

- `stores/app.ts` 第 7 行 `normalizeLocale(localStorage.getItem('tf_locale'))` 仍是裸调用，
  隐私模式下同样会抛（与主题同一个坑，但属于 locale 范畴）。建议后续与
  `main.ts` 的 `applyLocale(localStorage.getItem(...))` 一起收口，可并入一个
  「宿主存储容错」小 issue。
- 主题偏好目前只存在浏览器本地，未随用户账号同步到后端；多设备间不共享。
  这是既有设计（后端 `User.preferences` 另有用途），本次未改动。
