#!/usr/bin/env node
/**
 * v1.47.0 校验脚本：行程助手抽屉体验优化（打开定位最新消息 + 回到底部 + 键盘可用性）。
 *
 * 两段式（沿用本目录既有守卫脚本的写法）：
 *
 *  1) **时序模拟**：frontend-new 未引入 vitest / @vue/test-utils，无法对 SFC 做单测。
 *     本段 1:1 复刻 Vue 调度器语义（queueJob / flushJobs / nextTick 的微任务时序），
 *     把「打开抽屉 → 历史返回 → 列表渲染 → 滚动」这条链跑两遍：
 *       修复前：滚动发生在「加载中」占位符时期 —— 列表的 scrollHeight 还没长出来，
 *               滚动落在占位高度上，列表渲染完已没人再滚第二次 → 停在历史顶部（复现）；
 *       修复后：滚动发生在 loadingHistory 落回 false、列表渲染之后 → 打开即定位最新消息。
 *     重开场景同测：读历史时上滚过 → 关闭 → 再打开，仍回到底部。
 *
 *  2) **契约断言**：读真实 ChatDrawer.vue 源码，拦「看似做了其实没做」的写法 ——
 *     onSuccess 里偷偷滚、滚动早于 loadingHistory 落回、Esc/聚焦/回到底部缺失、
 *     消息 key 退回 index、加载占位恢复成每次重开都白屏闪烁等。
 *
 * 反向验证：把 ChatDrawer.vue 还原到 HEAD 后本脚本应变红（历史顶部落点 + 契约失败）；
 * 恢复修复版后全绿。
 *
 * 用法：node scripts/verify-chat-scroll.mjs
 * 退出码 0 = 全部通过；1 = 有失败项。
 */

import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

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
function read(rel) {
  return readFileSync(resolve(src, rel), 'utf8')
}
/** 取 `signature` 开头、以 `\n}\n` 收尾的函数体（script setup 顶层函数） */
function bodyOf(text, signature, closer = '\n}\n') {
  const start = text.indexOf(signature)
  assert(start >= 0, `找不到：${signature}`)
  const end = text.indexOf(closer, start)
  assert(end > start, `没有正常收尾：${signature}`)
  return text.slice(start, end)
}

const drawer = read('components/trip/ChatDrawer.vue')

// ==================== 1. 时序模拟（Vue 调度器语义 1:1 复刻）====================

/**
 * 复刻 Vue 3 调度器的最小语义：
 * - 每个响应式写入 → queueJob(render)（同一批次去重）；
 * - queueFlush 把 flushJobs 挂到微任务（`Promise.resolve().then`）并记下 currentFlushPromise；
 * - nextTick(cb) 挂到 currentFlushPromise 之后执行（这正是「滚动会不会等渲染」的关键）。
 */
function createScheduler() {
  const jobs = []
  let queued = false
  let currentFlushPromise = null

  function flushJobs() {
    queued = false
    const batch = jobs.splice(0)
    batch.forEach((job) => job())
    currentFlushPromise = null
  }
  function queueFlush() {
    if (queued) return
    queued = true
    currentFlushPromise = Promise.resolve().then(flushJobs)
  }
  function queueJob(job) {
    jobs.push(job)
    queueFlush()
  }
  function nextTick(fn) {
    const p = currentFlushPromise || Promise.resolve()
    return fn ? p.then(fn) : p
  }
  return { queueJob, nextTick }
}

const PLACEHOLDER_H = 40 // 「加载中」占位符高度
const EMPTY_H = 60 // 空态高度
const ROW_H = 60 // 单条消息高度
const LIST_VIEWPORT = 480 // 列表可视高度
const HISTORY = Array.from({ length: 15 }, (_, i) => ({
  role: i % 2 === 0 ? 'user' : 'assistant',
  content: `m${i}`,
}))

/**
 * 抽屉的最小替身。
 *
 * mode = 'before'：onSuccess 里就滚 + 占位符只认 loadingHistory（修复前的源码形态）
 * mode = 'after' ：列表渲染后才滚 + 占位符只在「加载中且没有消息」时显示（修复后）
 */
