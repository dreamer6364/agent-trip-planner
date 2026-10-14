#!/usr/bin/env node
/**
 * ISSUE-050 校验脚本：组件卸载后不再有幽灵任务。
 *
 * 前端没有测试框架，沿用 ISSUE-047 / 048 / 049 的两段式写法：
 *
 *  1) **行为测试**：用 esbuild 把 `src/utils/taskScope.ts` 单独打成可执行 ESM，
 *     在 Node 里**真实执行** —— 真的排定时器、真的 `dispose()`、真的等它本该
 *     触发的时刻过去，然后断言回调**一次都没被调用**。只扫源码文本是证明不了
 *     这一点的：「卸载后回调不会执行」是一条运行时性质。
 *  2) **契约测试**：扫全仓，确认没有残留的裸 `setTimeout` 防抖写法，且每个
 *     `createTaskScope()` 都在同一个文件里有配套的 `dispose()`。
 *
 * 用法：node scripts/verify-task-disposal.mjs
 * 退出码 0 = 全部通过；1 = 有失败项。
 */

import { readFileSync, writeFileSync, mkdtempSync, readdirSync, statSync } from 'node:fs'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { dirname, resolve, join, relative } from 'node:path'
import { tmpdir } from 'node:os'

const here = dirname(fileURLToPath(import.meta.url))
const root = resolve(here, '..')
const src = resolve(root, 'frontend-new/src')

const results = []
async function check(name, fn) {
  try {
    const detail = await fn()
    results.push({ name, ok: true, detail })
  } catch (err) {
    results.push({ name, ok: false, detail: err.message })
  }
}
function assert(cond, msg) {
  if (!cond) throw new Error(msg)
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

// ---------- 用 esbuild 打包真实源码 ----------
let esbuild
let S = null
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
  const outFile = resolve(mkdtempSync(resolve(tmpdir(), 'task-verify-')), outName)
  writeFileSync(outFile, built.outputFiles[0].text)
  return import(pathToFileURL(outFile).href)
}

if (!loadError) {
  try {
    S = await bundle('utils/taskScope.ts', 'taskScope.bundle.mjs')
  } catch (err) {
    loadError = `构建失败：${err.message}`
  }
}

await check('esbuild 打包真实 taskScope 成功', () => {
  assert(!loadError, loadError || '未知错误')
  assert(typeof S?.createTaskScope === 'function', '未导出 createTaskScope')
  const scope = S.createTaskScope()
  for (const fn of ['isActive', 'dispose', 'run', 'schedule', 'cancel', 'pendingCount']) {
    assert(typeof scope[fn] === 'function', `作用域上缺少 ${fn}`)
  }
  return 'createTaskScope 及其 6 个方法均可执行'
})

// ---------- 行为测试：防抖调度 ----------
await check('schedule 到点执行，且执行后 pendingCount 归零', async () => {
  const scope = S.createTaskScope()
  let fired = 0
  scope.schedule(() => { fired += 1 }, 10)
  assert(scope.pendingCount() === 1, `排程后应挂起 1 个定时器，实际 ${scope.pendingCount()}`)
  await sleep(40)
  assert(fired === 1, `应触发 1 次，实际 ${fired}`)
  assert(scope.pendingCount() === 0, '触发后应从挂起集合里摘掉')
  return '排程 → 触发 → 摘除，计数正确'
})

await check('默认防抖语义：连排 5 次只跑最后一次（原手写写法最容易漏的一条）', async () => {
  const scope = S.createTaskScope()
  const seen = []
  for (let i = 1; i <= 5; i++) {
    scope.schedule(() => seen.push(i), 10)
  }
  assert(scope.pendingCount() === 1, `应有且仅有 1 个挂起定时器，实际 ${scope.pendingCount()}`)
  await sleep(40)
  assert(seen.length === 1 && seen[0] === 5, `应只跑第 5 次，实际 ${JSON.stringify(seen)}`)
  return '5 次连排 → 只执行第 5 次'
})

await check('replace:false 让多个定时器并存（时间线高亮连点场景）', async () => {
  const scope = S.createTaskScope()
  const seen = []
  for (let i = 1; i <= 3; i++) {
    scope.schedule(() => seen.push(i), 10, { replace: false })
  }
  assert(scope.pendingCount() === 3, `应并存 3 个定时器，实际 ${scope.pendingCount()}`)
  await sleep(40)
  assert(seen.join(',') === '1,2,3', `三个都应执行，实际 ${JSON.stringify(seen)}`)
  return '3 个并存且全部执行'
})

