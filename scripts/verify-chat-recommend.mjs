#!/usr/bin/env node
/**
 * v1.42.0 校验脚本：功能 2A「地点推荐」。
 *
 * 沿用两段式写法：
 *
 *  1) **契约测试（跨服务）**：确认「泛指词 → 候选 → 点选落地」这条链路的每一环
 *     都真实接上了 —— 判定规则是单一来源、解析层会标 needChoice、落地侧有硬闸门、
 *     plan-service 有推荐端点、trip-service 有点选端点、前端有卡片且点了真的发请求。
 *  2) **反向契约**：专门拦"看起来做了其实没做"的写法 ——
 *     比如闸门被 `false &&` 短路、兜底级被跳过、点选请求没走 scope.run。
 *
 * 为什么这些必须跨服务看：硬闸门在 trip-service、判定规则在 common-module、
 * 候选来自 plan-service，任何一环没接上，现象都是"用户说了话但行程没变"，
 * 单看任何一个服务的单测都发现不了。
 *
 * 用法：node scripts/verify-chat-recommend.mjs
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

// ==================== 1. 判定规则：单一来源 ====================

await check('泛指判定放在 common-module（两个服务共用同一份判据，不各抄一遍）', () => {
  const p = resolve(root, 'common-module/src/main/java/com/tripplanner/common/util/PlacePhraseRules.java')
  assert(existsSync(p), 'common-module 下没有 PlacePhraseRules')
  const rules = readJava('common-module/src/main/java/com/tripplanner/common/util/PlacePhraseRules.java')
  assert(/public static boolean isVague\(/.test(rules), '缺少 isVague 判定入口')
  assert(/public static String searchKeyword\(/.test(rules), '缺少 searchKeyword 抽取入口')
  return '单一来源就位'
})

await check('两个服务都引用同一份判据（没有本地副本）', () => {
  const plan = readJava('plan-service/src/main/java/com/tripplanner/plan/agent/edit/IntentParserService.java')
  const trip = readJava('trip-service/src/main/java/com/tripplanner/trip/service/AlternativeService.java')
  assert(/import com\.tripplanner\.common\.util\.PlacePhraseRules/.test(plan),
    'plan-service 没有引用公共判据')
  assert(/import com\.tripplanner\.common\.util\.PlacePhraseRules/.test(trip),
    'trip-service 没有引用公共判据')
  // 本地副本判据：出现自定义的 vague/isGeneric 之类的方法定义就是抄了一份
  assert(!/private static boolean (isVague|looksVague|isGeneric)\(/.test(plan),
    'plan-service 里出现了本地副本的判定方法')
  assert(!/private static boolean (isVague|looksVague|isGeneric)\(/.test(trip),
    'trip-service 里出现了本地副本的判定方法')
  return '两处共用，无副本'
})

// ==================== 2. 解析层：标 needChoice ====================

await check('解析层在唯一出口标记 needChoice（LLM 与规则兜底两条路都覆盖）', () => {
  const svc = readJava('plan-service/src/main/java/com/tripplanner/plan/agent/edit/IntentParserService.java')
  assert(/setNeedChoice\(true\)/.test(svc), '没有设置 needChoice')
  // 唯一出口判据：parse 只调 resolve，resolve 里 LLM 路径与兜底路径都从同一个出口出去。
  // v1.45.0 起出口收敛成"一个 return"（原先两条 return 各标一次，谁加新逻辑都容易漏一条）
  assert(/return resolve\(callLlm\(request\), request\)/.test(svc),
    'parse 没有把 LLM 结果交给统一的 resolve 出口')
  assert(/EditIntent resolve\(/.test(svc), '缺少统一出口方法 resolve')
  // 本脚本没有 bodyOf，就地取 resolve 的方法体（先归一 CRLF，
  // 否则 `\n    }\n` 永远匹配不上 —— EditIntentRules.java 就是 CRLF）
  const flat = svc.replace(/\r\n/g, '\n')
  const start = flat.indexOf('EditIntent resolve(EditIntent llmIntent')
  assert(start >= 0, '找不到 resolve 方法')
  const end = flat.indexOf('\n    }\n', start)
  assert(end > start, 'resolve 方法体没有正常收尾')
  const resolveBody = flat.slice(start, end)
  const exits = resolveBody.split('\n').filter((l) => /^\s*return /.test(l))
  assert(exits.length === 1, `resolve 有 ${exits.length} 个出口，needChoice 会漏掉一条路径`)
  assert(/markNeedChoice\(/.test(exits[0]), '唯一出口没有过 needChoice 标记')
  assert(/resolveAnaphora\(/.test(exits[0]), '唯一出口没有做指代补全（LLM 给的「它」会流到落地侧）')
  // LLM 半成品必须走兜底：只判非空不够，抖动时会拿到"有 action 缺 newName"的结果
  assert(/llmIntent != null && llmIntent\.isComplete\(\)/.test(svc),
    'resolve 没有要求 LLM 结果完整，半成品会被直接采用导致整轮改稿失败')
  // 只认 add/replace：remove/retime 不写新地名，不该弹候选
  const gate = svc.slice(svc.indexOf('private static EditIntent markNeedChoice('))
  assert(/"add"\.equals\(action\)/.test(gate) && /"replace"\.equals\(action\)/.test(gate),
    '标记范围应只含 add/replace')
  return '统一出口覆盖两条路径'
})

await check('EditIntent 带上了 needChoice / placeQuery 字段', () => {
  const dto = readJava('plan-service/src/main/java/com/tripplanner/plan/dto/response/EditIntent.java')
  assert(/private boolean needChoice;/.test(dto), '缺少 needChoice 字段')
  assert(/private String placeQuery;/.test(dto), '缺少 placeQuery 字段')
  return '字段齐备'
})

// ==================== 3. 落地侧：硬闸门 ====================

await check('落地侧有硬闸门，且放在唯一入口（四类动作都过它）', () => {
  const svc = readJava('trip-service/src/main/java/com/tripplanner/trip/service/AlternativeService.java')
  const entry = svc.slice(svc.indexOf('public Map<String, Object> applyEditIntent('))
  assert(/vagueNameGate\(cmd, trip\)/.test(entry),
    '唯一入口 applyEditIntent 里没有调用硬闸门')
  // 闸门必须真的判定，不能是空壳
  const gate = svc.slice(svc.indexOf('private Map<String, Object> vagueNameGate('))
  assert(/PlacePhraseRules\.isVague\(/.test(gate), '闸门没有调用公共判定')
  assert(/"needChoice", true/.test(gate), '闸门未标记 needChoice，上层不知道要去拉候选')
  return '闸门在唯一入口'
})

await check('硬闸门没有被 false && 短路（拦不住就等于没有）', () => {
  const svc = readJava('trip-service/src/main/java/com/tripplanner/trip/service/AlternativeService.java')
  const lines = svc.split('\n').filter((l) => /vagueNameGate\(cmd, trip\)/.test(l))
  assert(lines.length > 0, '找不到闸门调用')
  const alive = lines.filter((l) => !/^\s*\/\//.test(l) && !/false\s*&&/.test(l))
  assert(alive.length > 0, `闸门调用被短路或注释掉了：${lines.join(' | ')}`)
  return '闸门有效'
})

await check('闸门不误伤真地名（判据宁可保守）', () => {
  const rules = readJava('common-module/src/main/java/com/tripplanner/common/util/PlacePhraseRules.java')
  // 没有判据的兜底：拿不准必须放行，否则用户说"中山公园"也要被拦一次
  assert(/return false;\s*}\s*$/m.test(rules.split('public static boolean isVague')[1] || ''),
    'isVague 末尾应有"拿不准判具体地名"的兜底 return false')
  return '保守取向'
})

// ==================== 4. plan-service：推荐端点 ====================

await check('plan-service 提供 POST /api/agent/recommend-places', () => {
  const ctl = readJava('plan-service/src/main/java/com/tripplanner/plan/controller/AgentController.java')
  assert(/@PostMapping\("\/recommend-places"\)/.test(ctl), '缺少 recommend-places 端点')
  assert(/placeRecommendService\.recommend\(/.test(ctl), '端点没有调推荐服务')
  return '端点存在'
})

await check('推荐有三级兜底（高德一抖用户也不能什么都看不到）', () => {
  const svc = readJava('plan-service/src/main/java/com/tripplanner/plan/service/PlaceRecommendService.java')
  assert(/searchByCategory\(/.test(svc), '缺少第一级：类别关键词检索')
  assert(/searchCityDiverse\(/.test(svc), '缺少第二级：该城多元热门')
  assert(/ClarifySupport\.builtinLandmarks\(/.test(svc), '缺少第三级：内置地标兜底')
  // 每一级都不能被短路
  for (const kw of ['searchByCategory(', 'searchCityDiverse(', 'builtinLandmarks(']) {
    const line = svc.split('\n').find((l) => l.includes(kw) && !/^\s*\/\//.test(l))
    assert(line !== undefined, `${kw} 的调用行不存在或是注释`)
    assert(!/false\s*&&/.test(line), `${kw} 被 false && 短路了：${line.trim()}`)
  }
  // 检索失败要按空结果处理，不能把推荐失败冒泡成 500
  assert(/catch \(Exception e\)/.test(svc), '推荐没有兜异常，一次检索失败会搞崩整轮对话')
  return '三级兜底齐备'
})

await check('类别检索必须走 searchByCategory（高德大类 types），绝不能再当地名模糊搜', () => {
  const svc = readJava('plan-service/src/main/java/com/tripplanner/plan/service/PlaceRecommendService.java')
  // 线上事故：把「美食」喂给 searchByKeyword，它的单字切片路拿「美」查全城，
  // 再用滑窗编辑距离放行「美骆护肤造型」「美廉美超市」—— 用户要吃的，卡片全是护肤店
  const code = svc.split('\n').filter((l) => !/^\s*\/\//.test(l)).join('\n')
  assert(!/searchByKeyword/.test(code),
    '推荐服务还在调 searchByKeyword：类别需求会被当成地名做模糊匹配')
  const search = readJava('plan-service/src/main/java/com/tripplanner/plan/service/PoiSearchService.java')
  assert(/public List<Map<String, Object>> searchByCategory\(/.test(search), 'PoiSearchService 缺少 searchByCategory')
  assert(/queryByTypes\(/.test(search), 'searchByCategory 没有走高德 types 直查')
  // 类型映射要对齐 PlacePhraseRules 的归一输出（「景点」→「旅游景点」等）
  assert(/"旅游景点"/.test(search) && /"美食"/.test(search),
    'CATEGORY_AMAP_TYPES 的键必须用 PlacePhraseRules 归一后的输出词')
  return '类别归类别、地名归地名'
})

await check('请求句 + LLM 编地名必须被拒（解析唯一出口的守卫）', () => {
  const parser = readJava('plan-service/src/main/java/com/tripplanner/plan/agent/edit/IntentParserService.java')
  // 线上事故：用户说「推荐个老字号涮肉」，LLM 自作主张把已有店名填进 newName 直接 add
  assert(/hallucinatedNameOnRequest\(llmIntent, request\)/.test(parser),
    'resolve() 没有走「请求句 + 编地名」守卫')
  const guard = parser.slice(parser.indexOf('private static boolean hallucinatedNameOnRequest('))
  assert(/PlacePhraseRules\.isRequestSentence\(/.test(guard), '守卫没有判请求句式')
  assert(/raw\.contains\(newName/.test(guard), '守卫没有校验新名字是否出自用户原话')
  // 规则类必须真的有请求句式判据
  const rules = readJava('common-module/src/main/java/com/tripplanner/common/util/PlacePhraseRules.java')
  assert(/public static boolean isRequestSentence\(/.test(rules), 'PlacePhraseRules 缺少 isRequestSentence')
  assert(/"推荐"/.test(rules) && /"帮我找"/.test(rules), '请求句式词表缺失')
  return '编地名进不了行程'
})

await check('兜底来源如实标注（用户有权知道是不是在线检索的结果）', () => {
  const svc = readJava('plan-service/src/main/java/com/tripplanner/plan/service/PlaceRecommendService.java')
  assert(/source = "amap";/.test(svc), '在线结果未标注 amap')
  assert(/source = "builtin";/.test(svc), '兜底结果未标注 builtin')
  // 每个候选也要带自己的来源标记，前端才能逐个说明
  assert(/one\.put\("source", sourceTag\)/.test(svc), '候选条目未标注来源')
  return '来源可辨'
})

// ==================== 5. trip-service：点选端点 ====================

await check('trip-service 提供 POST /{tripId}/chat/{messageId}/choose', () => {
  const ctl = readJava('trip-service/src/main/java/com/tripplanner/trip/controller/TripChatController.java')
  assert(/@PostMapping\("\/\{tripId\}\/chat\/\{messageId\}\/choose"\)/.test(ctl),
    '缺少 choose 端点')
  assert(/RequirePermission\(value = "trip:write"/.test(ctl), 'choose 端点没有权限校验')
  return '端点存在且受权限保护'
})

await check('点选落地复用原意图，只把 newName 换成真实地名', () => {
  const svc = readJava('trip-service/src/main/java/com/tripplanner/trip/service/TripChatService.java')
  assert(/cmd\.setNewName\(choice\.getName\(\)\.trim\(\)\)/.test(svc),
    '点选后没有把 newName 换成用户挑的地点')
  assert(/cmd\.setLat\(choice\.getLat\(\)\)/.test(svc), '候选坐标没有带上，白白多一次地理编码')
  assert(/chatRepository\.selectById\(messageId\)/.test(svc), '点选没有回读原消息里的意图')
  // 用户选了什么必须留痕
  assert(/"选：" \+/.test(svc), '点选没有记录用户选了什么')
  return '复用意图 + 留痕'
})

await check('拉候选失败能降级，不会让整轮对话崩掉', () => {
  const svc = readJava('trip-service/src/main/java/com/tripplanner/trip/service/TripChatService.java')
  const fill = svc.slice(svc.indexOf('private void fillCandidates('))
  assert(/catch \(Exception e\)/.test(fill), 'fillCandidates 没有兜异常')
  assert(/recommendPlaces\(/.test(fill), 'fillCandidates 没有真的去调推荐接口')
  // 兜底之后要给用户可操作的下一步，不能只说"失败了"
  assert(/直接说出想去的名字/.test(fill), '降级文案没有告诉用户下一步怎么做')
  return '降级可用'
})

await check('候选城市逐个试（省级写在前的跨城行程不能整个空掉）', () => {
  const svc = readJava('trip-service/src/main/java/com/tripplanner/trip/service/TripChatService.java')
  assert(/CityOwnershipUtils\.extractCities\(/.test(svc),
    '没有用 extractCities 取全部候选城市，跨城行程只能拿到第一个')
  // 判"找到了没"要用局部标志，不能看 map 里有没有 candidates 键
  // （闸门结果里预置了空 candidates，用键存在性判断会把空列表当成找到了）
  const fill = svc.slice(svc.indexOf('private void fillCandidates('))
  assert(/boolean found = false/.test(fill), '缺少 found 标志')
  assert(/if \(!found\)/.test(fill), '没有按 found 判断降级')
  // 循环必须真的遍历全部候选城市：只匹配"调了 extractCities"是不够的，
  // subList(0,1) 同样调了它却只试第一个 —— 那样跨城行程还是空
  const loopLines = fill.split('\n').filter((l) => /for \(String city/.test(l))
  assert(loopLines.length === 1, `应有一处城市循环，实际 ${loopLines.length} 处`)
  assert(/for \(String city : candidateCities\(trip\)\) \{/.test(loopLines[0]),
    `城市循环没有遍历全部候选城市：${loopLines[0].trim()}`)
  const utils = readJava('common-module/src/main/java/com/tripplanner/common/util/CityOwnershipUtils.java')
  assert(/public static List<String> extractCities\(/.test(utils), 'common-module 缺少 extractCities')
  // extractCity 必须仍是 extractCities 的第一个元素，否则既有调用方行为会漂移
  const ec = utils.slice(utils.indexOf('public static String extractCity('))
  assert(/extractCities\(rawInput\)/.test(ec) && /all\.get\(0\)/.test(ec),
    'extractCity 应实现为取 extractCities 的第一个，而不是另写一套逻辑')
  return '多城市逐个尝试'
})

await check('Feign 客户端声明了 recommend-places', () => {
  const client = readJava('trip-service/src/main/java/com/tripplanner/trip/client/PlanServiceClient.java')
  assert(/@PostMapping\("\/recommend-places"\)/.test(client), '缺少 recommend-places 的 Feign 方法')
  return '客户端接上了'
})

// ==================== 6. 前端：候选卡片 ====================

await check('抽屉渲染候选卡片，点击真的发请求', () => {
  const drawer = read('components/trip/ChatDrawer.vue')
  assert(/candidatesOf\(/.test(drawer), '没有解析候选的逻辑')
  assert(/tripApi\.chooseChatPlace\(/.test(drawer), '点选没有调 choose 接口')
  assert(/chooseChatPlace/.test(read('api/trip.ts')), 'api 层没有 chooseChatPlace')
  // 卡片要点得了：v-for 渲染 + click 绑定
  assert(/v-for="c in candidatesOf\(msg\)"/.test(drawer), '没有遍历渲染候选卡片')
  assert(/@click="choose\(msg, c\)"/.test(drawer), '卡片没有绑定点击')
  // 与 2B 同款教训：只匹配"调了 candidatesOf"拦不住把函数体退化成 `return []`
  const fn = drawer.slice(drawer.indexOf('function candidatesOf('))
  const body = fn.slice(0, fn.indexOf('\n}'))
  assert(/parsed\.candidates/.test(body),
    'candidatesOf 没有真的读 resultJson.candidates，退化成 return [] 时没有任何测试会红')
  return '卡片可点'
})

await check('点选请求走 scope.run（防 ISSUE-050 幽灵任务）', () => {
  const drawer = read('components/trip/ChatDrawer.vue')
  assert(/scope\.run\(\s*\(\) => tripApi\.chooseChatPlace/.test(drawer),
    '点选请求没有走 scope.run')
  // 乐观插入的用户消息也不能绕开作用域：点选同样要判活
  assert(/choosingId/.test(drawer), '没有防连点标记，快速点两张卡会并发落地两次')
  return '异步收口'
})

await check('候选只显示一次（点过之后不再重复给卡片）', () => {
  const drawer = read('components/trip/ChatDrawer.vue')
  // 2A 候选与 2B 建议共用同一个判据（shouldShowCards）：两处口径必须一致，
  // 各写一份必然出现"建议点过了还挂着卡片"这种不对称行为
  assert(/shouldShowCards/.test(drawer), '没有"是否还该显示卡片"的判断')
  assert(/选：/.test(drawer), '没有按"选："前缀识别用户已选过')
  return '不重复打扰'
})

await check('i18n 双语齐备（新键都要有中英两版）', () => {
  const zh = JSON.parse(readFileSync(resolve(src, 'i18n/zh-CN.json'), 'utf8'))
  const en = JSON.parse(readFileSync(resolve(src, 'i18n/en-US.json'), 'utf8'))
  const need = ['pickOne', 'picking']
  for (const k of need) {
    assert(zh?.chat?.[k] !== undefined, `zh-CN 缺少 chat.${k}`)
    assert(en?.chat?.[k] !== undefined, `en-US 缺少 chat.${k}`)
  }
  return `${need.length} 个新键双语齐备`
})

// ---------- 汇总 ----------
const failed = results.filter((r) => !r.ok)
console.log('\nv1.42.0 · 地点推荐（功能2A）校验\n' + '='.repeat(64))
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
