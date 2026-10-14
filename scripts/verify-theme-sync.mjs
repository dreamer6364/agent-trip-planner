#!/usr/bin/env node
/**
 * ISSUE-049 校验脚本：深色模式只有一个数据源 —— `appStore.darkMode`。
 *
 * 前端没有测试框架，沿用 ISSUE-047 / 048 的两段式写法：
 *
 *  1) **行为测试**：用 esbuild 把 `src/utils/themeManager.ts` 单独打成可执行 ESM，
 *     在 Node 里配上会抛异常的假 `localStorage`、缺失的 `matchMedia` 等宿主环境后
 *     **真实执行** —— 断言存储优先于系统、脏值退化、Storage 不可用时静默、
 *     `classList.toggle` 用幂等的两参形式；
 *  2) **契约测试**：扫 `AppNavbar.vue` / `stores/app.ts` / `ProfilePage.vue` /
 *     `App.vue` / `main.ts`，确认再也没有第二份暗色状态、没有绕过 store 直接改
 *     `<html>` class 的地方。
 *
 * 用法：node scripts/verify-theme-sync.mjs
 * 退出码 0 = 全部通过；1 = 有失败项。
 */

import { readFileSync, writeFileSync, mkdtempSync, readdirSync } from 'node:fs'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { dirname, resolve, join } from 'node:path'
import { tmpdir } from 'node:os'

const here = dirname(fileURLToPath(import.meta.url))
const root = resolve(here, '..')
const src = resolve(root, 'frontend-new/src')

const read = (rel) => readFileSync(resolve(root, rel), 'utf8')

const results = []
function check(name, fn) {
  try {
    const detail = fn()
    results.push({ name, ok: true, detail })
  } catch (err) {
    results.push({ name, ok: false, detail: err.message })
  }
}
function assert(cond, msg) {
  if (!cond) throw new Error(msg)
}

// ---------- 宿主环境：可替换的假实现 ----------
/** 会按指令抛异常的 Storage，用来模拟隐私模式 */
function createStorage(initial = {}, { throwOn = [] } = {}) {
  const map = new Map(Object.entries(initial))
  const maybeThrow = (op) => {
    if (throwOn.includes(op)) throw new Error(`SecurityError: ${op} is denied`)
  }
  return {
    getItem(k) {
      maybeThrow('get')
      return map.has(String(k)) ? map.get(String(k)) : null
    },
    setItem(k, v) {
      maybeThrow('set')
      map.set(String(k), String(v))
    },
    removeItem(k) {
      maybeThrow('remove')
      map.delete(String(k))
    },
    clear() {
      map.clear()
    },
    _dump: () => Object.fromEntries(map),
    _raw: () => map,
  }
}

/** 极简 classList 假实现，记录每次调用以便断言"用的是两参形式" */
function createClassList() {
  const set = new Set()
  const calls = []
  return {
    calls,
    add: (c) => {
      calls.push(['add', c])
      set.add(c)
    },
    remove: (c) => {
      calls.push(['remove', c])
      set.delete(c)
    },
    toggle: (c, force) => {
      // 真实 DOM 的两参形式：传了 force 就是"设为该值"，不传才是翻转
      calls.push(['toggle', c, force])
      if (force === undefined) {
        set.has(c) ? set.delete(c) : set.add(c)
      } else {
        force ? set.add(c) : set.delete(c)
      }
    },
    contains: (c) => set.has(c),
    _set: set,
  }
}

let env = {}

/** 重写全局宿主环境，让被测模块每次都读到我们构造的这一份 */
function installEnv({ storage, matchMedia, document: doc }) {
  env = { storage, matchMedia, document: doc }
  globalThis.localStorage = storage
  globalThis.window = matchMedia === undefined ? {} : { matchMedia }
  globalThis.document = doc
}

// ---------- 用 esbuild 打包真实源码 ----------
let esbuild
let T = null
let loadError = null

try {
  esbuild = (await import(pathToFileURL(resolve(root, 'frontend-new/node_modules/esbuild/lib/main.js')).href)).default
} catch (err) {
  loadError = `无法加载 esbuild：${err.message}`
}

