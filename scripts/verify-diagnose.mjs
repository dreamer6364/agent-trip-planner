#!/usr/bin/env node
/**
 * v1.43.0 校验脚本：功能 2B「语义诊断与建议」。
 *
 * 沿用两段式写法：
 *
 *  1) **契约测试（跨服务）**：确认「抱怨赶/满 → 算负荷 → 给可执行建议 → 点建议落地」
 *     这条链路的每一环都真实接上了 —— 负荷计算在 common-module、解析层认 diagnose、
 *     落地侧算账且不写版本、点选端点按 id 执行、前端有建议卡片且点了真的发请求。
 *  2) **反向契约**：专门拦"看起来做了其实没做"的写法 ——
 *     比如诊断轮偷偷写了新版本、建议不可执行（缺 action/targetName）、
 *     点选校验被 `false &&` 短路、删建议不跳过餐次。
 *
 * 为什么这些必须跨服务看：算账在 common-module、解释在 plan-service、
 * 落地在 trip-service、卡片在前端，任何一环没接上，现象都是
 * "用户说太赶了，系统只会回一句请说清时长"，单看任何一个服务的单测都发现不了。
 *
 * 用法：node scripts/verify-diagnose.mjs
 * 退出码 0 = 全部通过；1 = 有失败项。
 */

import { readFileSync, existsSync } from 'node:fs'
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
function readJava(rel) {
  return readFileSync(resolve(root, rel), 'utf8')
}
function read(rel) {
  return readFileSync(resolve(src, rel), 'utf8')
}

const DAY_LOAD = 'common-module/src/main/java/com/tripplanner/common/util/DayLoadRules.java'

// ==================== 1. 负荷计算：单一来源 ====================

await check('负荷计算放在 common-module（纯逻辑，两个服务共用同一份账）', () => {
  assert(existsSync(resolve(root, DAY_LOAD)), 'common-module 下没有 DayLoadRules')
  const rules = readJava(DAY_LOAD)
  for (const m of ['analyze(', 'suggestions(', 'ofDay(', 'mostLoadedDay(', 'describe(', 'ofTimeOfDay(']) {
    assert(rules.includes(`public static `) && new RegExp(`public static [\\w<>\\[\\], ]+ ${m.replace('(', '\\(')}`).test(rules),
      `缺少公开入口 ${m}`)
  }
  return '入口齐备'
})

await check('分级阈值是显式常量（不是散落各处的魔法数字）', () => {
  const rules = readJava(DAY_LOAD)
  assert(/public static final int DAY_WINDOW_MIN = 720/.test(rules), '缺少一天有效窗口常量')
  assert(/public static final double BUSY_RATIO = 0\.8/.test(rules), '缺少偏满阈值常量')
  assert(/return "overload"/.test(rules) && /return "busy"/.test(rules) && /return "ok"/.test(rules),
    '三级分级（ok/busy/overload）不完整')
  return '阈值显式'
})

await check('建议是可执行的（每条都带 action/targetName，retime 带 durationMin）', () => {
  const rules = readJava(DAY_LOAD)
  const sug = rules.slice(rules.indexOf('private static Map<String, Object> suggestion('))
  assert(/one\.put\("action", action\)/.test(sug), '建议没有带 action，落地侧执行不了')
  assert(/one\.put\("targetName", targetName\)/.test(sug), '建议没有带 targetName')
  assert(/one\.put\("durationMin", durationMin\)/.test(sug), 'retime 建议没有带目标时长')
  assert(/one\.put\("label", label\)/.test(sug), '建议没有给人看的一句话')
  assert(/one\.put\("id", "sg-" \+ seq\)/.test(sug), '建议没有 id，前端点选时无从回传')
  return '建议可直接当改稿指令用'
})

// ==================== 2. 建议生成的反向契约 ====================

await check('安排合理时不劝删（没抱怨满就不要主动让人家删景点）', () => {
  const rules = readJava(DAY_LOAD)
  const sug = rules.slice(rules.indexOf('public static List<Map<String, Object>> suggestions('))
  assert(/"busy"\.equals\(level\)/.test(sug) && /"overload"\.equals\(level\)/.test(sug),
    'suggestions 没有按 busy/overload 分级放行')
  assert(/return List\.of\(\)/.test(sug), 'ok 级别没有直接返回空建议')
  // 这一行不能被短路
  const guardLine = sug.split('\n').find((l) => /"busy"\.equals\(level\)/.test(l))
  assert(!/false\s*&&/.test(guardLine), `分级判断被短路了：${guardLine.trim()}`)
  return 'ok 级零建议'
})

