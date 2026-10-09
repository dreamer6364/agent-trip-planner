#!/usr/bin/env node
/**
 * ISSUE-017 验证脚本（控制流模拟，非真实 Vue 组件）
 *
 * 本机没有 vitest / @vue/test-utils（frontend-new 未引入测试框架），无法对 SFC 做单测。
 * 本脚本按 1:1 复刻 PlanningPage.vue 里 WebSocket 生命周期的控制流
 * （startMonitoring / ws.onclose / stopMonitoring / onUnmounted），
 * 用真实的 setInterval/setTimeout 跑一遍"进入规划页 → WS 连上 → 卸载 → 等待 5 个轮询周期"，
 * 比较修复前后后端被打了多少次请求。
 *
 * 运行：node scripts/verify-planning-ws-unbind.mjs
 */

const TICK_MS = 20;      // 模拟 2000ms 轮询（压缩以便脚本秒级跑完）
const TICKS = 5;

/** 最小 WebSocket 替身：close() 异步触发 onclose（真实浏览器行为） */
class FakeWebSocket {
  constructor() {
    this.onopen = null;
    this.onmessage = null;
    this.onerror = null;
    this.onclose = null;
    this.readyState = 0;
    setTimeout(() => {
      this.readyState = 1;
      this.onopen?.();
    }, 0);
  }
  close() {
    if (this.readyState === 3) return;
    this.readyState = 3;
    // 关键：close() 只是"发起"关闭，onclose 在下一个宏任务才到达
    setTimeout(() => this.onclose?.(), 0);
  }
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/** 修复前：stopMonitoring 只 close()；startPolling 无卸载判断 */
function makeBefore() {
  const state = {
    requests: 0,
    taskStatus: 'running',
    pollingTimer: null,
    ws: null,
  };

  function startPolling() {
    if (state.pollingTimer) return;
    state.pollingTimer = setInterval(() => {
      state.requests += 1; // 模拟 getTaskProgress / fetchTrip
    }, TICK_MS);
  }

  function stopMonitoring() {
    if (state.pollingTimer) {
      clearInterval(state.pollingTimer);
      state.pollingTimer = null;
    }
    if (state.ws) {
      state.ws.close();
      state.ws = null;
    }
  }

  function startMonitoring() {
    const ws = new FakeWebSocket();
    ws.onclose = () => {
      if (state.taskStatus !== 'completed' && state.taskStatus !== 'failed') {
        startPolling();
      }
    };
    state.ws = ws;
  }

  function onUnmounted() {
    stopMonitoring();
  }

  return { state, startMonitoring, onUnmounted };
}

/** 修复后：回调先摘除 + isUnmounted 标志位 + 卸载兜底清 interval */
function makeAfter() {
  const state = {
    requests: 0,
    taskStatus: 'running',
    pollingTimer: null,
    ws: null,
    isUnmounted: false,
  };

  function startPolling() {
    if (state.isUnmounted) return;
    if (state.pollingTimer) return;
    state.pollingTimer = setInterval(() => {
      if (state.isUnmounted) return;
      state.requests += 1;
    }, TICK_MS);
  }

  function stopMonitoring() {
    if (state.pollingTimer) {
      clearInterval(state.pollingTimer);
      state.pollingTimer = null;
    }
    if (state.ws) {
      const ws = state.ws;
      ws.onopen = null;
      ws.onmessage = null;
      ws.onerror = null;
      ws.onclose = null;
      ws.close();
      state.ws = null;
    }
  }

  function startMonitoring() {
    const ws = new FakeWebSocket();
    ws.onclose = () => {
      if (state.isUnmounted) return;
      if (state.taskStatus !== 'completed' && state.taskStatus !== 'failed') {
        startPolling();
      }
    };
    state.ws = ws;
    if (state.isUnmounted) stopMonitoring();
  }

  function onUnmounted() {
    state.isUnmounted = true;
    stopMonitoring();
    if (state.pollingTimer) {
      clearInterval(state.pollingTimer);
      state.pollingTimer = null;
    }
  }

  return { state, startMonitoring, onUnmounted };
}

async function run(label, app) {
  app.startMonitoring();
  await sleep(5);            // 等 onopen
  app.onUnmounted();         // 用户点返回，组件卸载
  await sleep(TICK_MS * TICKS + 30); // 卸载后再观察 5 个轮询周期
  console.log(`${label} 卸载后 ${TICKS} 个轮询周期内后端请求数 = ${app.state.requests}`);
  return app.state.requests;
}

const before = await run('修复前：', makeBefore());
const after = await run('修复后：', makeAfter());

console.log('');
if (before > 0 && after === 0) {
  console.log(`PASS：修复前每周期仍在打后端（${before} 次，永不停歇）；修复后为 0。`);
  process.exit(0);
}
console.log(`FAIL：before=${before}（应 > 0），after=${after}（应 = 0）`);
process.exit(1);
