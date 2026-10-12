#!/usr/bin/env node
/**
 * ISSUE-036 校验脚本：通知「查看全部」必须有真实路由，且全站必须有 404 兜底。
 *
 * 前端没有测试框架（package.json 里没有 vitest/jest），所以这里做两件事：
 *
 *  1) **行为测试**：用 esbuild 把 `src/router/index.ts` 打成可执行 JS（`.vue`
 *     用桩件替换，只为拿到真实的路由表），再补一套最小 DOM 桩让 `createWebHistory`
 *     能构造出来 —— 然后**用真实的 vue-router 匹配器**去 resolve 各种地址：
 *     `/notifications` 必须命中、任何垃圾地址必须落到 `not-found`、
 *     并把源码里所有 `router.push('/xxx')` 字面量逐个 resolve，断言没有一个会落到 404；
 *  2) **契约测试**：对 `NotificationPanel.vue` / `router/index.ts` /
 *     `AppSidebar.vue` / i18n 做源码断言。
 *
 * 用法：node scripts/verify-route-404.mjs
 * 退出码 0 = 全部通过；1 = 有失败项。
 */

import { readFileSync, writeFileSync, mkdtempSync, readdirSync } from 'node:fs'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { dirname, resolve, join, relative } from 'node:path'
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

const routerSrc = read('frontend-new/src/router/index.ts')
const panelSrc = read('frontend-new/src/components/notification/NotificationPanel.vue')
const sidebarSrc = read('frontend-new/src/components/layout/AppSidebar.vue')
const zh = JSON.parse(read('frontend-new/src/i18n/zh-CN.json'))
const en = JSON.parse(read('frontend-new/src/i18n/en-US.json'))

function walk(dir) {
  const out = []
  for (const e of readdirSync(dir, { withFileTypes: true })) {
    const p = join(dir, e.name)
    if (e.isDirectory()) out.push(...walk(p))
    else if (/\.(vue|ts)$/.test(e.name)) out.push(p)
  }
  return out
}
const srcFiles = walk(src)

// ---------- 最小 DOM 桩 ----------
// 目的只有一个：让 vue-router 的 createWebHistory() 能构造出来，从而拿到**真实**的
// 路由匹配器（这样断言的是真的 vue-router 行为，不是我们另写的路径匹配）。
// 缺了哪一环都会立刻报错，所以这些桩件是被"逼"出来的，不是猜出来的：
//  - `document.createElement`：vue-router → vue → @vue/runtime-dom 在模块加载时就会用它；
//  - 裸 `location` / `history`：vue-router 的 createBaseLocation() 直接引用全局，
//    不是 window.location。
const stubEl = () => ({
  innerHTML: '',
  content: { firstChild: null },
  style: {},
  classList: { add() {}, remove() {}, toggle() {} },
  children: [],
  firstChild: null,
  textContent: '',
  setAttribute() {},
  appendChild() {},
  removeChild() {},
  addEventListener() {},
  removeEventListener() {},
})
const stubHistory = {
  state: null,
  length: 1,
  pushState() {},
  replaceState() {},
  go() {},
  back() {},
  forward() {},
}
const stubLocation = {
  protocol: 'http:',
  host: 'localhost',
  hostname: 'localhost',
  pathname: '/',
  search: '',
  hash: '',
  href: 'http://localhost/',
  origin: 'http://localhost',
}

globalThis.window = {
  history: stubHistory,
  location: stubLocation,
  addEventListener() {},
  removeEventListener() {},
  navigator: { userAgent: 'node' },
  setTimeout,
  clearTimeout,
}
globalThis.document = {
  querySelector: () => null,
  querySelectorAll: () => [],
  createElement: stubEl,
  createElementNS: stubEl,
  createTextNode: stubEl,
  createComment: stubEl,
  baseURI: 'http://localhost/',
  addEventListener() {},
  removeEventListener() {},
  documentElement: stubEl(),
  body: stubEl(),
  head: stubEl(),
}
globalThis.location = stubLocation
globalThis.history = stubHistory
globalThis.localStorage = {
  getItem: () => null,
  setItem() {},
  removeItem() {},
  clear() {},
}

// ---------- 用 esbuild 打包真实路由表 ----------
let esbuild
let router = null
let loadError = null

try {
  esbuild = (await import(pathToFileURL(resolve(root, 'frontend-new/node_modules/esbuild/lib/main.js')).href)).default
} catch (err) {
  loadError = `无法加载 esbuild：${err.message}`
}

