#!/usr/bin/env node
/**
 * ISSUE-035 校验脚本：行程拖拽排序必须「移对对象 + 不翻倍 + 真落库」。
 *
 * 前端没有测试框架（package.json 里没有 vitest/jest），所以这里做两件事：
 *
 *  1) **行为测试**：用 esbuild 把 `src/utils/reorder.ts`（连带它依赖的
 *     `src/utils/activity.ts`）打成一份可直接执行的 JS，**跑的是真实源码**，
 *     断言重排结果、天号口径、seq 编号；
 *  2) **契约测试**：对 `DayTimeline.vue` / `TripDetailPage.vue` / `api/trip.ts`
 *     的源码做断言 —— dataTransfer 有没有写、源下标取谁、有没有调 saveActivities、
 *     失败有没有回滚、天号有没有统一口径。
 *
 * 用法：node scripts/verify-drag-reorder.mjs
 * 退出码 0 = 全部通过；1 = 有失败项。
 */

import { readFileSync, writeFileSync, mkdtempSync } from 'node:fs'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { dirname, resolve } from 'node:path'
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

const dayTimeline = read('frontend-new/src/components/timeline/DayTimeline.vue')
const detailPage = read('frontend-new/src/views/TripDetailPage.vue')
const tripApiSrc = read('frontend-new/src/api/trip.ts')
const zh = read('frontend-new/src/i18n/zh-CN.json')
const en = read('frontend-new/src/i18n/en-US.json')

// ============ 1) 行为测试：真实执行 utils/reorder.ts ============

let esbuild
let reorder = null
let loadError = null

try {
  esbuild = (await import(pathToFileURL(resolve(root, 'frontend-new/node_modules/esbuild/lib/main.js')).href)).default
} catch (err) {
  loadError = `无法加载 esbuild：${err.message}`
}

if (!loadError) {
  try {
    const stubDir = mkdtempSync(resolve(tmpdir(), 'reorder-verify-'))
    // activity.ts 顶部 import 了 i18n，但被测的两个函数（normalizeActivity /
    // formatTimePoint）并不用它 —— 用桩件替掉，避免把 vue-i18n 一起打进来。
    writeFileSync(
      resolve(stubDir, 'i18n-stub.js'),
      'export default { global: { t: (k) => k } }\n',
    )
    // 纯类型文件，运行时为空
    writeFileSync(resolve(stubDir, 'types-stub.js'), 'export {}\n')

    const built = await esbuild.build({
      entryPoints: [resolve(src, 'utils/reorder.ts')],
      bundle: true,
      write: false,
      format: 'esm',
      platform: 'node',
      target: 'node18',
      logLevel: 'silent',
      alias: {
        '@/i18n': resolve(stubDir, 'i18n-stub.js'),
        '@/api/types': resolve(stubDir, 'types-stub.js'),
      },
    })
    const outFile = resolve(stubDir, 'reorder.bundle.mjs')
    writeFileSync(outFile, built.outputFiles[0].text)
    reorder = await import(pathToFileURL(outFile).href)
  } catch (err) {
    loadError = `构建 utils/reorder.ts 失败：${err.message}`
  }
}

/** 构造活动：显式给 day（normalizeActivity 会把缺失的 day 补成 1） */
function act(id, day, seq, time, type = 'visit') {
  return { id, day, seq, poiName: id, activityType: type, scheduledStart: time, durationMin: 60 }
}

/** 纯时间格式（"09:00"）的 2 天行程 —— 正是 ISSUE-035 里活动翻倍的触发场景 */
function bareTimeTrip() {
  return [
    act('A', 1, 1, '09:00'),
    act('B', 1, 2, '10:00'),
    act('C', 1, 3, '11:00'),
    act('D', 1, 4, '12:00'),
    act('E', 2, 5, '09:30'),
    act('F', 2, 6, '10:30'),
  ]
}

const guard = (fn) => fn

check('utils/reorder.ts 可被构建加载', guard(() => {
  assert(!loadError, loadError || '未知错误')
  assert(reorder && typeof reorder.reorderActivities === 'function',
    'reorder.ts 未导出 reorderActivities')
  return 'reorderActivities / dayNumberOf / sortDayItems 已导出'
}))

check('拖拽移动的是「被拖的那个」，不是恒定的第 1 个', guard(() => {
  const out = reorder.reorderActivities(bareTimeTrip(), 1, 3, 1)
  assert(out, 'reorderActivities 返回了 null')
  const day1 = out.filter((a) => a.day === 1).map((a) => a.id)
  // 拖动第 4 个（下标 3，即 D）到第 2 位（下标 1）→ A, D, B, C
  assert(day1.join(',') === 'A,D,B,C', `期望 A,D,B,C，实际 ${day1.join(',')}`)
  return `day1 = ${day1.join(',')}`
}))