async function bundle(entry, outName) {
  const built = await esbuild.build({
    entryPoints: [resolve(src, entry)],
    bundle: true,
    write: false,
    format: 'esm',
    platform: 'browser',
    target: 'es2020',
    logLevel: 'silent',
  })
  const outFile = resolve(mkdtempSync(resolve(tmpdir(), 'theme-verify-')), outName)
  writeFileSync(outFile, built.outputFiles[0].text)
  return import(pathToFileURL(outFile).href)
}

if (!loadError) {
  try {
    T = await bundle('utils/themeManager.ts', 'themeManager.bundle.mjs')
  } catch (err) {
    loadError = `构建失败：${err.message}`
  }
}

check('esbuild 打包真实 themeManager 成功', () => {
  assert(!loadError, loadError || '未知错误')
  for (const fn of ['readStoredTheme', 'systemPrefersDark', 'resolveInitialTheme', 'persistTheme', 'applyThemeClass', 'commitTheme']) {
    assert(typeof T?.[fn] === 'function', `未导出 ${fn}`)
  }
  return '6 个导出均可执行'
})

// ---------- 行为测试：偏好解析 ----------
check('存储为 dark/light 时以存储为准，系统偏好不参与', () => {
  installEnv({ storage: createStorage({ tf_theme: 'dark' }), matchMedia: () => ({ matches: false }) })
  assert(T.resolveInitialTheme() === true, '存了 dark 却没用深色')

  installEnv({ storage: createStorage({ tf_theme: 'light' }), matchMedia: () => ({ matches: true }) })
  assert(T.resolveInitialTheme() === false,
    '用户显式选过 light 时，系统偏好深色也不能盖过他的选择')
  return '存储优先，含"选 light 但系统要 dark"这一 corner case'
})

check('没存过时跟随系统偏好', () => {
  installEnv({ storage: createStorage({}), matchMedia: () => ({ matches: true }) })
  assert(T.resolveInitialTheme() === true, '系统深色却没跟随')
  installEnv({ storage: createStorage({}), matchMedia: () => ({ matches: false }) })
  assert(T.resolveInitialTheme() === false, '系统浅色却进了深色')
  return '两种系统偏好都正确'
})

check('存储里是脏值（DARK / blue / 空串）时退化为跟随系统，而不是当成深色', () => {
  for (const junk of ['DARK', 'blue', '', 'dark ', '1']) {
    installEnv({ storage: createStorage({ tf_theme: junk }), matchMedia: () => ({ matches: true }) })
    assert(T.readStoredTheme() === null, `"${junk}" 被当成了合法偏好`)
    assert(T.resolveInitialTheme() === true, `"${junk}" 应退化为系统偏好（本例为深色）`)
  }
  return '5 种脏值全部退化'
})

check('matchMedia 缺失 / 抛异常 / 返回结果畸形时返回浅色而不是崩掉', () => {
  installEnv({ storage: createStorage({}), matchMedia: undefined })
  assert(T.systemPrefersDark() === false, '无 matchMedia 时应回退浅色')

  installEnv({
    storage: createStorage({}),
    matchMedia: () => {
      throw new Error('not supported')
    },
  })
  assert(T.systemPrefersDark() === false, 'matchMedia 抛异常时应回退浅色')

  installEnv({ storage: createStorage({}), matchMedia: () => ({}) })
  assert(T.systemPrefersDark() === false, '返回值没有 matches 字段时应回退浅色')

  installEnv({ storage: createStorage({}), matchMedia: () => ({ matches: 'yes' }) })
  assert(T.systemPrefersDark() === false, 'matches 不是布尔值时应回退浅色')
  return '4 种异常宿主环境均安全'
})

check('localStorage 访问即抛（隐私模式）时读写都静默降级', () => {
  installEnv({
    storage: createStorage({}, { throwOn: ['get', 'set'] }),
    matchMedia: () => ({ matches: true }),
  })
  assert(T.readStoredTheme() === null, '读取抛异常时应返回 null')
  assert(T.resolveInitialTheme() === true, '读取失败应退化为系统偏好而不是崩掉')
  let threw = false
  try {
    T.persistTheme(true)
  } catch {
    threw = true
  }
  assert(!threw, 'persistTheme 不该把 SecurityError 抛给调用方')
  return 'get/set 双双降级'
})

