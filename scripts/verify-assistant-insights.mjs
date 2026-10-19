#!/usr/bin/env node
/**
 * v1.49.0 校验脚本：助手「版本对比 / 版本列表 / 交通耗时」确定性能力。
 *
 * 重点拦三类"看起来接上了其实没接"：
 *
 *  1) 分流顺序：这两类问题必须在意图解析和 LLM 对话之前被本地技能接住，
 *     不能又甩给模型自由发挥，也不能被模型误判成 diagnose。
 *  2) 数据来源：版本来自 trip-service 的版本表，交通时长来自已落库字段
 *     或 plan-service 真实路线；路线失败必须标注估算，不能假装精确。
 *  3) 前后端一致：结构化 kind/字段、卡片解析、i18n 键必须对得上。
 *
 * 用法：node scripts/verify-assistant-insights.mjs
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
function countTests(rel) {
  const path = resolve(root, rel)
  assert(existsSync(path), `缺少测试文件 ${rel}`)
  const code = readFileSync(path, 'utf8')
  return (code.match(/@Test\b/g) || []).length
}
function between(text, startMarker, endMarker) {
  const start = text.indexOf(startMarker)
  assert(start >= 0, `找不到起点 ${startMarker}`)
  const end = text.indexOf(endMarker, start + startMarker.length)
  assert(end > start, `找不到终点 ${endMarker}`)
  return text.slice(start, end)
}

const INSIGHT = 'trip-service/src/main/java/com/tripplanner/trip/service/AssistantInsightService.java'
const CHAT = 'trip-service/src/main/java/com/tripplanner/trip/service/TripChatService.java'
const INSIGHT_TEST = 'trip-service/src/test/java/com/tripplanner/trip/service/AssistantInsightServiceTest.java'
const CHAT_TEST = 'trip-service/src/test/java/com/tripplanner/trip/service/TripChatChatTest.java'

// ==================== 后端：本地技能 ====================

await check('技能是 Spring Bean，版本/交通共用 tryAnswer 入口', () => {
  const code = readJava(INSIGHT)
  assert(/@Service/.test(code), '缺少 @Service')
  assert(/public Map<String, Object> tryAnswer\(Trip trip, String message,/.test(code), 'tryAnswer 签名不对')
  assert(/tryVersion\(trip, message\)/.test(code), '没有先查版本类问题')
  assert(/return tryTransport\(message, activities, city\)/.test(code), '没有回落到交通类问题')
  return '入口与分流顺序正确'
})

await check('版本数据来自版本表，默认取最近两个有内容的版本', () => {
  const code = readJava(INSIGHT)
  assert(/findByTripId\(tripId, 0, VERSION_PAGE_SIZE\)/.test(code), '没有查版本列表')
  assert(/withActivities\.size\(\) >= 2/.test(code), '没有优先挑有活动内容的版本')
  assert(/pick\.get\(pick\.size\(\) - 2\)/.test(code), '默认对比没有取倒数第二版')
  assert(/pick\.get\(pick\.size\(\) - 1\)/.test(code), '默认对比没有取最新版')
  return '最近两版选择正确'
})

await check('支持中英文版本号与天号（v2 / 版本2 / 第二版 / 第二天）', () => {
  const code = readJava(INSIGHT)
  assert(/String NUM = "\\\\d\+\|\[一二两三四五六七八九十\]\+"/.test(code), '数字词表缺失')
  assert(/VERSION_REF/.test(code) && /DAY_REF/.test(code), '缺少版本/天号正则')
  assert(/private static int numberOf\(String raw\)/.test(code), '缺少中文数字转换')
  assert(/case '二', '两' -> 2/.test(code), '中文数字 2 没有映射')
  return '中英文数字都接得住'
})

await check('版本对比输出增删改/保留与游览交通统计', () => {
  const code = readJava(INSIGHT)
  for (const key of ['added', 'removed', 'changed', 'kept', 'leftVisitMin', 'rightVisitMin',
    'leftTravelMin', 'rightTravelMin', 'days']) {
    assert(new RegExp(`(out|summary)\\.put\\("${key}"`).test(code), `对比结果缺少 ${key}`)
  }
  assert(/compareReply\(leftVersion, rightVersion, diff, leftStats, rightStats\)/.test(code),
    '没有生成可读的对比结论')
  return '结构化结果 + 人话结论齐备'
})

await check('版本列表输出 vN/状态/时间/活动数/最新标记', () => {
  const code = readJava(INSIGHT)
  const block = between(code, 'private Map<String, Object> versionList(', 'private Map<String, Object> versionCompare(')
  for (const key of ['versionNum', 'statusText', 'createdAt', 'activityCount', 'latest']) {
    assert(new RegExp(`"${key}"`).test(block), `版本列表缺少 ${key}`)
  }
  assert(/base\("version_list"\)/.test(block), 'kind 不是 version_list')
  return '列表字段齐备'
})

await check('当天/全程交通读已落库 travel_duration_min，缺失时估算', () => {
  const code = readJava(INSIGHT)
  assert(/travel_duration_min/.test(code), '没有读落库交通时长')
  assert(/transport\.put\("scope", "day"\)/.test(code), '缺少当天交通')
  assert(/transport\.put\("scope", "trip"\)/.test(code), '缺少全程交通')
  assert(/estimateMinutes\(GeoUtils\.distanceKm\(/.test(code), '缺失时长没有按距离估算')
  return '当天/全程/估算路径存在'
})

await check('两地交通走真实路线接口，失败回退估算并标注', () => {
  const code = readJava(INSIGHT)
  assert(/body\.put\("mode", mode\)/.test(code), '路线请求没有 mode')
  assert(/planMapClient\.route\(body\)/.test(code), '没有调用路线接口')
  assert(/planMapClient\.geocode\(body\)/.test(code), '没有地理编码兜底')
  assert(/ALL_MODES = List\.of\("drive", "transit", "walk", "bike"\)/.test(code),
    '默认四种方式不完整')
  assert(/modeResult\(mode, estimateMinutes\(straightKm, mode\)/.test(code), '路线失败没有估算')
  assert(/transport\.put\("estimated", anyEstimated\)/.test(code), '没有汇总估算标记')
  return '路线 + 估算 + 标记齐备'
})

await check('结果都带 kind/chat，且明确不改行程', () => {
  const code = readJava(INSIGHT)
  assert(/out\.put\("kind", kind\)/.test(code), 'base 没有 kind')
  assert(/out\.put\("chat", true\)/.test(code), 'base 没有 chat=true')
  assert(/base\("version_compare"\)/.test(code) && /base\("version_list"\)/.test(code)
    && /base\("transport"\)/.test(code), '三个 kind 不齐')
  return 'kind/chat 一致'
})

// ==================== 后端：接入对话 ====================

await check('本地技能先于意图解析/LLM 对话，避免问题被误判成改稿', () => {
  const code = readJava(CHAT)
  const insightCall = code.indexOf('assistantInsightService.tryAnswer(')
  const parseCall = code.indexOf('parseIntent(trip, message.trim(), history)', insightCall)
  const chatCall = code.indexOf('return chatTurn(tripId, userId, trip, message.trim(), history)', insightCall)
  assert(insightCall > 0, 'TripChatService 没有调用本地技能')
  assert(parseCall > insightCall, '本地技能必须排在意图解析之前')
  assert(chatCall > insightCall, '本地技能必须排在 LLM 对话之前')
  assert(/insight != null && !insight\.isEmpty\(\)/.test(code), '空结果没有被挡掉')
  return '分流顺序正确'
})

await check('技能轮落 applied=false 的助手消息，结构化结果原样进 resultJson', () => {
  const code = readJava(CHAT)
  const block = between(code, 'private TripChatMessage insightTurn(', 'private TripChatMessage chatTurn(')
  assert(/assistant\.setApplied\(false\)/.test(block), '技能轮不能改行程，applied 必须 false')
  assert(/assistant\.setResultJson\(jsonUtils\.toJson\(insight\)\)/.test(block), '结构化结果没有落库')
  assert(/intent\.put\("kind", insight\.get\("kind"\)\)/.test(block), 'intent 没有记录 kind')
  assert(/chatRepository\.insert\(assistant\)/.test(block), '助手消息没有落库')
  return '落库结构与对话轮同构'
})

await check('测试覆盖：技能 9 项 + 对话分流/误判用例', () => {
  const tests = countTests(INSIGHT_TEST)
  assert(tests >= 9, `AssistantInsightServiceTest 只有 ${tests} 个用例`)
  const chatTests = readFileSync(resolve(root, CHAT_TEST), 'utf8')
  assert(/insightAnswerSkipsChat/.test(chatTests), '缺少「技能命中不走 LLM」用例')
  assert(/insightWinsOverMisclassifiedIntent/.test(chatTests), '缺少「LLM 误判 diagnose 仍由技能回答」用例')
  assert(/verify\(planServiceClient, never\(\)\)\.chat/.test(chatTests), '没有断言不调用 LLM')
  return `${tests} 个技能用例 + 分流/误判用例`
})

// ==================== 前端：卡片与文案 ====================

await check('ChatDrawer 解析三类结果并渲染卡片', () => {
  const code = read('components/trip/ChatDrawer.vue')
  for (const fn of ['versionCompareOf', 'versionListOf', 'transportOf']) {
    assert(new RegExp(`function ${fn}\\(msg: TripChatMessage\\)`).test(code), `缺少 ${fn}`)
    assert(new RegExp(`${fn}\\(msg\\)`).test(code), `${fn} 没有被模板使用`)
  }
  assert(/import \{ formatDurationText \} from '@\/utils\/activity'/.test(code), '没有复用时长格式化')
  assert(/kind !== 'version_compare'/.test(code) && /kind !== 'version_list'/.test(code)
    && /kind !== 'transport'/.test(code), 'kind 判断不完整')
  assert(/transport\.\$\{mode\}/.test(code), '交通方式没有走 i18n')
  return '解析/渲染/格式化齐备'
})

await check('试说法包含版本对比与交通耗时', () => {
  const code = read('components/trip/ChatDrawer.vue')
  assert(/对比最近两个版本/.test(code), '试说法缺少版本对比')
  assert(/第二天交通要多久/.test(code), '试说法缺少交通耗时')
  return '两个入口都有'
})

await check('i18n 中英文齐备', () => {
  const zh = JSON.parse(readFileSync(resolve(src, 'i18n/zh-CN.json'), 'utf8'))
  const en = JSON.parse(readFileSync(resolve(src, 'i18n/en-US.json'), 'utf8'))
  const keys = ['compareTitle', 'versionListTitle', 'transportTitle', 'dayShort', 'tripScope',
    'routeScope', 'itemCount', 'latest', 'total', 'estimated', 'noLegs', 'sep',
    'compareHint', 'listHint']
  for (const key of keys) {
    assert(zh.chat?.insight?.[key], `zh-CN 缺少 chat.insight.${key}`)
    assert(en.chat?.insight?.[key], `en-US 缺少 chat.insight.${key}`)
  }
  assert(zh.compare?.status?.added && en.compare?.status?.added, 'compare.status 不可用')
  assert(zh.transport?.drive && en.transport?.drive, 'transport 方式文案不可用')
  return `${keys.length} 个键双语文案齐备`
})

// ==================== 输出 ====================

let failed = 0
for (const r of results) {
  console.log(`${r.ok ? 'PASS' : 'FAIL'}  ${r.name}${r.detail ? `  — ${r.detail}` : ''}`)
  if (!r.ok) failed++
}
console.log(`\n${results.length - failed}/${results.length} checks passed`)
process.exit(failed === 0 ? 0 : 1)
