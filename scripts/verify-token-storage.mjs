#!/usr/bin/env node
/**
 * ISSUE-047 校验脚本：令牌不再明文存 localStorage，401 兜底不再整页硬跳转。
 *
 * 前端没有测试框架，所以这里依旧做两件事（与 ISSUE-036 / ISSUE-042 的脚本同一套写法）：
 *
 *  1) **行为测试**：用 esbuild 把 `src/utils/tokenStorage.ts` 与
 *     `src/utils/authRedirect.ts` 打成可执行 ESM，在 Node 里配上 `localStorage` /
 *     `sessionStorage` 的假实现后**真实执行** —— 断言 access 落 sessionStorage、
 *     refresh 只活在内存、localStorage 里一个令牌字节都不留、旧令牌能被迁移并擦除、
 *     sessionStorage 不可用时降级不崩、并发 401 只排队触发一次跳转；
 *  2) **契约测试**：对 `api/index.ts` / `api/auth.ts` / `stores/auth.ts` /
 *     `router/index.ts` / `views/AuthPage.vue` / `main.ts` 做源码断言。
 *
 * 用法：node scripts/verify-token-storage.mjs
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

// ---------- 假 Web Storage ----------
/**
 * 用 Map 实现，额外暴露 `_dump()` 便于断言"到底写进去了什么"。
 * 真浏览器的 Storage 语义是"值一律转字符串"，这里保持一致。
 */
function createStorage(initial = {}) {
  const map = new Map(Object.entries(initial))
  return {
    getItem: (k) => (map.has(String(k)) ? map.get(String(k)) : null),
    setItem: (k, v) => {
      map.set(String(k), String(v))
    },
    removeItem: (k) => {
      map.delete(String(k))
    },
    clear: () => map.clear(),
    get length() {
      return map.size
    },
    _dump: () => Object.fromEntries(map),
  }
}

const localStore = createStorage()
const sessionStore = createStorage()

globalThis.window = {
  localStorage: localStore,
  sessionStorage: sessionStore,
  addEventListener() {},
  removeEventListener() {},
  setTimeout,
  clearTimeout,
}

// ---------- 用 esbuild 打包真实源码 ----------
let esbuild
let tokenStorage = null
let authRedirect = null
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
  const outFile = resolve(mkdtempSync(resolve(tmpdir(), 'token-verify-')), outName)
  writeFileSync(outFile, built.outputFiles[0].text)
  return import(pathToFileURL(outFile).href)
}

if (!loadError) {
  try {
    tokenStorage = await bundle('utils/tokenStorage.ts', 'tokenStorage.bundle.mjs')
    authRedirect = await bundle('utils/authRedirect.ts', 'authRedirect.bundle.mjs')
  } catch (err) {
    loadError = `构建失败：${err.message}`
  }
}

const API = 'access-abc'
const REFRESH = 'refresh-xyz'

check('esbuild 打包真实 tokenStorage / authRedirect 成功', () => {
  assert(!loadError, loadError || '未知错误')
  assert(typeof tokenStorage?.getAccessToken === 'function', '未拿到 tokenStorage 导出')
  assert(typeof authRedirect?.notifyUnauthorized === 'function', '未拿到 authRedirect 导出')
  return '两个模块均可执行'
})

// ---------- 行为测试：令牌介质 ----------
check('access token 写入 sessionStorage，且 localStorage 里没有它', () => {
  localStore.clear()
  sessionStore.clear()
  tokenStorage.saveTokens(API, REFRESH)

  assert(tokenStorage.getAccessToken() === API, `getAccessToken 期望 ${API}`)
  assert(sessionStore.getItem('tf_token') === API, 'access token 不在 sessionStorage')
  assert(localStore.getItem('tf_token') === null, `localStorage 里仍有 tf_token：${localStore.getItem('tf_token')}`)
  return 'sessionStorage 有值，localStorage 干净'
})

check('refresh token 只存在于内存，两个 Storage 里都读不到', () => {
  localStore.clear()
  sessionStore.clear()
  tokenStorage.saveTokens(API, REFRESH)

  assert(tokenStorage.getRefreshToken() === REFRESH, 'getRefreshToken 读不到刚写入的值')
  const dumpDone = { local: localStore._dump(), session: sessionStore._dump() }
  const everywhere = Object.entries({ ...dumpDone.local, ...dumpDone.session })
  for (const [k, v] of everywhere) {
    assert(v !== REFRESH, `refresh token 竟然出现在 ${k} = ${v}`)
  }
  return '内存中可取，Storage 中零残留'
})

