#!/usr/bin/env node
/**
 * 契约守卫：交通方式改稿（v1.46.0 ISSUE-061）。
 *
 * 「把所有的行程的工具 都换成地铁」曾被解析成「把「都」换成地铁」。这条链路断在
 * 三处（transport 分支优先级 / 量词剥离 / 落地强制模式），断哪一处用户都会看到
 * 同样的鬼话，所以每处都要有结构性断言 —— 只查「某段文本存在」拦不住
 * `if (false && …)` 式退化（第 5/6 次变体的教训），判据必须断到「条件是活的、
 * 函数体真的写了那个字段」。
 */
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, resolve } from 'node:path';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
let pass = 0, fail = 0;

function assert(cond, msg) {
  if (cond) { pass++; } else { fail++; console.error('  FAIL ' + msg); }
}

function readJava(rel) {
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
  // ==================== common-module：判据单一真源 ====================
  {
    const rules = readJava('common-module/src/main/java/com/tripplanner/common/util/TransportModeRules.java');
    const words = bodyOf(rules, 'private static Map<String, String> buildWords()');
    assert(words.includes('"地铁", "transit"'), '地铁没归到 transit');
    assert(words.includes('"公交", "transit"') && words.includes('"公共交通", "transit"'), '公交类没归到 transit');
    assert(words.includes('"打车", "drive"') && words.includes('"驾车", "drive"'), '打车/驾车没归到 drive');
    assert(words.includes('"步行", "walk"') && words.includes('"骑行", "bike"'), '步行/骑行缺归一');
    // 截图原句没有「交通」二字（语音转写成「行程的工具」）—— 话题词必须覆盖它
    assert(rules.includes('(?:行程|安排)的?工具'), '话题词没覆盖「行程的工具」，截图原句会漏');
    // 归一化必须「认不出返回 null」，落地侧才好明确拒绝
    assert(/return null;/.test(bodyOf(rules, 'public static String normalize(String word)')),
      'normalize 认不出时必须返回 null（不能蒙一个默认值）');
  }

  // ==================== plan-service：transport 分支优先于 REPLACE ====================
  {
    const f = 'plan-service/src/main/java/com/tripplanner/plan/agent/edit/EditIntentRules.java';
    const rules = readJava(f);
    const transportIdx = rules.indexOf('String modeWord = TransportModeRules.mentioned(text)');
    // 对照「第一次真的消费匹配结果」的位置：matcher 创建可以提前，find() 不行
    const replaceUseIdx = rules.indexOf('if (m.find())');
    assert(transportIdx > 0, 'parse 里没有交通改稿分支');
    assert(replaceUseIdx > 0, 'parse 里找不到 REPLACE 的消费点');
    assert(transportIdx < replaceUseIdx, 'transport 分支必须抢在 REPLACE 之前，否则「都」又被当地名');

    // 分支条件必须是活的（if (false && …) 式退化第 5/6 次变体都拦不住纯文本存在断言）
    const branchStart = rules.indexOf('if (modeWord != null', transportIdx);
    const branch = rules.slice(branchStart, branchStart + 220);
    assert(branch.includes('TransportModeRules.isTransportTopic(text)'), 'transport 判据缺话题词（缺了会把「去地铁站加个咖啡馆」误判成改交通）');
    assert(branch.includes('TransportModeRules.CHANGE_VERB'), 'transport 判据缺动作词（缺了闲聊「地铁方便吗」会被当成改稿）');

    // 量词剥离要真的用在 replace/remove 的目标上
    assert(/setTargetName\(stripQuantifier\(clean\(m\.group\(1\)\)\)\)/.test(rules),
      'replace 目标没剥量词，「把所有的都删了」会把「都」当地名');
    const strip = bodyOf(rules, 'private static String stripQuantifier(String s)');
    assert(strip.includes('QUANTIFIER.matcher(s).replaceAll'), 'stripQuantifier 退化了（量词没真的剥掉）');

    // 动作要能走通解析出口：isComplete 与摘要都要认 transport
    const dto = readJava('plan-service/src/main/java/com/tripplanner/plan/dto/response/EditIntent.java');
    assert(/case "transport" -> notBlank\(newName\)/.test(dto), 'isComplete 不认 transport → 整个动作塌成「没能理解」');
    assert(rules.includes('case "transport" -> "把"'), 'describe 缺 transport 分支 → 摘要显示「未知动作」');

    // 指代补全不能碰 transport（targetName 恒空是它的正常形态）
    const anaphora = bodyOf(rules, 'public static EditIntent resolveAnaphora');
    assert(anaphora.includes('!"transport".equals(action)'), 'resolveAnaphora 会把上一轮景点名塞进 transport 的 targetName');

    // LLM 也要被教过这个动作
    assert(rules.includes('action=transport'), 'buildPrompt 没写 transport，LLM 可用时永远返回不了这个动作');

    // 量词批指令 + LLM 猜目标必须被拦（E2E 真出过「把所有的都删了」被猜删第一天午餐）
    const parser = readJava('plan-service/src/main/java/com/tripplanner/plan/agent/edit/IntentParserService.java');
    const qguard = bodyOf(parser, 'private static boolean quantifierBatchGuess');
    assert(qguard.includes('STRONG_QUANTIFIER.matcher(raw).find()'), 'quantifierBatchGuess 没判强量词');
    // 强量词表必须排除裸「都」（「成都不要了」里就有「都」，会误伤真地名）
    const qpattern = parser.match(/STRONG_QUANTIFIER = Pattern\.compile\("([^"]+)"\)/);
    assert(qpattern && qpattern[1] === '所有的?|全部的?|全都', '强量词表必须是「所有的?|全部的?|全都」（含裸「都」会误伤成都）');
    assert(/!quantifierBatchGuess\(llmIntent, request\)/.test(parser),
      'resolve 的采纳条件没挂 quantifierBatchGuess，LLM 猜的目标会直接执行');
    assert(parser.includes('所有的?|全部的?|全都'), '强量词表退化了');
  }

  // ==================== trip-service：forced_mode 全链路 ====================
  {
    const f = 'trip-service/src/main/java/com/tripplanner/trip/service/AlternativeService.java';
    const svc = readJava(f);
    assert(/case "transport" -> transportByCommand/.test(svc), 'applyEditIntent 没分发 transport');

    const tcmd = bodyOf(svc, 'private Map<String, Object> transportByCommand');
    assert(tcmd.includes('TransportModeRules.normalize'), 'transportByCommand 没做归一化（会把「魔法扫帚」写进每段交通）');
    assert(tcmd.includes('from.put("forced_mode", canonical)'), 'transportByCommand 没写 forced_mode（改了等于没改）');
    assert(tcmd.includes('recomputeAllTravel('), 'transportByCommand 没全量重算（只重算一处，其他段距离还是旧模式算的）');
    assert(tcmd.includes('resequenceDayByTravel'), '交通时长变了没顺延后续活动起点');
    // 跨天段不能动
    assert(tcmd.includes('fromDay != numToInt(to.get("day"), 1)'), '没有跳过跨天交界段（城际/回酒店的路不该被改成地铁）');

    const leg = bodyOf(svc, 'private void applyLeg');
    assert(/boolean forcedMode = forced != null && !String\.valueOf\(forced\)\.isBlank\(\)/.test(leg),
      'applyLeg 的 forcedMode 判据退化（最危险的退化：字段写了但重算时被覆盖）');
    assert(/if \(forcedMode\) \{\s*mode = String\.valueOf\(forced\);/.test(leg.replace(/\r/g, '')),
      'applyLeg 没有真的采用 forced_mode');
    assert(/!forcedMode && m != null/.test(leg), '路线接口的返回会覆盖用户指定的交通方式');

    const all = bodyOf(svc, 'private void recomputeAllTravel');
    assert(all.split('applyLeg(').length - 1 >= 1, 'recomputeAllTravel 没调 applyLeg');
  }
} catch (e) {
  fail++;
  console.error('  FAIL 脚本异常: ' + e.message);
}

console.log(`${pass}/${pass + fail} 通过`);
process.exit(fail > 0 ? 1 : 0);
