#!/usr/bin/env node
/**
 * 契约守卫：一句话多意图（v1.60.0）。
 *
 * 「第二天太赶了，把故宫删了，再加个咖啡馆」过去只解析出第一个动作。
 * 断在任意一处用户都看到同样的"说了没反应"：
 *   ① 分句吃掉顿号（「把故宫、颐和园删了」被拆成两次删除）
 *   ② 小句没走解析唯一出口（LLM 路径的守卫/指代补全被绕过）
 *   ③ 落地只用第一个意图（后面几句静默丢失）
 *   ④ 待挑候选的步骤没浮到顶层（前端卡片渲染不到）
 * 判据必须断到"代码真的这么写"，只查文本存在拦不住 `if (false && …)` 式退化。
 */
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, resolve } from 'node:path';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
let pass = 0, fail = 0;

function assert(cond, msg) {
  if (cond) { pass++; } else { fail++; console.error('  FAIL ' + msg); }
}

function read(rel) {
  return readFileSync(resolve(root, rel), 'utf8').replace(/\r\n/g, '\n');
}

function bodyOf(src, signature) {
  const i = src.indexOf(signature);
  if (i < 0) return '';
  const open = src.indexOf('{', i);
  let depth = 0;
  for (let j = open; j < src.length; j++) {
    if (src[j] === '{') depth++;
    else if (src[j] === '}') { depth--; if (depth === 0) return src.slice(open, j + 1); }
  }
  return '';
}