check('saveRefreshedTokens 同样遵守介质分层（access 持久化 / refresh 仅内存）', () => {
  localStore.clear()
  sessionStore.clear()
  tokenStorage.saveRefreshedTokens('access-2', 'refresh-2')
  assert(sessionStore.getItem('tf_token') === 'access-2', '新 access 未落到 sessionStorage')
  assert(tokenStorage.getRefreshToken() === 'refresh-2', '新 refresh 未在内存中')
  assert(localStore.getItem('tf_token') === null, 'localStorage 出现泄漏')
  return '刷新后的令牌仍然分层存放'
})

check('clearAuthTokens 之后两个 Storage 与内存全部清空', () => {
  tokenStorage.saveTokens(API, REFRESH)
  tokenStorage.clearAuthTokens()
  assert(tokenStorage.getAccessToken() === '', 'access 未清空')
  assert(tokenStorage.getRefreshToken() === '', 'refresh 未清空')
  assert(sessionStore.getItem('tf_token') === null, 'sessionStorage 仍有残留')
  assert(localStore.getItem('tf_token') === null, 'localStorage 仍有残留')
  return '三个介质都干净'
})

check('migrateLegacyTokens 会把旧令牌搬走并擦除 localStorage', () => {
  localStore.clear()
  sessionStore.clear()
  tokenStorage.clearAuthTokens()
  localStore.setItem('tf_token', 'legacy-access')
  localStore.setItem('tf_refresh', 'legacy-refresh')

  tokenStorage.migrateLegacyTokens()

  assert(tokenStorage.getAccessToken() === 'legacy-access', '旧 access 未迁移成功')
  assert(tokenStorage.getRefreshToken() === 'legacy-refresh', '旧 refresh 未迁移到内存')
  assert(sessionStore.getItem('tf_token') === 'legacy-access', '旧 access 未落到 sessionStorage')
  assert(localStore.getItem('tf_token') === null, 'localStorage 的 tf_token 没删干净')
  assert(localStore.getItem('tf_refresh') === null, 'localStorage 的 tf_refresh 没删干净')
  return '迁移完成且旧键已擦除'
})

check('migrateLegacyTokens 不会用空值覆盖已有的新令牌', () => {
  localStore.clear()
  sessionStore.clear()
  tokenStorage.saveTokens('fresh-access', 'fresh-refresh')
  localStore.setItem('tf_token', 'stale-access')
  localStore.setItem('tf_refresh', 'stale-refresh')

  tokenStorage.migrateLegacyTokens()

  assert(tokenStorage.getAccessToken() === 'fresh-access', '被旧 access 覆盖了')
  assert(tokenStorage.getRefreshToken() === 'fresh-refresh', '被旧 refresh 覆盖了')
  return '新令牌优先级更高'
})

check('sessionStorage 不可用（setItem 抛异常）时不崩溃，降级到内存', () => {
  localStore.clear()
  const brokenSession = {
    getItem() {
      throw new Error('SecurityError')
    },
    setItem() {
      throw new Error('SecurityError')
    },
    removeItem() {
      throw new Error('SecurityError')
    },
  }
  globalThis.window.sessionStorage = brokenSession
  try {
    tokenStorage.saveTokens(API, REFRESH)
    assert(tokenStorage.getAccessToken() === API, '降级后读不到 access token')
    assert(tokenStorage.getRefreshToken() === REFRESH, '降级后读不到 refresh token')
    tokenStorage.clearAuthTokens()
    assert(tokenStorage.getAccessToken() === '', '清令牌抛异常了')
  } finally {
    globalThis.window.sessionStorage = sessionStore
  }
  return '隐私模式 / 配额异常下仍可用'
})

