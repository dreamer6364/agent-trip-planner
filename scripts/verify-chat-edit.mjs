#!/usr/bin/env node
/**
 * v1.41.0 校验脚本：功能 2「规划后对话改稿」。
 *
 * 沿用功能 1 的两段式写法：
 *
 *  1) **契约测试（跨服务）**：确认链路每一环都真实接上了 ——
 *     plan-service 有解析端点、trip-service 有对话端点、落地走唯一出口、
 *     聊天记录表有幂等迁移、前端抽屉真的挂在详情页上且用了 TaskScope。
 *     这些"两头对不对得上"的问题，单看任何一个服务的单测都发现不了。
 *  2) **反向契约**：专门拦"看起来做了其实没做"的写法 ——
 *     比如降级分支被 `false &&` 短路、卸载后仍写状态、迁移脚本不幂等。
 *
 * 用法：node scripts/verify-chat-edit.mjs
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

// ==================== 后端：链路每一环 ====================

await check('plan-service 提供了 POST /api/agent/parse-edit-intent（前端调的不是空气）', () => {
  const ctl = readJava('plan-service/src/main/java/com/tripplanner/plan/controller/AgentController.java')
  assert(/@PostMapping\("\/parse-edit-intent"\)/.test(ctl), '缺少 parse-edit-intent 端点')
  assert(/EditIntentRequest/.test(ctl), '端点未接收 EditIntentRequest')
  return '解析端点存在'
})

await check('意图解析有离线兜底（LLM 挂了也要能改稿，不能整个功能消失）', () => {
  const svc = readJava('plan-service/src/main/java/com/tripplanner/plan/agent/edit/IntentParserService.java')
  assert(/EditIntentRules\.parse\(request\)/.test(svc), 'LLM 失败后没有走规则兜底')
  assert(/setFallback\(true\)/.test(svc), '兜底结果未如实标记 fallback')
  const rules = readJava('plan-service/src/main/java/com/tripplanner/plan/agent/edit/EditIntentRules.java')
  // 四类动作都得有规则覆盖，缺一类用户就会觉得功能不完整
  for (const kw of ['换成', '去掉', '加', '太赶']) {
    assert(rules.includes(kw), `规则兜底缺少「${kw}」这类说法的覆盖`)
  }
  return '四类动作均有规则兜底'
})

await check('解析失败不臆造动作：返回空意图让调用方提示用户，而不是猜一个去硬改', () => {
  const rules = readJava('plan-service/src/main/java/com/tripplanner/plan/agent/edit/EditIntentRules.java')
  assert(/fromJson[\s\S]{0,800}?return null/.test(rules),
    'LLM 输出不合法时应返回 null 让调用方走兜底，而不是原样往下传')
  // 白名单随功能扩展：v1.43.0 加 diagnose，v1.50.0 补 transport + swap，
  // v1.51.0 加 move/shift/undo，判据不能再写死成最初的五类
  assert(/List\.of\("replace", "remove", "add", "retime",\s*"diagnose", "transport", "swap",\s*"move", "shift", "undo"\)\.contains/.test(rules),
    '未校验动作是否在白名单之内（未知动作会流到落地侧）')
  return '未知动作不会流到落地侧'
})

await check('trip-service 暴露了对话端点，且读写权限分开', () => {
  const ctl = readJava('trip-service/src/main/java/com/tripplanner/trip/controller/TripChatController.java')
  assert(/@PostMapping\("\/\{tripId\}\/chat"\)/.test(ctl), '缺少发送端点')
  assert(/@GetMapping\("\/\{tripId\}\/chat"\)/.test(ctl), '缺少历史端点')
  assert(/trip:write/.test(ctl) && /trip:read/.test(ctl), '读写权限未分开')
  return '端点与权限齐备'
})

await check('用户的话先落库再解析（解析挂了也不能让说过的话消失）', () => {
  const svc = readJava('trip-service/src/main/java/com/tripplanner/trip/service/TripChatService.java')
  const insertUser = svc.indexOf('setRole("user")')
  const parseCall = svc.indexOf('parseIntent(trip')
  assert(insertUser > 0 && parseCall > insertUser,
    '用户消息必须先于解析落库 —— 否则解析抛异常时这句话就凭空消失了')
  assert(/catch \(Exception e\)/.test(svc), '解析/落地的异常没有被兜住')
  return '先落库后解析'
})

await check('四类动作共用唯一落库出口（避免"改完忘了重建 routes"这类漏项）', () => {
  const alt = readJava('trip-service/src/main/java/com/tripplanner/trip/service/AlternativeService.java')
  assert(/applyEditIntent\(String tripId, String userId, ItineraryEditCommand/.test(alt),
    '缺少统一的意图落地入口')
  // 唯一出口：commitVersion 里必然重建 routes，任何动作想落版本都得经过它
  const commit = alt.slice(alt.indexOf('private Map<String, Object> commitVersion'))
  assert(/buildRoutesFromActivities\(activities\)/.test(commit),
    '唯一出口里没有重建 routes（改完行程路线会停留在旧版）')
  assert(/versionRepository\.insert\(newVersion\)/.test(commit), '唯一出口没有落库')
  // 四类分支都回到 commitVersion 或复用 replaceActivity，没有各自另写一套。
  // 必须定位到**方法定义**（`private Map<String, Object> xxx(`）——
  // 用 `indexOf(fn)` 取到的第一个出现点是 switch 里的调用，其后的定长窗口
  // 只是碰巧覆盖到出口，源码一有增删就变成假红/假绿（这次就是这么暴露的）
  for (const fn of ['removeByCommand', 'addByCommand', 'retimeByCommand']) {
    const def = alt.indexOf('private Map<String, Object> ' + fn + '(')
    assert(def >= 0, `找不到 ${fn} 的方法定义`)
    const body = alt.slice(def, def + 4000)
    assert(/commitVersion\(/.test(body), `${fn} 没有走统一出口`)
  }
  return '唯一出口覆盖了全部动作'
})

await check('swap 动作端到端接通（解析侧认得、落地侧有分支、走统一出口）', () => {
  // v1.50.0：没有 swap 动作时，「交换 A 和 B 的位置」被 LLM 判成 replace，
  // 一条真活动被静默换成另一条的重复副本 —— 链路任何一环缺了都会复发
  const rules = readJava('plan-service/src/main/java/com/tripplanner/plan/agent/edit/EditIntentRules.java')
  assert(rules.includes('"swap"'), '解析侧白名单/prompt 没写 swap')
  assert(/swapNames/.test(rules), '解析侧没有交换说法的规则')
  const svc = readJava('plan-service/src/main/java/com/tripplanner/plan/agent/edit/IntentParserService.java')
  assert(/swapMisreadAsReplace/.test(svc), 'LLM 把交换判成 replace 时没有守卫')
  const alt = readJava('trip-service/src/main/java/com/tripplanner/trip/service/AlternativeService.java')
  assert(/case "swap" -> swapByCommand/.test(alt), 'applyEditIntent 没分派 swap')
  const def = alt.indexOf('private Map<String, Object> swapByCommand(')
  assert(def >= 0, '找不到 swapByCommand 的方法定义')
  assert(/commitVersion\(/.test(alt.slice(def, def + 4000)), 'swapByCommand 没有走统一出口')
  return 'swap 链路齐全'
})

await check('move/shift/undo 动作端到端接通（解析侧认得、守卫拦误判、落地侧走统一出口）', () => {
  // v1.51.0：以前「把颐和园挪到第三天」被判 retime（要求给时长）而失败，
  // 「故宫提前半小时」被当成"游览时长改成 30 分钟"，「恢复到 v3」被 LLM 猜成 remove
  const rules = readJava('plan-service/src/main/java/com/tripplanner/plan/agent/edit/EditIntentRules.java')
  for (const kw of ['"move"', '"shift"', '"undo"', 'sourceDay', 'shiftMin', 'versionNum']) {
    assert(rules.includes(kw), `解析侧白名单/prompt 没写 ${kw}`)
  }
  const svc = readJava('plan-service/src/main/java/com/tripplanner/plan/agent/edit/IntentParserService.java')
  for (const guard of ['undoMisreadAsEdit', 'moveMisreadAsEdit', 'shiftMisreadAsRetime']) {
    assert(svc.includes(guard), `缺少守卫 ${guard}`)
  }
  const alt = readJava('trip-service/src/main/java/com/tripplanner/trip/service/AlternativeService.java')
  for (const action of ['move', 'shift', 'undo']) {
    assert(alt.includes(`case "${action}" ->`), `applyEditIntent 没分派 ${action}`)
  }
  for (const fn of ['moveByCommand', 'shiftByCommand', 'undoByCommand']) {
    const def = alt.indexOf('private Map<String, Object> ' + fn + '(')
    assert(def >= 0, `找不到 ${fn} 的方法定义`)
  }
  const undoDef = alt.indexOf('private Map<String, Object> undoByCommand(')
  assert(/commitVersion\(/.test(alt.slice(undoDef, undoDef + 4000)), 'undoByCommand 没有走统一出口')
  return 'move/shift/undo 链路齐全'
})

await check('调时长不接受"太赶"这种没给时长的说法（拒绝瞎猜）', () => {
  const alt = readJava('trip-service/src/main/java/com/tripplanner/trip/service/AlternativeService.java')
  const body = alt.slice(alt.indexOf('private Map<String, Object> retimeByCommand'))
  // 判据写成「== null || … <= 0」而不是精确匹配整行：中间可能带 cmd. 前缀，
  // 精确匹配会让"断言写错"伪装成"实现写错"
  assert(/getDurationMin\(\)\s*==\s*null\s*\|\|[^;{]*getDurationMin\(\)\s*<=\s*0/.test(body),
    '没有时长就落地 = 自己编一个比例去改行程，必须拦住')
  return '没给时长就拒绝'
})

await check('聊天记录表迁移是幂等的（全新库与存量库都能重复执行）', () => {
  const path = resolve(root, 'init-sql/05_migration_20261016.sql')
  assert(existsSync(path), '缺少 05_migration_20261016.sql')
  const sql = readFileSync(path, 'utf8')
  assert(/CREATE TABLE IF NOT EXISTS `trip_chat_messages`/.test(sql), '建表不幂等')
  assert(/information_schema/.test(sql), '索引/外键没有 information_schema 守卫')
  // 加外键前必须清孤儿行，否则存量库会 ERROR 1452 中断初始化
  assert(/DELETE FROM `trip_chat_messages`/.test(sql), '加外键前没有清理孤儿行')
  // UNIQUE 本身就是索引，另建同列 INDEX 是浪费（ISSUE-054）
  assert(!/CREATE INDEX[^;]*`trip_id`\s*\)/.test(sql),
    '给 trip_id 单独建了索引，与复合索引最左前缀重复')
  return '幂等且无冗余索引'
})

// ==================== 前端 ====================

await check('对话抽屉已挂到行程详情页上（功能可达）', () => {
  const page = read('views/TripDetailPage.vue')
  assert(/import ChatDrawer from/.test(page), '详情页未引入 ChatDrawer')
  assert(/<ChatDrawer/.test(page), '详情页未挂载 ChatDrawer')
  assert(/:trip-id="tripId"/.test(page), '未把 tripId 传给抽屉')
  return '已集成'
})

await check('改稿落地后必须刷新行程（否则用户看到的是改之前那一版）', () => {
  const page = read('views/TripDetailPage.vue')
  const handler = page.slice(page.indexOf('function handleChatApplied'))
  assert(/tripStore\.fetchTrip\(/.test(handler), '落地后没有重新拉行程')
  assert(/loadVersions\(\)/.test(handler), '落地后没有刷新版本列表')
  assert(/@applied="handleChatApplied"/.test(page), '抽屉的 applied 事件没人接')
  return '落地即刷新'
})

await check('抽屉用了 TaskScope 并在卸载时释放（拦"卸载后写状态/弹 toast"）', () => {
  const drawer = read('components/trip/ChatDrawer.vue')
  assert(/createTaskScope\(\)/.test(drawer), '抽屉没有用 TaskScope')
  assert(/onUnmounted\(\(\) => \{?\s*scope\.dispose\(\)/.test(drawer), '卸载时没有释放作用域')
  // 发请求必须走 scope.run，直接 await 就是漏了判活
  assert(/scope\.run\(\(\) => tripApi\.sendChatMessage/.test(drawer), '发送请求没有走 scope.run')
  assert(/scope\.run\(\(\) => tripApi\.getChatHistory/.test(drawer), '加载历史没有走 scope.run')
  return '异步全部收口'
})

await check('发送失败也要给用户一个交代（不能发出去毫无反应）', () => {
  const drawer = read('components/trip/ChatDrawer.vue')
  const sendFn = drawer.slice(drawer.indexOf('async function send()'))
  assert(/onError/.test(sendFn), '发送没有错误处理分支')
  assert(/sendFailed/.test(sendFn), '失败时没有提示文案')
  // 反向契约：onError 分支不能被短路掉
  const lines = sendFn.split('\n').filter((l) => /onError/.test(l))
  const alive = lines.filter((l) => !/^\s*\/\//.test(l) && !/false\s*&&/.test(l))
  assert(alive.length > 0, `onError 分支被短路或注释掉了：${lines.join(' | ')}`)
  return '失败可见'
})

await check('i18n 双语齐备（抽屉用到的每个键都要有中英两版）', () => {
  const zh = JSON.parse(readFileSync(resolve(src, 'i18n/zh-CN.json'), 'utf8'))
  const en = JSON.parse(readFileSync(resolve(src, 'i18n/en-US.json'), 'utf8'))
  const need = ['open', 'title', 'subtitle', 'loading', 'empty', 'trySaying',
    'placeholder', 'send', 'sending', 'sendFailed', 'notApplied', 'appliedToast']
  for (const k of need) {
    assert(zh?.chat?.[k] !== undefined, `zh-CN 缺少 chat.${k}`)
    assert(en?.chat?.[k] !== undefined, `en-US 缺少 chat.${k}`)
  }
  return `${need.length} 个键双语齐备`
})

// ---------- 汇总 ----------
const failed = results.filter((r) => !r.ok)
console.log('\nv1.41.0 · 规划后对话改稿（功能2）校验\n' + '='.repeat(64))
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
