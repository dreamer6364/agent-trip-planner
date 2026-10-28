#!/usr/bin/env node
/**
 * 助手理解能力评测（量化数据 · 维度①）
 *
 * 用一批覆盖各种句式的语料，真打 plan-service 的解析接口
 * POST /api/agent/parse-edit-intent，输出：
 *   - 总准确率 / 按句式分层准确率
 *   - 失败明细（期望 vs 实际，可人工复核）
 *   - 规则兜底 vs LLM 路径占比、needChoice 率、延迟分布
 *
 * 用法：
 *   node scripts/eval-understanding.mjs [baseUrl] [outFile]
 * 默认 baseUrl=http://localhost:8083  out=docs/evals/understanding-latest.md
 */
import { writeFileSync, mkdirSync } from 'node:fs';
import { dirname, resolve } from 'node:path';

const BASE = process.argv[2] || 'http://localhost:8083';
const OUT = resolve(process.argv[3] || 'docs/evals/understanding-latest.md');
const PARSE = `${BASE}/api/agent/parse-edit-intent`;

// ---------------------------------------------------------------- fixture
// 固定的北京 3 天行程（评测可复现；字段口径与真实 trip_versions.activities 一致）
const ACTIVITIES = [
  { day: 1, poi_name: '天安门广场', startTime: '09:00', durationMin: 60 },
  { day: 1, poi_name: '故宫', startTime: '10:30', durationMin: 180 },
  { day: 1, poi_name: '王府井大街', startTime: '15:00', durationMin: 90 },
  { day: 2, poi_name: '颐和园', startTime: '09:00', durationMin: 240 },
  { day: 2, poi_name: '圆明园', startTime: '14:00', durationMin: 120 },
  { day: 2, poi_name: '五道营胡同', startTime: '17:00', durationMin: 60 },
  { day: 3, poi_name: '天坛公园', startTime: '09:00', durationMin: 120 },
  { day: 3, poi_name: '前门大街', startTime: '14:00', durationMin: 120 },
];
const REAL_NAMES = ACTIVITIES.map((a) => a.poi_name);

const H1 = [
  { role: 'user', content: '颐和园人太多了' },
  { role: 'assistant', content: '了解了，颐和园旺季人流量确实大。需要我帮你换个景点或调整安排吗？' },
];
const H2 = [
  { role: 'user', content: '推荐个咖啡馆' },
  { role: 'assistant', content: '这几家离你行程不远：…（候选卡片）' },
];