await check('删建议跳过餐次/赶路/住宿（再满也不劝用户删掉一顿饭）', () => {
  const rules = readJava(DAY_LOAD)
  assert(/UNDROPPABLE_TYPES = List\.of\("meal", "transit", "stay"\)/.test(rules),
    '缺少不可删类型表')
  assert(/!UNDROPPABLE_TYPES\.contains\(typeOf\(act\)\)/.test(rules),
    'shortestDroppable 没有真的按不可删类型过滤')
  return '餐次不可删'
})

await check('少于 3 项不给删除建议（删哪项不该由系统替用户决定）', () => {
  const rules = readJava(DAY_LOAD)
  assert(/acts\.size\(\) >= MIN_ACTS_FOR_REMOVE/.test(rules), '删除建议没有最小项数门槛')
  assert(/MIN_ACTS_FOR_REMOVE = 3/.test(rules), '最小项数常量缺失')
  return '门槛在'
})

await check('选天判据确定：占比最高，打平取较早的', () => {
  const rules = readJava(DAY_LOAD)
  const pick = rules.slice(rules.indexOf('public static int mostLoadedDay('))
  assert(/ratio > bestRatio/.test(pick), '挑最满的一天没有用严格大于，打平时结果会不确定')
  return '判据确定'
})

// ==================== 3. plan-service：认 diagnose ====================

await check('EditIntent.isComplete 认 diagnose（只抱怨赶/满也是完整意图）', () => {
  const dto = readJava('plan-service/src/main/java/com/tripplanner/plan/dto/response/EditIntent.java')
  assert(/case "diagnose" -> true/.test(dto), 'isComplete 没有认 diagnose')
  return '完整性判据齐备'
})

await check('规则兜底：只说太赶/太满且没给时长 → diagnose；给了时长仍是 retime', () => {
  const rules = readJava('plan-service/src/main/java/com/tripplanner/plan/agent/edit/EditIntentRules.java')
  assert(/setAction\("diagnose"\)/.test(rules), '规则没有产出 diagnose 动作')
  // 判据：太赶类词命中 && 不是"搬动安排"的说法 && 没有时长 才是 diagnose
  // —— 不能把所有带时长的话也吞掉（v1.45.0 起还要排除「挪到下午 / 提前一小时」，
  //    那些是真指令，判成 diagnose 就变成"我看下安排合不合理"）
  assert(/if \(retimeWord && !moveWord && durationMin == null\)/.test(rules),
    'diagnose 的触发条件不是"有太赶类词、无搬动说法且无时长"，会抢明确改时长指令的活')
  // 本脚本没有 assertLive，就地做一次行级活性检查（只匹配文本存在拦不住 `false &&`）
  const moveLines = rules.split('\n').filter((l) => /boolean moveWord =/.test(l))
  assert(moveLines.length === 1, '找不到 moveWord 的赋值')
  assert(!/false\s*&&/.test(moveLines[0]) && !/^\s*\/\//.test(moveLines[0]),
    '搬动说法的判据被注释或短路了，「挪到下午」会被当成一句抱怨')
  assert(/setAction\("retime"\)/.test(rules), '明确给时长的路径不见了')
  // 词表要覆盖"太满"（用户原话就是「第二天太满了」）
  const retime = rules.slice(rules.indexOf('private static final Pattern RETIME'))
  assert(/太满/.test(retime), 'RETIME 词表没有"太满"，用户说太满会被当成听不懂')
  return '规则分流正确'
})

await check('LLM 路径也认 diagnose（白名单 + 提示词都写上）', () => {
  const rules = readJava('plan-service/src/main/java/com/tripplanner/plan/agent/edit/EditIntentRules.java')
  assert(/"replace", "remove", "add", "retime", "diagnose"\.contains/.test(rules) ||
        /List\.of\("replace", "remove", "add", "retime", "diagnose"\)/.test(rules),
    'fromJson 的动作白名单没有 diagnose，LLM 返回 diagnose 会被当没解析出来')
  const prompt = rules.slice(rules.indexOf('public static String buildPrompt('))
  assert(/diagnose/.test(prompt), '提示词没有告诉 LLM 什么时候该用 diagnose')
  return '两条路径都覆盖'
})

