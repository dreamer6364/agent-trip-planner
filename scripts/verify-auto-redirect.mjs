#!/usr/bin/env node
/**
 * ISSUE-052 校验脚本：规划完成后「N 秒自动跳转」的承诺必须兑现。
 *
 * 沿用 ISSUE-047 ~ 051 的两段式写法：
 *
 *  1) **行为测试**：用 esbuild 把 `src/utils/autoRedirect.ts` 单独打成可执行 ESM，
 *     在 Node 里**真实执行** —— 真排定时器、真等到本该跳转的时刻过去，再断言
 *     「跳转发生了一次」「秒数按 3→2→1→跳转 递减」「取消后不再跳」。
 *     「倒计时会走到跳转」是一条运行时性质，扫源码文本证明不了。
 *  2) **契约测试**：扫全仓源码，确认进完成态的所有分支都经过同一个入口
 *     （不再有「设完状态就 return」的漏排路径），且模板的倒计时文案是有条件渲染的。
 *
 * 用法：node scripts/verify-auto-redirect.mjs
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
let A = null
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
  const outFile = resolve(mkdtempSync(resolve(tmpdir(), 'redirect-verify-')), outName)
  writeFileSync(outFile, built.outputFiles[0].text)
  return import(pathToFileURL(outFile).href)
}

if (!loadError) {
  try {
    A = await bundle('utils/autoRedirect.ts', 'autoRedirect.bundle.mjs')
  } catch (err) {
    loadError = `构建失败：${err.message}`
  }
}

/** 造一个可计数的宿主：schedule 用真定时器，tickMs 调快以便脚本秒级跑完 */
function makeHost(overrides = {}) {
  const host = {
    navigateCalls: 0,
    scheduleCalls: 0,
    cancelCalls: 0,
    alive: true,
    seconds: [],
    schedule(task, delayMs) {
      host.scheduleCalls += 1
      host.lastDelay = delayMs
      host.timer = setTimeout(task, delayMs)
    },
    cancel() {
      host.cancelCalls += 1
      if (host.timer) clearTimeout(host.timer)
      host.timer = null
    },
    isActive() { return host.alive },
    navigate() { host.navigateCalls += 1 },
    ...overrides,
  }
  return host
}

function makeRedirect(host, options = { tickMs: 20 }) {
  const seen = []
  const redirect = A.createAutoRedirect(host, (v) => seen.push(v), options)
  return { redirect, seen, host }
}

await check('esbuild 打包真实 autoRedirect 成功，导出齐全', () => {
  assert(!loadError, loadError || '未知错误')
  for (const fn of ['createAutoRedirect']) {
    assert(typeof A?.[fn] === 'function', `未导出 ${fn}`)
  }
  assert(A.AUTO_REDIRECT_SECONDS === 3, `默认倒计时应为 3 秒，实际 ${A.AUTO_REDIRECT_SECONDS}`)
  assert(A.AUTO_REDIRECT_TICK_MS === 1000, `步进应为 1000ms，实际 ${A.AUTO_REDIRECT_TICK_MS}`)
  return 'createAutoRedirect + 两个常量'
})

// ---------- 行为测试 ----------
await check('ISSUE-052 主场景：arm 之后倒计时真的会走到跳转（3 → 2 → 1 → 跳）', async () => {
  const host = makeHost()
  const { redirect, seen } = makeRedirect(host)
  assert(redirect.remaining() === null, '未 arm 时不应有剩余秒数')
  redirect.arm()
  assert(redirect.remaining() === 3, `arm 后应剩 3 秒，实际 ${redirect.remaining()}`)
  assert(redirect.isArmed() === true, 'arm 后应处于已起跳状态')
  await sleep(20 * 3 + 60)
  assert(host.navigateCalls === 1, `应跳转 1 次，实际 ${host.navigateCalls} 次`)
  // null 在 join 里会变成空串，必须显式转成 'null' 再比
  const seq = seen.map((v) => (v === null ? 'null' : String(v))).join(',')
  assert(seq === '3,2,1,null', `回传序列应为 3,2,1,null，实际 ${seq}`)
  assert(redirect.remaining() === null, '跳转后应清空剩余秒数（模板据此收掉文案）')
  return '回传 3,2,1,null 且跳转一次'
})

