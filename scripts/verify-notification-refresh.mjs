#!/usr/bin/env node
/**
 * ISSUE-051 校验脚本：通知未读数会持续刷新，面板每次打开都能看到新内容。
 *
 * 沿用 ISSUE-047 ~ 050 的两段式写法：
 *
 *  1) **行为测试**：用 esbuild 把 `src/utils/notificationRefresh.ts` 单独打成
 *     可执行 ESM，在 Node 里**真实执行** —— 真排定时器、真等它本该触发的时刻
 *     过去，再断言取数次数。「30 秒后还会再拉一次」「卸载后不再拉」都是运行时
 *     性质，只扫源码文本证明不了。
 *  2) **契约测试**：扫全仓，确认 NotificationBell 不再有「只在挂载时取一次」
 *     和「列表非空就永不刷新」这两条旧写法，且 store 的已读动作会回服务端对账。
 *
 * 用法：node scripts/verify-notification-refresh.mjs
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
let R = null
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
  const outFile = resolve(mkdtempSync(resolve(tmpdir(), 'notif-verify-')), outName)
  writeFileSync(outFile, built.outputFiles[0].text)
  return import(pathToFileURL(outFile).href)
}

if (!loadError) {
  try {
    R = await bundle('utils/notificationRefresh.ts', 'notificationRefresh.bundle.mjs')
  } catch (err) {
    loadError = `构建失败：${err.message}`
  }
}

/** 造一个可计数的宿主：schedule 用真定时器，能数出真实调用次数 */
function makeHost(overrides = {}) {
  const host = {
    fetchCalls: 0,
    scheduleCalls: 0,
    cancelCalls: 0,
    hidden: false,
    alive: true,
    fetchThrows: false,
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
    isHidden() { return host.hidden },
    fetch() {
      host.fetchCalls += 1
      if (host.fetchThrows) return Promise.reject(new Error('boom'))
      return Promise.resolve(host.fetchResult ?? null)
    },
    ...overrides,
  }
  return host
}

await check('esbuild 打包真实 notificationRefresh 成功，导出齐全', () => {
  assert(!loadError, loadError || '未知错误')
  for (const fn of ['shouldRefresh', 'decrementUnread', 'isDocumentHidden', 'createUnreadPoller']) {
    assert(typeof R?.[fn] === 'function', `未导出 ${fn}`)
  }
  assert(R.UNREAD_POLL_INTERVAL_MS === 30_000, `轮询间隔应为 30000，实际 ${R.UNREAD_POLL_INTERVAL_MS}`)
  assert(R.LIST_REFRESH_MIN_INTERVAL_MS > 0, '列表节流间隔必须为正')
  return `导出 4 个函数 + 2 个常量（轮询 ${R.UNREAD_POLL_INTERVAL_MS}ms / 节流 ${R.LIST_REFRESH_MIN_INTERVAL_MS}ms）`
})

// ---------- 行为测试：刷新时机判定 ----------
await check('shouldRefresh：从没拉过（null/undefined/NaN）一律要刷（ISSUE-051 的根因）', () => {
  const now = 1_000_000
  assert(R.shouldRefresh(null, now, 2000) === true, 'null 应判定为需要刷新')
  assert(R.shouldRefresh(undefined, now, 2000) === true, 'undefined 应判定为需要刷新')
  assert(R.shouldRefresh(NaN, now, 2000) === true, 'NaN 应判定为需要刷新')
  return '三种「没有时间戳」都刷新，不会退化成永不刷新'
})

await check('shouldRefresh：刚刷过不刷，超过间隔才刷（含边界相等）', () => {
  const now = 10_000
  assert(R.shouldRefresh(now - 500, now, 2000) === false, '500ms 前刚刷过不该再刷')
  assert(R.shouldRefresh(now - 1999, now, 2000) === false, '差 1ms 不满间隔不该刷')
  assert(R.shouldRefresh(now - 2000, now, 2000) === true, '刚好满间隔应刷')
  assert(R.shouldRefresh(now - 5000, now, 2000) === true, '远超间隔应刷')
  return '节流窗口正确，且窗口内不会把「开面板」变成无操作'
})