// ---------- 行为测试：持久化与 DOM 落地 ----------
check('persistTheme 写入 tf_theme，且键名与历史版本一致', () => {
  const storage = createStorage({})
  installEnv({ storage, matchMedia: () => ({ matches: false }) })
  T.persistTheme(true)
  assert(storage.getItem('tf_theme') === 'dark', `写入失败：${storage.getItem('tf_theme')}`)
  T.persistTheme(false)
  assert(storage.getItem('tf_theme') === 'light', '切回浅色未写 light')
  assert(T.THEME_STORAGE_KEY === 'tf_theme', `键名变了：${T.THEME_STORAGE_KEY}（会让老用户偏好丢失）`)
  return '键名与取值都对'
})

check('commitTheme 一次做完「持久化 + 落 DOM」，且返回新状态', () => {
  const storage = createStorage({})
  const classList = createClassList()
  installEnv({
    storage,
    matchMedia: () => ({ matches: false }),
    document: { documentElement: { classList } },
  })
  const next = T.commitTheme(true)
  assert(next === true, '返回值应为新状态')
  assert(storage.getItem('tf_theme') === 'dark', '未持久化')
  assert(classList.contains('dark'), '未落到 <html> 的 class 上')
  return '两步都生效'
})

check('applyThemeClass 用幂等的两参 toggle，重复调用不会翻转', () => {
  const classList = createClassList()
  installEnv({
    storage: createStorage({}),
    matchMedia: () => ({ matches: false }),
    document: { documentElement: { classList } },
  })
  T.applyThemeClass(true)
  T.applyThemeClass(true)
  T.applyThemeClass(true)
  assert(classList.contains('dark'), '连续设三次深色后竟然不是深色')
  // 必须显式传第二个参数：不带 force 的 toggle 依赖"当前是否已有该类"来翻转，
  // 历史 bug 就是导航栏自己 toggle 过一次后，再点方向就反了
  for (const call of classList.calls) {
    assert(call.length === 3 && call[2] === true,
      `toggle 调用应为两参形式，实际 ${JSON.stringify(call)}`)
  }
  T.applyThemeClass(false)
  assert(!classList.contains('dark'), '设浅色后仍带 dark 类')
  return `${classList.calls.length} 次调用全部带 force 参数`
})

check('document 缺失时 applyThemeClass 不抛异常（非浏览器环境可用）', () => {
  installEnv({ storage: createStorage({}), matchMedia: undefined, document: undefined })
  let threw = false
  try {
    T.applyThemeClass(true)
  } catch {
    threw = true
  }
  assert(!threw, '缺少 document 时崩了')
  return '静默通过'
})