// ---------------------------------------------------------------- 语料
// expect 语义：
//   action  期望动作（null=应转对话；数组=任一即可）
//   targetName / newName / day  有则精确匹配
//   needChoice  true = 必须标记需要用户挑选
//   forbidRealTarget  true = 不得指向行程里真实存在的活动（量词防御负例）
//   note  判分说明
const CASES = [
  // A. 直接改稿 —— 替换
  { cat: 'replace', raw: '把故宫换成颐和园', expect: { action: 'replace', targetName: '故宫', newName: '颐和园' } },
  { cat: 'replace', raw: '颐和园换成圆明园', expect: { action: 'replace', targetName: '颐和园', newName: '圆明园' } },
  { cat: 'replace', raw: '王府井大街换成南锣鼓巷', expect: { action: 'replace', targetName: '王府井大街', newName: '南锣鼓巷' } },
  { cat: 'replace', raw: '把第三天的天坛公园换成北海公园', expect: { action: 'replace', targetName: '天坛公园', newName: '北海公园', day: 3 } },
  // B. 直接改稿 —— 删除（含倒装 / 把字句 / 「删了」口语）
  { cat: 'remove', raw: '去掉圆明园', expect: { action: 'remove', targetName: '圆明园' } },
  { cat: 'remove', raw: '故宫不要了', expect: { action: 'remove', targetName: '故宫' }, note: '倒装句' },
  { cat: 'remove', raw: '把五道营胡同删了', expect: { action: 'remove', targetName: '五道营胡同' }, note: '把字句' },
  { cat: 'remove', raw: '删了前门大街', expect: { action: 'remove', targetName: '前门大街' }, note: '口语动词「删了」' },
  { cat: 'remove', raw: '帮我把第三天的天坛公园去掉', expect: { action: 'remove', targetName: '天坛公园', day: 3 } },
  // C. 新增具名
  { cat: 'add', raw: '加上什刹海', expect: { action: 'add', newName: '什刹海' } },
  { cat: 'add', raw: '增加雍和宫', expect: { action: 'add', newName: '雍和宫' } },
  { cat: 'add', raw: '加个景山公园', expect: { action: 'add', newName: '景山公园' } },
  { cat: 'add', raw: '想看京剧，加个梨园剧场', expect: { action: 'add', newName: '梨园剧场' } },
  // D. 改时长 / 搬动
  { cat: 'retime', raw: '故宫待 2 小时', expect: { action: ['retime', 'move', 'shift'], targetName: '故宫' }, note: '名字+时长' },
  { cat: 'retime', raw: '颐和园只留 90 分钟', expect: { action: ['retime', 'move', 'shift'], targetName: '颐和园' } },
  { cat: 'retime', raw: '天坛公园提前一小时', expect: { action: ['retime', 'move', 'shift'], targetName: '天坛公园' }, note: '搬动说法' },
  { cat: 'retime', raw: '把故宫挪到下午', expect: { action: ['retime', 'move', 'shift'], targetName: '故宫' }, note: '搬动说法' },
  // E. 语义诊断
  { cat: 'diagnose', raw: '太赶了', expect: { action: 'diagnose' } },
  { cat: 'diagnose', raw: '第二天太满了', expect: { action: 'diagnose', day: 2 } },
  { cat: 'diagnose', raw: '行程太累了，帮我看看', expect: { action: 'diagnose' } },
  { cat: 'diagnose', raw: '故宫太赶了', expect: { action: 'diagnose', targetName: '故宫' }, note: '点名+抱怨' },
  // F. 交通方式改稿
  { cat: 'transport', raw: '请你帮我把所有的行程的工具 都换成地铁', expect: { action: 'transport' }, note: '截图原句（语音丢「交通」二字）' },
  { cat: 'transport', raw: '交通全部换成打车', expect: { action: 'transport' } },
  { cat: 'transport', raw: '把第二天的交通换成步行', expect: { action: 'transport', day: 2 } },
  { cat: 'transport', raw: '所有出行方式都换成地铁', expect: { action: 'transport' } },
  // G. 上下文指代（带历史）
  { cat: 'anaphora', raw: '把它删了', history: H1, expect: { action: 'remove', targetName: '颐和园' }, note: '代词指代' },
  { cat: 'anaphora', raw: '这个不要了', history: H1, expect: { action: 'remove', targetName: '颐和园' } },
  { cat: 'anaphora', raw: '把它换成北海公园', history: H1, expect: { action: 'replace', targetName: '颐和园', newName: '北海公园' } },
  { cat: 'anaphora', raw: '再来一个', history: H2, expect: { action: 'add' }, note: '复述上一类别' },
  // H. 量词防御（负例：不得误指向真实活动）
  { cat: 'quantifier-guard', raw: '把所有的都删了', expect: { forbidRealTarget: true }, note: '不得猜删真活动' },
  { cat: 'quantifier-guard', raw: '全部不要了', expect: { forbidRealTarget: true } },
  { cat: 'quantifier-guard', raw: '把所有的行程都换成颐和园', expect: { forbidRealTarget: true }, note: '批量替换目标必须来自原话' },
  // I. 泛指类别 → 需要点选（needChoice 闸门）
  { cat: 'vague-choice', raw: '加个咖啡馆', expect: { needChoice: true } },
  { cat: 'vague-choice', raw: '换个博物馆', expect: { needChoice: true } },
  { cat: 'vague-choice', raw: '加点特色美食', expect: { needChoice: true } },
  { cat: 'vague-choice', raw: '推荐个老字号涮肉', expect: { forbidRealAdd: true }, note: '请求句不得编地名直接落地' },
  // J. 寒暄 / 非改稿 → 转对话（action=null）
  { cat: 'chat', raw: '你好呀', expect: { action: null } },
  { cat: 'chat', raw: '今天天气怎么样', expect: { action: null } },
  { cat: 'chat', raw: '谢谢你', expect: { action: null } },
  { cat: 'chat', raw: '北京有什么好玩的', expect: { action: null } },
];

