#!/usr/bin/env node
/**
 * ISSUE-048 校验脚本：TripForm 起止时间必须合法且递增、标题留空要有兜底、TripCard
 * 天数口径与后端一致。
 *
 * 前端依旧没有测试框架，这里沿用 ISSUE-042 / 047 的两段式写法：
 *
 *  1) **行为测试**：用 esbuild 把 `src/utils/tripValidation.ts` 单独打成可执行 ESM
 *     在 Node 里**真实执行** —— 断言倒挂区间被拒、非法日期（2 月 31 日 / 24 点）
 *     被拒、日历日口径正确、60 天上限与后端常量同值、默认标题的三级兜底；
 *  2) **契约测试**：对 `TripForm.vue` / `TripCard.vue` / 两份 i18n 做源码断言，
 *     并把前端 `MAX_PLANNING_DAYS` 与后端 `TripDateUtils.MAX_PLANNING_DAYS`、
 *     前端 `MAX_TITLE_LENGTH` 与 `CreateTripRequest.title` 的 `@Size(max = …)` 对账。
 *
 * 用法：node scripts/verify-trip-form-validation.mjs
 * 退出码 0 = 全部通过；1 = 有失败项。
 */

import { readFileSync, writeFileSync, mkdtempSync, existsSync } from 'node:fs'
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

// ---------- 用 esbuild 打包真实源码 ----------
let esbuild
let V = null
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
  const outFile = resolve(mkdtempSync(resolve(tmpdir(), 'tripform-verify-')), outName)
  writeFileSync(outFile, built.outputFiles[0].text)
  return import(pathToFileURL(outFile).href)
}

if (!loadError) {
  try {
    V = await bundle('utils/tripValidation.ts', 'tripValidation.bundle.mjs')
  } catch (err) {
    loadError = `构建失败：${err.message}`
  }
}

check('esbuild 打包真实 tripValidation 成功', () => {
  assert(!loadError, loadError || '未知错误')
  for (const fn of ['validateTripDateRange', 'calendarDays', 'parseDateTimeLocal', 'buildTripTitle', 'endMinAttribute', 'isTripPlanningBlocked']) {
    assert(typeof V?.[fn] === 'function', `未导出 ${fn}`)
  }
  return '7 个导出均可执行'
})

// ---------- 行为测试：日期范围 ----------
check('正常区间通过校验，日历日口径 = 3 天（10/10 08:00 → 10/12 18:00）', () => {
  const r = V.validateTripDateRange('2026-10-10T08:00', '2026-10-12T18:00')
  assert(r.ok, `ok 应为 true，实际 code=${r.code}`)
  assert(r.code === null, `code 应为 null，实际 ${r.code}`)
  assert(r.days === 3, `天数应为 3，实际 ${r.days}`)
  assert(r.exceedsPlanningLimit === false, '3 天不该触发规划上限')
  return `ok=true, days=${r.days}`
})

check('跨午夜但不足 24 小时也算 2 天（口径跟随后端，不是按时长取 0）', () => {
  const r = V.validateTripDateRange('2026-05-01T22:00', '2026-05-02T10:00')
  assert(r.ok, '同星期的正常区间应当通过')
  assert(r.days === 2, `应为 2 天，实际 ${r.days}`)
  return `days=${r.days}`
})

check('结束早于开始被拒绝（10/10 → 10/01）', () => {
  const r = V.validateTripDateRange('2026-10-10T08:00', '2026-10-01T08:00')
  assert(r.ok === false, '倒挂区间竟然通过校验')
  assert(r.code === 'END_NOT_AFTER_START', `原因码应为 END_NOT_AFTER_START，实际 ${r.code}`)
  assert(r.days !== null && r.days <= 0, `倒挂时天数为 ${r.days}（≤0），TripCard 若直接用就会显示负数`)
  return `code=${r.code}, days=${r.days}`
})

check('起止同一时刻也被拒绝（0 分钟行程排不出活动）', () => {
  const r = V.validateTripDateRange('2026-10-10T08:00', '2026-10-10T08:00')
  assert(r.ok === false, '零长区间竟然通过校验')
  assert(r.code === 'END_NOT_AFTER_START', `原因码应一致，实际 ${r.code}`)
  return `code=${r.code}`
})

check('同日内的正常区间仍算 1 天且通过', () => {
  const r = V.validateTripDateRange('2026-10-10T08:00', '2026-10-10T20:00')
  assert(r.ok, '当日往返应当通过')
  assert(r.days === 1, `应为 1 天，实际 ${r.days}`)
  return `days=${r.days}`
})