// ---------- 契约测试：单一数据源 ----------
function stripComments(code) {
  return code.replace(/\/\*[\s\S]*?\*\//g, '')
}

const navbar = stripComments(read('frontend-new/src/components/layout/AppNavbar.vue'))

check('AppNavbar 不再持有本地的深色状态 ref', () => {
  assert(!/const darkMode = ref\(/.test(navbar), 'AppNavbar 仍在维护本地 darkMode ref')
  assert(!/darkMode\.value = !darkMode\.value/.test(navbar), '仍在翻转本地状态')
  assert(!/document\.documentElement\.classList\.toggle\('dark'\)/.test(navbar),
    '仍在绕过 store 直接改 <html> 的 class')
  return '本地 ref 与直接 DOM 操作均已移除'
})

check('AppNavbar 的图标状态来自 appStore，点击走 appStore.toggleTheme()', () => {
  assert(/v-if="!appStore\.darkMode"/.test(navbar), '图标未绑定 appStore.darkMode')
  assert(/appStore\.toggleTheme\(\)/.test(navbar), '点击未走 store')
  return '显示与操作都指向同一份数据'
})

check('全仓除 themeManager 外，没有第二处直接改 <html> 的 dark class', () => {
  const offenders = []
  const walk = (dir) => {
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
      const p = join(dir, entry.name)
      if (entry.isDirectory()) walk(p)
      else if (/\.(vue|ts|js)$/.test(entry.name)) {
        const code = stripComments(readFileSync(p, 'utf8'))
        if (/documentElement\.classList\.(add|remove|toggle)\(\s*'dark'/.test(code)) {
          offenders.push(p.replace(root, '').replace(/\\/g, '/'))
        }
      }
    }
  }
  walk(src)
  assert(offenders.length === 0, `仍有绕过收口的直接 DOM 操作：${offenders.join(', ')}`)
  return `扫过 ${src.replace(root, '')} 下所有 .vue/.ts，零处违规`
})

const appStore = stripComments(read('frontend-new/src/stores/app.ts'))

check('store 的 darkMode 初值就按存储/系统解析，不再先给 false 再纠正', () => {
  assert(/const darkMode = ref\(resolveInitialTheme\(\)\)/.test(appStore),
    'darkMode 初值仍是硬编码 false（首帧会闪一下浅色）')
  assert(!/const darkMode = ref\(false\)/.test(appStore), '残留硬编码初值')
  return '初值即正确'
})

check('initTheme 幂等：不重新解析存储值，避免覆盖本次会话内的手动切换', () => {
  assert(/function initTheme\(\) \{\s*applyThemeClass\(darkMode\.value\)\s*\}/.test(appStore),
    'initTheme 仍在重解析存储值，会把会话内已改的状态覆盖回去')
  return '只落 DOM'
})

check('store 提供幂等的 setTheme，toggleTheme 建立在它之上', () => {
  assert(/function setTheme\(isDark: boolean\)/.test(appStore), '缺少幂等的 setTheme')
  assert(/persistTheme\(isDark\)/.test(appStore), 'setTheme 未持久化')
  assert(/applyThemeClass\(isDark\)/.test(appStore), 'setTheme 未落 DOM')
  assert(/function toggleTheme\(\) \{\s*setTheme\(!darkMode\.value\)\s*\}/.test(appStore),
    'toggleTheme 未复用 setTheme（两条路径容易走偏）')
  return 'toggle ⟵ setTheme'
})

const profile = stripComments(read('frontend-new/src/views/ProfilePage.vue'))
check('ProfilePage 保存偏好改用幂等 setTheme，不再"先比较再 toggle"', () => {
  assert(/appStore\.setTheme\(prefsForm\.theme === 'dark'\)/.test(profile),
    '仍在用「比较当前值再决定要不要 toggle」的脆弱写法')
  assert(!/prefsForm\.theme !== \(appStore\.darkMode \? 'dark' : 'light'\)/.test(profile),
    '旧的比较式分支仍在')
  return '按表单值直设'
})

const appVue = stripComments(read('frontend-new/src/App.vue'))
check('App.vue 的 wrapper 仍绑定 store 状态，且启动时调用 initTheme 落地', () => {
  assert(/:class="\{ dark: appStore\.darkMode \}"/.test(appVue), 'wrapper 未绑定 store')
  assert(/appStore\.initTheme\(\)/.test(appVue), '启动时未落地 DOM')
  return 'wrapper + initTheme 两处都还在'
})

// ---------- 契约测试：不应存在第二个持久化键 ----------
check('主题只有 tf_theme 一个持久化键，没有第二套存储', () => {
  const offenders = []
  const walk = (dir) => {
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
      const p = join(dir, entry.name)
      if (entry.isDirectory()) walk(p)
      else if (/\.(vue|ts)$/.test(entry.name)) {
        const code = stripComments(readFileSync(p, 'utf8'))
        const m = code.match(/(?:localStorage\.(?:get|set)Item\(\s*|THEME_STORAGE_KEY\s*=\s*)'([a-z0-9_]*(?:theme|darkmode)[a-z0-9_]*)'/gi)
        if (m) {
          const keys = new Set(
            m.map((x) => (x.match(/'([^']+)'/) || [])[1]).filter((k) => !k.startsWith('tf_theme'))
          )
          if (keys.size) offenders.push(`${p.replace(root, '').replace(/\\/g, '/')}: ${[...keys].join(',')}`)
        }
      }
    }
  }
  walk(src)
  assert(offenders.length === 0, `出现了第二套主题存储键：${offenders.join(' | ')}`)
  return '全仓只有 tf_theme'
})

// ---------- 汇总 ----------
const failed = results.filter((r) => !r.ok)
for (const r of results) {
  console.log(`${r.ok ? '  ✓' : '  ✗'} ${r.name}\n      ${r.detail}`)
}
console.log(`\n${results.length - failed.length}/${results.length} 通过`)
if (failed.length) {
  console.log('\n失败项：')
  for (const r of failed) console.log(`  - ${r.name}：${r.detail}`)
  process.exit(1)
}
console.log('ISSUE-049 守卫全部通过 ✅')
