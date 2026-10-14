# ISSUE-050 · ExplorePage 与 SwapPanel 的防抖定时器未在卸载时清除

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-050 |
| 优先级 | **P2** |
| 模块 | frontend-new |
| 类型 | 前端-资源泄漏 |
| 状态 | **CLOSED**（已修复 · v1.38.50 · 2026-10-14） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发 |
| 复核 | 测试（守卫 25 项全绿 + 两级反向验证） |

## 位置

`frontend-new/src/views/ExplorePage.vue:20、50-53、80`；
`frontend-new/src/components/swap/SwapPanel.vue:46、91-99、217-220`

## 问题描述（原始）

ExplorePage 有 `debounceTimer` 但完全没有 `onUnmounted`；SwapPanel 的 `onUnmounted`
清了 keydown 监听与 body overflow，唯独漏了 `clearTimeout(searchTimer)`。

## 根因分析

### 表层

两处防抖搜索都是「`setTimeout` 存进一个模块级 `let`」的手写写法。

### 深层：这种写法要求四个地方同时写对

| # | 必须做对的事 | 漏掉的后果 |
|---|---|---|
| 1 | 排新任务前先清掉旧的 | 连打 10 个字发 10 个请求 |
| 2 | `onUnmounted` 里清掉 | **卸载后照样发请求**（本 issue） |
| 3 | `await` 回来后判断「我还活着吗」再写状态 | **卸载后写状态**（本 issue） |
| 4 | `catch` 分支同样判断 | **卸载后弹全局 toast**（本 issue） |

第 1 条两者都做对了；第 2 条 `ExplorePage` 完全缺失、`SwapPanel` 的 `onUnmounted` 漏了
这一项；第 3、4 条两者都没有 —— 请求结果直接 `trips.value = ...` / `toast.error(...)`。

第 2、3 条在开发环境下几乎看不出来：请求确实发出去了、状态确实写了，只是没人再看那个
组件了。这正是它能一路留到 P2 阶段的原因。

### `SwapPanel` 里那道「拦不住」的守卫

```ts
async function doSearch() {
  const kw = searchKeyword.value.trim()
  if (!kw || !props.open) return      // ← 看起来已经守住了
  ...
}
```

`props.open` 只在**面板关闭但组件仍在**时才会变 `false`。而换景点面板是随父级一起卸载的
（`v-if`），此时 props 停在运行时的最后一帧，`open` 仍然是 `true` —— 这道守卫在那个
分支上形同虚设。这是本 issue 里最容易被误判为「已经修好了」的一处。

## 影响

卸载后的无效网络请求与状态写入；`SwapPanel` 的失败分支会在已关闭的面板上弹出全局
toast（用户已经关掉面板了，却收到一条跟他当前操作无关的全局错误）。

## 复现 / 触发条件

1. `/explore` 输入关键词后 300ms 内跳走 → 观察仍有请求发出；
2. 换景点面板输入后 500ms 内按 Esc 关闭 → 观察幽灵请求与 toast。

## 修复方案

### 1. 新增 `frontend-new/src/utils/taskScope.ts`

把「延时任务」与「异步任务」收进一个作用域对象，让「漏一处」变成「不可能」：

```ts
const scope = createTaskScope()
onUnmounted(() => scope.dispose())          // 一次，之后所有任务自动失效

scope.schedule(() => doSearch(), 500)        // 防抖：自动清掉上一次
await scope.run(() => api.list(), {          // 异步：回来后自动判活再回调
  onSuccess: (data) => { items.value = data },
  onError:   (e)    => { toast.error(...) },
})
```

- `schedule(task, delay, { replace })`：默认防抖（后一次清掉前一次）；传
  `{ replace: false }` 可让多个定时器并存（时间线高亮连点场景需要）；已释放则不排程，
  触发时若已释放则丢弃。
- `run(task, { onSuccess, onError })`：已释放则**连请求都不发**；请求途中被释放时结果仍
  返回给 `await` 处（调用方可能还需要它），但 `onSuccess` / `onError` 都不会被调用；
  未提供 `onError` 且仍存活时异常照原样上抛，**不静默吞掉真 bug**。
- `dispose()` 幂等，一次性清空所有挂起定时器。
- **刻意不 import `vue`**：「还活着吗」这个判断必须能在任何上下文里得到答案；而且一旦
  import 了 `onUnmounted`，这个模块就没法脱离组件实例单独打包执行，守卫脚本也就只能靠
  扫源码文本做正则匹配，无法真正跑一遍「卸载后回调不会被调用」这条断言。

### 2. 六个文件接入作用域