check('缺失起始/结束给出区分度足够的原因码', () => {
  const a = V.validateTripDateRange('', '2026-10-10T08:00')
  assert(a.code === 'MISSING_START', `应为 MISSING_START，实际 ${a.code}`)
  const b = V.validateTripDateRange('2026-10-10T08:00', '   ')
  assert(b.code === 'MISSING_END', `应为 MISSING_END，实际 ${b.code}`)
  return 'MISSING_START / MISSING_END'
})

check('非法格式全部判 null：2026-13-01 / 2026-02-31 / 24 点 / 斜杠分隔 / 乱码', () => {
  for (const bad of ['2026-13-01T10:00', '2026-02-31T10:00', '2026-01-01T24:00', '2026/01/01 10:00', 'not-a-date', '2026-10-10', '2026-10-10T08:99']) {
    const ms = V.parseDateTimeLocal(bad)
    assert(ms === null, `${bad} 被误判为合法值 ${ms}（new Date 会静默溢出到别的日期）`)
  }
  assert(V.validateTripDateRange('2026-02-31T10:00', '2026-03-05T10:00').code === 'INVALID_START', '非法起始应为 INVALID_START')
  assert(V.validateTripDateRange('2026-03-01T10:00', '2026-13-01T10:00').code === 'INVALID_END', '非法结束应为 INVALID_END')
  return '7 种非法输入全部 reject'
})

check('带秒与毫秒的 datetime-local 值照样能解析', () => {
  assert(V.parseDateTimeLocal('2026-10-10T08:30:45') !== null, 'HH:mm:ss 解析失败')
  assert(V.parseDateTimeLocal('2026-10-10T08:30:45.123') !== null, '毫秒级取值解析失败')
  const r = V.validateTripDateRange('2026-10-10T08:30:00', '2026-10-11T08:30:00')
  assert(r.days === 2, `应为 2 天，实际 ${r.days}`)
  return '秒/毫秒变体均可用'
})

// ---------- 行为测试：规划上限 ----------
check('恰好 60 天不触发上限，61 天触发（但仍然 ok，允许存草稿）', () => {
  const a = V.validateTripDateRange('2026-01-01T08:00', '2026-03-01T08:00') // 1/1→3/1 = 60 天
  assert(a.ok, '60 天应当通过')
  assert(a.days === 60, `应为 60 天，实际 ${a.days}`)
  assert(a.exceedsPlanningLimit === false, '60 天不该触发上限')
  assert(V.isTripPlanningBlocked(a) === false, '60 天不该阻塞规划')

  const b = V.validateTripDateRange('2026-01-01T08:00', '2026-03-02T08:00') // 61 天
  assert(b.ok === true, '超长仍算合法区间（可存草稿）')
  assert(b.days === 61, `应为 61 天，实际 ${b.days}`)
  assert(b.exceedsPlanningLimit === true, '61 天应触发上限')
  assert(V.isTripPlanningBlocked(b) === true, '61 天应阻塞「开始规划」但不阻塞草稿')
  return '边界 60/61 天区分正确'
})

check('倒挂区间同样被 isTripPlanningBlocked 挡下', () => {
  const r = V.validateTripDateRange('2026-10-10T08:00', '2026-10-01T08:00')
  assert(V.isTripPlanningBlocked(r) === true, '倒挂不该阻塞失败')
  return 'ok=false ⟹ blocked'
})

// ---------- 行为测试：min 属性与默认标题 ----------
check('endMinAttribute 原样返回开始时间，空值返回 undefined', () => {
  assert(V.endMinAttribute('2026-10-10T08:00') === '2026-10-10T08:00', 'min 取值被改写')
  assert(V.endMinAttribute('') === undefined, '空值应返回 undefined（Vue 会忽略该属性）')
  assert(V.endMinAttribute(undefined) === undefined, 'undefined 应穿透')
  return 'min 取值正确'
})

check('buildTripTitle 三级兜底：用户输入 > 城市 > 描述首句 > 兜底文案', () => {
  const a = V.buildTripTitle('  我的北京行  ', { city: '上海', rawInput: '逛外滩', fallback: '未命名' })
  assert(a.title === '我的北京行', `应用 trim 后的用户输入，实际 ${a.title}`)
  assert(a.autoNamed === false, '用户填了标题就不该标 autoNamed')

  const b = V.buildTripTitle('   ', { city: '上海', rawInput: '逛外滩', fallback: '未命名' })
  assert(b.title === '上海', `城市优先级最高，实际 ${b.title}`)
  assert(b.autoNamed === true, '缺标题时应标 autoNamed')

  const c = V.buildTripTitle('', { city: '', rawInput: '我想去杭州玩三天，主要想去西湖', fallback: '未命名' })
  assert(c.title.length > 0 && c.title.length <= 20, `描述兜底长度应 ≤20，实际 "${c.title}"(${c.title.length})`)
  assert(!c.title.endsWith('，'), `不该保留尾标点，实际 "${c.title}"`)
  assert(c.autoNamed === true, 'autoNamed 标志缺失')

  const d = V.buildTripTitle('', { city: '', rawInput: '', fallback: '未命名' })
  assert(d.title === '未命名', `空到极致应落兜底文案，实际 "${d.title}"`)
  return '四级分支全部命中'
})

