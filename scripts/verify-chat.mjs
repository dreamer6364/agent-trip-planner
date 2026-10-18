#!/usr/bin/env node
/**
 * v1.44.0 校验脚本：功能 3「对话助手」。
 *
 * 沿用两段式写法：
 *
 *  1) **契约测试（跨服务）**：确认「不是改稿指令 → 对话助手 → 人话回复」这条链路
 *     每一环都真实接上了 —— plan-service 有对话端点与兜底、trip-service 会把
 *     action=null 转交对话、点推荐卡片能合成 add 落地、前端有卡片且点了真发请求。
 *  2) **反向契约**：专门拦"看起来做了其实没做"的写法 ——
 *     比如兜底退化成一句"没听懂"、兜底原因不进提示词、点选不按最松的一天加。
 *
 * 为什么这些必须跨服务看：解析在 plan-service、路由与落库在 trip-service、
 * 最松一天的判据在 common-module。任何一环没接上，现象都是"用户打了个招呼，
 * 回他的还是一句没能理解"—— 单看任何一个服务的单测都发现不了。
 *
 * 用法：node scripts/verify-chat.mjs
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
 * <p>只匹配文本存在拦不住退化：`if (false && intent.get("action") == null)`
 * 同样含那段文本，整条链路却已经死了（v1.43.0 踩过同款坑）。所以必须回到行级：
 * 有匹配、不是注释、没有被 `false &&` / `true ||` 短路。
 */
