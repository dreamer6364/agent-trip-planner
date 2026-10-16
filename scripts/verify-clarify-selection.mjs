#!/usr/bin/env node
/**
 * v1.39.0 校验脚本：模糊需求澄清（功能 1）的选择与合成行为。
 *
 * 沿用 ISSUE-047 ~ 058 的两段式写法：
 *
 *  1) **行为测试**：用 esbuild 把 `src/utils/clarifySelection.ts` 单独打成可执行 ESM，
 *     在 Node 里**真实执行** —— 真勾选、真取消勾选、真换一批、真把结果合成回描述。
 *     「点第二次应用不会把描述堆成两遍景点」是一条运行时性质，扫源码文本证明不了。
 *  2) **契约测试**：扫全仓源码，确认组件真的把结果写回描述框、换一批真的带上排除名单、
 *     没核实位置的候选没有被当成可导航地点展示、i18n 双语齐备。
 *
 * 用法：node scripts/verify-clarify-selection.mjs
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
  const outFile = resolve(mkdtempSync(resolve(tmpdir(), 'clarify-verify-')), outName)
  writeFileSync(outFile, built.outputFiles[0].text)
  return import(pathToFileURL(outFile).href)
}

if (!loadError) {
  try {
    A = await bundle('utils/clarifySelection.ts', 'clarifySelection.bundle.mjs')
  } catch (err) {
    loadError = `构建失败：${err.message}`
  }
}

const LABELS = { selected: '已选景点', extra: '补充要求' }
const c = (name, extra = {}) => ({ name, reason: '符合需求', ...extra })

/** 递归列出目录下所有 .vue / .ts */
function walk(dir, out = []) {
  for (const entry of readdirSync(dir)) {
    const p = join(dir, entry)
    if (statSync(p).isDirectory()) walk(p, out)
    else if (/\.(vue|ts)$/.test(p)) out.push(p)
  }
  return out
}
const allFiles = walk(src)
const read = (rel) => readFileSync(resolve(src, rel), 'utf8')

// ------------------------------------------------------------------ 行为测试

await check('esbuild 打包真实 clarifySelection 成功，导出齐全', () => {
  assert(!loadError, loadError || '未知错误')
  const need = ['normalizeName', 'isSelected', 'toggleSelection', 'selectedNames',
    'mergeAnswers', 'answeredOnly', 'freeTextsOf', 'nextExclude',
    'stripAppliedBlock', 'composeRawInput', 'hasAnythingToApply',
    'buildClarifyRequest', 'usableCandidates', 'poiMatchedCount']
  for (const fn of need) {
    assert(typeof A?.[fn] === 'function', `未导出 ${fn}`)
  }
  return `${need.length} 个导出齐全`
})

await check('勾选 → 再点一次取消（幂等），且不改动原数组', () => {
  const list = []
  const after1 = A.toggleSelection(list, c('西湖'))
  assert(after1.length === 1, '第一次勾选应加入')
  assert(list.length === 0, 'toggleSelection 不得改动入参')
  const after2 = A.toggleSelection(after1, c('西湖'))
  assert(after2.length === 0, '第二次点击应取消')
  return '勾/取消对称，入参未被改动'
})

await check('勾选判定按归一化名：「西湖 风景区」与「西湖」视为同一个', () => {
  const list = [c('西湖风景区')]
  assert(A.isSelected(list, '西湖'), '行政后缀差异应视为同一个地点')
  assert(A.isSelected(list, ' 西湖 '), '空白差异应视为同一个地点')
  assert(!A.isSelected(list, '西溪湿地'), '不同地点不应误判')
  return '归一化口径与后端一致'
})

await check('归一化不得剥掉有实义的词（中山公园不能被并进中山）', () => {
  assert(A.normalizeName('中山公园') !== A.normalizeName('中山'), '“公园”被错误剥离，会误杀真候选')
  assert(A.normalizeName('中国丝绸博物馆') !== A.normalizeName('博物馆'), '“博物馆”被错误剥离')
  assert(A.normalizeName('西湖风景区') === A.normalizeName('西湖'), '行政后缀应当被剥掉')
  return '只剥行政后缀'
})