| 文件 | 原先的定时器 | 备注 |
|---|---|---|
| `views/ExplorePage.vue` | 300ms 搜索防抖 | **主犯**：无 `onUnmounted` |
| `components/swap/SwapPanel.vue` | 500ms 搜索防抖 | **主犯**：`onUnmounted` 漏清；加双重守卫 |
| `components/notification/NotificationPanel.vue` | `setTimeout(...,0)` 挂 mousedown 监听 | 与 `onUnmounted` **竞态**（见下） |
| `components/planning/PlanningProgress.vue` | 3000ms 撒花收尾 | 无回收 |
| `components/share/ShareDialog.vue` | 2000ms「已复制」复位 ×2 | 无回收，抽成 `flashCopied()` |
| `views/TripDetailPage.vue` | 1600ms 摘时间线高亮 | 无回收；用 `{ replace: false }` 支持连点 |

**`NotificationPanel` 的竞态是清扫中最有价值的一处**：`setTimeout(..., 0)` 负责挂
mousedown 监听，若面板在下一个宏任务之前就被卸载，`removeEventListener` 会先跑、随后
定时器才把监听器**加回去** —— document 上永久残留一个指向已销毁组件的 handler，之后
每次点击页面都会触发一次无用的 `emit('close')`。修复时除 `dispose()` 外，还在
「关闭」分支补了 `cancel()`，覆盖「开→关」快于一个 tick 的情形。

### 3. 顺带

`SwapPanel` 里硬编码的 `Failed to load alternative attractions` 改为 i18n
（新增 `swap.loadFailed` / `swap.loadFailedToast`，中英双语）。

## 遗留 / 取舍

- **白名单里的 7 个裸定时器**由守卫脚本逐条写明理由（`useToast` 的 toast 生命周期本就
  长于组件、`download.ts` 的一次性 `revokeObjectURL`、`mapPerf` 自带 `cancel()`、
  `TripMap` / `useWebSocket` / `PlanningPage` / `AIPlanIntroModal` 已有回收）。新增裸
  定时器前必须先回答「它凭什么可以不被回收」。
- `useToast.ts` 的自动消失定时器是**设计如此**：toast 由全局 store 持有，本就该活过
  触发它的组件。放到白名单而非强改。
- 服务端与后端测试未受影响（本 issue 纯前端）。

## 验证

新增 `scripts/verify-task-disposal.mjs` **25 项**：

- **15 项行为测试**：用 esbuild 打包真实 `utils/taskScope.ts`，在 Node 里**真的排定时器、
  真的 `dispose()`、真的等它本该触发的时刻过去**，再断言回调一次都没被调用。两条
  最关键的用例用「手动 gate 住的 Promise」模拟请求在途，在 `await` 挂起时执行
  `dispose()`，然后断言 `onSuccess` / `onError` 均未被调用。
- **10 项契约测试**：扫全仓源码 —— 白名单外的裸定时器为零、每个 `createTaskScope()`
  都有配套 `dispose()`、两个主犯的手写定时器已移除、`doSearch` 双重守卫仍在、toast 在
  受保护回调里、i18n 键齐全、`NotificationPanel` 关闭分支有 `cancel()`、
  `TripDetailPage` 用了 `replace: false`。

**反向验证 A**（组件层）：6 个组件 + 2 个 i18n 文件 `git checkout HEAD --` →
**25 项红 10 项**。取证：

```
仍有裸 setTimeout 的文件：components/notification/NotificationPanel.vue,
  components/planning/PlanningProgress.vue, components/share/ShareDialog.vue,
  components/swap/SwapPanel.vue, views/ExplorePage.vue, views/TripDetailPage.vue
作用域使用者应覆盖 6 个文件，实际 0
ExplorePage：仍在维护手写 debounceTimer
ExplorePage：列表结果没有走 onSuccess 回调
SwapPanel：仍在维护手写 searchTimer
SwapPanel：缺少作用域存活守卫
SwapPanel：doSearch 的失败分支没走 onError
SwapPanel：仍有硬编码英文错误文案
NotificationPanel：仍有裸 setTimeout
TripDetailPage：高亮摘除定时器必须允许多个并存
```

**反向验证 B**（纯模块层，`taskScope.ts` 是新文件、无法用 `checkout` 还原，改用语义退化）：
去掉三处 `disposed` 判定 + `dispose()` 不再清定时器 → **红 6 项**。取证：

```
已释放的作用域不该再挂定时器
已释放的作用域仍发起了请求
卸载后 onSuccess 被调用了 1 次 —— 这就是卸载后写状态
卸载后 onError 被调用了 1 次 —— 这就是幽灵 toast
卸载后定时器仍执行了 N 次
3 个定时器应全部作废，实际跑了 N 个
```

恢复后 **25/25 全绿**；`npm run build`（`vue-tsc --noEmit` + vite）通过并 robocopy 同步
gateway static；全仓 `mvn -B clean test` 844 全绿。

## 复核结论

两处主犯与四处同源写法均已收口到统一作用域，卸载后不发请求、不写状态、不弹 toast。
守卫脚本的两级反向验证均能复现修复前的失效模式。**同意关闭。**