// ---------- 行为测试：401 去重 ----------
check('并发 401 只触发一次跳转，reset 之后才允许再跳', () => {
  const calls = []
  authRedirect.setUnauthorizedHandler((reason) => calls.push(reason))

  const outcomes = [1, 2, 3, 4, 5].map(() => authRedirect.notifyUnauthorized('refresh-failed'))
  assert(calls.length === 1, `期望只触发 1 次，实际 ${calls.length} 次：${JSON.stringify(calls)}`)
  assert(outcomes[0] === true, '第一次应当返回 true（真正触发）')
  assert(outcomes.slice(1).every((o) => o === false), '后续应当返回 false（已去重）')

  authRedirect.resetUnauthorizedGuard()
  authRedirect.notifyUnauthorized('no-refresh-token')
  assert(calls.length === 2, `reset 后应当能再触发，实际 ${calls.length} 次`)
  return `5 次并发 → ${calls.length - 1} 次跳转，reset 后可再次触发`
})

check('未注册 handler 时 notifyUnauthorized 不抛异常', () => {
  authRedirect.setUnauthorizedHandler(null)
  authRedirect.resetUnauthorizedGuard()
  const r = authRedirect.notifyUnauthorized('refresh-failed')
  assert(r === true, '应当正常返回 true')
  authRedirect.resetUnauthorizedGuard()
  return '处理器可选，调用方不会炸'
})

// ---------- 契约测试 ----------
const walk = (dir) => {
  const out = []
  for (const e of readdirSync(dir, { withFileTypes: true })) {
    const p = join(dir, e.name)
    if (e.isDirectory()) out.push(...walk(p))
    else if (/\.(vue|ts)$/.test(e.name)) out.push(p)
  }
  return out
}
const srcFiles = walk(src)

/**
 * 去掉 /* *\/ 块注释与 `//` 行注释。
 *
 * **不能**粗暴地用 `[^:]\/\/.*$` 全局替换：`raw.startsWith('//')` 这种字符串里的双斜杠
 * 会被当成注释起点删掉，守卫就变成自己在骗自己（第一版就踩了，断言永远为真/假都不对）。
 * 只处理"整行注释"与"行尾注释（后面不再出现引号）"两种最常见的形态。
 */