await check('多选可累积，且空名/重复名不会污染列表', () => {
  let list = []
  list = A.toggleSelection(list, c('西湖'))
  list = A.toggleSelection(list, c('灵隐寺'))
  list = A.toggleSelection(list, c('西溪湿地'))
  assert(A.selectedNames(list).length === 3, '应累积 3 个')
  list = A.toggleSelection(list, c('西湖'))
  assert(A.selectedNames(list).length === 2, '取消后应剩 2 个')
  return '累积与去重都正确'
})

await check('换一批：本轮展示过的名字全部进入排除名单（含已勾选的）', () => {
  const shown = [c('西湖'), c('灵隐寺'), c('宋城')]
  const ex = A.nextExclude(shown, ['上一批A'])
  for (const n of ['西湖', '灵隐寺', '宋城', '上一批A']) {
    assert(ex.includes(n), `排除名单缺少 ${n}`)
  }
  // 再换一批要累积，不能只留最后一批
  const ex2 = A.nextExclude([c('新景点')], ex)
  assert(ex2.length === 5, `应累积到 5 个，实际 ${ex2.length}`)
  return '累积式排除'
})

await check('同一题重复作答覆盖而非堆积；自由补充优先于预设选项', () => {
  let a = A.mergeAnswers([], { questionId: 'q1', prompt: '节奏？', choice: '紧凑' })
  a = A.mergeAnswers(a, { questionId: 'q1', prompt: '节奏？', choice: '轻松' })
  assert(a.length === 1, `同一题应只有 1 条，实际 ${a.length}`)
  assert(a[0].choice === '轻松', '应保留最后一次的选择')

  a = A.mergeAnswers(a, { questionId: 'q1', prompt: '节奏？', choice: '紧凑', freeText: '不要爬山' })
  assert(a.length === 1, '自由补充仍应覆盖')
  assert(a[0].freeText === '不要爬山', 'freeText 应保留')
  assert(!a[0].choice, '有 freeText 时应清掉 choice，避免两条互斥信息同时送给模型')
  return '覆盖语义正确'
})

await check('空白作答不会被带进请求体', () => {
  const raw = [
    { questionId: 'q1', prompt: '节奏？', choice: '', freeText: '' },
    { questionId: 'q2', prompt: '预算？', choice: '正常', freeText: '' },
    { questionId: 'q3', prompt: '补充？', choice: '', freeText: '   ' },
  ]
  assert(A.answeredOnly(raw).length === 1, '只有真正作答的 1 条应保留')
  assert(A.freeTextsOf(raw).join('|') === '正常', 'freeTextsOf 应回落到 choice')
  return '过滤生效'
})

await check('合成到描述：原始描述 + 已选 + 补充，三段齐全', () => {
  const text = A.composeRawInput('想找个安静的古镇', ['西溪湿地', '良渚古城'], ['不要爬山'], LABELS)
  assert(text.includes('想找个安静的古镇'), '原始描述必须保留在开头')
  assert(text.includes('已选景点：西溪湿地、良渚古城'), `已选段缺失/格式不对：${text}`)
  assert(text.includes('补充要求：不要爬山'), '补充段缺失')
  return '三段齐全'
})

await check('重复应用不堆叠（关键：每点一次「应用到描述」不能多出一段）', () => {
  const base = '想找个安静的古镇'
  const t1 = A.composeRawInput(base, ['西溪湿地'], ['不要爬山'], LABELS)
  const t2 = A.composeRawInput(t1, ['西溪湿地', '良渚古城'], ['不要爬山', '带老人'], LABELS)
  assert(t2.split('已选景点：').length === 2, `已选段只能有 1 段，实际：${t2}`)
  assert(t2.split('补充要求：').length === 2, '补充段只能有 1 段')
  assert(t2.includes('西溪湿地、良渚古城'), '第二次应合并两次的选择')
  assert(t2.includes('不要爬山；带老人'), '补充应合并')
  assert(t2.startsWith(base), '原始描述应始终在最前')
  return '幂等：不堆叠'
})

await check('没有任何选择时不产生垃圾文本', () => {
  const t = A.composeRawInput('原描述', [], [], LABELS)
  assert(t === '原描述', `应原样返回，实际：${JSON.stringify(t)}`)
  assert(A.hasAnythingToApply([], []) === false, '无可应用内容时不得点亮按钮')
  assert(A.hasAnythingToApply(['西湖'], []) === true, '有选择时应可应用')
  assert(A.hasAnythingToApply([], ['不要爬山']) === true, '有补充时应可应用')
  return '空输入不追加'
})