await check('倒计时用的是传入的步进（组件传 1000ms，测试里调快）', async () => {
  const host = makeHost()
  const { redirect } = makeRedirect(host, { tickMs: 15 })
  redirect.arm()
  assert(host.lastDelay === 15, `应使用传入的步进，实际 ${host.lastDelay}`)
  await sleep(15 * 3 + 40)
  assert(host.navigateCalls === 1, '到点应跳转')
  return '步进来自入参，不是写死的 1000'
})

await check('seconds=1 时一步就跳，不会先显示 2', async () => {
  const host = makeHost()
  const { redirect, seen } = makeRedirect(host, { seconds: 1, tickMs: 15 })
  redirect.arm()
  await sleep(15 + 40)
  assert(host.navigateCalls === 1, `应跳转 1 次，实际 ${host.navigateCalls}`)
  const seq = seen.map((v) => (v === null ? 'null' : String(v))).join(',')
  assert(seq === '1,null', `序列应为 1,null，实际 ${seq}`)
  return '边界正确'
})

await check('重复 arm 不叠加：不会变成两次跳转', async () => {
  const host = makeHost()
  const { redirect } = makeRedirect(host)
  redirect.arm()
  redirect.arm()
  redirect.arm()
  assert(redirect.remaining() === 3, '重复 arm 应维持 3 秒而不是被重置/叠加')
  await sleep(20 * 3 + 60)
  assert(host.navigateCalls === 1, `应只跳 1 次，实际 ${host.navigateCalls} 次`)
  return '幂等 arm'
})

await check('cancel 之后彻底不跳，且收掉文案（用户主动点「查看行程」）', async () => {
  const host = makeHost()
  const { redirect, seen } = makeRedirect(host)
  redirect.arm()
  await sleep(25)
  redirect.cancel()
  assert(redirect.remaining() === null, 'cancel 后不应还有剩余秒数')
  assert(redirect.isArmed() === false, 'cancel 后不应处于已起跳状态')
  assert(host.cancelCalls >= 1, 'cancel 应取消挂起的那一次排程')
  await sleep(20 * 4)
  assert(host.navigateCalls === 0, `cancel 后仍跳了 ${host.navigateCalls} 次`)
  assert(seen[seen.length - 1] === null, 'cancel 时应回传 null 收掉文案')
  return '取消后既不跳转也不再显示倒计时'
})

await check('cancel 之后仍能重新 arm（不是一次性作废）', async () => {
  const host = makeHost()
  const { redirect } = makeRedirect(host)
  redirect.arm()
  redirect.cancel()
  redirect.arm()
  assert(redirect.remaining() === 3, '重新 arm 应再次起跳')
  await sleep(20 * 3 + 60)
  assert(host.navigateCalls === 1, `重新 arm 后应跳 1 次，实际 ${host.navigateCalls}`)
  return '可重复使用'
})

await check('ISSUE-052 主场景：组件已释放（isActive=false）时既不 arm 也不 navigate', async () => {
  const host = makeHost()
  const { redirect } = makeRedirect(host)
  host.alive = false
  redirect.arm()
  assert(redirect.remaining() === null, '已释放时 arm 应无效')
  await sleep(60)
  assert(host.navigateCalls === 0, '已释放时不应跳转')

  // 再验一次「排在途中的作用域被释放」：arm 完立刻失效
  const host2 = makeHost()
  const { redirect: r2 } = makeRedirect(host2)
  r2.arm()
  host2.alive = false
  await sleep(20 * 3 + 60)
  assert(host2.navigateCalls === 0, `arm 之后被释放仍跳了 ${host2.navigateCalls} 次`)
  return '卸载即作废，不会把用户从别的页面拽回行程页'
})

await check('倒计时期间不会有多余的排程堆积（每 tick 只排一个）', async () => {
  const host = makeHost()
  const { redirect } = makeRedirect(host)
  redirect.arm()
  const first = host.scheduleCalls
  await sleep(20 * 3 + 60)
  // 3 秒倒计时 = arm 1 次 + 每次 tick 后排下一次（2 次，归零那次不再排）
  assert(host.scheduleCalls - first === 2,
    `排程次数异常：${host.scheduleCalls - first}（应为 2）`)
  return '每轮只挂一个定时器'
})