await check('cancel 取消未触发的任务，但作用域仍然存活（还能再排）', async () => {
  const scope = S.createTaskScope()
  let fired = 0
  scope.schedule(() => { fired += 1 }, 10)
  scope.cancel()
  assert(scope.pendingCount() === 0, 'cancel 后应无挂起')
  assert(scope.isActive() === true, 'cancel 不等于 dispose，作用域应仍存活')
  await sleep(40)
  assert(fired === 0, `cancel 后不该再触发，实际触发 ${fired} 次`)

  scope.schedule(() => { fired += 1 }, 10)
  await sleep(40)
  assert(fired === 1, 'cancel 之后应还能正常排程')
  return 'cancel 生效且可恢复排程'
})

await check('dispose 后再 schedule：任务一次都不会执行', async () => {
  const scope = S.createTaskScope()
  let fired = 0
  scope.dispose()
  scope.schedule(() => { fired += 1 }, 5)
  assert(scope.pendingCount() === 0, '已释放的作用域不该再挂定时器')
  await sleep(40)
  assert(fired === 0, `已释放的作用域仍执行了 ${fired} 次`)
  return '释放后不再排程'
})

await check('ISSUE-050 主场景：排程后卸载，定时器不会触发（/explore 输入后 300ms 内跳走）', async () => {
  const scope = S.createTaskScope()
  let fired = 0
  scope.schedule(() => { fired += 1 }, 20)
  scope.dispose()
  await sleep(80)
  assert(fired === 0, `卸载后定时器仍执行了 ${fired} 次`)
  return '卸载即作废，幽灵请求被拦下'
})

await check('dispose 幂等：重复调用无副作用，多个定时器一次清干净', async () => {
  const scope = S.createTaskScope()
  const seen = []
  for (let i = 0; i < 3; i++) {
    scope.schedule(() => seen.push(i), 10, { replace: false })
  }
  scope.dispose()
  scope.dispose()
  scope.dispose()
  assert(scope.pendingCount() === 0, '释放后应清空挂起集合')
  assert(scope.isActive() === false, '应处于已释放状态')
  await sleep(40)
  assert(seen.length === 0, `3 个定时器应全部作废，实际跑了 ${seen.length} 个`)
  return '幂等且清空'
})

// ---------- 行为测试：异步任务 ----------
await check('run 成功：onSuccess 收到结果，返回值也是结果', async () => {
  const scope = S.createTaskScope()
  let got = null
  const ret = await scope.run(async () => 'payload', { onSuccess: (r) => { got = r } })
  assert(got === 'payload', `onSuccess 未收到结果：${got}`)
  assert(ret === 'payload', `返回值应为结果，实际 ${ret}`)
  return '回调与返回值一致'
})

await check('run 失败：走 onError 且不向上抛', async () => {
  const scope = S.createTaskScope()
  let got = null
  let threw = false
  try {
    await scope.run(async () => { throw new Error('boom') }, { onError: (e) => { got = e.message } })
  } catch {
    threw = true
  }
  assert(!threw, '提供了 onError 就不该再向上抛')
  assert(got === 'boom', `onError 未收到错误：${got}`)
  return '错误被 onError 接住'
})

await check('run 失败且未提供 onError：异常照原样上抛，不静默吞掉', async () => {
  const scope = S.createTaskScope()
  let threw = false
  try {
    await scope.run(async () => { throw new Error('boom') })
  } catch (e) {
    threw = e.message === 'boom'
  }
  assert(threw, '未提供 onError 时异常应向上抛，否则会静默吞掉真 bug')
  return '异常未被吞'
})

await check('ISSUE-050 主场景：已释放时 run 连请求都不发', async () => {
  const scope = S.createTaskScope()
  let invoked = 0
  scope.dispose()
  const ret = await scope.run(async () => { invoked += 1; return 'x' }, { onSuccess: () => {} })
  assert(invoked === 0, '已释放的作用域仍发起了请求')
  assert(ret === undefined, `应返回 undefined，实际 ${ret}`)
  return '不发请求是省流量的第一道闸门'
})