// ==================== 4. trip-service：诊断落地 ====================

await check('唯一入口认 diagnose 分支（四类动作 + 诊断都过同一个入口）', () => {
  const svc = readJava('trip-service/src/main/java/com/tripplanner/trip/service/AlternativeService.java')
  const entry = svc.slice(svc.indexOf('public Map<String, Object> applyEditIntent('))
  assert(/case "diagnose" -> diagnoseByCommand\(/.test(entry),
    'applyEditIntent 没有 diagnose 分支，用户说太赶了会走到"不支持的改写动作"')
  const branchLine = entry.split('\n').find((l) => /case "diagnose"/.test(l))
  assert(!/^\s*\/\//.test(branchLine) && !/false\s*&&/.test(branchLine),
    `diagnose 分支被注释或短路了：${branchLine.trim()}`)
  return '入口分流就位'
})

await check('诊断真的在算账（调 DayLoadRules 的负荷与建议，不是空壳）', () => {
  const svc = readJava('trip-service/src/main/java/com/tripplanner/trip/service/AlternativeService.java')
  const diag = svc.slice(svc.indexOf('private Map<String, Object> diagnoseByCommand('))
  assert(/DayLoadRules\.analyze\(/.test(diag), 'diagnoseByCommand 没有算负荷')
  assert(/DayLoadRules\.suggestions\(/.test(diag), 'diagnoseByCommand 没有生成建议')
  assert(/DayLoadRules\.mostLoadedDay\(/.test(diag), '没说哪天时没有挑最满的一天')
  assert(/DayLoadRules\.ofDay\(/.test(diag), '没有按天取活动')
  assert(/"diagnosed", true/.test(diag), '诊断结果没有 diagnosed 标记，上层不知道怎么渲染')
  assert(/"suggestions", suggestions/.test(diag), '诊断结果没有带建议列表')
  return '算账是真的'
})

await check('诊断轮不写新版本（用户还没挑建议，一行都不能落库）', () => {
  const svc = readJava('trip-service/src/main/java/com/tripplanner/trip/service/AlternativeService.java')
  const diag = svc.slice(svc.indexOf('private Map<String, Object> diagnoseByCommand('))
  const body = diag.slice(0, diag.indexOf('\n    }'))
  assert(!/versionRepository\.insert/.test(body), 'diagnoseByCommand 里出现了 insert，诊断会偷偷改行程')
  assert(!/tripRepository\.updateById/.test(body), 'diagnoseByCommand 里出现了 updateById')
  assert(!/commitVersion/.test(body), 'diagnoseByCommand 走了 commitVersion，诊断会产生新版本')
  return '只读不写'
})

await check('自动选天如实告知（用户没说哪天时不能默默看了一天）', () => {
  const svc = readJava('trip-service/src/main/java/com/tripplanner/trip/service/AlternativeService.java')
  const diag = svc.slice(svc.indexOf('private Map<String, Object> diagnoseByCommand('))
  assert(/你没说哪天/.test(diag), '自动选天没有告知用户')
  return '口径透明'
})

// ==================== 5. trip-service：点建议落地 ====================

await check('提供 POST /{tripId}/chat/{messageId}/apply-suggestion', () => {
  const ctl = readJava('trip-service/src/main/java/com/tripplanner/trip/controller/TripChatController.java')
  assert(/@PostMapping\("\/\{tripId\}\/chat\/\{messageId\}\/apply-suggestion"\)/.test(ctl),
    '缺少 apply-suggestion 端点')
  assert(/RequirePermission\(value = "trip:write"/.test(ctl), '端点没有权限校验')
  return '端点存在且受权限保护'
})

await check('只传建议 id：命令以服务端存的建议为准，客户端拼不出来', () => {
  const dto = readJava('trip-service/src/main/java/com/tripplanner/trip/dto/request/SuggestionPickRequest.java')
  const fields = dto.match(/private [\w<>\[\]]+ (\w+);/g) || []
  assert(fields.length === 1 && /suggestionId/.test(fields[0]),
    `SuggestionPickRequest 应只有 suggestionId 一个字段，实际：${fields.join(' | ')}`)
  const svc = readJava('trip-service/src/main/java/com/tripplanner/trip/service/TripChatService.java')
  assert(/findSuggestion\(pending\.getResultJson\(\), pick\.getSuggestionId\(\)\)/.test(svc),
    'applySuggestion 没有按 id 回读服务端存的建议')
  assert(/cmd\.setAction\(String\.valueOf\(suggestion\.get\("action"\)\)\)/.test(svc),
    '执行时没有用建议里的 action，客户端可能拼错命令')
  return '命令服务端说了算'
})

await check('点选前校验这确实是条诊断结论（不是诊断结论的消息不许执行）', () => {
  const svc = readJava('trip-service/src/main/java/com/tripplanner/trip/service/TripChatService.java')
  assert(/"diagnose"\.equals\(String\.valueOf\(intent\.get\("action"\)\)\)/.test(svc),
    'applySuggestion 没有校验原意图是 diagnose')
  // 这一行不能被 false && 短路，也不能是注释
  const line = svc.split('\n').find((l) => /"diagnose"\.equals\(String\.valueOf\(intent\.get\("action"\)\)\)/.test(l))
  assert(line !== undefined && !/^\s*\/\//.test(line) && !/false\s*&&/.test(line),
    `diagnose 校验被短路或注释掉了：${line ? line.trim() : '(缺失)'}`)
  assert(/这条建议已经失效了/.test(svc), 'id 对不上时没有明确拒绝')
  // 用户选了什么必须留痕（与 2A 的「选：」同格式）
  assert(/"选：" \+/.test(svc), '点建议没有记录用户选了什么')
  return '校验有效 + 留痕'
})

// ==================== 6. 前端：建议卡片 ====================

await check('抽屉渲染建议卡片，点击真的发请求', () => {
  const drawer = read('components/trip/ChatDrawer.vue')
  assert(/suggestionsOf\(/.test(drawer), '没有解析建议的逻辑')
  assert(/tripApi\.applySuggestion\(/.test(drawer), '点建议没有调 apply-suggestion 接口')
  assert(/applySuggestion/.test(read('api/trip.ts')), 'api 层没有 applySuggestion')
  assert(/v-for="s in suggestionsOf\(msg\)"/.test(drawer), '没有遍历渲染建议卡片')
  assert(/@click="applySuggestion\(msg, s\)"/.test(drawer), '卡片没有绑定点击')
  // 只匹配"调了 suggestionsOf"不够：把函数体退化成 `return []` 契约照样全绿，
  // 而用户看到的是"没有卡片"。必须断言函数体真的去读了 suggestions 字段
  const fn = drawer.slice(drawer.indexOf('function suggestionsOf('))
  const body = fn.slice(0, fn.indexOf('\n}'))
  assert(/parsed\.suggestions/.test(body),
    'suggestionsOf 没有真的读 resultJson.suggestions，退化成 return [] 时这条链路上没有任何测试会红')
  return '卡片可点'
})

await check('点建议走 scope.run + 防连点（防 ISSUE-050 幽灵任务与并发落地）', () => {
  const drawer = read('components/trip/ChatDrawer.vue')
  assert(/scope\.run\(\s*\(\) => tripApi\.applySuggestion/.test(drawer),
    '点建议请求没有走 scope.run')
  assert(/applyingId/.test(drawer), '没有防连点标记，快速点两张卡会并发落地两次')
  // 2A 候选与 2B 建议共用同一个"还该不该显示"判据
  assert(/function shouldShowCards\(/.test(drawer), '卡片显隐判据没有收敛成一处')
  return '异步收口'
})

await check('i18n 双语齐备（新键都要有中英两版）', () => {
  const zh = JSON.parse(readFileSync(resolve(src, 'i18n/zh-CN.json'), 'utf8'))
  const en = JSON.parse(readFileSync(resolve(src, 'i18n/en-US.json'), 'utf8'))
  const need = ['pickSuggestion']
  for (const k of need) {
    assert(zh?.chat?.[k] !== undefined, `zh-CN 缺少 chat.${k}`)
    assert(en?.chat?.[k] !== undefined, `en-US 缺少 chat.${k}`)
  }
  return `${need.length} 个新键双语齐备`
})

// ---------- 汇总 ----------
const failed = results.filter((r) => !r.ok)
console.log('\nv1.43.0 · 语义诊断与建议（功能2B）校验\n' + '='.repeat(64))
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
