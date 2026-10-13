#!/usr/bin/env node
/**
 * ISSUE-042 校验脚本：TripMap 大行程下不得串行补 POI、不得无上限并发路径规划。
 *
 * 前端没有测试框架，所以沿用 ISSUE-035 的做法：
 *
 *  1) **行为测试**：用 esbuild 把 `src/utils/mapPerf.ts` 打成可直接执行的 JS，
 *     跑的是真实源码 —— 断言并发上限、失败隔离、有界缓存、段去重、防抖合并；
 *  2) **契约测试**：对 `components/map/TripMap.vue` 源码做断言 ——
 *     POI 补全有没有走有限并发、路径规划有没有并发上限与缓存、
 *     watcher 有没有去掉 deep:true 并加防抖、卸载有没有清定时器。
 *
 * 用法：node scripts/verify-tripmap-throttle.mjs
 * 退出码 0 = 全部通过；1 = 有失败项。
 */

import { readFileSync, writeFileSync, mkdtempSync } from 'node:fs'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { dirname, resolve } from 'node:path'
import { tmpdir } from 'node:os'

const here = dirname(fileURLToPath(import.meta.url))
const root = resolve(here, '..')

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
async function checkAsync(name, fn) {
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

const tripMap = read('frontend-new/src/components/map/TripMap.vue')
const utilSrc = read('frontend-new/src/utils/mapPerf.ts')

// ============ 1) 行为测试：真实执行 utils/mapPerf.ts ============

let esbuild
let perf = null
let loadError = null

try {
  esbuild = (await import(pathToFileURL(resolve(root, 'frontend-new/node_modules/esbuild/lib/main.js')).href)).default
} catch (err) {
  loadError = `无法加载 esbuild：${err.message}`
}

if (!loadError) {
  try {
    const stubDir = mkdtempSync(resolve(tmpdir(), 'mapperf-verify-'))
    const built = await esbuild.build({
      entryPoints: [resolve(root, 'frontend-new/src/utils/mapPerf.ts')],
      bundle: true,
      write: false,
      format: 'esm',
      platform: 'node',
      target: 'node18',
      logLevel: 'silent',
    })
    const outFile = resolve(stubDir, 'mapperf.bundle.mjs')
    writeFileSync(outFile, built.outputFiles[0].text)
    perf = await import(pathToFileURL(outFile).href)
  } catch (err) {
    loadError = `构建 utils/mapPerf.ts 失败：${err.message}`
  }
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

await checkAsync('utils/mapPerf.ts 可被构建加载', async () => {
  assert(!loadError, loadError || '未知错误')
  assert(perf && typeof perf.mapWithConcurrency === 'function', 'mapPerf.ts 未导出 mapWithConcurrency')
  assert(typeof perf.routeSegmentKey === 'function', 'mapPerf.ts 未导出 routeSegmentKey')
  assert(typeof perf.activitySignature === 'function', 'mapPerf.ts 未导出 activitySignature')
  assert(typeof perf.createDebouncedRunner === 'function', 'mapPerf.ts 未导出 createDebouncedRunner')
  return 'mapWithConcurrency / routeSegmentKey / activitySignature / createDebouncedRunner 已导出'
})

await checkAsync('30 个任务的实际并发不超过上限（不再一次性全发出去）', async () => {
  let running = 0
  let peak = 0
  const items = Array.from({ length: 30 }, (_, i) => i)
  await perf.mapWithConcurrency(items, perf.POI_CONCURRENCY, async (i) => {
    running++
    peak = Math.max(peak, running)
    await sleep(5)
    running--
    return i * 2
  })
  assert(peak <= perf.POI_CONCURRENCY, `峰值并发 ${peak} 超过上限 ${perf.POI_CONCURRENCY}`)
  assert(peak > 1, `峰值并发 ${peak} = 1，说明退化成了串行（ISSUE-042 的老毛病）`)
  return `峰值并发 ${peak}（上限 ${perf.POI_CONCURRENCY}）`
})

await checkAsync('结果按输入顺序返回（并发乱序完成不能打乱下标）', async () => {
  const items = [0, 1, 2, 3, 4, 5, 6, 7]
  // 故意让小下标慢、大下标快
  const out = await perf.mapWithConcurrency(items, 4, async (i) => {
    await sleep((8 - i) * 5)
    return i
  })
  assert(out.join(',') === items.join(','), `期望 ${items.join(',')}，实际 ${out.join(',')}`)
  return out.join(',')
})

await checkAsync('单个任务失败不影响其余（失败项为 null）', async () => {
  const out = await perf.mapWithConcurrency([1, 2, 3, 4, 5], 2, async (i) => {
    await sleep(2)
    if (i === 3) throw new Error('boom')
    return i * 10
  })
  // items[2] === 3 → 该任务抛错 → out[2] 为 null，其余照常有值
  assert(out[0] === 10 && out[1] === 20 && out[2] === null && out[3] === 40 && out[4] === 50,
    `失败隔离不正确：${JSON.stringify(out)}`)
  return JSON.stringify(out)
})

await checkAsync('limit 非法 / 空输入不会崩', async () => {
  const empty = await perf.mapWithConcurrency([], 3, async (i) => i)
  assert(Array.isArray(empty) && empty.length === 0, '空输入应返回空数组')
  const zero = await perf.mapWithConcurrency([1, 2], 0, async (i) => i)
  assert(zero.join(',') === '1,2', `limit=0 应退化为 1 并发而非死循环，实际 ${JSON.stringify(zero)}`)
  const huge = await perf.mapWithConcurrency([1, 2], 99, async (i) => i)
  assert(huge.join(',') === '1,2', `limit 大于任务数应正常完成，实际 ${JSON.stringify(huge)}`)
  return 'empty=[] / limit=0 → 串行跑完 / limit=99 → 正常'
})

await checkAsync('并发上限确实降低了总耗时（30 个 × 20ms 任务）', async () => {
  const items = Array.from({ length: 30 }, (_, i) => i)
  const t0 = Date.now()
  await perf.mapWithConcurrency(items, 3, async () => {
    await sleep(20)
    return 1
  })
  const cost = Date.now() - t0
  // 串行约 600ms；并发 3 应显著更快（留足 CI 抖动空间，阈值取 450ms）
  assert(cost < 450, `并发 3 耗时 ${cost}ms，接近串行（600ms），并发没生效`)
  return `${cost}ms（串行约 600ms）`
})

await checkAsync('路段键量化到 1 米级：浮点抖动不算新路段', async () => {
  const a = { lat: 30.5728001, lng: 104.0668001 }
  const b = { lat: 30.6512, lng: 104.1033 }
  const k1 = perf.routeSegmentKey(a, b, 'walk')
  const k2 = perf.routeSegmentKey({ lat: 30.5728, lng: 104.0668 }, b, 'walk')
  assert(k1 === k2, `1 米内的抖动应当视为同一段：${k1} vs ${k2}`)
  return k1
})

await checkAsync('路段键区分方向、出行方式，且归一大小写/同义词', async () => {
  const a = { lat: 30.5728, lng: 104.0668 }
  const b = { lat: 30.6512, lng: 104.1033 }
  const ab = perf.routeSegmentKey(a, b, 'walk')
  const ba = perf.routeSegmentKey(b, a, 'walk')
  assert(ab !== ba, 'A→B 与 B→A 是两条不同路段，不能归一')
  assert(perf.routeSegmentKey(a, b, 'Walk') === ab, 'Walk / walk 应命中同一份缓存')
  assert(perf.routeSegmentKey(a, b, 'walking') === ab, 'walking 应归一为 walk')
  assert(perf.routeSegmentKey(a, b, 'drive') !== ab, '不同出行方式应是不同路段')
  return `${ab} ≠ ${ba}`
})

await checkAsync('POI / 路径缓存都是有界的（不会跨行程无限膨胀）', async () => {
  const { BoundedCache } = perf
  const c = new BoundedCache(3)
  c.set('a', 1)
  c.set('b', 2)
  c.set('c', 3)
  assert(c.get('a') === 1, '容量内的数据不该被淘汰')
  c.set('d', 4)
  assert(c.size === 3, `写入超限时 size 应为 3，实际 ${c.size}`)
  assert(c.get('a') === undefined, '最早的条目应被淘汰')
  assert(c.get('d') === 4, '最新条目应存在')
  // 模块级缓存的容量必须是有限值
  assert(perf.poiCoordCache.limitSize > 0 && Number.isFinite(perf.poiCoordCache.limitSize),
    'poiCoordCache 容量非法')
  assert(perf.routeLineCache.limitSize > 0 && Number.isFinite(perf.routeLineCache.limitSize),
    'routeLineCache 容量非法')
  return `BoundedCache(3) 淘汰最旧；模块级缓存上限 ${perf.poiCoordCache.limitSize}`
})

await checkAsync('活动指纹：无关字段变化不算变化（deep watcher 的病根）', async () => {
  const base = [{ id: 'a1', seq: 1, poiName: '宽窄巷子', lat: 30.66, lng: 104.05, rating: 4.5 }]
  const s0 = perf.activitySignature(base)
  const s1 = perf.activitySignature([{ ...base[0], rating: 4.8, _tmp: 1 }])
  assert(s0 === s1, '评分 / 临时字段变化不应触发整套重算')
  const s2 = perf.activitySignature([{ ...base[0], poiName: '锦里' }])
  assert(s0 !== s2, '名称变化应触发重算')
  const s3 = perf.activitySignature([{ ...base[0], lat: 30.9 }])
  assert(s0 !== s3, '坐标变化应触发重算')
  const s4 = perf.activitySignature([...base, { id: 'a2', seq: 2, poiName: '武侯祠' }])
  assert(s0 !== s4, '新增活动应触发重算')
  return `rating 变化 → 同签名；名称/坐标/新增 → 不同签名`
})

await checkAsync('活动指纹对乱序 / 空值稳定', async () => {
  assert(perf.activitySignature([]) === '', '空列表应返回空串')
  assert(perf.activitySignature(null) === '', 'null 应返回空串')
  assert(perf.activitySignature([null, undefined]) === '', '空元素应被跳过')
  return '[] / null / [null,undefined] → ""'
})

await checkAsync('防抖：窗口内连续 schedule 只跑最后一次', async () => {
  const runner = perf.createDebouncedRunner(60)
  let calls = 0
  let last = ''
  for (let i = 0; i < 10; i++) {
    runner.schedule(() => {
      calls++
      last = `run${i}`
    })
    await sleep(5)
  }
  assert(runner.pending(), '窗口内应处于 pending')
  await sleep(120)
  assert(calls === 1, `10 次 schedule 应只执行 1 次，实际 ${calls} 次`)
  assert(last === 'run9', `应执行最后一次，实际 ${last}`)
  assert(!runner.pending(), '执行后不应再 pending')
  return `10 次 schedule → 执行 1 次（${last}）`
})

await checkAsync('防抖：cancel 后不再执行（卸载不留定时器）', async () => {
  const runner = perf.createDebouncedRunner(40)
  let calls = 0
  runner.schedule(() => {
    calls++
  })
  runner.cancel()
  await sleep(100)
  assert(calls === 0, `cancel 后仍执行了 ${calls} 次`)
  assert(!runner.pending(), 'cancel 后不应 pending')
  return 'cancel → 0 次执行'
})

await checkAsync('POI 缓存键区分城市、忽略大小写与首尾空格', async () => {
  assert(perf.poiCacheKey('成都', '锦里') === perf.poiCacheKey('成都', '锦里'), '同名同城应同键')
  assert(perf.poiCacheKey(' 成都 ', '锦里') === perf.poiCacheKey('成都', '锦里'), '首尾空格应被忽略')
  assert(perf.poiCacheKey('成都', '成都锦里') !== perf.poiCacheKey('成都', '锦里'), '不同查询名应不同键')
  assert(perf.poiCacheKey('成都', '锦里') !== perf.poiCacheKey('重庆', '锦里'), '不同城市应不同键')
  return 'city|query（trim + lower）'
})

await checkAsync('模拟 30 活动 POI 补全：同名只请求一次 + 峰值并发受控', async () => {
  // 30 个活动中 12 个缺坐标，但只有 4 个不同的查询名
  const names = Array.from({ length: 12 }, (_, i) => `POI-${i % 4}`)
  let peak = 0
  let running = 0
  let requests = 0
  const cache = new perf.BoundedCache(100)
  const jobs = new Map()
  for (const n of names) {
    const key = perf.poiCacheKey('成都', n)
    if (cache.has(key)) continue
    if (!jobs.has(key)) jobs.set(key, key)
  }
  const pending = [...jobs.values()]
  await perf.mapWithConcurrency(pending, perf.POI_CONCURRENCY, async (key) => {
    running++
    peak = Math.max(peak, running)
    requests++
    await sleep(5)
    running--
    cache.set(key, { lat: 30.6, lng: 104.1 })
    return key
  })
  assert(requests === 4, `12 个缺坐标活动去重后应只发 4 次请求，实际 ${requests} 次`)
  assert(peak <= perf.POI_CONCURRENCY, `峰值并发 ${peak} 超过上限`)
  return `12 个活动 → ${requests} 次请求，峰值并发 ${peak}`
})

await checkAsync('模拟 30 活动路径规划：段缓存命中后零请求', async () => {
  const acts = Array.from({ length: 30 }, (_, i) => ({
    lat: 30.5 + i * 0.01,
    lng: 104.0 + i * 0.01,
  }))
  let requests = 0
  let peak = 0
  let running = 0
  const cache = new perf.BoundedCache(500)

  // 与 TripMap.loadRealRoutes 同构：先算段键，再交给 mapWithConcurrency 并发请求
  const segments = []
  for (let i = 0; i < acts.length - 1; i++) {
    segments.push({ segKey: perf.routeSegmentKey(acts[i], acts[i + 1], 'walk') })
  }
  assert(segments.length === 29, `30 个活动应有 29 段，实际 ${segments.length}`)
  assert(new Set(segments.map((s) => s.segKey)).size === 29, '构造的活动应产生 29 个互不相同的路段')

  const ask = async (seg) => {
    if (cache.has(seg.segKey)) return cache.get(seg.segKey)
    running++
    peak = Math.max(peak, running)
    requests++
    await sleep(2)
    running--
    const line = `line-${seg.segKey}`
    cache.set(seg.segKey, line)
    return line
  }

  await perf.mapWithConcurrency(segments, perf.ROUTE_CONCURRENCY, ask)
  const firstPass = requests
  assert(firstPass === 29, `首轮 29 段应各请求一次，实际 ${firstPass} 次`)
  assert(peak <= perf.ROUTE_CONCURRENCY, `首轮峰值并发 ${peak} 超过上限 ${perf.ROUTE_CONCURRENCY}`)

  // 第二轮：坐标完全一致 → 全命中缓存，一次请求都不发
  const before = requests
  await perf.mapWithConcurrency(segments, perf.ROUTE_CONCURRENCY, ask)
  assert(requests === before, `第二轮应零请求（全命中缓存），实际新增 ${requests - before} 次`)
  return `首轮 ${firstPass} 次（峰值并发 ${peak}）→ 二轮 0 次`
})

// ============ 2) 契约测试：修复是否真的落在 TripMap.vue 里 ============

check('TripMap 从 utils/mapPerf 导入并发与缓存工具', () => {
  assert(/from '@\/utils\/mapPerf'/.test(tripMap), 'TripMap.vue 未引用 utils/mapPerf')
  for (const name of ['mapWithConcurrency', 'routeSegmentKey', 'activitySignature', 'createDebouncedRunner']) {
    assert(new RegExp(`\\b${name}\\b`).test(tripMap.split("from '@/utils/mapPerf'")[0]),
      `TripMap.vue 未导入 ${name}`)
  }
  return 'mapWithConcurrency / routeSegmentKey / activitySignature / createDebouncedRunner'
})

check('POI 补全不再是 for + await 串行', () => {
  assert(!/for \(const activity of missing\)[\s\S]{0,600}await new Promise/.test(tripMap),
    'fillMissingCoordsByPlace 仍在用 for + await new Promise 串行搜 POI')
  assert(/for \(const activity of missing\)[\s\S]{0,800}jobs\.set\(/.test(tripMap),
    'fillMissingCoordsByPlace 没有按查询名聚合成 jobs')
  return '已改为先聚合 jobs，再统一调度'
})

check('POI 补全走有限并发（mapWithConcurrency + POI_CONCURRENCY）', () => {
  assert(/mapWithConcurrency\(pending,\s*POI_CONCURRENCY/.test(tripMap),
    'fillMissingCoordsByPlace 未使用 mapWithConcurrency(pending, POI_CONCURRENCY, ...)')
  assert(/searchPoiCoord\(search,\s*job\.query,\s*city\)/.test(tripMap),
    '并发体里调的不是 searchPoiCoord')
  return 'mapWithConcurrency(pending, POI_CONCURRENCY, ...)'
})

check('POI 结果进缓存，且缓存命中不发请求', () => {
  assert(/const cached = poiCoordCache\.get\(key\)/.test(tripMap),
    'fillMissingCoordsByPlace 未先查 poiCoordCache')
  assert(/if \(cached\) \{\s*\n\s*applyTo\(\[activity\], cached\)/.test(tripMap),
    '缓存命中时没有直接回填（仍在发请求）')
  assert(/poiCoordCache\.set\(pending\[i\]\.key, c\)/.test(tripMap),
    '搜索结果没有写回 poiCoordCache')
  return 'get → 命中直接回填；miss → 并发搜索后 set'
})

check('POI 单次搜索带超时兜底（SDK 回调不触发也不会挂死）', () => {
  const m = tripMap.match(/function searchPoiCoord\([\s\S]*?\n\}/)
  assert(m, '未找到 searchPoiCoord')
  assert(/setTimeout\(\(\) => done\(null\)/.test(m[0]), 'searchPoiCoord 没有超时兜底')
  assert(/clearTimeout\(timer\)/.test(m[0]), 'searchPoiCoord 没有清理定时器')
  return '8s 超时 + clearTimeout'
})

check('路径规划不再是 N-1 个请求一次性 Promise.all', () => {
  assert(!/Promise\.all\(\s*pairs\.map/.test(tripMap),
    'loadRealRoutes 仍在用 Promise.all(pairs.map(...)) 一次性发出全部路段请求')
  assert(/mapWithConcurrency\(pending,\s*ROUTE_CONCURRENCY/.test(tripMap),
    'loadRealRoutes 未使用 mapWithConcurrency(pending, ROUTE_CONCURRENCY, ...)')
  return '已改为 mapWithConcurrency(pending, ROUTE_CONCURRENCY, ...)'
})

check('路径规划按段去重 + 段缓存（往返/重复路段只请求一次）', () => {
  assert(/segKey:\s*routeSegmentKey\(a, b, mode\)/.test(tripMap),
    'loadRealRoutes 未用 routeSegmentKey 生成段键')
  assert(/const cached = routeLineCache\.get\(pair\.segKey\)/.test(tripMap),
    'loadRealRoutes 未先查 routeLineCache')
  assert(/routeLineCache\.set\(p\.segKey, line\)/.test(tripMap),
    '拿到的 polyline 没有写回 routeLineCache')
  assert(/const unique = new Map<string, \(typeof pairs\)\[number\]>\(\)/.test(tripMap),
    '没有对相同 segKey 的路段去重')
  return 'segKey + unique Map + 双向缓存'
})

check('activities watcher 去掉了 deep:true（改为指纹比对）', () => {
  const m = tripMap.match(/watch\(\s*\n\s*\(\) => activitySignature[\s\S]*?\n\)/)
  assert(m, '未找到基于 activitySignature 的 watcher')
  assert(!/deep:\s*true/.test(m[0]), 'activities watcher 仍是 deep:true')
  assert(/if \(sig === activitySig\) return/.test(m[0]),
    'watcher 没有做指纹相等即跳过的短路')
  return 'activitySignature + 指纹短路，无 deep'
})

check('activities watcher 走防抖调度（连续变更只跑一次）', () => {
  assert(/createDebouncedRunner\(GEO_DEBOUNCE_MS\)/.test(tripMap),
    'TripMap.vue 未创建防抖调度器')
  assert(/geoRunner\.schedule\(\(\) => void refreshForActivities\(\)\)/.test(tripMap),
    'watcher 没有通过 geoRunner.schedule 调度重算')
  assert(/async function refreshForActivities\(\)/.test(tripMap),
    '未把重算流水线抽成 refreshForActivities')
  return 'geoRunner.schedule(refreshForActivities)'
})

check('组件卸载时取消防抖定时器', () => {
  const m = tripMap.match(/onUnmounted\(\(\) => \{[\s\S]*?\n\}\)/)
  assert(m, '未找到 onUnmounted')
  assert(/geoRunner\.cancel\(\)/.test(m[0]), 'onUnmounted 未调用 geoRunner.cancel()')
  return 'onUnmounted → geoRunner.cancel() + map.destroy()'
})

check('并发上限常量集中定义且为有限正整数', () => {
  assert(/export const POI_CONCURRENCY = \d+/.test(utilSrc), 'utils/mapPerf.ts 未定义 POI_CONCURRENCY')
  assert(/export const ROUTE_CONCURRENCY = \d+/.test(utilSrc), 'utils/mapPerf.ts 未定义 ROUTE_CONCURRENCY')
  assert(/export const GEO_DEBOUNCE_MS = \d+/.test(utilSrc), 'utils/mapPerf.ts 未定义 GEO_DEBOUNCE_MS')
  const poi = Number(utilSrc.match(/export const POI_CONCURRENCY = (\d+)/)[1])
  const route = Number(utilSrc.match(/export const ROUTE_CONCURRENCY = (\d+)/)[1])
  assert(poi >= 1 && poi <= 8, `POI_CONCURRENCY = ${poi} 不在合理区间 1..8`)
  assert(route >= 1 && route <= 8, `ROUTE_CONCURRENCY = ${route} 不在合理区间 1..8`)
  return `POI=${poi} / ROUTE=${route} / DEBOUNCE=${utilSrc.match(/export const GEO_DEBOUNCE_MS = (\d+)/)[1]}ms`
})

// ============ 汇总 ============

const failed = results.filter((r) => !r.ok)
console.log('\nISSUE-042 校验：TripMap 大行程并发与去重\n' + '-'.repeat(60))
for (const r of results) {
  console.log(`${r.ok ? '  PASS' : '  FAIL'}  ${r.name}`)
  if (!r.ok) console.log(`        └─ ${r.detail}`)
  else if (process.env.VERBOSE) console.log(`        └─ ${r.detail}`)
}
console.log('-'.repeat(60))
console.log(`${results.length - failed.length}/${results.length} 通过\n`)

process.exit(failed.length === 0 ? 0 : 1)
