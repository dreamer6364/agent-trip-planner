#!/usr/bin/env node
/** 运行时性能采样（维度③）：parse / recommend / chat 三个接口各 N 次，输出延迟分布与回退率。 */
import { writeFileSync, mkdirSync } from 'node:fs';
import { dirname } from 'node:path';

const BASE = process.argv[2] || 'http://localhost:8083';
const N = Number(process.argv[3] || 10);
const OUT = process.argv[4] || 'docs/evals/perf-latest.md';

const ACTIVITIES = [
  { day: 1, poi_name: '天安门广场', startTime: '09:00', durationMin: 60 },
  { day: 1, poi_name: '故宫', startTime: '10:30', durationMin: 180 },
  { day: 2, poi_name: '颐和园', startTime: '09:00', durationMin: 240 },
  { day: 3, poi_name: '天坛公园', startTime: '09:00', durationMin: 120 },
];
const H = [
  { role: 'user', content: '颐和园人太多了' },
  { role: 'assistant', content: '了解了，需要我帮你调整吗？' },
];
const TARGETS = [
  { name: 'parse（改稿意图解析）', url: '/api/agent/parse-edit-intent', body: { rawInput: '把故宫换成颐和园', city: '北京', activities: ACTIVITIES } },
  { name: 'recommend（地点推荐）', url: '/api/agent/recommend-places', body: { city: '北京', query: '咖啡馆' } },
  { name: 'chat（对话助手）', url: '/api/agent/chat', body: { message: '颐和园人多怎么办', city: '北京', activities: ACTIVITIES, history: H } },
];

const pct = (xs, p) => xs[Math.min(xs.length - 1, Math.floor(p * xs.length))];
const stat = (ms) => {
  const xs = ms.slice().sort((a, b) => a - b);
  return {
    p50: pct(xs, 0.5), p95: pct(xs, 0.95), max: xs[xs.length - 1],
    avg: Math.round(xs.reduce((s, x) => s + x, 0) / xs.length),
  };
};

const lines = [`# 运行时性能采样`, '', `- 时间：${new Date().toISOString()}`, `- 接口：${BASE}（真实服务）`, `- 每接口采样：${N} 次`, '', '| 接口 | 成功 | P50(ms) | P95(ms) | max(ms) | avg(ms) | 备注 |', '|---|---|---|---|---|---|---|'];
const summary = {};
for (const t of TARGETS) {
  const ms = [];
  let ok = 0, fallback = 0, notes = [];
  for (let i = 0; i < N; i++) {
    const t0 = Date.now();
    try {
      const r = await fetch(BASE + t.url, {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(t.body), signal: AbortSignal.timeout(120_000),
      });
      const j = await r.json().catch(() => ({}));
      ms.push(Date.now() - t0);
      if (r.ok) ok++;
      if (j?.data && 'fallback' in j.data && j.data.fallback === true) fallback++;
      if (j?.data?.notice && i === 0) notes.push(`notice="${j.data.notice}"`);
    } catch (e) {
      ms.push(Date.now() - t0);
      notes.push(`异常:${e.message}`);
    }
  }
  const s = stat(ms);
  summary[t.name] = { ...s, ok, fallback };
  lines.push(`| ${t.name} | ${ok}/${N} | ${s.p50} | ${s.p95} | ${s.max} | ${s.avg} | ${notes.join('；')} |`);
}
const md = lines.join('\n') + '\n';
mkdirSync(dirname(OUT), { recursive: true });
writeFileSync(OUT, md, 'utf8');
console.log(md);
process.exit(0);