function assertLive(text, pattern, msg) {
  const lines = text.split('\n').filter((l) => pattern.test(l))
  assert(lines.length > 0, `${msg}：找不到调用`)
  const dead = lines.filter((l) => /^\s*\/\//.test(l) || /false\s*&&/.test(l) || /true\s*\|\|/.test(l))
  // 注意：assert 的消息参数是 eager 求值的，dead 为空时不能去读 dead[0]
  if (dead.length > 0) {
    throw new Error(`${msg}：调用被注释或短路了 —— ${dead[0].trim()}`)
  }
  return lines[0]
}

// ==================== 1. plan-service：对话端点 ====================

await check('plan-service 提供 POST /api/agent/chat', () => {
  const ctl = readJava('plan-service/src/main/java/com/tripplanner/plan/controller/AgentController.java')
  assert(/@PostMapping\("\/chat"\)/.test(ctl), '缺少 chat 端点')
  assert(/agentChatService\.chat\(request\)/.test(ctl), '端点没有调对话服务')
  return '端点存在'
})

await check('对话先判"是不是求推荐"，求推荐才拉真实候选', () => {
  const rules = 'plan-service/src/main/java/com/tripplanner/plan/agent/chat/ChatPhraseRules.java'
  assert(existsSync(resolve(root, rules)), '缺少 ChatPhraseRules 规则类')
  const svc = readJava('plan-service/src/main/java/com/tripplanner/plan/agent/chat/AgentChatService.java')
  const chat = bodyOf(svc, 'public ChatReply chat(ChatRequest request)')
  assertLive(chat, /ChatPhraseRules\.isRecommendation\(/, 'chat() 没有先判是不是求推荐')
  assertLive(chat, /placeRecommendService\.recommend\(/, '求推荐时没有去拉候选')
  // 拉候选失败不能冒泡：对话本身必须给出回复
  assertLive(chat, /catch \(Exception e\)/, '拉候选没有兜异常，推荐服务一抖整轮对话就崩')
  return '推荐才拉候选，失败可降级'
})

await check('LLM 不可用时规则兜底接得住（四种处境各有一句有用的话）', () => {
  const svc = readJava('plan-service/src/main/java/com/tripplanner/plan/agent/chat/AgentChatService.java')
  const chat = bodyOf(svc, 'public ChatReply chat(ChatRequest request)')
  // callLlm 的结果必须判空/判空白后再用，不能直接把 null 当回复显示给用户
  assertLive(chat, /String reply = callLlm\(/, 'chat() 没有走 callLlm')
  assertLive(chat, /boolean fallback = reply == null \|\| reply\.isBlank\(\)/,
    '没有对 LLM 结果判空，null/空白会被当成回复')
  assertLive(chat, /fallbackReply\(/, '没有走兜底文案')
  // 兜底文案必须分处境：寒暄/有候选/没候选/其他 —— 只有一句"没听懂"就等于没做
  const fb = bodyOf(svc, 'String fallbackReply(')
  assertLive(fb, /isGreeting\(/, '兜底没有寒暄分支')
  assert(/行程助手/.test(fb), '寒暄兜底没有介绍自己能做什么')
  assert(/点一个/.test(fb), '有候选时兜底没有让用户去点')
  assert(/没检索到/.test(fb), '没候选时兜底没有如实说没找到')
  assert(/我在呢/.test(fb), '默认处境兜底没有给能力清单')
  return '四种处境都有兜底'
})

await check('候选是兜底来的时候，原因要进提示词（不能把天坛说成咖啡馆）', () => {
  const svc = readJava('plan-service/src/main/java/com/tripplanner/plan/agent/chat/AgentChatService.java')
  const prompt = bodyOf(svc, 'String buildPrompt(')
  assertLive(prompt, /notice/, '提示词没有接收兜底原因 notice')
  assert(/如实提到/.test(prompt), '没有要求模型如实说明兜底原因')
  return '诚实性接上了'
})

await check('提示词必须带上行程、对话历史与用户原话（否则助手只能瞎编）', () => {
  const svc = readJava('plan-service/src/main/java/com/tripplanner/plan/agent/chat/AgentChatService.java')
  const prompt = bodyOf(svc, 'String buildPrompt(')
  assertLive(prompt, /describeAgenda\(/, '提示词没有拼进行程安排')
  assertLive(prompt, /request\.getMessage\(\)\.trim\(\)/, '提示词没有拼进用户原话')
  // 历史必须真的拼进提示词：带上下文的对话和"每轮都当第一次聊"是两回事，
  // 而 if (false && history...) 同样含有这段文本 —— 所以要用行级活性断言
  assertLive(prompt, /request\.getHistory\(\)/, '提示词没有拼进最近对话')
  assertLive(prompt, /【最近几轮对话】/, '历史段落没有真的写入提示词')
  // 候选也要真的列进提示词，否则模型会推荐它自己编的地方
  assertLive(prompt, /【推荐候选】/, '候选没有真的列进提示词')
  return '上下文齐备'
})

await check('Feign 客户端声明了 chat', () => {
  const client = readJava('trip-service/src/main/java/com/tripplanner/trip/client/PlanServiceClient.java')
  assert(/@PostMapping\("\/chat"\)/.test(client), '缺少 chat 的 Feign 方法')
  return '客户端接上了'
})

// ==================== 2. trip-service：路由与落库 ====================

await check('不是改稿指令就转交对话（不能再回"没能理解"）', () => {
  const svc = readJava('trip-service/src/main/java/com/tripplanner/trip/service/TripChatService.java')
  const send = svc.slice(svc.indexOf('public TripChatMessage send('), svc.indexOf('private TripChatMessage chatTurn('))
  // 分流条件必须是活的：`if (false && ...)` 文本上一样存在，链路却已经死了
  assertLive(send, /intent\.get\("action"\) == null/, 'send() 没有按 action=null 分流')
  assertLive(send, /return chatTurn\(/, '分流后没有转交对话轮')
  return '路由就位'
})

await check('对话轮只落消息不落版本（只是聊天，一行都不改行程）', () => {
  const svc = readJava('trip-service/src/main/java/com/tripplanner/trip/service/TripChatService.java')
  const turn = bodyOf(svc, 'private TripChatMessage chatTurn(')
  assertLive(turn, /planServiceClient\.chat\(/, 'chatTurn 没有真的去调对话接口')
  assert(!/applyEditIntent/.test(turn), '对话轮里出现了落地调用，聊天会改行程')
  assertLive(turn, /setApplied\(false\)/, '对话轮没有标记 applied=false')
  // 候选必须随回复返回，前端才有卡片可点
  assertLive(turn, /result\.put\("candidates", candidates\)/,
    '候选没有塞进 resultJson，前端拿不到卡片数据')
  // 光看 put 那行不够：`if (false && candidates instanceof …)` 时 put 行原样还在，
  // 只是永远不执行（用户侧表现：什么都没点就没卡片）。所以还要断言**包裹它的条件是活的**
  assertLive(turn, /if \(candidates instanceof/,
    '候选写入的 if 条件被短路了，卡片永远不会出现')
  // 降级文案要给一句有用的话，不能是空消息
  assertLive(turn, /接不上大脑/, '对话失败没有降级文案')
  return '只读不写 + 候选随行'
})

await check('对话请求带行程上下文与最近对话', () => {
  const svc = readJava('trip-service/src/main/java/com/tripplanner/trip/service/TripChatService.java')
  const turn = bodyOf(svc, 'private TripChatMessage chatTurn(')
  assert(/request\.put\("city", cityOf\(trip\)\)/.test(turn), '对话请求没有带城市')
  assert(/request\.put\("activities", slimForPrompt\(currentActivities\(trip\)\)\)/.test(turn),
    '对话请求没有带行程（提示词侧要瘦身，省 token）')
  // v1.45.0 起历史由 send() 统一取好再传进来（必须在落库当前这句之前取，
  // 否则历史里带着这句自己，「它」永远指向不到上一话题），chatTurn 只负责塞进请求
  assert(/request\.put\("history"/.test(turn), '对话请求没有带最近对话，LLM 接不上指代')
  const send = bodyOf(svc, 'public TripChatMessage send(String tripId')
  assert(/recentHistory\(/.test(send), 'send() 没有取最近对话')
  return '上下文齐备'
})

await check('挑最松的一天必须吃完整活动列表（瘦身列表会让"挑最松"退化成"挑项最少"）', () => {
  const svc = readJava('trip-service/src/main/java/com/tripplanner/trip/service/TripChatService.java')
  const pick = bodyOf(svc, 'private Integer leastLoadedDay(')
  // 真出过的事故：为了省 token 把活动瘦身成 day+poi_name，负荷计算复用它时缺失的
  // duration 被默认值顶上，每天算出来一样重 → "挑最松"退化成"挑项最少"，
  // 实测把推荐加到了游览时长最满的那天
  assertLive(pick, /DayLoadRules\.leastLoadedDay\(currentActivities\(trip\)\)/,
    '挑最松的一天没有用完整活动列表')
  assert(!/slimForPrompt/.test(pick), '挑最松的那天被喂了瘦身列表，算不出真实负荷')
  // 瘦身只允许出现在拼提示词那一处
  const prompts = svc.split('\n')
    .filter((l) => /slimForPrompt\(/.test(l))
    .filter((l) => !/private static List/.test(l)) // 排除方法声明本身
  assert(prompts.length >= 1, '没有任何地方在用瘦身（提示词会塞进整份 JSON）')
  const misused = prompts.filter((l) => !/request\.put\("activities"/.test(l))
  if (misused.length > 0) {
    assert(false, '瘦身用在了提示词之外的地方（算账必须用完整列表）: ' + misused[0].trim())
  }
  return '算账用完整，只有提示词才瘦身'
})

await check('点推荐卡片：合成 add 指令，加在最松的一天', () => {
  const svc = readJava('trip-service/src/main/java/com/tripplanner/trip/service/TripChatService.java')
  const choose = svc.slice(svc.indexOf('public TripChatMessage choose('), svc.indexOf('private static String replyAfterPick('))
  assertLive(choose, /"chat"\)/, '点选没有识别对话轮消息')
  const chatPick = choose.slice(choose.indexOf('if (chatPick) {'))
  assertLive(chatPick, /cmd\.setAction\("add"\)/, '对话点选没有合成 add 指令')
  assertLive(chatPick, /leastLoadedDay\(/, '对话点选没有挑最松的一天')
  // 替他决定了加哪天，就要在回复里如实说
  const reply = bodyOf(svc, 'private static String replyAfterPick(')
  assertLive(reply, /pickedDay/, '回复没有告诉用户加在了第几天')
  return '合成落地 + 如实告知'
})

await check('最松的一天有唯一判据（与 mostLoadedDay 同口径，不另写一套）', () => {
  const rules = readJava('common-module/src/main/java/com/tripplanner/common/util/DayLoadRules.java')
  assert(/public static int leastLoadedDay\(/.test(rules), 'DayLoadRules 缺少 leastLoadedDay')
  // 打平必须取较早的一天：判据不确定时两次点击可能加到不同天
  const body = bodyOf(rules, 'public static int leastLoadedDay(')
  assert(/ratio < bestRatio/.test(body), 'leastLoadedDay 没有按占比取最小')
  return '单一判据'
})

// ==================== 3. 前端：卡片与文案 ====================

await check('对话轮的候选卡片复用同一套渲染（点了真的发请求）', () => {
  const drawer = read('components/trip/ChatDrawer.vue')
  // 与 2A/2B 同款教训：只匹配"调了 candidatesOf"拦不住把函数体退化成 return []
  const fn = drawer.slice(drawer.indexOf('function candidatesOf('))
  const body = fn.slice(0, fn.indexOf('\n}'))
  assert(/parsed\.candidates/.test(body),
    'candidatesOf 没有真的读 resultJson.candidates，对话轮的卡片会整个消失')
  assert(/v-for="c in candidatesOf\(msg\)"/.test(drawer), '没有遍历渲染候选卡片')
  assert(/@click="choose\(msg, c\)"/.test(drawer), '卡片没有绑定点击')
  assert(/shouldShowCards/.test(drawer), '没有"是否还该显示卡片"的判断，点过的卡片会重复出现')
  return '卡片可点且不重复'
})

await check('抽屉文案从"改稿"改成"助手"（用户要知道这里能聊天）', () => {
  const drawer = read('components/trip/ChatDrawer.vue')
  // 建议说法里要有聊天入口，否则用户不知道除了改稿还能说什么
  assert(/const suggestions = \[[\s\S]*?'你好'[\s\S]*?\]/.test(drawer),
    '建议说法里没有"你好"，用户看不出这里能正常聊天')
  const zh = JSON.parse(readFileSync(resolve(src, 'i18n/zh-CN.json'), 'utf8'))
  const en = JSON.parse(readFileSync(resolve(src, 'i18n/en-US.json'), 'utf8'))
  assert(zh?.chat?.title !== undefined && en?.chat?.title !== undefined, '缺少 chat.title')
  assert(/助手|Assistant/i.test(zh.chat.title + en.chat.title),
    '标题还停留在"改稿"框架，没有体现这是助手')
  return '文案与入口就位'
})

// ---------- 汇总 ----------
const failed = results.filter((r) => !r.ok)
console.log('\nv1.44.0 · 对话助手（功能3）校验\n' + '='.repeat(64))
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