check('重排后活动总数守恒（不再 [...全部, ...当天] 翻倍）', guard(() => {
  const input = bareTimeTrip()
  const out = reorder.reorderActivities(input, 1, 0, 2)
  assert(out, 'reorderActivities 返回了 null')
  assert(out.length === input.length,
    `期望 ${input.length} 个活动，实际 ${out.length} —— 又在翻倍`)
  const ids = out.map((a) => a.id).sort()
  assert(new Set(ids).size === input.length,
    `活动出现重复：${ids.join(',')}`)
  return `${out.length} 个，无重复`
}))

check('天号口径统一：纯时间 "09:00" 判为第 1 天而非 NaN', guard(() => {
  const d = reorder.dayNumberOf({ day: 1, scheduledStart: '09:00', seq: 1 })
  assert(Number.isFinite(d), `dayNumberOf 返回了非有限值 ${d}`)
  assert(d === 1, `期望 1，实际 ${d}`)
  // 极端输入也不能返回 NaN —— NaN !== dayNumber 恒真正是翻倍的根源
  const d2 = reorder.dayNumberOf({ scheduledStart: '昨天上午', seq: 1 }, '2026-10-01')
  assert(Number.isFinite(d2), `无法解析的时间应兜底成有限天号，实际 ${d2}`)
  return `"09:00" → 1；"昨天上午" → ${d2}`
}))

check('seq 全局连续唯一（跨天不撞号）', guard(() => {
  const out = reorder.reorderActivities(bareTimeTrip(), 2, 1, 0)
  assert(out, 'reorderActivities 返回了 null')
  const seqs = out.map((a) => a.seq)
  assert(seqs.every((s) => Number.isInteger(s) && s > 0), `seq 非法：${seqs.join(',')}`)
  assert(new Set(seqs).size === seqs.length, `seq 撞号：${seqs.join(',')}`)
  const sorted = [...seqs].sort((a, b) => a - b)
  assert(sorted.every((s, i) => s === i + 1), `seq 不连续：${seqs.join(',')}`)
  return `seq = ${seqs.join(',')}`
}))

check('只动目标天：其它天的活动原样保留', guard(() => {
  const out = reorder.reorderActivities(bareTimeTrip(), 1, 2, 0)
  assert(out, 'reorderActivities 返回了 null')
  const day2 = out.filter((a) => a.day === 2).map((a) => a.id)
  assert(day2.join(',') === 'E,F', `第 2 天应保持 E,F，实际 ${day2.join(',')}`)
  return `day2 = ${day2.join(',')}`
}))

check('越界 / 原地放置一律返回 null（调用方放弃本次拖拽）', guard(() => {
  const input = bareTimeTrip()
  assert(reorder.reorderActivities(input, 1, 2, 2) === null, 'from === to 应返回 null')
  assert(reorder.reorderActivities(input, 1, 99, 0) === null, '越界 from 应返回 null')
  assert(reorder.reorderActivities(input, 1, 0, 99) === null, '越界 to 应返回 null')
  assert(reorder.reorderActivities(input, 9, 0, 1) === null, '不存在的天号应返回 null')
  assert(reorder.reorderActivities(input, 1, Number.NaN, 0) === null, 'NaN 下标应返回 null')
  return 'null'
}))

check('不修改入参（重排前先做拷贝）', guard(() => {
  const input = bareTimeTrip()
  const before = input.map((a) => `${a.id}:${a.seq}`).join(',')
  reorder.reorderActivities(input, 1, 0, 2)
  const after = input.map((a) => `${a.id}:${a.seq}`).join(',')
  assert(before === after, `入参被改写：${before} → ${after}`)
  return before
}))

check('天内排序以 seq 为主键（否则改完 seq 又被按时间排回去）', guard(() => {
  const items = [
    act('晚', 1, 3, '18:00'),
    act('早', 1, 1, '08:00'),
    act('中', 1, 2, '12:00'),
  ]
  const order = reorder.sortDayItems(items).map((a) => a.id)
  assert(order.join(',') === '早,中,晚', `期望按 seq 排成 早,中,晚，实际 ${order.join(',')}`)
  return order.join(',')
}))

check('seq 缺失/为 0 时退回按时间排序（兼容旧数据）', guard(() => {
  const items = [
    act('晚', 1, 0, '18:00'),
    act('早', 1, 0, '08:00'),
  ]
  const order = reorder.sortDayItems(items).map((a) => a.id)
  assert(order.join(',') === '早,晚', `期望按时间排成 早,晚，实际 ${order.join(',')}`)
  return order.join(',')
}))

// ============ 2) 契约测试：三处修复是否真的落在源码里 ============

check('DayTimeline.dragstart 写入 dataTransfer（此前从不 setData）', () => {
  assert(/setData\(\s*'text\/plain'\s*,\s*String\(index\)\s*\)/.test(dayTimeline),
    'DayTimeline.vue 的 dragstart 未调用 dataTransfer.setData("text/plain", String(index))')
  return "setData('text/plain', String(index))"
})

check('DayTimeline 不再把 getData 结果硬转成 number（空串→0 的元凶）', () => {
  assert(!/as unknown as number/.test(dayTimeline),
    'DayTimeline.vue 仍在用 `getData(...) as unknown as number`，空串会被当成下标 0')
  return '已改为 Number.isFinite 校验后下发 -1'
})