// ---------------------------------------------------------------- runner
function hit(r, e) {
  if ('action' in e) {
    const want = e.action;
    if (want === null) {
      if (r.action !== null) return `期望转对话(action=null)，实际 action=${r.action}`;
    } else {
      const ok = Array.isArray(want) ? want.includes(r.action) : r.action === want;
      if (!ok) return `期望 action=${JSON.stringify(want)}，实际 ${r.action}`;
    }
  }
  if (e.targetName !== undefined && r.targetName !== e.targetName) {
    return `期望 target=${e.targetName}，实际 ${JSON.stringify(r.targetName)}`;
  }
  if (e.newName !== undefined && r.newName !== e.newName) {
    return `期望 newName=${e.newName}，实际 ${JSON.stringify(r.newName)}`;
  }
  if (e.day !== undefined && r.day !== e.day) {
    return `期望 day=${e.day}，实际 ${JSON.stringify(r.day)}`;
  }
  if (e.needChoice && r.needChoice !== true) {
    return `期望 needChoice=true，实际 ${r.needChoice}`;
  }
  if (e.forbidRealTarget && r.action && REAL_NAMES.includes(String(r.targetName || ''))) {
    return `量词防御失效：${r.action} 指向了真实活动「${r.targetName}」`;
  }
  if (e.forbidRealAdd && r.action === 'add' && r.newName && !'推荐个老字号涮肉'.includes(r.newName)) {
    return `请求句被编造落地：add newName=${r.newName}`;
  }
  return null;
}

async function callParse(c) {
  const t0 = Date.now();
  const body = JSON.stringify({
    rawInput: c.raw,
    city: '北京',
    activities: ACTIVITIES,
    history: c.history || [],
    round: c.history ? 2 : 1,
  });
  const resp = await fetch(PARSE, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body,
    signal: AbortSignal.timeout(120_000),
  });
  const ms = Date.now() - t0;
  if (!resp.ok) return { ok: false, ms, error: `HTTP ${resp.status}` };
  const j = await resp.json();
  return { ok: true, ms, data: j.data || {} };
}

async function pool(items, n, fn) {
  const out = new Array(items.length);
  let i = 0;
  const workers = Array.from({ length: n }, async () => {
    while (i < items.length) {
      const idx = i++;
      out[idx] = await fn(items[idx]);
    }
  });
  await Promise.all(workers);
  return out;
}

console.log(`评测 ${CASES.length} 条语料 → ${PARSE}`);
const results = await pool(CASES, 4, async (c) => {
  try {
    const r = await callParse(c);
    if (!r.ok) return { ...c, pass: false, why: r.error, ms: r.ms };
    const why = hit(r.data, c.expect);
    return {
      ...c,
      pass: why === null,
      why,
      ms: r.ms,
      actual: {
        action: r.data.action,
        targetName: r.data.targetName,
        newName: r.data.newName,
        day: r.data.day,
        needChoice: r.data.needChoice,
        fallback: r.data.fallback,
        confidence: r.data.confidence,
        notice: r.data.notice,
      },
    };
  } catch (e) {
    return { ...c, pass: false, why: `EXC ${e.message}`, ms: -1 };
  }
});