await check('decrementUnread：永远不会减成负数，垃圾输入也兜住', () => {
  assert(R.decrementUnread(3, 1) === 2, '3-1 应为 2')
  assert(R.decrementUnread(0, 1) === 0, '0 再减不该变负')
  assert(R.decrementUnread(2, 5) === 0, '减超量应夹到 0')
  assert(R.decrementUnread(-4, 1) === 0, '负数初值应夹到 0')
  assert(R.decrementUnread(Number.NaN, 1) === 0, 'NaN 应夹到 0')
  assert(R.decrementUnread(5) === 4, '默认减 1')
  return '六组输入全部夹在 [0, +∞)'
})

await check('isDocumentHidden：拿不到 document / 畸形对象一律判定为可见（不因探测失败停轮询）', () => {
  assert(R.isDocumentHidden(null) === false, 'null 应判可见')
  assert(R.isDocumentHidden(undefined) === false, 'undefined 应判可见')
  assert(R.isDocumentHidden({}) === false, '空对象应判可见')
  assert(R.isDocumentHidden({ hidden: 'yes' }) === false, 'hidden 不是 boolean 就当可见')
  assert(R.isDocumentHidden({ hidden: true }) === true, 'hidden:true 应判不可见')
  assert(R.isDocumentHidden({ hidden: false }) === false, 'hidden:false 应判可见')
  assert(R.isDocumentHidden({ visibilityState: 'hidden' }) === true, 'visibilityState=hidden 应判不可见')
  assert(R.isDocumentHidden({ visibilityState: 'visible' }) === false, 'visibilityState=visible 应判可见')
  return '8 种宿主形态均不误判，失败时倾向于继续轮询'
})

// ---------- 行为测试：轮询器 ----------
await check('ISSUE-051 主场景：轮询真的会周期性取数（原状是挂载时只取一次）', async () => {
  const host = makeHost()
  R.createUnreadPoller(host, 10)
  await sleep(120)
  assert(host.fetchCalls >= 3, `120ms / 10ms 间隔至少应取 3 次，实际 ${host.fetchCalls} 次`)
  assert(host.scheduleCalls >= host.fetchCalls, '每取完一次都应重新排下一轮')
  return `${host.fetchCalls} 次取数 + ${host.scheduleCalls} 次排程，链条在自转`
})

await check('轮询间隔用的是传入值（30s 常量而非写死的魔数）', async () => {
  const host = makeHost()
  R.createUnreadPoller(host, 25)
  assert(host.lastDelay === 25, `首次排程延时应为 25ms，实际 ${host.lastDelay}`)
  await sleep(60)
  assert(host.lastDelay === 25, '后续轮次仍应使用同一间隔')
  return '间隔来自入参，组件传的是 UNREAD_POLL_INTERVAL_MS'
})

await check('后台标签页跳过当次请求，但轮询链条不断（切回前台立刻补上）', async () => {
  const host = makeHost({ hidden: true })
  R.createUnreadPoller(host, 10)
  await sleep(50)
  assert(host.fetchCalls === 0, `不可见期间不该请求，实际 ${host.fetchCalls} 次`)
  host.hidden = false
  await sleep(60)
  assert(host.fetchCalls >= 1, `切回前台后应继续取数，实际 ${host.fetchCalls} 次`)
  return '不可见时省流量，恢复可见后自动续上'
})

await check('单次取数失败不会让轮询停摆（未读数接口抖一下不该永久断更）', async () => {
  const host = makeHost({ fetchThrows: true })
  R.createUnreadPoller(host, 10)
  await sleep(70)
  assert(host.fetchCalls >= 3, `失败后应继续轮询，实际尝试 ${host.fetchCalls} 次`)
  return '连续失败仍继续排下一轮'
})

await check('组件已释放（isActive=false）后既不取数也不再排程', async () => {
  const host = makeHost()
  R.createUnreadPoller(host, 10)
  await sleep(25)
  const before = host.fetchCalls
  host.alive = false
  const schedulesBefore = host.scheduleCalls
  await sleep(60)
  assert(host.fetchCalls === before, `失效后仍取了 ${host.fetchCalls - before} 次`)
  assert(host.scheduleCalls === schedulesBefore, '失效后不应再排新的定时器')
  return '卸载即停，无幽灵请求'
})

await check('ISSUE-051 主场景：stop() 之后连已排好的那一轮都不再执行', async () => {
  const host = makeHost()
  const poller = R.createUnreadPoller(host, 20)
  poller.stop()
  const before = host.fetchCalls
  await sleep(80)
  assert(host.fetchCalls === before, `stop 后仍取了 ${host.fetchCalls - before} 次`)
  assert(host.cancelCalls >= 1, 'stop 应取消挂起的那一次排程')
  return 'stop 后彻底静默'
})