function stripComments(code) {
  return code
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/^[ \t]*\/\/.*$/gm, '')
    .replace(/\s+\/\/[^'"\n]*$/gm, '')
}

/** tokenStorage.ts 自身需要引用旧键做迁移，其余文件一律禁止 */
const forbidden = []
for (const file of srcFiles) {
  const rel = file.replace(/\\/g, '/').split('/frontend-new/')[1]
  if (rel === 'src/utils/tokenStorage.ts') continue
  const code = stripComments(readFileSync(file, 'utf8'))
  if (/localStorage\.(get|set)Item\(\s*['"`]tf_(token|refresh)/.test(code)) {
    forbidden.push(rel)
  }
}

check('除 tokenStorage.ts 外，全源码不再从 localStorage 读写令牌', () => {
  assert(forbidden.length === 0, `仍在 localStorage 读写令牌：${forbidden.join(', ')}`)
  return `扫描 ${srcFiles.length} 个 .ts/.vue 文件，0 处直连 localStorage`
})

const apiIndexSrc = read('frontend-new/src/api/index.ts')
const apiAuthSrc = read('frontend-new/src/api/auth.ts')
const authStoreSrc = read('frontend-new/src/stores/auth.ts')
const routerSrc = read('frontend-new/src/router/index.ts')
const authPageSrc = read('frontend-new/src/views/AuthPage.vue')
const mainSrc = read('frontend-new/src/main.ts')

check('api/index.ts 不再执行整页跳转', () => {
  const code = stripComments(apiIndexSrc)
  assert(!/window\.location\s*[.=]/.test(code), '仍有 window.location 赋值/取址')
  assert(!/location\.replace|location\.assign/.test(code), '仍有 location.replace/assign')
  return '拦截器里已无硬跳转'
})

check('api/index.ts 的 401 分支改用 tokenStorage + notifyUnauthorized', () => {
  assert(/@\/utils\/tokenStorage/.test(apiIndexSrc), '未 import @/utils/tokenStorage')
  assert(/@\/utils\/authRedirect/.test(apiIndexSrc), '未 import @/utils/authRedirect')
  assert(/notifyUnauthorized\(\s*'no-refresh-token'\s*\)/.test(apiIndexSrc), '无 refresh token 分支未通知')
  assert(/notifyUnauthorized\(\s*'refresh-failed'\s*\)/.test(apiIndexSrc), '刷新失败分支未通知')
  assert(/saveRefreshedTokens\(/.test(apiIndexSrc), '刷新成功未走 saveRefreshedTokens')
  return '两条失效路径均已改道'
})

check('api/auth.ts 的头像上传与刷新路径同样不再碰 localStorage', () => {
  const code = stripComments(apiAuthSrc)
  assert(!/localStorage/.test(code), 'api/auth.ts 仍引用 localStorage')
  assert(/getAccessToken\(\)/.test(code), '未改用 getAccessToken()')
  assert(/getRefreshToken\(\)/.test(code), '未改用 getRefreshToken()')
  return 'fetch 路径已收口'
})

check('auth store 不再直接写 localStorage', () => {
  const code = stripComments(authStoreSrc)
  assert(!/localStorage/.test(code), 'stores/auth.ts 仍引用 localStorage')
  assert(/persistTokens\(/.test(code), 'saveTokens 未委托给 tokenStorage')
  assert(/clearAuthTokens\(\)/.test(code), 'clearTokens 未委托给 tokenStorage')
  assert(/resetUnauthorizedGuard\(\)/.test(code), '拿到新令牌后未解锁 401 闸门')
  return 'store 已全部委托'
})

check('路由层注册了 401 处理器，且带 redirect 参数做 SPA 跳转', () => {
  const code = stripComments(routerSrc)
  assert(!/localStorage/.test(code), 'router/index.ts 仍读 localStorage')
  assert(/setUnauthorizedHandler\(/.test(code), '未注册 setUnauthorizedHandler')
  assert(/router\.push\(\{\s*\n?\s*name:\s*'login'/.test(code), '401 处理里没有 router.push({ name: login })')
  assert(/redirect:/.test(code), 'push 未携带 redirect 参数')
  assert(/resetUnauthorizedGuard\(\)/.test(code), '未配置 afterEach 解锁')
  return '跳转方式与目标参数均已就位'
})

check('未登录访问受保护路由时会带上 redirect 便于登录后回跳', () => {
  const code = stripComments(routerSrc)
  assert(/\{\s*name:\s*'login',\s*query:\s*\{\s*redirect:/.test(code), '守卫重定向未带 redirect')
  return '守卫与 401 处理口径一致'
})

check('登录页按 redirect 回跳，且拒绝站外/协议相对地址', () => {
  const code = stripComments(authPageSrc)
  assert(code.includes('query.redirect'), 'AuthPage 未读取 redirect')
  assert(code.includes("raw.startsWith('//')"), '未拦截协议相对地址 //evil.com')
  assert(code.includes("raw.startsWith('/')"), '未校验 redirect 必须是站内相对路径')
  assert(!/router\.push\('\/dashboard'\)/.test(code), '仍有无条件 push(/dashboard)')
  return 'redirectTarget() 已接管线并进行安全校验'
})

check('refresh token 不会被写进任何 Storage（含 401 刷新成功后）', () => {
  assert(!/localStorage\.setItem\(\s*['"`]tf_refresh/.test(apiIndexSrc), 'api/index.ts 仍在写 tf_refresh')
  assert(!/sessionStorage\.setItem\(\s*['"`]tf_refresh/.test(apiIndexSrc), '又写到了 sessionStorage')
  const ts = read('frontend-new/src/utils/tokenStorage.ts')
  assert(/Refresh only lives in memory|仅内存|refreshInMemory/.test(ts), 'tokenStorage 未说明 refresh 仅内存')
  assert(!/setItem\([^)]*REFRESH/.test(ts), 'tokenStorage 里有写 refresh 的分支')
  return 'refresh 仅存在于模块变量'
})

check('main.ts 在启动时执行旧令牌迁移', () => {
  assert(/migrateLegacyTokens\(\)/.test(mainSrc), 'main.ts 未调用 migrateLegacyTokens')
  assert(/@\/utils\/tokenStorage/.test(mainSrc), 'main.ts 未 import tokenStorage')
  return '升级路径上的旧令牌会被擦除'
})

// ---------- 汇总 ----------
const failed = results.filter((r) => !r.ok)
console.log(`\nISSUE-047 守卫：${results.length} 项`)
for (const r of results) {
  console.log(`${r.ok ? '  PASS' : '  FAIL'}  ${r.name}${r.detail ? ` — ${r.detail}` : ''}`)
}
console.log(`\n通过 ${results.length - failed.length}/${results.length}`)
if (failed.length > 0) {
  console.error(`\n${failed.length} 项失败`)
  process.exit(1)
}