check('TripDetailPage.handleDrop 以 dragFromIndex 为源下标', () => {
  const m = detailPage.match(/async function handleDrop\([\s\S]*?\n\}/)
  assert(m, '未找到 handleDrop')
  const body = m[0]
  assert(/dragFromIndex\.value/.test(body),
    'handleDrop 没有使用 dragFromIndex —— 真实下标就在里面却没被用上')
  assert(/const fromIndex = dragFromIndex\.value/.test(body),
    'handleDrop 未把 dragFromIndex.value 作为源下标')
  return 'const fromIndex = dragFromIndex.value'
})

check('TripDetailPage.handleDrop 调用 tripApi.saveActivities 落库', () => {
  const m = detailPage.match(/async function handleDrop\([\s\S]*?\n\}/)
  assert(m, '未找到 handleDrop')
  assert(/await tripApi\.saveActivities\(/.test(m[0]),
    'handleDrop 没有调用 tripApi.saveActivities —— 排序只改内存，刷新即丢')
  return 'await tripApi.saveActivities(tripId.value, { activities: reordered })'
})

check('落库失败回滚内存状态并提示', () => {
  const m = detailPage.match(/async function handleDrop\([\s\S]*?\n\}/)
  assert(m, '未找到 handleDrop')
  const body = m[0]
  assert(/catch/.test(body), 'handleDrop 没有 catch 分支')
  assert(/currentVersion\.value\.activities = snapshot/.test(body),
    '失败时没有把 activities 恢复成 snapshot')
  assert(/reorderFailed/.test(body), '失败时没有提示 reorderFailed')
  return 'catch → 恢复 snapshot + toast.error(reorderFailed)'
})

check('落库成功后回拉行程与版本列表（后端每次保存都新建版本）', () => {
  const m = detailPage.match(/async function handleDrop\([\s\S]*?\n\}/)
  assert(m, '未找到 async handleDrop（handleDrop 必须是 async 才能在保存后回拉）')
  const body = m[0]
  assert(/tripStore\.fetchTrip\(tripId\.value\)/.test(body),
    '保存后没有重新拉取行程（currentVersionId 已变）')
  assert(/loadVersions\(\)/.test(body), '保存后没有刷新版本列表')
  return 'fetchTrip + loadVersions'
})

check('TripDetailPage 不再用 new Date(scheduledStart) 反推天号', () => {
  assert(!/new Date\(a\.scheduledStart\)/.test(detailPage),
    'TripDetailPage.vue 仍在用 new Date(a.scheduledStart) 推天号 —— 纯时间会解析成 NaN')
  return '已统一为 dayNumberOf()'
})

check('days 分组与拖拽重建共用同一个 dayNumberOf', () => {
  assert(/ensureDay\(dayNumberOf\(activity/.test(detailPage),
    'days 分组没有使用 dayNumberOf，两边口径会再次漂移')
  assert(/import \{[^}]*dayNumberOf[^}]*\} from '@\/utils\/reorder'/.test(detailPage),
    'TripDetailPage.vue 未从 utils/reorder 导入 dayNumberOf')
  return 'ensureDay(dayNumberOf(activity, trip.value?.timeStart))'
})

check('天内排序改用 sortDayItems（与重排后的 seq 编号一致）', () => {
  assert(/items: sortDayItems\(d\.items\)/.test(detailPage),
    'days 里仍在用按时间排序的旧逻辑，重排后会被立刻排回去')
  return 'items: sortDayItems(d.items)'
})

check('api/trip.ts 暴露 saveActivities（POST /api/trips/{id}/activities）', () => {
  assert(/saveActivities\(id: string, data: unknown\)/.test(tripApiSrc),
    'api/trip.ts 未定义 saveActivities')
  assert(/apiPost<\{ message: string \}>\(`\/api\/trips\/\$\{id\}\/activities`, data\)/.test(tripApiSrc),
    'saveActivities 的请求路径不正确')
  return 'POST /api/trips/{id}/activities'
})

check('i18n 补齐 reorderFailed（中英双语）', () => {
  assert(/tripDetail[\s\S]*"reorderFailed"/.test(zh) || JSON.parse(zh).tripDetail.reorderFailed,
    'zh-CN.json 缺少 tripDetail.reorderFailed')
  assert(JSON.parse(en).tripDetail.reorderFailed, 'en-US.json 缺少 tripDetail.reorderFailed')
  return `${JSON.parse(zh).tripDetail.reorderFailed} / ${JSON.parse(en).tripDetail.reorderFailed}`
})

// ============ 汇总 ============

const failed = results.filter((r) => !r.ok)
console.log('\nISSUE-035 校验：行程拖拽排序\n' + '-'.repeat(60))
for (const r of results) {
  console.log(`${r.ok ? '  PASS' : '  FAIL'}  ${r.name}`)
  if (!r.ok) console.log(`        └─ ${r.detail}`)
  else if (process.env.VERBOSE) console.log(`        └─ ${r.detail}`)
}
console.log('-'.repeat(60))
console.log(`${results.length - failed.length}/${results.length} 通过\n`)

process.exit(failed.length === 0 ? 0 : 1)