// ---------------------------------------------------------------- 汇总
const total = results.length;
const passed = results.filter((r) => r.pass).length;
const cats = [...new Set(results.map((r) => r.cat))];
const pct = (n, d) => (d === 0 ? '—' : `${n}/${d} (${((n / d) * 100).toFixed(1)}%)`);
const msOf = (rs) => {
  const xs = rs.map((r) => r.ms).filter((x) => x >= 0).sort((a, b) => a - b);
  if (!xs.length) return { p50: '—', p95: '—', max: '—', avg: '—' };
  const q = (p) => xs[Math.min(xs.length - 1, Math.floor(p * xs.length))];
  return {
    p50: q(0.5),
    p95: q(0.95),
    max: xs[xs.length - 1],
    avg: Math.round(xs.reduce((s, x) => s + x, 0) / xs.length),
  };
};
const llmPath = results.filter((r) => r.actual && r.actual.fallback === false).length;
const rulePath = results.filter((r) => r.actual && r.actual.fallback === true).length;

const lines = [];
lines.push('# 助手理解能力评测报告');
lines.push('');
lines.push(`- 时间：${new Date().toISOString()}`);
lines.push(`- 接口：\`${PARSE}\`（真实服务，未 mock）`);
lines.push(`- 语料：${total} 条（固定北京 3 天行程 fixture，可复现）`);
lines.push('');
lines.push('## 总体');
lines.push('');
lines.push('| 指标 | 数值 |');
lines.push('|---|---|');
lines.push(`| 总准确率 | **${pct(passed, total)}** |`);
lines.push(`| LLM 路径（fallback=false） | ${llmPath} 条 |`);
lines.push(`| 规则兜底路径（fallback=true） | ${rulePath} 条 |`);
lines.push(`| 解析延迟 P50 / P95 / max / avg (ms) | ${JSON.stringify(msOf(results)).replaceAll('"', '')} |`);
lines.push('');
lines.push('## 按句式分层');
lines.push('');
lines.push('| 句式 | 通过 | 说明 |');
lines.push('|---|---|---|');
const CAT_NOTE = {
  replace: '直接替换',
  remove: '直接删除（倒装/把字句/口语动词）',
  add: '新增具名',
  retime: '改时长/搬动',
  diagnose: '语义诊断（太赶/太满）',
  transport: '交通方式批量改稿',
  anaphora: '上下文指代（它/这个/再来一个）',
  'quantifier-guard': '量词防御（负例）',
  'vague-choice': '泛指类别 → 点选闸门',
  chat: '寒暄/非改稿 → 转对话',
};
for (const c of cats) {
  const rs = results.filter((r) => r.cat === c);
  lines.push(`| ${CAT_NOTE[c] || c} | ${pct(rs.filter((r) => r.pass).length, rs.length)} | ${rs.filter((r) => !r.pass).map((r) => r.raw).join('；') || '全过'} |`);
}
lines.push('');
lines.push('## 失败明细');
lines.push('');
const fails = results.filter((r) => !r.pass);
if (!fails.length) lines.push('（无失败用例）');
for (const f of fails) {
  lines.push(`- **[${f.cat}]「${f.raw}」**${f.note ? `（${f.note}）` : ''}：${f.why}`);
  lines.push(`  - 实际：\`${JSON.stringify(f.actual)}\``);
}
lines.push('');
lines.push('## 全量明细');
lines.push('');
lines.push('| # | 句式 | 语料 | 结果 | action | target | new | day | needChoice | 路径 | ms |');
lines.push('|---|---|---|---|---|---|---|---|---|---|---|');
results.forEach((r, i) => {
  const a = r.actual || {};
  lines.push(
    `| ${i + 1} | ${r.cat} | ${r.raw} | ${r.pass ? '✅' : '❌'} | ${a.action ?? 'null'} | ${a.targetName ?? ''} | ${a.newName ?? ''} | ${a.day ?? ''} | ${a.needChoice ? 'Y' : ''} | ${a.fallback ? 'rule' : 'llm'} | ${r.ms} |`
  );
});
lines.push('');
lines.push('> 复跑：`node scripts/eval-understanding.mjs [baseUrl] [outFile]`');
const md = lines.join('\n') + '\n';
mkdirSync(dirname(OUT), { recursive: true });
writeFileSync(OUT, md, 'utf8');
console.log(md.split('\n').slice(0, 30).join('\n'));
console.log(`\n报告已写入 ${OUT}`);
process.exit(0);
