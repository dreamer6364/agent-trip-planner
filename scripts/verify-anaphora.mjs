#!/usr/bin/env node
/**
 * v1.45.0 校验脚本：用户口语里的「指代 / 省略 / 倒装」。
 *
 * 沿用两段式写法：
 *
 *  1) **契约测试（跨服务）**：确认「用户说半句 → 用上一轮补回来」这条链路每一环都接上了 ——
 *     trip-service 把历史带过去、plan-service 有补全规则、提示词写清了怎么补、
 *     两条解析路径都从同一个出口出去。
 *  2) **反向契约**：专门拦"看起来做了其实没做"的写法 ——
 *     补全退化成恒返回第一个景点、助手的话被当成锚点、LLM 那条路径忘了补。
 *
 * 为什么必须跨服务看：判据在 common-module、补全在 plan-service、历史在 trip-service。
 * 任何一环没接上，现象都一样 —— 用户说「把它删了」，回他的还是一句"没能理解"。
 *
 * 用法：node scripts/verify-anaphora.mjs
 * 退出码 0 = 全部通过；1 = 有失败项。
 */

import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

const here = dirname(fileURLToPath(import.meta.url))
const root = resolve(here, '..')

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
/**
 * 读 Java 源码。
 *
 * 必须先把 CRLF 归一成 LF：仓库里 EditIntentRules.java 是 CRLF（历史遗留），
 * 而 `bodyOf` 找的是 `\n    }\n` —— 带着 \r 就永远找不到方法体的结尾，
 * 报错还偏偏写成"方法体没有正常收尾"，看上去像源码坏了。
 */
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
/**
 * 断言某段代码里 pattern 对应的调用行是"活的"。
 *
 * 只匹配文本存在拦不住退化：`if (false && needsContext(...))` 同样含那段文本，
 * 整条链路却已经死了。所以必须回到行级：有匹配、不是注释、没有被短路。
 */