check('buildTripTitle 会把超长标题截断到 MAX_TITLE_LENGTH', () => {
  const long = 'A'.repeat(500)
  const r = V.buildTripTitle(long, { fallback: 'x' })
  assert(r.title.length === V.MAX_TITLE_LENGTH, `应截断到 ${V.MAX_TITLE_LENGTH}，实际 ${r.title.length}`)
  return `截断到 ${r.title.length}`
})

// ---------- 契约测试：前端常量 ↔ 后端口径对账 ----------
check('前端 MAX_PLANNING_DAYS 与后端 TripDateUtils.MAX_PLANNING_DAYS 同值', () => {
  const javaPath = 'common-module/src/main/java/com/tripplanner/common/util/TripDateUtils.java'
  assert(existsSync(resolve(root, javaPath)), `找不到后端口径类：${javaPath}`)
  const java = read(javaPath)
  const m = /MAX_PLANNING_DAYS\s*=\s*(\d+)/.exec(java)
  assert(m, '后端未声明 MAX_PLANNING_DAYS')
  const backend = Number(m[1])
  assert(V.MAX_PLANNING_DAYS === backend, `前端 ${V.MAX_PLANNING_DAYS} ≠ 后端 ${backend}（两边错开会让用户看到 contradictory 的天数）`)
  return `两端都是 ${backend} 天`
})

check('前端 MAX_TITLE_LENGTH 与 CreateTripRequest.title 的 @Size(max) 同值', () => {
  const dto = read('trip-service/src/main/java/com/tripplanner/trip/dto/request/CreateTripRequest.java')
  const block = dto.slice(0, dto.indexOf('private String title') + 40)
  const m = /@Size\(max\s*=\s*(\d+)[^)]*\)[\s\S]{0,120}?private String title/.exec(dto.slice(Math.max(0, dto.indexOf('private String title') - 200)))
  assert(m, '未在 CreateTripRequest.title 上找到 @Size(max)')
  assert(V.MAX_TITLE_LENGTH === Number(m[1]), `前端 ${V.MAX_TITLE_LENGTH} ≠ 后端 ${m[1]}`)
  assert(block.length > 0, 'DTO 结构异常')
  return `两端都是 ${m[1]}`
})

// ---------- 契约测试：TripForm.vue ----------
const tripForm = read('frontend-new/src/components/trip/TripForm.vue')