await check('ISSUE-050 主场景：请求途中卸载，onSuccess 不再被调用（不写状态）', async () => {
  const scope = S.createTaskScope()
  let successCalls = 0
  let resolveFn
  const gate = new Promise((r) => { resolveFn = r })
  const promise = scope.run(
    async () => { await gate; return 'late-result' },
    { onSuccess: () => { successCalls += 1 } },
  )
  scope.dispose()
  resolveFn()
  const ret = await promise
  assert(ret === 'late-result', '结果仍应返回给 await 处（调用方可能需要它）')
  assert(successCalls === 0, `卸载后 onSuccess 被调用了 ${successCalls} 次 —— 这就是卸载后写状态`)
  return '结果可达，但状态写入被拦下'
})

await check('ISSUE-050 主场景：请求途中卸载，onError 不再被调用（不弹幽灵 toast）', async () => {
  const scope = S.createTaskScope()
  let errorCalls = 0
  let rejectFn
  const gate = new Promise((_, rej) => { rejectFn = rej })
  const promise = scope.run(
    async () => { await gate; return 'never' },
    { onError: () => { errorCalls += 1 } },
  )
  scope.dispose()
  rejectFn(new Error('network down'))
  let threw = false
  try {
    await promise
  } catch {
    threw = true
  }
  assert(!threw, '卸载后到达的失败不该再抛给调用方')
  assert(errorCalls === 0, `卸载后 onError 被调用了 ${errorCalls} 次 —— 这就是幽灵 toast`)
  return '失败静默作废，已关闭的面板不会再弹错误'
})

await check('作用域健康时 run 正常回调（确认上面的拦截不是"永远不回调"）', async () => {
  const scope = S.createTaskScope()
  let ok = 0
  let bad = 0
  await scope.run(async () => 'a', { onSuccess: () => { ok += 1 } })
  await scope.run(async () => { throw new Error('e') }, { onError: () => { bad += 1 } })
  assert(ok === 1 && bad === 1, `回调次数异常：ok=${ok} bad=${bad}`)
  return '存活状态下成功/失败回调都正常'
})

// ---------- 契约测试：源码扫描 ----------
/** 只去掉整行注释、块注释与 HTML 注释 —— 绝不做全局 `//xxx` 替换（会误删字符串里的 `//`） */
function stripComments(code) {
  return code
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/<!--[\s\S]*?-->/g, '')
    .split('\n')
    .filter((l) => !/^\s*(\/\/|\*|\/\*)/.test(l))
    .join('\n')
}

function walk(dir, out = []) {
  for (const name of readdirSync(dir)) {
    const p = join(dir, name)
    if (statSync(p).isDirectory()) walk(p, out)
    else if (/\.(ts|vue|js)$/.test(name)) out.push(p)
  }
  return out
}

const allFiles = walk(src).map((p) => ({
  path: p,
  rel: relative(src, p).replace(/\\/g, '/'),
  code: stripComments(readFileSync(p, 'utf8')),
}))

/**
 * 允许保留裸定时器的文件白名单。**每一条都必须写明理由** ——
 * 新增裸定时器之前先问一句：它凭什么可以不被回收？
 */
const TIMER_ALLOWLIST = {
  'composables/useToast.ts': 'toast 由全局 store 持有，生命周期本就长于任何组件；它的自动消失定时器必须活过触发它的组件',
  'utils/download.ts': '一次性 revokeObjectURL，与组件生命周期无关',
  'utils/mapPerf.ts': '通用防抖工具，返回的 runner 自带 cancel()，由 TripMap 在 onUnmounted 调用',
  'components/map/TripMap.vue': '8s 超时是 Promise 内部的兜底，Promise 结算时即被丢弃，且 TripMap 已调 cancel()',
  'composables/useWebSocket.ts': '重连定时器已有 clearTimeout，且 onUnmounted 已释放',
  'views/PlanningPage.vue': '仅剩 2s 轮询 interval（已有 clearInterval 且 onUnmounted 释放）；自动跳转定时器已改走 utils/autoRedirect + taskScope',
  'components/trip/AIPlanIntroModal.vue': '两个阶段定时器已有 clearInterval，onUnmounted 已调 stopTimers',
}