function assertLive(text, pattern, msg) {
  const lines = text.split('\n').filter((l) => pattern.test(l))
  assert(lines.length > 0, `${msg}：找不到调用`)
  const dead = lines.filter((l) => /^\s*\/\//.test(l) || /false\s*&&/.test(l) || /true\s*\|\|/.test(l))
  // assert 的消息参数是 eager 求值的，dead 为空时不能去读 dead[0]
  if (dead.length > 0) {
    throw new Error(`${msg}：调用被注释或短路了 —— ${dead[0].trim()}`)
  }
  return lines[0]
}

const UTT = 'common-module/src/main/java/com/tripplanner/common/util/UtteranceRules.java'
const RULES = 'plan-service/src/main/java/com/tripplanner/plan/agent/edit/EditIntentRules.java'
const PARSER = 'plan-service/src/main/java/com/tripplanner/plan/agent/edit/IntentParserService.java'
const REQ = 'plan-service/src/main/java/com/tripplanner/plan/dto/request/EditIntentRequest.java'
const CHAT = 'trip-service/src/main/java/com/tripplanner/trip/service/TripChatService.java'
const ALT = 'trip-service/src/main/java/com/tripplanner/trip/service/AlternativeService.java'

// ==================== 1. common-module：判据 ====================

await check('指代判据是唯一来源（common-module 里，不在各服务里各抄一份）', () => {
  const utt = readJava(UTT)
  assert(/public static boolean needsContext\(/.test(utt), '缺少 needsContext')
  assert(/public static boolean hasPronoun\(/.test(utt), '缺少 hasPronoun')
  assert(/public static String stripPronoun\(/.test(utt), '缺少 stripPronoun')
  assert(/public static boolean isRepeatRequest\(/.test(utt), '缺少 isRepeatRequest')
  return '四类判据齐备'
})

await check('补全的锚点只能来自 user 消息（助手的话里常同时有新旧两个名字）', () => {
  const body = bodyOf(readJava(UTT), 'public static String lastMentionedName(')
  assertLive(body, /!"user"\.equals\(/, '没有过滤角色，助手的话会被当成锚点')
  // 必须真的去读 history，而不是退化成"返回行程里第一个景点"
  assertLive(body, /history\.get\(/, '补全没有真的读历史')
  assertLive(body, /lastIndexOf\(/, '一句话里出现多个名字时没有取最后出现的那个')
  // 倒序：最近一句优先
  assertLive(body, /i = history\.size\(\) - 1/, '历史不是倒序遍历，会补到很久以前的话题')
  return '只看用户、倒序、取最后出现'
})

await check('补不出来就返回 null（不许退回第一个活动蒙一个）', () => {
  const body = bodyOf(readJava(UTT), 'public static String lastMentionedName(')
  assert(/return null/.test(body), '没有返回 null 的分支')
  // 反向：函数体里不许出现"直接取第一个名字"这种偷懒写法
  assert(!/names\.get\(0\)/.test(body), '出现 names.get(0) —— 退化成恒返回第一个活动名')
  return '补不出来宁可不做'
})

// ==================== 2. plan-service：规则与出口 ====================

await check('解析请求带上了最近对话（没有它指代永远补不上）', () => {
  const req = readJava(REQ)
  assert(/private List<Map<String, Object>> history/.test(req), 'EditIntentRequest 缺 history 字段')
  const chat = readJava(CHAT)
  assertLive(chat, /request\.put\("history"/, 'trip-service 没有把历史放进解析请求')
  return '请求字段 + 装配都在'
})

await check('历史必须在落库当前这句之前取（否则「它」会指向自己）', () => {
  const chat = readJava(CHAT)
  const send = bodyOf(chat, 'public TripChatMessage send(String tripId')
  const histIdx = send.indexOf('recentHistory(tripId)')
  const insertIdx = send.indexOf('chatRepository.insert(userMsg)')
  assert(histIdx >= 0, 'send() 没有取历史')
  assert(insertIdx >= 0, 'send() 没有落库用户消息')
  assert(histIdx < insertIdx, '取历史发生在落库之后，历史里会带上当前这句')
  return '顺序正确'
})

await check('补全在唯一出口，LLM 与规则兜底两条路径都过', () => {
  const parser = readJava(PARSER)
  const resolve = bodyOf(parser, 'EditIntent resolve(EditIntent llmIntent')
  // 只有一个出口：resolve 里 return 的次数必须是 1，否则必然有一条路径漏补
  const returns = resolve.split('\n').filter((l) => /^\s*return /.test(l))
  assert(returns.length === 1, `resolve 有 ${returns.length} 个出口，会漏掉一条路径：${returns.join(' | ')}`)
  assertLive(resolve, /EditIntentRules\.resolveAnaphora\(/, '唯一出口没有做指代补全')
  return '单出口 + 补全'
})

await check('补全函数真的读了历史（不是空壳）', () => {
  const body = bodyOf(readJava(RULES), 'public static EditIntent resolveAnaphora(')
  assertLive(body, /UtteranceRules\.lastMentionedName\(/, '没有去历史里找用户点过名的景点')
  assertLive(body, /UtteranceRules\.lastCategoryPhrase\(/, '「再来一个」没有用上一轮的类别兜底')
  assertLive(body, /UtteranceRules\.stripPronoun\(/, '没有剥掉「这个故宫」里的代词')
  // 补不出来要把代词清掉，否则落地侧会去找一个叫「它」的景点
  assertLive(body, /intent\.setTargetName\(null\)/, '补不出来时没有把代词清掉')
  return '补全三件事都在'
})

await check('补全发生在生成摘要之前（否则 summary 里是「去掉 null」）', () => {
  const parse = bodyOf(readJava(RULES), 'public static EditIntent parse(EditIntentRequest request)')
  const fillIdx = parse.indexOf('resolveAnaphora(')
  const descIdx = parse.lastIndexOf('describe(')
  assert(fillIdx >= 0, 'parse() 没有做补全')
  assert(descIdx >= 0, 'parse() 没有生成摘要')
  assert(fillIdx < descIdx, '补全发生在 describe 之后，摘要里会带上代词或 null')
  return '顺序正确'
})

await check('口语说法覆盖面：把字句 / 倒装句 / 删了 / 再来一个', () => {
  const rules = readJava(RULES)
  // 定义了正则不等于用上了：必须断言它在解析链里真的参与匹配
  assert(/REMOVE_BA = Pattern\.compile\(/.test(rules), '缺少把字句规则 REMOVE_BA')
  assertLive(rules, /REMOVE_BA\.matcher\(/, 'REMOVE_BA 定义了却没参与匹配')
  assert(/REMOVE_PREFIX = Pattern\.compile\(/.test(rules), '缺少倒装句规则 REMOVE_PREFIX')
  assertLive(rules, /removePrefixName\(text\)/, '倒装句规则没接进解析链')
  assert(/REMOVE = Pattern\.compile\([\s\S]{0,200}删了/.test(rules), '删除动词表缺最口语的「删了」')
  assert(/REPEAT_ADD = Pattern\.compile\(/.test(rules), '不认「再来一个」这类复述')
  assertLive(rules, /REPEAT_ADD\.matcher\(/, 'REPEAT_ADD 定义了却没参与匹配')
  assert(/stripScene\(/.test(rules), '倒装句没有先剥场景词，会把「第二天」并进名字')
  return '四种口语形态都覆盖'
})

await check('「挪到下午 / 提前一小时」是改时间，不是一句抱怨', () => {
  const rules = readJava(RULES)
  assert(/MOVE = Pattern\.compile\(/.test(rules), '缺少搬动说法的词表，这类话会被判成 diagnose')
  assert(/提前|推迟/.test(rules), '词表里没有「提前 / 推迟」')
  assertLive(rules, /boolean moveWord = MOVE\.matcher\(text\)\.find\(\)/, '搬动判据没有真的参与判断')
  assert(/NAME_BEFORE_DURATION/.test(rules), '「故宫待 2 小时」的名字捞不出来')
  return '搬动与时长都能定位到景点'
})

await check('提示词写清了指代怎么补，并带上最近对话', () => {
  const prompt = bodyOf(readJava(RULES), 'public static String buildPrompt(EditIntentRequest request)')
  assertLive(prompt, /request\.getHistory\(\)/, '提示词没有读历史')
  assert(/最近对话/.test(prompt), '提示词里没有"最近对话"这一段')
  assert(/补不出来/.test(prompt), '没有要求模型补不出来就返回 null')
  return '提示词就位'
})

// ==================== 3. trip-service：诊断也听得懂点名 ====================

await check('诊断听得懂点名：「故宫太赶了」看故宫那天，不是最满那天', () => {
  const body = bodyOf(readJava(ALT), 'private Map<String, Object> diagnoseByCommand(')
  assertLive(body, /findActivityByNameInVersion\(/, '诊断没有按名字定位景点')
  assertLive(body, /cmd\.getTargetName\(\)/, '诊断没有读 targetName')
  assert(/所在的这天/.test(body), '定位到了也没如实告诉用户看的是哪天')
  assert(/行程里没有/.test(body), '点名的景点不在行程里时没有如实说明')
  return '点名优先于"挑最满"'
})

// ---------- 汇总 ----------
const failed = results.filter((r) => !r.ok)
console.log('\nv1.45.0 · 口语指代与省略 校验\n' + '='.repeat(64))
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