await check('请求体：轮次递增，且带上已选/已答/排除', () => {
  const req = A.buildClarifyRequest({
    rawInput: '杭州三日',
    city: '杭州',
    round: 3,
    selected: [c('西湖'), c('灵隐寺')],
    answers: [{ questionId: 'q1', prompt: '节奏？', choice: '轻松', freeText: '' },
      { questionId: 'q2', prompt: '预算？', choice: '', freeText: '' }],
    exclude: ['宋城'],
    limit: 6,
  })
  assert(req.round === 3, '轮次应透传')
  assert(req.selected.length === 2, '已选应带上')
  assert(req.answers.length === 1, '空白作答应被过滤掉')
  assert(req.exclude.includes('宋城'), '排除名单应带上')
  assert(req.city === '杭州', '城市应带上')
  return '请求体字段齐全'
})

await check('不可用的候选（无名字）会被剔除', () => {
  const list = [c('正常'), { name: '' }, { name: '   ' }, null]
  assert(A.usableCandidates(list).length === 1, '只应保留 1 条有名字的')
  assert(A.poiMatchedCount([c('A', { poiMatched: true }), c('B')]) === 1, '已核实计数应为 1')
  return '清洗生效'
})

// ------------------------------------------------------------------ 契约测试

const panelPath = 'components/trip/ClarifyPanel.vue'
const formPath = 'components/trip/TripForm.vue'
const apiPath = 'api/plan.ts'

