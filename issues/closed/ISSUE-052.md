# ISSUE-052 · PlanningPage 已完成态承诺『3 秒后自动跳转』但该分支没有定时器

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-052 |
| 优先级 | **P2** |
| 模块 | frontend-new |
| 类型 | 前端-体验 |
| 状态 | **CLOSED**（已修复 · v1.38.52 · 2026-10-14） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发 |
| 复核 | 测试（守卫 19 项全绿 + 两级反向验证） |

## 位置

`frontend-new/src/views/PlanningPage.vue:55-61、290-292、636-640`（原）

## 问题描述（原始）

命中『已完成行程直接展示完成态』分支时只设置 `taskStatus` / `progress` / `stage` 就
`return`，没有设置 `autoNavigateTimer`（只有走 `handleProgressMessage` 的完成路径才有
定时器）。而模板无条件展示倒计时文案。

## 根因分析

### 表层：三条完成路径，只有一条排了定时器

| 路径 | 位置（原） | 是否排定时器 |
|---|---|---|
| `handleProgressMessage` 收到 `COMPLETED` | :290-292 | 有（3000ms） |
| 行程本就 `planned` / `completed`（**主犯**） | :55-61 | **无，只设状态就 return** |
| 从 `getTripTasks` 恢复出的已完成任务（**同源**） | :102-104 | **无，只设状态就 return** |

模板那句 `{{ t('planningPage.autoRedirect', { seconds: 3 }) }}` 是**无条件渲染**的。

### 深层：两条信息不同源

- 文案里的 `3` 是写死的模板常量，定时器里的 `3000` 是另一个写死的源码常量 ——
  谁也没法保证它们一致；
- 更关键的是，**"到底有没有排定时器"这个事实模板根本无从得知**。组件把
  "我要跳转吗"这件事编码在「一个可能为 null 的 timer ref」里，而模板读不到它。

同类结构（"每处分支各自手抄一遍状态赋值"）必然产生这种遗漏：抄三遍，漏一遍，
而漏的那一遍只有在用户真的走到那条分支时才暴露。

## 影响

用户看到"3 秒后自动跳转"却永远不跳转，会误以为页面卡住；对已完成行程重新进入规划页
是最常见的路径之一。

## 复现 / 触发条件

对已完成的行程重新进入 `/trips/{id}/planning`，观察是否跳转。

## 修复方案

### 1. 新增 `frontend-new/src/utils/autoRedirect.ts`

纯逻辑模块（**刻意不 import vue** —— 否则守卫只能扫源码文本，无法执行"倒计时真的
会走到跳转"这条运行时性质）。

```ts
export const AUTO_REDIRECT_SECONDS = 3
export const AUTO_REDIRECT_TICK_MS = 1_000

createAutoRedirect(host, onTick, { seconds, tickMs })
// → { arm(), cancel(), remaining(), isArmed() }
```

- **剩余秒数由它回传**（`onTick`），模板照着渲染 —— "显示几秒"与"真的会跳"在结构上
  不可能再对不上。
- `arm()` 幂等（重复调用不叠加、不重置）；`cancel()` 收掉倒计时与文案，但**不是永久
  作废**，后面再次进完成态仍能重新 arm（与原状 `clearTimeout` + 置 null 的语义一致）。
- 「卸载后不得再跳」由 `host.isActive()`（组件传 `taskScope`）兜住，不靠内部标志位。
- 归零时**先收掉文案再跳转**，避免跳转那一刻页面上还挂着"1 秒后跳转"。

### 2. `PlanningPage`：进完成态的唯一入口

```ts
function markCompleted(versionId?: string): void {
  taskStatus.value = 'completed'
  progress.value = 100
  stage.value = 'SAVE_RESULT'
  stageMessage.value = t('planning.completed')
  if (versionId) resultVersionId.value = versionId
  stopMonitoring()
  autoRedirect.arm()
}
```

三条完成路径全部改走它："漏排定时器"这件事在结构上不再可能发生。失败分支
（`latestTask.status === 'failed'`）顺带补上 `stopMonitoring()` 与错误文案 —— 原先它
也是只 `return`，失败态的轮询不会被停掉。

### 3. 模板与生命周期

- 文案改为 `v-if="autoRedirectIn !== null"` 条件渲染，秒数取自倒计时对象（真实递减
  3 → 2 → 1）；
- `handleViewTrip` / `handleBackToDashboard` 改为 `autoRedirect.cancel()`（原先要各自
  手写 `clearTimeout`）；
- `onUnmounted` 里 `autoRedirect.cancel()` → `navigateScope.dispose()`，顺序固定。

## 遗留 / 取舍

- **仍保留 2s 轮询的裸 `setInterval`**：换成"tick 里重排"的写法会牵动整个
  ISSUE-017 的卸载守卫（`startPolling` / `stopMonitoring` / `isUnmounted` 三者的交互），
  风险大于收益。已同步更新 `verify-task-disposal.mjs` 白名单里该文件的理由文案，
  明确它只剩轮询、自动跳转已改走作用域。
- 倒计时期间用户点"查看行程"会取消倒计时 —— 与原状一致（原状是 `clearTimeout`），
  不会出现"已经在行程页了又被推一次"。

## 验证

新增 `scripts/verify-auto-redirect.mjs` **19 项**（8 行为 + 11 契约）：

- **8 项行为测试**：esbuild 打包真实 `utils/autoRedirect.ts`，在 Node 里**真排定时器、
  真等到跳转时刻过去**，断言回传序列 `3,2,1,null` 与跳转次数；并覆盖"取消后不跳"
  "取消后仍可重新 arm""已释放时既不 arm 也不跳转""每轮只挂一个定时器""seconds=1
  一步就跳"等。
- **11 项契约测试**：扫全仓源码 —— 手写 `autoNavigateTimer` 已消失、完成态只有一个
  入口且自带 `arm()`、三条路径全部收口、失败分支自洽、文案条件渲染且秒数不再写死、
  两个手动跳转按钮都会取消、`onUnmounted` 顺序正确、i18n 双语带 `{seconds}` 占位符。

**反向验证 A**：`git checkout HEAD -- PlanningPage.vue` → **红 8 项**。取证：

```
PlanningPage：仍在维护手写 autoNavigateTimer ref
PlanningPage：缺少统一的完成态入口
PlanningPage：「行程已完成」分支仍在手抄完成态赋值（绕过了统一入口）
PlanningPage：「任务已完成」分支没有走统一入口
PlanningPage：任务失败分支没有停监控
PlanningPage：倒计时文案仍是条件渲染缺失 —— 没有定时器时也会显示「N 秒后跳转」
PlanningPage：「查看行程」没有取消倒计时
PlanningPage：卸载时没有取消倒计时
```

**反向验证 B**（纯模块层，新文件无法 `checkout` 还原，改用语义退化）：归零不跳转、
`cancel` 不真取消、`tick` 不看存活、归零判定 `next > 0` 改成 `next >= 0` → **红 7 项**
（取证：`应跳转 1 次，实际 0`、`cancel 后仍跳了 1 次`、`排程次数异常：3（应为 2）`）；
单独去掉 `isActive` 判定 → "组件已释放时既不 arm 也不 navigate"变红。

恢复后 **19/19 全绿**；`npm run build` 通过并 robocopy 同步 gateway static；
全仓 `mvn -B clean test` 通过。

## 复核结论

三条完成路径收口到唯一入口，倒计时秒数由倒计时对象回传给模板，"文案承诺"与"真的跳转"
从此同源。守卫的两级反向验证均能复现修复前的失效模式。**同意关闭。**