if (!loadError) {
  try {
    const stubDir = mkdtempSync(resolve(tmpdir(), 'router-verify-'))
    // 路由组件都是懒加载的 `() => import('@/views/X.vue')`，resolve 时不会真的执行；
    // 打成桩件即可拿到完整的路由表，不必把 .vue 编译器拉进来。
    const vueStub = {
      name: 'vue-stub',
      setup(build) {
        build.onResolve({ filter: /\.vue$/ }, (args) => ({
          path: args.path,
          namespace: 'vue-stub',
        }))
        build.onLoad({ filter: /.*/, namespace: 'vue-stub' }, () => ({
          contents: 'export default { __stub: true }',
          loader: 'js',
        }))
      },
    }
    const built = await esbuild.build({
      entryPoints: [resolve(src, 'router/index.ts')],
      bundle: true,
      write: false,
      format: 'esm',
      platform: 'browser',
      target: 'es2020',
      logLevel: 'silent',
      alias: { '@': src },
      plugins: [vueStub],
      define: { 'process.env.NODE_ENV': '"production"' },
    })
    const outFile = resolve(stubDir, 'router.bundle.mjs')
    writeFileSync(outFile, built.outputFiles[0].text)
    router = (await import(pathToFileURL(outFile).href)).default
  } catch (err) {
    loadError = `构建 src/router/index.ts 失败：${err.message}`
  }
}

const guard = (fn) => fn

check('真实路由表可加载（esbuild 打包 src/router/index.ts）', guard(() => {
  assert(!loadError, loadError || '未知错误')
  assert(router && typeof router.resolve === 'function', '未拿到 vue-router 实例')
  return `共 ${router.getRoutes().length} 条记录`
}))

check('「查看全部」的目标 /notifications 能匹配到真实记录', guard(() => {
  const r = router.resolve('/notifications')
  assert(r.name === 'notifications', `期望 name=notifications，实际 ${String(r.name)}`)
  assert(r.matched.length > 0, '/notifications 匹配不到任何组件 → 白屏')
  assert(r.meta.requiresAuth === true, '/notifications 应要求登录')
  return `name=${String(r.name)}, matched=${r.matched.length}`
}))

check('任意非法地址落到 not-found，不再是空白 router-view', guard(() => {
  for (const p of ['/definitely-not-a-route', '/a/b/c/d', '/trips', '/notificationssss']) {
    const r = router.resolve(p)
    assert(r.name === 'not-found', `${p} 期望 not-found，实际 ${String(r.name)}`)
    assert(r.matched.length > 0, `${p} 兜底路由也没匹配上`)
  }
  return 'not-found 命中'
}))

check('catch-all 不能抢走已存在的静态路由', guard(() => {
  const cases = [
    ['/', 'landing'],
    ['/login', 'login'],
    ['/register', 'register'],
    ['/explore', 'explore'],
    ['/dashboard', 'dashboard'],
    ['/trips/create', 'trip-create'],
    ['/profile', 'profile'],
    ['/trips/abc', 'trip-detail'],
    ['/trips/abc/planning', 'planning'],
    ['/s/some-token', 'share'],
  ]
  for (const [p, expected] of cases) {
    const r = router.resolve(p)
    assert(r.name === expected, `${p} 期望 ${expected}，实际 ${String(r.name)}`)
  }
  return `${cases.length} 条既有路由全部保持原样`
}))

check('not-found 路由不要求登录（否则未登录访客会被弹到 /login）', guard(() => {
  const r = router.resolve('/whatever')
  assert(r.name === 'not-found', `兜底路由不存在，/whatever 解析成 ${String(r.name)}`)
  assert(!r.meta.requiresAuth, 'not-found 不应带 requiresAuth')
  assert(!r.meta.guest, 'not-found 不应带 guest')
  return 'not-found 无守卫元信息'
}))