await check('pollNow：立刻取一次，并重置下一轮（手动刷完不会紧接着又刷一次）', async () => {
  const host = makeHost()
  const poller = R.createUnreadPoller(host, 60)
  await poller.pollNow()
  assert(host.fetchCalls === 1, `手动刷新应立刻取 1 次，实际 ${host.fetchCalls} 次`)
  await sleep(25)
  assert(host.fetchCalls === 1, '间隔未到不该重复取')
  await sleep(60)
  assert(host.fetchCalls === 2, `下一轮应照常执行，实际 ${host.fetchCalls} 次`)
  return '立即取一次 + 重新起算下一轮'
})

await check('pollNow 在 stop 之后是空操作（路由变化发生在卸载之后也不打请求）', async () => {
  const host = makeHost()
  const poller = R.createUnreadPoller(host, 10)
  poller.stop()
  await poller.pollNow()
  await poller.pollNow()
  await sleep(40)
  assert(host.fetchCalls === 0, `stop 后 pollNow 仍取了 ${host.fetchCalls} 次`)
  return '已停止的轮询器不再对外发请求'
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
const bell = fileOf('components/layout/NotificationBell.vue')
const store = fileOf('stores/notification.ts')

await check('NotificationBell：不再直连 notificationApi，未读数/列表以 store 为唯一数据源', () => {
  assert(!/notificationApi/.test(bell.code), '仍在组件里直接调 notificationApi')
  assert(/useNotificationStore\(\)/.test(bell.code), '未接入 notification store')
  assert(/store\.unreadCount/.test(bell.code), '未读红点没有读 store')
  return '单一数据源，通知页与铃铛共享同一份计数'
})

await check('NotificationBell：不再有「列表非空就永不刷新」的旧条件', () => {
  assert(!/notifications\.value\.length\s*===\s*0/.test(bell.code),
    '仍残留 notifications.value.length === 0 的刷新条件')
  assert(!/const notifications = ref/.test(bell.code), '仍在维护组件本地的 notifications ref')
  return '开面板刷新不再看列表是否为空'
})

await check('NotificationBell：接入轮询器，且定时器走 taskScope（卸载即作废）', () => {
  assert(/createUnreadPoller\(/.test(bell.code), '未接入轮询器')
  assert(/createTaskScope\(\)/.test(bell.code), '轮询定时器没有挂在作用域上')
  assert(!/setTimeout\(|setInterval\(/.test(bell.code), '组件里仍有裸定时器')
  assert(/UNREAD_POLL_INTERVAL_MS/.test(bell.code), '轮询间隔没有用统一常量')
  return '30s 轮询 + 作用域托管'
})

await check('NotificationBell：onUnmounted 里同时停轮询、释放作用域、摘可见性监听', () => {
  const unmount = bell.code.slice(bell.code.indexOf('onUnmounted('))
  assert(unmount.length > 0, '缺少 onUnmounted')
  assert(/poller\.stop\(\)/.test(unmount), '卸载时没有停轮询')
  assert(/scope\.dispose\(\)/.test(unmount), '卸载时没有释放作用域')
  assert(/removeEventListener\('visibilitychange'/.test(unmount), '卸载时没有摘可见性监听')
  assert(unmount.indexOf('poller.stop()') < unmount.indexOf('scope.dispose()'),
    '应先停轮询再释放作用域')
  return '三件事都做且顺序正确'
})

await check('NotificationBell：路由变化会刷新未读数', () => {
  assert(/useRoute\(\)/.test(bell.code), '没有取 route')
  assert(/watch\(\s*\(\)\s*=>\s*route\./.test(bell.code), '没有 watch 路由变化')
  assert(/poller\.pollNow\(\)/.test(bell.code), '路由变化后没有触发刷新')
  return '切页即补一次未读数'
})

await check('NotificationBell：切回前台会立刻补一次（visibilitychange 双向注册/摘除）', () => {
  assert(/addEventListener\('visibilitychange'/.test(bell.code), '没有监听可见性变化')
  assert(/function handleVisibilityChange/.test(bell.code), '缺少可见性变化处理函数')
  const seg = bell.code.slice(bell.code.indexOf('function handleVisibilityChange'))
  assert(/!pageHidden\(\)/.test(seg.slice(0, 200)), '恢复可见时没有立刻刷新')
  assert(/poller\.pollNow\(\)/.test(seg.slice(0, 200)), '可见性回调里没有触发刷新')
  return '后台期间的通知回到前台就能看到'
})

await check('NotificationBell：打开面板每次都刷列表（内部节流，不是「永不刷新」）', () => {
  const seg = bell.code.slice(bell.code.indexOf('function togglePanel()'))
  assert(/\/\*\*|panelOpen\.value = !panelOpen\.value/.test(seg.slice(0, 200)), '未定位到 togglePanel')
  assert(/store\.refreshList\(/.test(seg), '打开面板没有刷列表')
  assert(!/if\s*\(\s*notifications/.test(seg), '刷新仍带条件')
  return '开面板无条件刷新（2s 节流在 store 内）'
})

await check('store：列表有"上次成功拉取时刻"，refreshList 用它做节流', () => {
  assert(/lastListFetchAt/.test(store.code), '缺少 lastListFetchAt')
  assert(/async function refreshList\(/.test(store.code), '缺少 refreshList')
  const seg = store.code.slice(store.code.indexOf('async function refreshList('))
  assert(/shouldRefresh\(/.test(seg), 'refreshList 没有走统一的节流判定')
  assert(/return false/.test(seg), '节流命中时应返回 false 表示没真拉')
  assert(/LIST_REFRESH_MIN_INTERVAL_MS/.test(store.code), '节流间隔没有用统一常量')
  return '节流基于时间戳而非「列表是否为空」'
})

await check('store：lastListFetchAt 只在成功拉取后写入（失败不该冒充新鲜）', () => {
  const seg = store.code.slice(
    store.code.indexOf('async function fetchNotifications('),
    store.code.indexOf('async function refreshList('),
  )
  const assignAt = seg.indexOf('lastListFetchAt.value =')
  const listAt = seg.indexOf('notifications.value =')
  assert(assignAt !== -1, 'fetchNotifications 里没有写入时间戳')
  assert(listAt !== -1 && listAt < assignAt, '时间戳应在成功赋值列表之后才写')
  assert(seg.indexOf('finally') > assignAt, '时间戳写在 finally 外，说明只有成功路径才更新')
  return '失败的请求不会刷新时间戳'
})

await check('store：标记已读后回服务端对账（不再只改本地计数）', () => {
  const readSeg = store.code.slice(store.code.indexOf('async function markAsRead('))
  const allSeg = store.code.slice(store.code.indexOf('async function markAllAsRead('))
  assert(/fetchUnreadCount\(\)/.test(readSeg), 'markAsRead 后没有向服务端对账')
  assert(/fetchUnreadCount\(\)/.test(allSeg), 'markAllAsRead 后没有向服务端对账')
  assert(/decrementUnread\(/.test(readSeg), 'markAsRead 的本地扣减没有走受保护的减法')
  return '本地乐观更新 + 服务端对账'
})

await check('store：未读数以服务端为准，接口返回空也不炸', () => {
  const seg = store.code.slice(
    store.code.indexOf('async function fetchUnreadCount()'),
    store.code.indexOf('async function fetchUnread()'),
  )
  assert(/data\?\.count\s*\?\?\s*0/.test(seg), '未读数取值没有兜底，data 为空会抛错')
  return '取不到就当 0，不会因一次抖动把红点弄丢'
})

await check('全仓再无第二处「只在 onMounted 取一次未读数」的写法', () => {
  const offenders = []
  for (const f of allFiles) {
    if (f.rel === 'components/layout/NotificationBell.vue') continue
    if (f.rel.startsWith('api/')) continue // api 层只是把接口声明出来，本身不做刷新决策
    if (/getUnreadCount\(\)/.test(f.code) && !/fetchUnreadCount|refreshList|createUnreadPoller/.test(f.code)) {
      offenders.push(f.rel)
    }
  }
  assert(offenders.length === 0,
    `这些地方仍只取一次未读数：${offenders.join(', ')}`)
  return '未读数刷新路径已收敛到 store + 轮询器'
})

// ---------- 汇总 ----------
const failed = results.filter((r) => !r.ok)
console.log('\nISSUE-051 · 通知未读数持续刷新 校验\n' + '='.repeat(60))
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
// 行为测试里遗留的轮询定时器还在自转（这正说明链条没断），必须显式退出，
// 否则 Node 会永远等在这个进程上（经验：管道里的 tail 会把退出码吞成 0）
process.exit(failed.length > 0 ? 1 : 0)