/** 只剥注释里的"示例代码"——不能简单删除 `//` 之后的内容，那会把字符串吃掉 */
function stripComments(code) {
  return code.replace(/\/\*[\s\S]*?\*\//g, '')
}

check('TripForm 引用 utils/tripValidation，且校验结果真正参与 canSubmit', () => {
  const body = stripComments(tripForm)
  assert(/from '@\/utils\/tripValidation'/.test(body), 'TripForm 未引入校验工具')
  assert(/validateTripDateRange\(form\.timeStart, form\.timeEnd\)/.test(body), '未用真实字段调用 validateTripDateRange')
  assert(/basicReady/.test(body) && /dateCheck\.value\.ok/.test(body), 'canSubmit 未依赖 dateCheck.ok')
  assert(!/!!form\.timeStart && !!form\.timeEnd/.test(body), '仍在用「只看非空」的旧判据')
  return 'canSubmit ⟵ dateCheck.ok'
})

check('结束时间输入框绑定了 min（开始时间的 datetime-local 值）', () => {
  const body = stripComments(tripForm)
  assert(/:min="endTimeMin"/.test(body), 'timeEnd 输入框没有 min 约束')
  assert(/endTimeMin = computed\(\(\) => endMinAttribute\(form\.timeStart\)\)/.test(body), 'min 未绑定到开始时间')
  return ':min="endTimeMin"'
})

check('提交/存草稿前都有前置校验与 toast 反馈', () => {
  const body = stripComments(tripForm)
  assert(/toast\.error\(describeInvalid\(\)\)/.test(body), '没有 toast 兜底提示')
  const submitCalls = (body.match(/toast\.error\(describeInvalid\(\)\)/g) || []).length
  assert(submitCalls >= 2, `handleSubmit 与 handleSaveDraft 都应提示，实际只有 ${submitCalls} 处`)
  assert(/isTripPlanningBlocked\(dateCheck\.value\)/.test(body), '「开始规划」路径未拦超长天数')
  return `${submitCalls} 处 toast 提示`
})

check('「保存草稿」不被 60 天规划上限误伤', () => {
  const body = stripComments(tripForm)
  assert(/canSaveDraft/.test(body), '缺少草稿专用判据')
  assert(/canSaveDraft = computed\(\(\) => !props\.loading && basicReady\.value\)/.test(body),
    'canSaveDraft 应只看 basicReady（不含 tooLongForPlanning）')
  assert(/:disabled="!canSaveDraft"/.test(body), '草稿按钮未改用 canSaveDraft')
  return '草稿 ⟵ basicReady，规划 ⟵ basicReady && !tooLong'
})

check('buildPayload 不再直接 trim 空标题，走 buildTripTitle 兜底', () => {
  const body = stripComments(tripForm)
  assert(!/title: form\.title\.trim\(\)/.test(body), '仍在把可能为空的标题原样发后端')
  assert(/title: resolvedTitle\.value\.title/.test(body), '未使用兜底后的标题')
  return 'title ⟵ resolvedTitle'
})

check('标题输入框限制了最大长度，并提示自动命名结果', () => {
  const body = stripComments(tripForm)
  assert(/:maxlength="MAX_TITLE_LENGTH"/.test(body), '标题没有长度上限')
  assert(/resolvedTitle\.autoNamed/.test(body), '没有自动命名提示')
  return 'maxlength + autoNamed 提示'
})

// ---------- 契约测试：TripCard.vue ----------
check('TripCard 天数改用日历日口径，不再出现 -N 天', () => {
  const card = stripComments(read('frontend-new/src/components/trip/TripCard.vue'))
  assert(/import \{ calendarDays \} from '@\/utils\/tripValidation'/.test(card), 'TripCard 未复用统一口径')
  assert(!/Math\.ceil\(\(end\.getTime\(\) - start\.getTime\(\)\)/.test(card), '仍在按小时数向上取整算天数')
  assert(/Math\.max\(1, calendarDays\(/.test(card), '非法区间未兜底到 1')
  return 'Math.max(1, calendarDays(...))'
})

// ---------- 契约测试：i18n 文案不缺项 ----------
check('中英文 i18n 都补齐了校验文案，且键集合完全一致', () => {
  const zh = JSON.parse(read('frontend-new/src/i18n/zh-CN.json'))
  const en = JSON.parse(read('frontend-new/src/i18n/en-US.json'))
  const expect = [
    'descriptionRequired', 'startRequired', 'endRequired',
    'invalidDate', 'endNotAfterStart', 'exceedsPlanningDays', 'totalDays', 'generic',
  ]
  for (const [lang, dict] of [['zh-CN', zh], ['en-US', en]]) {
    for (const k of expect) {
      assert(dict.tripForm?.validation?.[k], `${lang} 缺 tripForm.validation.${k}`)
    }
    assert(dict.tripForm.defaultTitle, `${lang} 缺 tripForm.defaultTitle`)
    assert(dict.tripForm.autoTitleHint, `${lang} 缺 tripForm.autoTitleHint`)
  }
  const zhKeys = Object.keys(zh.tripForm.validation).sort().join(',')
  const enKeys = Object.keys(en.tripForm.validation).sort().join(',')
  assert(zhKeys === enKeys, `中英键不一致：\n  zh=${zhKeys}\n  en=${enKeys}`)
  return `${expect.length + 2} 个键两端齐全`
})

check('i18n 插值占位符与代码里的调用参数对得上', () => {
  const zh = JSON.parse(read('frontend-new/src/i18n/zh-CN.json'))
  assert(zh.tripForm.validation.exceedsPlanningDays.includes('{days}'), 'exceedsPlanningDays 缺 {days}')
  assert(zh.tripForm.validation.exceedsPlanningDays.includes('{max}'), 'exceedsPlanningDays 缺 {max}')
  assert(zh.tripForm.validation.totalDays.includes('{days}'), 'totalDays 缺 {days}')
  assert(zh.tripForm.autoTitleHint.includes('{title}'), 'autoTitleHint 缺 {title}')
  const body = stripComments(tripForm)
  assert(/days: c\.days, max: MAX_PLANNING_DAYS/.test(body), 'TripForm 未传 days/max 两个插值参数')
  assert(/title: resolvedTitle\.value\.title/.test(body), ' TripForm 未传 title 插值参数')
  return '4 个占位符均已传参'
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
console.log('ISSUE-048 守卫全部通过 ✅')