function createHarness(mode) {
  const sched = createScheduler()
  const state = {
    loadingHistory: false,
    messages: [],
    scrollHeight: 0,
    scrollTop: 0,
    showBackToBottom: false,
  }

  function heightFor() {
    const placeholder = mode === 'before'
      ? state.loadingHistory
      : state.loadingHistory && state.messages.length === 0
    if (placeholder) return PLACEHOLDER_H
    if (state.messages.length === 0) return EMPTY_H
    return ROW_H * state.messages.length
  }
  function render() {
    state.scrollHeight = heightFor()
  }
  function setMessages(list) {
    state.messages = list
    sched.queueJob(render)
  }
  function setLoading(v) {
    state.loadingHistory = v
    sched.queueJob(render)
  }

  function scrollToBottom() {
    void sched.nextTick(() => {
      state.scrollTop = state.scrollHeight
      state.showBackToBottom = false
    })
  }

  // scope.run 的最小替身：onSuccess 在任务完成后被同步调用，随后 await 才继续
  async function scopeRun(task, onSuccess) {
    const result = await task()
    onSuccess(result)
    return result
  }

  async function loadHistory() {
    if (mode === 'before') {
      setLoading(true)
      await scopeRun(async () => HISTORY, (list) => {
        setMessages(list)
        scrollToBottom() // 修复前：占位符时期就滚
      })
      setLoading(false)
    } else {
      setLoading(true)
      await scopeRun(async () => HISTORY, (list) => {
        setMessages(list)
      })
      setLoading(false)
      scrollToBottom() // 修复后：列表渲染之后才滚
    }
  }

  return {
    state,
    /** 模拟打开抽屉（watch(open) → loadHistory），并清空微任务队列 */
    async open() {
      await loadHistory()
      await new Promise((r) => setTimeout(r, 0))
    },
    /** 模拟用户把列表滚到指定位置（触发 @scroll 的显隐逻辑） */
    scrollTo(y) {
      state.scrollTop = y
      state.showBackToBottom = state.scrollHeight - state.scrollTop - LIST_VIEWPORT > 48
    },
  }
}

await check('复现（修复前时序）：打开抽屉滚动落在占位符高度上 —— 停在历史顶部', async () => {
  const h = createHarness('before')
  await h.open()
  const { scrollTop, scrollHeight } = h.state
  assert(
    scrollTop < scrollHeight,
    `旧时序竟然滚到了底部（${scrollTop}/${scrollHeight}），复现模型失效，请检查模拟器`,
  )
  return `scrollTop=${scrollTop} / scrollHeight=${scrollHeight}（非底部，复现成立）`
})

await check('修复（新时序）：打开抽屉即定位到最新消息（滚动 == 底部）', async () => {
  const h = createHarness('after')
  await h.open()
  const { scrollTop, scrollHeight } = h.state
  assert(
    scrollTop === scrollHeight && scrollHeight === ROW_H * HISTORY.length,
    `打开后没有落在底部：scrollTop=${scrollTop} / scrollHeight=${scrollHeight}`,
  )
  return `scrollTop=${scrollTop} / scrollHeight=${scrollHeight}（底部）`
})

await check('重开场景：读历史时上滚过 → 关闭 → 再打开，仍回到最新消息', async () => {
  const h = createHarness('after')
  await h.open()
  h.scrollTo(120) // 用户上滚读旧消息（离底 900-120-480=300 > 48）
  assert(h.state.showBackToBottom === true, '上滚后「回到底部」按钮应出现')
  await h.open() // 关闭再打开 = 再拉一次历史
  const { scrollTop, scrollHeight } = h.state
  assert(scrollTop === scrollHeight, `重开后没有回到最新消息：${scrollTop}/${scrollHeight}`)
  return `上滚后按钮可见，重开回底 ${scrollTop}/${scrollHeight}`
})

// ==================== 2. 契约断言（真实源码）====================

const threshold = Number((drawer.match(/BACK_TO_BOTTOM_THRESHOLD = (\d+)/) || [])[1])
await check('「回到底部」阈值是具名常量且被显隐逻辑真实使用', () => {
  assert(Number.isFinite(threshold) && threshold > 0, '缺少 BACK_TO_BOTTOM_THRESHOLD 常量')
  const scroll = bodyOf(drawer, 'function handleListScroll()')
  assert(
    /el\.scrollHeight - el\.scrollTop - el\.clientHeight > BACK_TO_BOTTOM_THRESHOLD/.test(scroll),
    'handleListScroll 没有用同一口径的离底公式',
  )
  // 阈值行为抽检：离底 100px 应显示按钮；离底 40px 不显示
  assert(100 > threshold, `阈值 ${threshold} 过大：离底 100px 都不给用户"回到底部"入口`)
  assert(!(40 > threshold), `阈值 ${threshold} 过小：轻微上滚就弹出按钮，非常扰民`)
  return `阈值 ${threshold}px`
})

await check('滚动必须发生在 loadingHistory 落回 false 之后（本轮缺陷的本质）', () => {
  const load = bodyOf(drawer, 'async function loadHistory()')
  const clearedAt = load.indexOf('loadingHistory.value = false')
  const scrollAt = load.indexOf('scrollToBottom()')
  assert(clearedAt >= 0, 'loadHistory 里没有把 loadingHistory 落回 false')
  assert(scrollAt >= 0, 'loadHistory 里没有滚动调用')
  assert(
    clearedAt < scrollAt,
    '滚动调用在 loadingHistory 落回之前 —— 又会滚在"加载中"占位符上，缺陷复发',
  )
  // onSuccess 里绝不能自己再滚一次（旧写法就藏在这里）
  const osStart = load.indexOf('onSuccess')
  const osEnd = load.indexOf('},', osStart)
  assert(osStart >= 0 && osEnd > osStart, '找不到 onSuccess 回调体')
  assert(
    !load.slice(osStart, osEnd).includes('scrollToBottom'),
    'onSuccess 里又出现了 scrollToBottom —— 时序把戏被搬回了旧位置',
  )
  return '滚动晚于渲染，onSuccess 不越位'
})