await check('面板通过 /api/agent/clarify 调后端澄清接口', async () => {
  const api = read(apiPath)
  assert(/\/api\/agent\/clarify/.test(api), 'api/plan.ts 未定义 clarify 端点')
  const panel = read(panelPath)
  assert(/planApi\.clarify\(/.test(panel), '面板没有真的调用 planApi.clarify')
  return '端点与调用对得上'
})

await check('「应用到描述」真的把结果写回表单的 rawInput（不是只发了个事件没人接）', () => {
  const panel = read(panelPath)
  assert(/emit\(\s*'apply'/.test(panel), '面板未 emit apply')
  const form = read(formPath)
  assert(/@apply=/.test(form), 'TripForm 未监听 apply 事件')
  assert(/form\.rawInput\s*=\s*text/.test(form), 'TripForm 收到 apply 后没有写回 form.rawInput')
  return '闭环完整：勾选 → 合成 → 写回描述'
})

await check('换一批走 reshuffle，且真的把展示过的名字并入 exclude', () => {
  const panel = read(panelPath)
  assert(/nextExclude\(/.test(panel), '面板未使用 nextExclude')
  assert(/exclude\.value\s*=\s*nextExclude\(candidates\.value, exclude\.value\)/.test(panel),
    '换一批没有累积排除名单（只传了当前批次会漏掉历史批次）')
  return '换一批语义正确'
})

await check('后端返回 success=false 时不展示空面板，而是如实提示', () => {
  const panel = read(panelPath)
  // 只匹配"存在 success === false 这段文本"是不够的：写成 `if (false && res.success === false)`
  // 同样含这段文本，但分支已经被短路掉了。必须确认这一行没有被短路。
  const lines = panel.split('\n').filter((l) => /res\.success\s*===\s*false/.test(l))
  assert(lines.length > 0, '面板没有处理 success=false')
  const alive = lines.filter((l) => !/^\s*\/\//.test(l) && !/false\s*&&/.test(l))
  assert(alive.length > 0, `success=false 分支被短路了：${lines.join(' | ')}`)
  assert(/candidates\.value\s*=\s*\[\]/.test(panel), '失败时应清空候选而不是留着上一批')
  return '失败可见且分支未被短路'
})

await check('降级（fallback）必须让用户看见，不能静默给出质量更低的候选', () => {
  const panel = read(panelPath)
  assert(/fallback/.test(panel), '面板未处理 fallback 标记')
  const zh = JSON.parse(readFileSync(resolve(src, 'i18n/zh-CN.json'), 'utf8'))
  const en = JSON.parse(readFileSync(resolve(src, 'i18n/en-US.json'), 'utf8'))
  assert(zh?.clarify?.fallbackNotice, 'zh-CN 缺少 clarify.fallbackNotice')
  assert(en?.clarify?.fallbackNotice, 'en-US 缺少 clarify.fallbackNotice')
  return '降级有提示且双语齐备'
})

await check('未核实位置的候选不展示地图入口（避免把用户导航到不存在的点）', () => {
  const panel = read(panelPath)
  assert(/c\.poiMatched/.test(panel), '面板未区分 poiMatched')
  assert(!/v-if="c\.lat"/.test(panel) || /!c\.poiMatched/.test(panel),
    '有坐标但未核实的候选不应无条件展示地图入口')
  return '按 poiMatched 分流'
})

await check('澄清问题的自由补充输入框存在（「进一步补充」的核心入口）', () => {
  const panel = read(panelPath)
  assert(/freeTextPlaceholder/.test(panel), '面板没有自由补充输入框')
  assert(/@input="setFreeText/.test(panel), '自由补充没有真的写回答案')
  return '可自由补充'
})

await check('i18n 双语键齐全（面板用到的每个键都要有中英两版）', () => {
  const zh = JSON.parse(readFileSync(resolve(src, 'i18n/zh-CN.json'), 'utf8'))
  const en = JSON.parse(readFileSync(resolve(src, 'i18n/en-US.json'), 'utf8'))
  const need = ['hint', 'start', 'running', 'rerun', 'reshuffle', 'candidatesTitle',
    'multiSelectHint', 'questionsTitle', 'freeTextPlaceholder', 'apply',
    'appliedCount', 'matchedCount', 'unverified', 'fallbackNotice', 'missing',
    'composeSelected', 'composeExtra', 'minutesUnit']
  for (const k of need) {
    assert(zh?.clarify?.[k] !== undefined, `zh-CN 缺少 clarify.${k}`)
    assert(en?.clarify?.[k] !== undefined, `en-US 缺少 clarify.${k}`)
  }
  for (const k of ['empty', 'general']) {
    assert(zh?.clarify?.errors?.[k], `zh-CN 缺少 clarify.errors.${k}`)
    assert(en?.clarify?.errors?.[k], `en-US 缺少 clarify.errors.${k}`)
  }
  return `${need.length} 个键双语齐备`
})

await check('澄清面板已挂到创建行程表单里（功能可达）', () => {
  const form = read(formPath)
  assert(/ClarifyPanel/.test(form), 'TripForm 未引入 ClarifyPanel')
  assert(/import ClarifyPanel from/.test(form), 'TripForm 未 import ClarifyPanel')
  return '已集成'
})

await check('后端确实提供了 /api/agent/clarify（前端调的不是空气）', () => {
  const ctl = readFileSync(resolve(root, 'plan-service/src/main/java/com/tripplanner/plan/controller/AgentController.java'), 'utf8')
  assert(/@PostMapping\("\/clarify"\)/.test(ctl), 'AgentController 上没有 POST /clarify')
  return '后端端点存在'
})

await check('澄清不生成行程（与 /plan-itinerary 职责分离）', () => {
  const svc = readFileSync(resolve(root, 'plan-service/src/main/java/com/tripplanner/plan/agent/clarify/PoiClarifyService.java'), 'utf8')
  assert(!/planDetailedItinerary/.test(svc), '澄清服务不应调用行程生成')
  assert(!/saveActivities|resultPersist/.test(svc), '澄清服务不应写库')
  return '职责清晰：只做收敛'
})

// ---------- 汇总 ----------
const failed = results.filter((r) => !r.ok)
console.log('\nv1.39.0 · 模糊需求澄清（功能1）校验\n' + '='.repeat(64))
for (const r of results) {
  console.log(`${r.ok ? '  PASS' : '✗ FAIL'}  ${r.name}`)
  if (!r.ok) console.log(`        ↳ ${r.detail}`)
}
console.log('='.repeat(64))
console.log(`${results.length - failed.length}/${results.length} 通过`)
if (failed.length > 0) {
  console.log(`\n${failed.length} 项失败：`)
  for (const f of failed) console.log(`  - ${f.name}: ${f.detail}`)
}
process.exit(failed.length > 0 ? 1 : 0)