try {
  // ==================== plan-service：保守分句 + 唯一出口 ====================
  {
    const splitter = read('plan-service/src/main/java/com/tripplanner/plan/agent/edit/MultiIntentSplitter.java');
    const clause = splitter.match(/Pattern\.compile\("\[,，;；\]"\)/);
    assert(!!clause, '分句只用逗号/分号；顿号不能切（否则「把故宫、颐和园删了」变两次删除）');
    assert(splitter.includes('return out.size() >= 2 ? List.copyOf(out) : List.of();'),
      '不足两个小句时必须退回空列表，让调用方走单意图路径');
    assert(splitter.includes('LEAD.matcher(candidate.trim()).replaceFirst("")'),
      '小句开头的「然后/再/另外」要剥掉，否则名字会被吞进去');
    assert(splitter.includes('CONNECTOR.split(chunk)'),
      '没有逗号时也要按「然后/再/另外」切分，否则「删了故宫再加个天坛」只执行前半句');
    assert(splitter.includes('ENUM.split(piece)'),
      '顿号要作为候选分隔拆开；凑不够两个完整意图时 parseMulti 会整句回退');

    const dto = read('plan-service/src/main/java/com/tripplanner/plan/dto/response/EditIntent.java');
    assert(dto.includes('private List<EditIntent> intents;'), 'EditIntent 缺 intents 字段，多意图传不到落地侧');

    const parser = read('plan-service/src/main/java/com/tripplanner/plan/agent/edit/IntentParserService.java');
    const multi = bodyOf(parser, 'public EditIntent parseMulti(EditIntentRequest request)');
    assert(multi.includes('MultiIntentSplitter.split('), 'parseMulti 没有真的分句');
    assert(multi.includes('parseSegment(request, segment)'),
      '每个候选小句都要经 parseSegment 过滤，半截小句不能占动作名额');
    assert(multi.includes('if (parts.size() < 2)') && multi.includes('return parse(request);'),
      '不足两个完整意图时必须退回原单意图解析，不能改变老行为');
    assert(multi.includes('parts.get(0).copy()') && multi.includes('head.setIntents('),
      '顶层必须是第一个意图的副本再挂 intents；直接用原对象会自引用递归（StackOverflow）');
    const copyBody = bodyOf(dto, 'public EditIntent copy()');
    assert(copyBody.includes('c.setSummary(summary)') && !copyBody.includes('setIntents'),
      'copy() 必须逐字段复制且不复制 intents（否则自引用）');

    const parseSegment = bodyOf(parser,
      'private EditIntent parseSegment(EditIntentRequest request, String segment)');
    assert(parseSegment.includes('resolve(null, segmentRequest(request, segment))'),
      '每个小句都必须过 resolve 唯一出口，否则 LLM 守卫/指代补全会被绕过');
    assert(parseSegment.includes('one.setPlaceQuery(request.getRawInput())'),
      '泛指小句的推荐查询要用整句话，不能用残缺小句');

    const controller = read('plan-service/src/main/java/com/tripplanner/plan/controller/AgentController.java');
    assert(controller.includes('intentParserService.parseMulti(request)'),
      'Controller 还在调单意图 parse，多意图永远到不了 trip-service');
  }

  // ==================== trip-service：顺序落地 + 合成回复 ====================
  {
    const chat = read('trip-service/src/main/java/com/tripplanner/trip/service/TripChatService.java');
    const send = bodyOf(chat, 'public TripChatMessage send(String tripId, String userId, String message)');
    assert(send.includes('intentsOf(intent)') && send.includes('applyMulti('),
      'send 没有把多意图交给顺序落地');

    const applyMulti = bodyOf(chat, 'private TripChatMessage applyMulti(String tripId, String userId, Trip trip,');
    assert(applyMulti.includes('for (Map<String, Object> one : intents)'),
      '没有逐个意图循环，退化成只做第一个');
    assert(!applyMulti.includes('subList(0, 1)'),
      '落地不许截成第一个意图；任意多个请求都要按说的顺序执行');
    assert(applyMulti.includes('applyOne(tripId, userId, cmd)'),
      '多意图必须逐条走落地入口，不能自己改行程');
    assert(applyMulti.includes('steps.add(step)') && applyMulti.includes('agg.put("steps", steps)'),
      '每步结果要留在 resultJson.steps 里，便于复盘哪一步失败');

    const applyOne = bodyOf(chat, 'private Map<String, Object> applyOne(String tripId, String userId, ItineraryEditCommand cmd)');
    assert(applyOne.includes('alternativeService.applyEditIntent(tripId, userId, cmd)'),
      '落地必须复用 AlternativeService 唯一入口（路程重算/版本提交不能重抄）');

    const needChoiceBranch = applyMulti.slice(
      applyMulti.indexOf('if (Boolean.TRUE.equals(applied.get("needChoice")))'));
    assert(needChoiceBranch.includes('fillCandidates(') && needChoiceBranch.includes('pendingIntent = one'),
      '待挑候选的步骤要拉候选，并记住是哪条意图可点选');
    assert(applyMulti.includes('copyIfPresent(agg, applied, "candidates"'),
      '候选必须浮到结果顶层，前端卡片只读顶层字段');
    assert(applyMulti.includes('stored = pendingIntent == null ? intent'),
      '助手消息要存待选择的那条意图，否则点选后无法按原动作落地');
    assert(applyMulti.includes('agg.put("needChoice", true)'),
      '多意图结果要标记 needChoice，前端才知道还有一步在等用户');

    const intentsOf = bodyOf(chat, 'private static List<Map<String, Object>> intentsOf(Map<String, Object> intent)');
    assert(intentsOf.includes('intent.get("intents") instanceof List'),
      'intentsOf 没读 intents 字段');
  }

  // ==================== 前端：部分落地 + 待选择共存 ====================
  {
    const vue = read('frontend-new/src/components/trip/ChatDrawer.vue');
    const pending = bodyOf(vue, 'function pendingDecision(msg: TripChatMessage): boolean');
    assert(pending.includes('parsed.needChoice === true') && pending.includes('parsed.needFitDecision === true'),
      'pendingDecision 要认得候选/决策两种待办');
    const cards = bodyOf(vue, 'function shouldShowCards(msg: TripChatMessage, index: number): boolean');
    assert(cards.includes('if (msg.applied && !pending) return false'),
      '多意图已落地一部分时，待选卡片不能被 applied 隐藏');
  }

  console.log(`multi-intent guard: ${pass} passed, ${fail} failed`);
  if (fail > 0) process.exit(1);
  process.exit(0);
} catch (e) {
  console.error('guard 执行失败:', e);
  process.exit(1);
}
