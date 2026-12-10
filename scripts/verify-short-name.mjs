#!/usr/bin/env node
/**
 * v1.62.0 校验脚本：口语简称 → 行程真实景点名的智能补全。
 *
 * 背景：用户说「把博物馆换成咖啡店」，行程里真实景点叫「警察局博物馆」。
 * 老口径只做精确 + 前缀匹配，「博物馆」是后缀子串，永远定位不到 —— 改稿静默失败。
 *
 * 这里守四个点，缺一个都会以"用户说简称没反应"的形式复发：
 *  1) matchActivityName 三级匹配：精确 → 前缀 → 包含；
 *  2) 包含匹配必须唯一命中才采用，多候选交回用户（防止误删/误改）；
 *  3) 补全过程必须在 resolve 唯一出口，LLM 与规则两条路径都覆盖；
 *  4) 三条硬约束：原话可追溯、只补要定位的对象、newName 不改写。
 *
 * 用法：node scripts/verify-short-name.mjs
 * 退出码 0 = 全部通过；1 = 有失败项。
 */

import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

const here = dirname(fileURLToPath(import.meta.url))
const root = resolve(here, '..')

const RULES = 'plan-service/src/main/java/com/tripplanner/plan/agent/edit/EditIntentRules.java'
const PARSER = 'plan-service/src/main/java/com/tripplanner/plan/agent/edit/IntentParserService.java'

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
  return readFileSync(resolve(root, rel), 'utf8').replace(/\r\n/g, '\n')
}
/** 取某个方法签名之后的函数体（到下一个同级右花括号为止） */
function bodyOf(text, signature) {
  const start = text.indexOf(signature)
  assert(start >= 0, `找不到方法：${signature}`)
  const end = text.indexOf('\n    }\n', start)
  assert(end > start, `方法体没有正常收尾：${signature}`)
  return text.slice(start, end)
}
/** 只认活调用：注释掉、被 false && 短路都不算 */
function assertLive(text, pattern, msg) {
  const lines = text.split('\n').filter((l) => pattern.test(l))
  assert(lines.length > 0, `${msg}：找不到调用`)
  const dead = lines.filter((l) => /^\s*\/\//.test(l) || /false\s*&&/.test(l) || /true\s*\|\|/.test(l))
  if (dead.length > 0) {
    throw new Error(`${msg}：调用被注释或短路了 —— ${dead[0].trim()}`)
  }
}

const rules = readJava(RULES)
const parser = readJava(PARSER)

await check('matchActivityName 三级匹配：精确 → 前缀 → 包含', () => {
  const body = bodyOf(rules,
    'public static String matchActivityName(List<Map<String, Object>> activities, String mentioned)')
  assert(/name\.equals\(want\)/.test(body), '丢了精确相等这一级')
  assert(/startsWith\(shorter\)/.test(body), '丢了互为前缀这一级（老口径会被退化掉）')
  assertLive(body, /name\.contains\(want\)/, '没有包含匹配，用户说简称依然定位不到')
  assert(/want\.length\(\) < 2/.test(body), '单字也做包含匹配，会把一串景点都当候选')
  return '三级匹配齐全'
})

await check('包含匹配唯一命中才采用，多候选交回用户', () => {
  const body = bodyOf(rules,
    'public static String matchActivityName(List<Map<String, Object>> activities, String mentioned)')
  const pos = body.indexOf('3) 包含匹配')
  assert(pos > 0, '找不到包含匹配那一级')
  const tail = body.slice(pos)
  assert(/if \(hit != null\)/.test(tail), '没有"已命中过一个"的判定，多候选会静默挑第一个')
  assertLive(tail, /return null;/, '多候选时没有交回用户，可能删错景点')
  assert(/name\.length\(\) < 2/.test(tail) || /name == null/.test(tail),
    '没有跳过空名字，包含匹配会被脏数据干扰')
  return '多候选不替用户猜'
})

await check('补全过程在 resolve 唯一出口，两条解析路径都覆盖', () => {
  const body = bodyOf(parser, 'EditIntent resolve(EditIntent llmIntent, EditIntentRequest request)')
  assertLive(body, /resolveShortName\(/, 'resolve 没有调用简称补全')
  assert(/markNeedChoice\(resolveShortName\(/.test(body),
    '简称补全没有包在 markNeedChoice 里，说明不在唯一出口上')
  const a = body.indexOf('resolveAnaphora(')
  const b = body.indexOf('resolveShortName(')
  assert(a > 0 && b > a, '要先补指代再补简称：不然「把它删了」补全不到真实景点')
  return '出口唯一，指代 → 简称 → 泛指闸门'
})

await check('硬约束一：只补原话里确实写出来的词（防 LLM 幻觉目标坐实）', () => {
  const body = bodyOf(parser, 'static EditIntent resolveShortName(EditIntent intent, EditIntentRequest request)')
  assertLive(body, /raw\.contains\(target\.trim\(\)\)/, '原话没出现的目标也被补全，LLM 幻觉会被坐实成真景点')
  return '原话可追溯'
})

await check('硬约束二：只补要定位的对象，replace/add 的 newName 不改写', () => {
  const body = bodyOf(parser, 'static EditIntent resolveShortName(EditIntent intent, EditIntentRequest request)')
  const guarded = /\"swap\"\.equals\(intent\.getAction\(\)\)/.test(body)
  assert(guarded, '没有 swap 限定：会把用户要写入的新地点也补全成行程里已有的景点')
  assertLive(body, /EditIntentRules\.matchActivityName\(request\.getActivities\(\), target\)/,
    '没有拿真实活动清单补全 targetName')
  return 'swap 的 newName 补全，replace/add 的不动'
})

await check('硬约束三：补全后同步 summary，用户看到的解释与落地一致', () => {
  const body = bodyOf(parser, 'static EditIntent resolveShortName(EditIntent intent, EditIntentRequest request)')
  assertLive(body, /intent\.setSummary\(/, 'summary 没同步，回复里还是用户说的简称，容易误以为改错了')
  return 'summary 同步'
})

await check('句首礼貌前缀在 parse 入口统一剥掉，所有动作规则都受益', () => {
  const parse = bodyOf(rules, 'public static EditIntent parse(EditIntentRequest request)')
  assertLive(parse, /stripLead\(/, 'parse 入口不剥「请你」，REPLACE 会把「请你把博物馆」当成整个名字')
  const stripPos = parse.indexOf('stripLead(')
  const replacePos = parse.indexOf('Matcher m = REPLACE.matcher')
  assert(stripPos >= 0 && replacePos > stripPos, '剥前缀必须发生在 REPLACE 匹配之前')
  const lead = bodyOf(rules, 'private static String stripLead(String text)')
  assert(/请你/.test(lead), 'stripLead 不认「请你」这个最常见的礼貌前缀')
  return '前缀先剥，规则后走'
})

// ---------- 汇总 ----------
const failed = results.filter((r) => !r.ok)
console.log('\nv1.62.0 · 口语简称智能补全 校验\n' + '='.repeat(64))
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