await check('打开抽屉自动聚焦输入框；关闭后焦点还给悬浮按钮', () => {
  assert(/const textareaRef = ref/.test(drawer), '缺少 textareaRef')
  assert(/const fabRef = ref/.test(drawer), '缺少 fabRef')
  const watchBody = bodyOf(drawer, 'watch(open,', '\n})\n')
  assert(/void loadHistory\(\)/.test(watchBody), '打开时不再拉历史')
  assert(/textareaRef\.value\?\.focus\(\)/.test(watchBody), '打开时没有自动聚焦输入框')
  assert(/fabRef\.value\?\.focus\(\)/.test(watchBody), '关闭后没有把焦点还给悬浮按钮')
  return '聚焦即用、关后归还'
})

await check('Esc 可以关闭抽屉（注册与清理成对出现）', () => {
  assert(
    /addEventListener\('keydown', handleEscapeKey\)/.test(drawer),
    '没有注册 Esc 监听',
  )
  assert(
    /removeEventListener\('keydown', handleEscapeKey\)/.test(drawer),
    '卸载时没有摘掉 Esc 监听（幽灵监听积少成多）',
  )
  const esc = bodyOf(drawer, 'function handleEscapeKey(')
  assert(/event\.key === 'Escape'/.test(esc), 'Esc 判断缺失')
  assert(/open\.value = false/.test(esc), 'Esc 没有真正关闭抽屉')
  return '注册 + 清理 + 关闭齐备'
})

await check('「回到底部」按钮：离底才出现、点击平滑回底并立即收掉', () => {
  assert(/@scroll="handleListScroll"/.test(drawer), '列表没有挂 @scroll 维护显隐')
  assert(/v-if="showBackToBottom"/.test(drawer), '缺少「回到底部」按钮渲染')
  assert(/@click="jumpToBottom"/.test(drawer), '按钮没有绑定点击')
  const jump = bodyOf(drawer, 'function jumpToBottom()')
  assert(/scrollToBottom\(true\)/.test(jump), 'jumpToBottom 没有走平滑滚动分支')
  const scroll = bodyOf(drawer, 'function scrollToBottom(')
  assert(/behavior: 'smooth'/.test(scroll), '缺少平滑滚动实现')
  assert(
    /showBackToBottom\.value = false/.test(scroll),
    '滚动后没有立即收掉按钮（等 scroll 事件会闪）',
  )
  return '显隐、平滑、收掉齐备'
})

await check('消息 key 用后端 id 兜底 index（重渲染不再错位）', () => {
  assert(/:key="msg\.id \?\? index"/.test(drawer), '缺少稳定的消息 key')
  assert(!/:key="index"/.test(drawer), '还残留裸 index 的消息 key')
  return 'key 稳定化'
})

await check('加载占位只在「首次打开」出现（重开不再白屏闪烁）', () => {
  assert(
    /v-if="loadingHistory && messages\.length === 0"/.test(drawer),
    '加载占位条件没有收敛，重开抽屉会先闪一下"加载中"再显示列表',
  )
  return '占位条件已收敛'
})

await check('i18n 中英双语都有 chat.backToBottom', () => {
  const zh = JSON.parse(read('i18n/zh-CN.json'))
  const en = JSON.parse(read('i18n/en-US.json'))
  assert(typeof zh?.chat?.backToBottom === 'string' && zh.chat.backToBottom.length > 0, 'zh 缺失')
  assert(typeof en?.chat?.backToBottom === 'string' && en.chat.backToBottom.length > 0, 'en 缺失')
  return `zh="${zh.chat.backToBottom}" / en="${en.chat.backToBottom}"`
})

// ---------- 汇总 ----------
const failed = results.filter((r) => !r.ok)
console.log('\nv1.47.0 · 行程助手抽屉体验优化校验\n' + '='.repeat(64))
for (const r of results) {
  console.log(`${r.ok ? '  PASS' : '✗ FAIL'}  ${r.name}`)
  if (r.ok && r.detail) console.log(`        ↳ ${r.detail}`)
  if (!r.ok) console.log(`        ↳ ${r.detail}`)
}
console.log('='.repeat(64))
console.log(`${results.length - failed.length}/${results.length} 通过`)
if (failed.length > 0) {
  console.log(`\n${failed.length} 项失败：`)
  for (const f of failed) console.log(`  - ${f.name}: ${f.detail}`)
}
process.exit(failed.length > 0 ? 1 : 0)