// ---------- 契约测试：源码扫描 ----------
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
const fileOf = (rel) => {
  const f = allFiles.find((x) => x.rel === rel)
  assert(f, `未找到 ${rel}`)
  return f
}
const page = fileOf('views/PlanningPage.vue')

await check('PlanningPage：不再有手写 autoNavigateTimer', () => {
  assert(!/autoNavigateTimer/.test(page.code), '仍在维护手写 autoNavigateTimer ref')
  assert(/createAutoRedirect\(/.test(page.code), '未接入倒计时对象')
  assert(/createTaskScope\(\)/.test(page.code), '倒计时定时器没有挂在作用域上')
  return '手写定时器已移除'
})

await check('PlanningPage：进完成态只有一个入口 markCompleted，且它一定会排倒计时', () => {
  assert(/function markCompleted\(/.test(page.code), '缺少统一的完成态入口')
  const seg = page.code.slice(page.code.indexOf('function markCompleted('))
  const body = seg.slice(0, seg.indexOf('\n}'))
  assert(/taskStatus\.value = 'completed'/.test(body), '入口没有置完成态')
  assert(/autoRedirect\.arm\(\)/.test(body), '入口没有排自动跳转 —— 这正是本 issue 的病根')
  assert(/stopMonitoring\(\)/.test(body), '入口没有停监控')
  return '完成态入口自带 arm()'
})

await check('PlanningPage：三条完成/失败路径都改走统一入口（不再「设完状态就 return」）', () => {
  // 1) 行程本就已完成
  const already = page.code.slice(
    page.code.indexOf('非强制/非换版重规划时') >= 0
      ? page.code.indexOf('// 非强制')
      : page.code.indexOf('trip.status === \'planned\''),
  )
  const alreadyBlock = already.slice(0, already.indexOf('\n  }'))
  assert(/markCompleted\(/.test(alreadyBlock), '「行程已完成」分支没有走统一入口')
  assert(!/taskStatus\.value = 'completed'/.test(alreadyBlock),
    '「行程已完成」分支仍在手抄完成态赋值（绕过了统一入口）')

  // 2) 从任务列表恢复出的完成态
  const latest = page.code.slice(page.code.indexOf('latestTask.status === \'completed\''))
  const latestBlock = latest.slice(0, latest.indexOf('startMonitoring()'))
  assert(/markCompleted\(/.test(latestBlock), '「任务已完成」分支没有走统一入口')
  assert(/latestTask.status === 'failed'/.test(latestBlock), '「任务已失败」分支不见了')

  // 3) 进度消息里的完成
  const msg = page.code.slice(page.code.indexOf("msg.type === 'COMPLETED'"))
  const msgBlock = msg.slice(0, msg.indexOf("msg.type === 'FAILED'"))
  assert(/markCompleted\(/.test(msgBlock), 'handleProgressMessage 的完成分支没有走统一入口')
  assert(!/setTimeout\(/.test(msgBlock), '完成分支里仍有裸 setTimeout')
  return '三条路径全部收口'
})

await check('PlanningPage：失败分支也会停监控并给出错误文案', () => {
  const seg = page.code.slice(page.code.indexOf("latestTask.status === 'failed'"))
  const block = seg.slice(0, seg.indexOf('startMonitoring()'))
  assert(/stopMonitoring\(\)/.test(block), '任务失败分支没有停监控')
  assert(/errorMessage\.value\s*=/.test(block), '任务失败分支没有设置错误文案')
  return '失败态同样自洽'
})

await check('PlanningPage：倒计时文案只在真的排了倒计时时渲染（不再无条件承诺）', () => {
  const at = page.code.indexOf("t('planningPage.autoRedirect'")
  const tag = page.code.slice(Math.max(0, at - 300), at + 200)
  assert(/v-if="autoRedirectIn !== null"/.test(tag),
    '倒计时文案仍是条件渲染缺失 —— 没有定时器时也会显示「N 秒后跳转」')
  assert(!/seconds: 3\}/.test(page.code), '倒计时秒数仍是写死的 3')
  assert(/seconds: autoRedirectIn/.test(page.code), '秒数应来自倒计时对象')
  return '文案与行为同源'
})

await check('PlanningPage：手动跳转的两个按钮都会取消倒计时', () => {
  const view = page.code.slice(page.code.indexOf('function handleViewTrip()'))
  const viewBlock = view.slice(0, view.indexOf('function handleBackToDashboard()'))
  assert(/autoRedirect\.cancel\(\)/.test(viewBlock), '「查看行程」没有取消倒计时')
  const back = page.code.slice(page.code.indexOf('function handleBackToDashboard()'))
  const backBlock = back.slice(0, back.indexOf('watch('))
  assert(/autoRedirect\.cancel\(\)/.test(backBlock), '「返回首页」没有取消倒计时')
  return '两处均取消，不会在离开后再被推一次'
})

await check('PlanningPage：onUnmounted 里取消倒计时并释放作用域', () => {
  const unmount = page.code.slice(page.code.indexOf('onUnmounted('))
  assert(/autoRedirect\.cancel\(\)/.test(unmount), '卸载时没有取消倒计时')
  assert(/navigateScope\.dispose\(\)/.test(unmount), '卸载时没有释放作用域')
  assert(unmount.indexOf('autoRedirect.cancel()') < unmount.indexOf('navigateScope.dispose()'),
    '应先取消倒计时再释放作用域')
  return '卸载即作废'
})

await check('全仓再无第二处「完成态分支漏排定时器」的写法', () => {
  const offenders = []
  for (const f of allFiles) {
    if (f.rel === 'views/PlanningPage.vue') continue
    if (!/setTimeout\(/.test(f.code)) continue
    if (/router\.push\(/.test(f.code) && /createAutoRedirect|createTaskScope/.test(f.code)) continue
    // 只看「延时跳转」这一类：定时器体里直接 push 路由
    if (/setTimeout\([^)]*=>\s*router\.push|setTimeout\(\(\)\s*=>\s*\{?\s*router\.push/.test(f.code)) {
      offenders.push(f.rel)
    }
  }
  assert(offenders.length === 0,
    `这些地方仍有手写的延时跳转定时器：${offenders.join(', ')}`)
  return '延时跳转已收敛到 autoRedirect'
})

await check('markCompleted 把阶段推到 SAVE_RESULT，且该阶段确在阶段表里', () => {
  const seg = page.code.slice(page.code.indexOf('function markCompleted('))
  const body = seg.slice(0, seg.indexOf('\n}'))
  assert(/stage\.value = 'SAVE_RESULT'/.test(body), '完成态没有把阶段推到 SAVE_RESULT')
  const stages = page.code.slice(page.code.indexOf('const STAGE_KEYS'), page.code.indexOf('const STAGE_ALIASES'))
  assert(/'SAVE_RESULT'/.test(stages), 'STAGE_KEYS 里没有 SAVE_RESULT')
  return '完成态与阶段表对得上'
})

await check('倒计时文案的 i18n 键双语齐备且带 {seconds} 占位符', () => {
  const zh = JSON.parse(readFileSync(resolve(src, 'i18n/zh-CN.json'), 'utf8'))
  const en = JSON.parse(readFileSync(resolve(src, 'i18n/en-US.json'), 'utf8'))
  for (const [lang, dict] of [['zh-CN', zh], ['en-US', en]]) {
    const text = dict?.planningPage?.autoRedirect
    assert(text, `${lang} 缺少 planningPage.autoRedirect`)
    assert(/\{seconds\}/.test(text), `${lang} 的 autoRedirect 少了 {seconds} 占位符，秒数会渲染不出来`)
  }
  return '中英双语均带占位符'
})

// ---------- 汇总 ----------
const failed = results.filter((r) => !r.ok)
console.log('\nISSUE-052 · 规划完成后自动跳转 校验\n' + '='.repeat(60))
for (const r of results) {
  console.log(`${r.ok ? '  PASS' : '✗ FAIL'}  ${r.name}`)
  if (!r.ok) console.log(`        ↳ ${r.detail}`)
}
console.log('='.repeat(60))
console.log(`${results.length - failed.length}/${results.length} 通过`)
if (failed.length > 0) {
  console.log(`\n${failed.length} 项失败：`)
  for (const f of failed) console.log(`  - ${f.name}: ${f.detail}`)
}
// 行为测试里可能还留着自转的定时器，必须显式退出，否则 Node 永不结束
process.exit(failed.length > 0 ? 1 : 0)