await check('全仓没有「无主」的裸定时器（白名单外一律不得出现）', () => {
  const offenders = []
  for (const f of allFiles) {
    if (!/setTimeout\(|setInterval\(/.test(f.code)) continue
    if (TIMER_ALLOWLIST[f.rel]) continue
    offenders.push(f.rel)
  }
  assert(offenders.length === 0,
    `这些文件里有裸定时器且不在白名单内：${offenders.join(', ')}`)
  return `${Object.keys(TIMER_ALLOWLIST).length} 个白名单文件均已说明回收方式，其余文件零裸定时器`
})

await check('每个 createTaskScope() 都在同一文件内配套 dispose()（漏一处就等于没修）', () => {
  const FACTORY = 'utils/taskScope.ts' // 工厂本身不是使用者
  const bad = []
  for (const f of allFiles) {
    if (f.rel === FACTORY) continue
    if (!/createTaskScope\(\)/.test(f.code)) continue
    if (!/\.dispose\(\)/.test(f.code)) bad.push(f.rel)
  }
  assert(bad.length === 0, `这些文件创建了作用域却没有释放它：${bad.join(', ')}`)
  const users = allFiles
    .filter((f) => f.rel !== FACTORY && /createTaskScope\(\)/.test(f.code))
    .map((f) => f.rel)
  assert(users.length >= 6, `作用域使用者应覆盖 6 个文件，实际 ${users.length}：${users.join(', ')}`)
  return `${users.length} 处使用者均有释放：${users.join(', ')}`
})

// ---------- 契约测试：两个主犯的专项断言 ----------
const explore = allFiles.find((f) => f.rel === 'views/ExplorePage.vue')
const swap = allFiles.find((f) => f.rel === 'components/swap/SwapPanel.vue')

await check('ExplorePage：不再有手写 debounceTimer，改用作用域', () => {
  assert(explore, '未找到 ExplorePage.vue')
  assert(!/debounceTimer/.test(explore.code), '仍在维护手写 debounceTimer')
  assert(/createTaskScope\(\)/.test(explore.code), '未接入统一作用域')
  assert(/onUnmounted\(\(\)\s*=>\s*scope\.dispose\(\)\)/.test(explore.code),
    '缺少 onUnmounted(() => scope.dispose())')
  return '手写定时器已移除，onUnmounted 已释放'
})

await check('ExplorePage：异步结果只在存活时写回 trips/total/error', () => {
  const body = explore.code.slice(
    explore.code.indexOf('async function load()'),
    explore.code.indexOf('function searchNow()'),
  )
  assert(body.length > 0, '未定位到 load() 函数体')
  assert(/onSuccess:\s*\(data\)/.test(body), '列表结果没有走 onSuccess 回调')
  assert(/onError:/.test(body), '失败分支没有走 onError 回调')
  // 关键性质：真正由响应决定的状态写入，必须落在 onSuccess / onError 的**函数体内**。
  // 开头那句 `error.value = false` 是发起请求前的同步复位（此刻组件必然还活着），
  // 不受此约束；其余三处一旦裸在 `await` 之后，卸载时就照样会执行。
  const okAt = body.indexOf('onSuccess:')
  const errAt = body.indexOf('onError:')
  assert(okAt !== -1 && errAt !== -1 && okAt < errAt, 'load() 缺少成对的受保护回调')
  const okBody = body.slice(okAt, errAt)
  const errBody = body.slice(errAt)

  for (const [pattern, label] of [
    [/trips\.value\s*=/, 'trips'],
    [/total\.value\s*=/, 'total'],
  ]) {
    assert(pattern.test(okBody), `${label} 的赋值不在 onSuccess 回调体内 —— 卸载后仍会写状态`)
  }
  assert(/error\.value\s*=\s*true/.test(errBody), '错误态不在 onError 回调体内 —— 卸载后仍会写状态')
  assert(/trips\.value\s*=\s*\[\]/.test(errBody), '失败时的清空不在 onError 回调体内')

  // 反向确认：await 之后、回调之外，不能再出现任何状态写入
  const afterRun = body.slice(body.indexOf('await scope.run(') + 'await scope.run('.length)
  const outside = afterRun.replace(/onSuccess:[\s\S]*$/, '')
  assert(!/trips\.value\s*=|total\.value\s*=/.test(outside),
    'await 之后仍有裸写的状态赋值')
  return '结果相关的三处状态写入全部收进受作用域保护的回调'
})

await check('SwapPanel：不再有手写 searchTimer，onUnmounted 里先释放作用域', () => {
  assert(swap, '未找到 SwapPanel.vue')
  assert(!/searchTimer/.test(swap.code), '仍在维护手写 searchTimer')
  assert(/createTaskScope\(\)/.test(swap.code), '未接入统一作用域')
  const unmount = swap.code.slice(swap.code.indexOf('onUnmounted('))
  assert(/scope\.dispose\(\)/.test(unmount.slice(0, 200)), 'onUnmounted 里没有释放作用域')
  assert(unmount.indexOf('scope.dispose()') < unmount.indexOf('removeEventListener'),
    '释放作用域应排在摘监听之前，避免残余回调再排定时器')
  return '手写定时器已移除，卸载顺序正确'
})

await check('SwapPanel：doSearch 有「面板已关闭 + 作用域已释放」双重守卫', () => {
  const seg = swap.code.slice(swap.code.indexOf('async function doSearch()'), swap.code.indexOf('async function doSearch()') + 400)
  assert(/!props\.open/.test(seg), '缺少面板关闭守卫')
  assert(/!scope\.isActive\(\)/.test(seg), '缺少作用域存活守卫')
  return '两道闸门都在'
})

await check('SwapPanel：搜索失败与备选加载失败的 toast 都在 onError 回调里', () => {
  // 取 doSearch 与 fetchAlternatives 两段，确认 toast 不是裸在 catch 里
  const seg = swap.code.slice(swap.code.indexOf('async function doSearch()'), swap.code.indexOf('function handleSelectAlternative'))
  assert(/onError:/.test(seg), 'doSearch 的失败分支没走 onError')
  const seg2 = swap.code.slice(swap.code.indexOf('async function fetchAlternatives()'), swap.code.indexOf('function handleSelectAlternative'))
  assert(/onError:/.test(seg2), 'fetchAlternatives 的失败分支没走 onError')
  return '两处 toast 均受作用域保护，卸载后不再弹'
})

await check('SwapPanel：错误文案已 i18n 化，且中英文键齐全', () => {
  assert(!/'Failed to load alternative attractions'/.test(swap.code), '仍有硬编码英文错误文案')
  const zh = JSON.parse(readFileSync(resolve(src, 'i18n/zh-CN.json'), 'utf8'))
  const en = JSON.parse(readFileSync(resolve(src, 'i18n/en-US.json'), 'utf8'))
  for (const k of ['loadFailed', 'loadFailedToast']) {
    assert(zh.swap?.[k], `zh-CN 缺少 swap.${k}`)
    assert(en.swap?.[k], `en-US 缺少 swap.${k}`)
  }
  return 'swap.loadFailed / swap.loadFailedToast 双语齐备'
})

await check('NotificationPanel：关闭分支一并 cancel，避免延时挂监听与卸载竞态', () => {
  const f = allFiles.find((x) => x.rel === 'components/notification/NotificationPanel.vue')
  assert(f, '未找到 NotificationPanel.vue')
  assert(!/setTimeout\(/.test(f.code), '仍有裸 setTimeout')
  assert(/panelScope\.cancel\(\)/.test(f.code), '关闭分支没有取消未触发的「加监听」任务')
  const unmount = f.code.slice(f.code.indexOf('onUnmounted('))
  assert(/panelScope\.dispose\(\)/.test(unmount.slice(0, 200)), 'onUnmounted 里没有释放作用域')
  return '延时挂监听与卸载的竞态已消除'
})

await check('TripDetailPage：时间线高亮用 replace:false，避免连点时高亮环残留', () => {
  const f = allFiles.find((x) => x.rel === 'views/TripDetailPage.vue')
  assert(f, '未找到 TripDetailPage.vue')
  assert(/replace:\s*false/.test(f.code),
    '高亮摘除定时器必须允许多个并存，否则后一次会取消前一次的摘除')
  assert(/highlightScope\.dispose\(\)/.test(f.code), 'onUnmounted 里没有释放作用域')
  return '连点多个活动也都能各自摘除高亮'
})

// ---------- 汇总 ----------
const failed = results.filter((r) => !r.ok)
console.log('\nISSUE-050 · 卸载后无幽灵任务 校验\n' + '='.repeat(60))
for (const r of results) {
  console.log(`${r.ok ? '  PASS' : '✗ FAIL'}  ${r.name}`)
  if (!r.ok) console.log(`        ↳ ${r.detail}`)
}
console.log('='.repeat(60))
console.log(`${results.length - failed.length}/${results.length} 通过`)
if (failed.length > 0) {
  console.log(`\n${failed.length} 项失败：`)
  for (const f of failed) console.log(`  - ${f.name}: ${f.detail}`)
  process.exit(1)
}
