# ISSUE-017 · PlanningPage WebSocket onclose 未解绑，组件卸载后产生永不停止的 2 秒轮询

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-017 |
| 优先级 | **P0** |
| 模块 | frontend-new |
| 类型 | 前端-资源泄漏 |
| 状态 | **CLOSED**（已修复） |
| 发现日期 | 2026-10-08 |
| 修复日期 | 2026-10-09 |
| 修复版本 | 1.38.17 |
| 提交 | 见 `git log --grep ISSUE-017` |

## 位置

frontend-new/src/views/PlanningPage.vue:207-224（绑定）、302-311（stopMonitoring）、227-259（startPolling）、432-433

## 问题描述

`ws.onclose` 回调里判断状态未完成就调用 `startPolling()` 新建 `setInterval`。`stopMonitoring` 只执行 `ws.close()` 并把 `wsRef` 置 null，没有把 onclose/onerror/onmessage 置空；而 `close()` 是异步的，onclose 稍后仍会触发，此时 `onUnmounted` 已执行完毕，新 interval 再也不会被清除。

```ts
// 修复前
ws.onclose = () => {
  if (taskStatus.value !== 'completed' && taskStatus.value !== 'failed') {
    useWebSocket.value = false
    startPolling()          // ← 卸载后才到达，建出来的 interval 无人清理
  }
}
function stopMonitoring() {
  if (pollingTimer.value) { clearInterval(pollingTimer.value); pollingTimer.value = null }
  if (wsRef.value) { wsRef.value.close(); wsRef.value = null }   // ← 没摘回调
}
```

## 影响

SPA 全程每 2 秒发一次 `getTaskProgress` / `fetchTrip`，永不停歇；后端被持续打；卸载后的代码持续写入 `tripStore`，可能覆盖用户在别的页面刚拉取的数据。反复进出规划页会叠加多条 interval。

---

## 根因

`WebSocket.close()` 只是**发起**关闭，`onclose` 在下一个宏任务才到达。清理函数把引用置 null 并不等于解绑回调——回调闭包仍挂在那个 WebSocket 实例上，浏览器照样会调用它。于是"清理"和"重新建定时器"发生了跨生命周期的竞态：清理在前、回调在后。

## 修复（frontend-new/src/views/PlanningPage.vue）

1. **`stopMonitoring` 在 `close()` 前先摘掉全部回调**
   `ws.onopen / onmessage / onerror / onclose = null`，再 `close()`。
2. **新增 `isUnmounted` 标志位**，`onUnmounted` 第一行置 true（顺序不能反）
   - `startPolling` / `startTripStatusPolling` 开头判断已卸载则直接 return，不再建定时器；
   - 两个 interval 回调体开头再判一次（防止已排队的 tick 继续打后端）；
   - `ws.onopen / onmessage / onerror` 与 `startMonitoring` 的 catch 分支同样加判断；
   - `handleProgressMessage` 开头判断 —— 卸载后不再写 `planningStore` / `tripStore`，
     也不再排 3 秒后 `router.push` 的自动跳转（否则会把用户从别的页面硬拽回行程页）。
3. **`startMonitoring` 尾部兜底**：若在 `new WebSocket(...)` 之后才卸载（`wsRef` 刚赋值、
   `onUnmounted` 已经跑完），立刻 `stopMonitoring()`。
4. **`onUnmounted` 兜底再清一次** `pollingTimer` 与 `autoNavigateTimer`（并置 null，
   原来只 clearTimeout 没置 null）。

## 验证

| 项 | 结果 |
|---|---|
| `npm run build`（`vue-tsc --noEmit` + `vite build`） | ✅ 通过（类型检查 0 错误，19.82s 构建完成） |
| `scripts/verify-planning-ws-unbind.mjs`（新增） | 修复前 5 个轮询周期仍在打后端 **4 次**；修复后 **0 次** → PASS |
| 产物同步 | `robocopy frontend-new\dist gateway\src\main\resources\static /MIR` exit **3**（复制成功 + 清理多余文件），与既有部署链一致 |

**验证边界**：`frontend-new` 没有引入 vitest / @vue/test-utils（无测试框架、离线装不上），
无法对 SFC 做真实单测；`scripts/verify-planning-ws-unbind.mjs` 是按 1:1 复刻组件控制流的
**模拟验证**（含 `close()` 异步触发 onclose 的真实时序），不是真实组件测试。
浏览器内复现（Network 面板观察 2s 请求）需人工在页面上确认。

## 备注

- 本次只改了 `PlanningPage.vue` 一处组件的生命周期治理；其它页面若也有
  "WebSocket + setInterval + 仅 close() 清理"的写法，存在同类风险，建议单独排查。
- `stopMonitoring()` 在 `handleProgressMessage` 的 COMPLETED/FAILED 分支里也会被调用，
  回调摘除对这些路径同样有效（本来就该在完成后停掉一切）。
