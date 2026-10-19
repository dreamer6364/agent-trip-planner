#!/usr/bin/env node
/**
 * v1.48.0 校验脚本：加景点「按空闲落位 + 放不下再询问」。
 *
 * 与前几个脚本同一套路，重点拦三类"看起来做了其实没做"：
 *
 *  1) 落位规则：必须真的按空档算，而不是把"放在第 N 天"换了个说法；
 *     放不下时必须<b>先返回询问、不落版本</b>，不能先改再问。
 *  2) 选择链路：替换目标只能来自服务端当时存下的候选；「仍要放入」
 *     必须是用户点出来的 force，不能默认滑过去。
 *  3) 前后端一致：卡片解析的字段、按钮文案、i18n 键与后端返回完全对得上。
 *
 * 用法：node scripts/verify-day-fit.mjs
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

const RULES = 'common-module/src/main/java/com/tripplanner/common/util/DayFitRules.java'
const ALT = 'trip-service/src/main/java/com/tripplanner/trip/service/AlternativeService.java'
const CHAT = 'trip-service/src/main/java/com/tripplanner/trip/service/TripChatService.java'

// ==================== 后端：落位规则 ====================

await check('落位规则是纯规则：窗口/缓冲对齐 DayLoadRules，默认时长 90 分钟', () => {
  const rules = readJava(RULES)
  assert(/WINDOW_START_MIN = 9 \* 60/.test(rules), '舒适窗口不是 09:00 起')
  assert(/WINDOW_END_MIN = 21 \* 60/.test(rules), '舒适窗口不是 21:00 止')
  assert(/TRAVEL_BUFFER_MIN = 30/.test(rules), '路程缓冲没有对齐 30 分钟')
  assert(/DEFAULT_DURATION_MIN = 90/.test(rules), '没说时长时没有 90 分钟默认值')
  assert(/public static Map<String, Object> evaluate/.test(rules), '缺少 evaluate')
  assert(/public static String askText/.test(rules), '缺少 askText')
  assert(/public static String insertLabel/.test(rules), '缺少 insertLabel')
  return '纯函数 + 常量齐备'
})

await check('落位顺序真实存在：空天 → 头段 → 中段空档 → 末尾（不是一律追加）', () => {
  const rules = readJava(RULES)
  const empty = rules.indexOf('out.put("kind", "empty")')
  const head = rules.indexOf('return fits(out, "head"')
  const mid = rules.indexOf('return fits(out, "mid"')
  const tail = rules.indexOf('return fits(out, "tail"')
  assert(empty > 0 && head > empty && mid > head && tail > mid,
    '四类落点的判定顺序不对 —— 必须先找空档再考虑末尾')
  assert(/return fits\(out, "head", 0, WINDOW_START\)/.test(rules), '头段位置/开始时间不对')
  assert(/return fits\(out, "mid", i \+ 1, gapStart\)/.test(rules), '中段插入位置应为"后一项之前"')
  assert(/return fits\(out, "tail", acts\.size\(\), tailStart\)/.test(rules), '末尾位置应为当天最后')
  return '四类落点顺序正确'
})

await check('中段空档把真实路程算进去（不是拿时长硬凑）', () => {
  const rules = readJava(RULES)
  assert(/plusMinutes\(travelOf\(acts\.get\(i\)\)\)/.test(rules),
    '中段空档起点没有叠加前一项的路程')
  assert(/minutesBetween\(gapStart, spans\.get\(i \+ 1\)\[0\]\) >= dur \+ TRAVEL_BUFFER_MIN/.test(rules),
    '空档是否够大没有算「新活动时长 + 缓冲」')
  return '路程与缓冲都参与判定'
})

await check('末尾只在 21:00 前放得下才算（超舒适上限不硬塞）', () => {
  const rules = readJava(RULES)
  assert(/minutesBetween\(tailStart, WINDOW_END\) >= dur/.test(rules),
    '末尾接续没有检查是否越过 21:00')
  return '末尾受舒适上限约束'
})

await check('老数据没有时间字段时退回接末尾，不打扰用户', () => {
  const rules = readJava(RULES)
  assert(/if \(!allTimed\)/.test(rules), '没有识别"时间字段缺失"的老数据')
  const fallback = rules.slice(rules.indexOf('if (!allTimed)'), rules.indexOf('// ① 头段'))
  assert(/out\.put\("fits", true\)/.test(fallback), '老数据被当成放不下，会无端打扰用户')
  assert(/"tail"/.test(fallback), '老数据没有退回"接末尾"的旧行为')
  return '老数据静默兼容'
})

await check('放不下时给出可替换候选：餐次/赶路/住宿不换，最多 3 个，先换代价小的', () => {
  const rules = readJava(RULES)
  assert(/MAX_REPLACE_CANDIDATES = 3/.test(rules), '候选没有上限 3 个')
  assert(/List\.of\("meal", "transit", "stay"\)/.test(rules), '餐次/赶路/住宿没有被排除')
  assert(/out\.size\(\) >= MAX_REPLACE_CANDIDATES/.test(rules), '候选数量没有被截断')
  assert(/comparingInt\(DayFitRules::priorityRank\)\s*\.thenComparingInt\(DayFitRules::durationOf\)/.test(rules),
    '候选没有按"可选项优先、同级别短的优先"排序')
  return '候选可控且可解释'
})

await check('询问文案本身就是下一步操作（不拼"换个说法"）', () => {
  const rules = readJava(RULES)
  assert(/可以替换一个安排，或直接仍要放入/.test(rules), 'askText 没告诉用户两个选项')
  assert(/仍要放入第 /.test(rules) && /会排到 /.test(rules), 'insertLabel 没有预告落点后果')
  const chat = readJava(CHAT)
  assert(/needFitDecision/.test(chat) && /Boolean\.TRUE\.equals\(applied\.get\("needChoice"\)\)/.test(chat),
    'buildReply 的询问分支丢失（needFitDecision 会被拼上"换个说法"）')
  return '文案可操作'
})

// ==================== 后端：落地与选择 ====================

await check('落地侧先判空档：放不下直接返回询问，且发生在 commitVersion 之前', () => {
  const alt = readJava(ALT)
  const def = alt.indexOf('private Map<String, Object> addByCommand(')
  assert(def >= 0, '找不到 addByCommand 定义')
  const end = alt.indexOf('private static Map<String, Object> fitDecision(', def)
  assert(end > def, '找不到 addByCommand 的结束边界')
  const body = alt.slice(def, end)
  const gate = body.indexOf('if (!force && !Boolean.TRUE.equals(fit.get("fits")))')
  const commit = body.indexOf('commitVersion(')
  assert(gate > 0, 'addByCommand 没有 fit 闸门')
  assert(commit > gate, '闸门必须在落库之前 —— 先改再问等于没问')
  assert(/return fitDecision\(trip, cmd, day, duration, fit\)/.test(body), '闸门没有走询问结果')
  const commits = body.split('commitVersion(').length - 1
  assert(commits === 1, `正常落地与询问路径应只有一个 commitVersion，实际 ${commits} 个`)
  return '询问不落版本'
})

await check('「仍要放入」才允许接末尾（force 是用户点出来的，不是默认值）', () => {
  const alt = readJava(ALT)
  assert(/boolean force = Boolean\.TRUE\.equals\(cmd\.getForce\(\)\)/.test(alt),
    'force 没有读取用户选择')
  assert(/int position = force \? dayActs\.size\(\) : \(\(Number\) fit\.get\("position"\)\)\.intValue\(\)/.test(alt),
    'force 与非 force 的落位没有区分')
  assert(/String start = force \? nextStartAfter\(activities, day\) : String\.valueOf\(fit\.get\("start"\)\)/.test(alt),
    'force 与非 force 的开始时间没有区分')
  return 'force 非默认'
})

await check('正常落地如实告知落点（第几天几点），并返回 day/placedStart/dayEnd', () => {
  const alt = readJava(ALT)
  assert(/放在第 " \+ day \+ " 天 " \+ placedStart/.test(alt), '摘要里没有落点')
  assert(/result\.put\("placedStart", placedStart\)/.test(alt), '结果里没有实际开始时间')
  assert(/result\.put\("dayEnd", dayEndClock\(activities, day\)\)/.test(alt), '结果里没有当天结束时间')
  assert(/private static String dayEndClock\(/.test(alt), '缺少 dayEndClock 计算')
  assert(/private static int dayInsertIndex\(/.test(alt), '缺少当天插入位置换算')
  return '落点可见'
})

await check('落位后重排 seq（前端按 seq 渲染，中间项不能显示到末尾）', () => {
  const alt = readJava(ALT)
  const def = alt.indexOf('private Map<String, Object> addByCommand(')
  const end = alt.indexOf('private static Map<String, Object> fitDecision(', def)
  assert(def >= 0 && end > def, '找不到 addByCommand 方法边界')
  const body = alt.slice(def, end)
  const insert = body.indexOf('resequenceDayByTravel(activities, insertAt)')
  const renumber = body.indexOf('resequenceSeq(activities)')
  assert(insert > 0, '插入后没有按真实路程顺延')
  assert(renumber > insert, '插入后没有重排 seq —— 前端会把新活动显示到当天末尾')
  const helper = alt.slice(alt.indexOf('private static void resequenceSeq('))
  assert(/put\("seq", i \+ 1\)/.test(helper), 'resequenceSeq 没有按列表顺序编号 1..N')
  assert(!/maxSeq\(activities\) \+ 1/.test(body), '新增活动仍在用"全表最大 seq"（会掉到当天末尾）')
  return 'seq 跟随落位'
})

await check('询问结果带齐重新落地所需信息（点选路径没有原始坐标）', () => {
  const alt = readJava(ALT)
  const def = alt.indexOf('private static Map<String, Object> fitDecision(')
  const end = alt.indexOf('private Map<String, Object> retimeByCommand(', def)
  assert(def >= 0 && end > def, '找不到 fitDecision 方法边界')
  const body = alt.slice(def, end)
  for (const key of ['needFitDecision', 'day', 'newName', 'durationMin', 'lat', 'lng',
    'replaceCandidates', 'insertLabel', 'message']) {
    assert(new RegExp(`"${key}"`).test(body), `dayFit/结果缺少 ${key}`)
  }
  assert(/dayFit\.put\("dayEnd"/.test(body), 'dayFit 缺少 dayEnd（询问文案要用）')
  assert(!/commitVersion\(/.test(body), '询问结果里出现了落库调用')
  return 'dayFit 自包含'
})

await check('新增了 /fit-choice 端点，写权限 + 独立 DTO', () => {
  const ctl = readJava('trip-service/src/main/java/com/tripplanner/trip/controller/TripChatController.java')
  assert(/@PostMapping\("\/\{tripId\}\/chat\/\{messageId\}\/fit-choice"\)/.test(ctl),
    '缺少 fit-choice 端点')
  const endpoint = ctl.slice(ctl.indexOf('/fit-choice'))
  assert(/trip:write/.test(endpoint), '端点没有写权限')
  assert(/FitChoiceRequest/.test(endpoint), '端点未接收 FitChoiceRequest')
  const dto = readJava('trip-service/src/main/java/com/tripplanner/trip/dto/request/FitChoiceRequest.java')
  assert(/private String choice/.test(dto) && /private String targetName/.test(dto),
    'DTO 字段不是"选择本身"（choice/targetName）')
  return '端点与权限齐备'
})

await check('选择只能落在服务端存的候选上；「仍要放入」必须显式 force', () => {
  const chat = readJava(CHAT)
  const def = chat.indexOf('public TripChatMessage fitChoice(')
  const end = chat.indexOf('private Map<String, Object> dayFitOf(', def)
  assert(def >= 0 && end > def, '找不到 fitChoice 方法边界')
  const body = chat.slice(def, end)
  assert(/chatRepository\.selectById\(messageId\)/.test(body), '没有回读待处理的助手消息')
  assert(/"assistant"\.equals\(pending\.getRole\(\)\)/.test(body), '没有校验消息角色')
  assert(/findReplaceCandidate\(dayFit, pick\.getTargetName\(\)\)/.test(body),
    '替换目标没有走服务端候选校验')
  assert(/这个替换对象已经不在候选里/.test(body), '候选不匹配时没有明确拒绝')
  assert(/cmd\.setForce\(true\)/.test(body), '「仍要放入」没有设置 force')
  assert(/cmd\.setLat\(numOf\(dayFit\.get\("lat"\)\)\)/.test(body), '重新落地丢了坐标')
  return '候选白名单 + 显式 force'
})

await check('超舒适上限如实提醒；点选回复不重复"第 N 天"', () => {
  const chat = readJava(CHAT)
  assert(/private static boolean isPastWindow/.test(chat), '缺少是否越过 21:00 的判断')
  assert(/超过 21:00 的舒适上限/.test(chat), '插入超窗时没有如实告知')
  assert(/base\.contains\(dayMark\)/.test(chat),
    '落地摘要已带落点时回复仍会重复"第 N 天"')
  assert(/这天安排最松/.test(chat), '点选回复没有解释为什么挑这天')
  return '文案去重且如实'
})

// ==================== 前端 ====================

await check('前端 API 打到 /fit-choice（不另造一套落地接口）', () => {
  const api = read('api/trip.ts')
  assert(/chooseChatFit\(/.test(api), 'trip.ts 缺少 chooseChatFit')
  assert(/`\/api\/trips\/\$\{id\}\/chat\/\$\{messageId\}\/fit-choice`/.test(api),
    '请求路径不是 fit-choice')
  const fn = api.slice(api.indexOf('chooseChatFit('))
  assert(/timeout: 300000/.test(fn), '选择请求没有长超时（落地包含解析/路线重算）')
  return '路径与超时正确'
})

await check('抽屉卡片：解析 dayFit、用 shouldShowCards、防连点、点击走 scope.run', () => {
  const drawer = read('components/trip/ChatDrawer.vue')
  assert(/function fitDecisionOf\(/.test(drawer), '缺少 fitDecisionOf 解析')
  assert(/parsed\.needFitDecision !== true/.test(drawer), '没有以 needFitDecision 作为卡片开关')
  assert(/fitDecisionOf\(msg\)\?\.replaceCandidates/.test(drawer), '卡片没有渲染替换候选')
  assert(/choice: 'replace', targetName: c\.name/.test(drawer), '替换按钮没有带目标名')
  assert(/choice: 'insert'/.test(drawer), '缺少「仍要放入」按钮')
  assert(/const fittingId = ref<string \| null>\(null\)/.test(drawer), '缺少防连点状态')
  assert(/scope\.run\(\s*\(\) => tripApi\.chooseChatFit/.test(drawer), '选择没有走 scope.run')
  const cardStart = drawer.indexOf('<!-- 「放不下」决策卡片')
  const card = drawer.slice(cardStart, drawer.indexOf('落地结果', cardStart))
  assert(/shouldShowCards\(msg, index\)/.test(card), '卡片没有和"选过就收起"共用同一判据')
  return '卡片链路完整'
})

await check('i18n 双语齐备（chat.fitAsk）', () => {
  const zh = JSON.parse(readFileSync(resolve(src, 'i18n/zh-CN.json'), 'utf8'))
  const en = JSON.parse(readFileSync(resolve(src, 'i18n/en-US.json'), 'utf8'))
  assert(zh?.chat?.fitAsk, 'zh-CN 缺少 chat.fitAsk')
  assert(en?.chat?.fitAsk, 'en-US 缺少 chat.fitAsk')
  return 'fitAsk 双语齐备'
})

// ==================== 测试可见性 ====================

await check('落位规则/落地/询问三层都有测试（规则 9、落地 4、询问 8）', () => {
  const rules = countTests('common-module/src/test/java/com/tripplanner/common/util/DayFitRulesTest.java')
  const landing = countTests('trip-service/src/test/java/com/tripplanner/trip/service/AddFitPlacementTest.java')
  const ask = countTests('trip-service/src/test/java/com/tripplanner/trip/service/TripChatFitDecisionTest.java')
  assert(rules >= 9, `DayFitRulesTest 只有 ${rules} 个用例`)
  assert(landing >= 4, `AddFitPlacementTest 只有 ${landing} 个用例`)
  assert(ask >= 8, `TripChatFitDecisionTest 只有 ${ask} 个用例`)
  return `规则 ${rules} / 落地 ${landing} / 询问 ${ask}`
})

await check('规则层不碰数据库/Spring（否则"纯规则"无法穷举验证）', () => {
  const rules = readJava(RULES)
  assert(!/Repository|Autowired|jdbc|MyBatis|@Service/.test(rules),
    'DayFitRules 混入了基础设施依赖')
  return '规则层无副作用'
})

// ---------- 汇总 ----------
const failed = results.filter((r) => !r.ok)
console.log('\nv1.48.0 · 加景点智能落位与替换询问 校验\n' + '='.repeat(64))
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