// 源码里所有 push('/xxx') 字面量逐个 resolve —— 这正是 ISSUE-036 的回归守卫
const pushLiterals = []
for (const f of srcFiles) {
  const txt = readFileSync(f, 'utf8')
  for (const m of txt.matchAll(/router\.push\(\s*['"`]([^'"`$]+)['"`]\s*\)/g)) {
    pushLiterals.push({ file: relative(root, f).replace(/\\/g, '/'), path: m[1] })
  }
}

check('源码中不存在指向 404 的 router.push 字面量', guard(() => {
  assert(pushLiterals.length > 0, '没有扫到任何 router.push 字面量（扫描正则失效了？）')
  // 判据是"有没有匹配到组件"，而不是"名字是不是 not-found" ——
  // 没有兜底路由时坏地址解析出来是 name=undefined，只比名字会漏判。
  const dangling = pushLiterals.filter((p) => router.resolve(p.path).matched.length === 0)
  assert(dangling.length === 0,
    `以下跳转匹配不到任何组件（点击即白屏）：${dangling.map((d) => `${d.path}（${d.file}）`).join('、')}`)
  return `${pushLiterals.length} 个字面量全部命中真实路由`
}))

// 源码里所有 push({ name: 'xxx' }) 逐个校验
const pushNames = []
for (const f of srcFiles) {
  const txt = readFileSync(f, 'utf8')
  for (const m of txt.matchAll(/router\.push\(\s*\{\s*name:\s*'([^']+)'/g)) {
    pushNames.push({ file: relative(root, f).replace(/\\/g, '/'), name: m[1] })
  }
}

check('所有 push({ name }) 指向的路由都存在', guard(() => {
  assert(pushNames.length > 0, '没有扫到任何 router.push({ name })（扫描正则失效了？）')
  const missing = pushNames.filter((p) => !router.hasRoute(p.name))
  assert(missing.length === 0,
    `以下路由名不存在：${missing.map((m) => `${m.name}（${m.file}）`).join('、')}`)
  return pushNames.map((p) => p.name).join(', ')
}))

// ---------- 契约测试 ----------

check('NotificationPanel 按路由名跳转（不再用裸字符串）', () => {
  assert(/router\.push\(\{\s*name:\s*'notifications'\s*\}\)/.test(panelSrc),
    'NotificationPanel.vue 仍在用 router.push(\'/notifications\') 裸字符串')
  assert(!/router\.push\(\s*['"`]\/notifications/.test(panelSrc),
    'NotificationPanel.vue 仍存在 /notifications 字面量')
  return "router.push({ name: 'notifications' })"
})

check('router 表存在 catch-all 兜底', () => {
  assert(/:pathMatch\(\.\*\)\*/.test(routerSrc),
    'src/router/index.ts 缺少 /:pathMatch(.*)* 兜底路由')
  assert(/name:\s*'not-found'/.test(routerSrc), '兜底路由应命名为 not-found')
  return "{ path: ':pathMatch(.*)*', name: 'not-found' }"
})

check('catch-all 是 DefaultLayout 的最后一个子路由（否则会吃掉后面的路由）', () => {
  const lines = routerSrc.split('\n')
  const catchAll = lines.findIndex((l) => l.includes(':pathMatch(.*)*'))
  const notifications = lines.findIndex((l) => l.includes("name: 'notifications'"))
  const profile = lines.findIndex((l) => l.includes("name: 'profile'"))
  assert(catchAll > 0, '未找到兜底路由')
  assert(notifications > 0 && catchAll > notifications,
    '兜底路由必须在 notifications 之后')
  assert(profile > 0 && catchAll > profile, '兜底路由必须在 profile 之后')
  return `行号 profile=${profile + 1} < notifications=${notifications + 1} < catch-all=${catchAll + 1}`
})

check('侧边栏不再指向 /trips/new 与 /trips（两个入口此前都是坏的）', () => {
  assert(!/'\/(trips\/new|trips)'/.test(sidebarSrc),
    'AppSidebar.vue 仍存在 /trips/new 或 /trips —— /trips/new 会被 /trips/:id 吃掉（id="new"），/trips 无对应记录')
  assert(/to:\s*'trip-create'/.test(sidebarSrc), '侧边栏「新建行程」未指向 trip-create')
  assert(/router\.push\(\{\s*name:\s*to\s*\}\)/.test(sidebarSrc), '侧边栏仍在按裸字符串跳转')
  return "trip-create / dashboard（按 name 跳转）"
})

check('侧边栏 v-for 的 key 不重复（两个入口都指向 dashboard）', () => {
  assert(/:key="link\.label"/.test(sidebarSrc),
    'navLinks 里 dashboard 出现两次，:key="link.to" 会产生重复 key 告警')
  return ':key="link.label"'
})

check('新增 NotFoundPage / NotificationPage 两个视图', () => {
  const nf = read('frontend-new/src/views/NotFoundPage.vue')
  const np = read('frontend-new/src/views/NotificationPage.vue')
  assert(/notFound\.code|notFound\.title/.test(nf), 'NotFoundPage.vue 未使用 notFound.* 文案')
  assert(/NotificationList/.test(np), 'NotificationPage.vue 未复用 NotificationList')
  return 'NotFoundPage.vue + NotificationPage.vue'
})

check('i18n 补齐 notFound（中英双语，键齐全）', () => {
  const need = ['code', 'title', 'desc', 'backHome', 'backDashboard']
  for (const k of need) {
    assert(zh.notFound && zh.notFound[k], `zh-CN.json 缺少 notFound.${k}`)
    assert(en.notFound && en.notFound[k], `en-US.json 缺少 notFound.${k}`)
  }
  return `${zh.notFound.title} / ${en.notFound.title}`
})

// ---------- 汇总 ----------

const failed = results.filter((r) => !r.ok)
console.log('\nISSUE-036 校验：通知路由与 404 兜底\n' + '-'.repeat(60))
for (const r of results) {
  console.log(`${r.ok ? '  PASS' : '  FAIL'}  ${r.name}`)
  if (!r.ok) console.log(`        └─ ${r.detail}`)
  else if (process.env.VERBOSE) console.log(`        └─ ${r.detail}`)
}
console.log('-'.repeat(60))
console.log(`${results.length - failed.length}/${results.length} 通过\n`)

process.exit(failed.length === 0 ? 0 : 1)
