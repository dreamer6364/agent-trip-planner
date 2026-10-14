# ISSUE-048 · TripForm 无日期范围与标题校验，可提交结束早于开始的空标题行程

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-048 |
| 优先级 | **P2** |
| 模块 | frontend-new |
| 类型 | 前端-校验 |
| 状态 | **CLOSED**（已修复） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复日期 | 2026-10-14 |
| 修复版本 | **1.38.48** |
| 提交 | 见 `git log --grep ISSUE-048` |

## 位置

frontend-new/src/components/trip/TripForm.vue:56-58、64-79、178-192
（顺带修）frontend-new/src/components/trip/TripCard.vue:94-99

## 问题描述

canSubmit 只校验非空，不比较 timeEnd >= timeStart；title 允许为空串；两个 datetime-local
输入框没有 min/max 约束。

## 代码证据（修复前）

```ts
// TripForm.vue:56-58
const canSubmit = computed(
  () => !props.loading && !!form.rawInput.trim() && !!form.timeStart && !!form.timeEnd
)
// TripForm.vue:67
title: form.title.trim()   // 允许空串
// TripCard.vue:98
return Math.ceil((end.getTime() - start.getTime()) / (1000 * 60 * 60 * 24)) + 1
```

## 影响

- 脏数据入库：服务端 `CreateTripRequest` 只有 `@NotNull`、`@Size`，**不校验跨度与先后**，
  「开始 10/10、结束 10/01」的请求会被原样接受并落库。
- 前端零拦截：错误提示完全依赖后端返回，而后端这次不会报错，于是用户安静地得到一条坏数据。
- 展示层连带出错：`TripCard` 的 `Math.ceil((end-start)/86400000)+1` 会产出 ≤0 的天数。
- 同一行程两套天数口径：ISSUE-044 已把服务端收敛到**日历日**口径，卡片却仍按小时数取整
  （5/1 22:00 → 5/2 10:00，后端 2 天、卡片 1 天）。
- placeholder 写着「留空则按规划城市自动命名」，代码却只是把空串丢给后端 —— 后端确实有
  `autoTitle` 兜底，但那发生在请求之后，用户回列表才发现标题变了个陌生名字。

## 复现 / 触发条件

创建行程：开始 2026-10-10、结束 2026-10-01、标题留空 → 仍可提交。

## 修复方案

### 1. 新增 `frontend-new/src/utils/tripValidation.ts`（纯模块，无 vue / vue-i18n / pinia 依赖）

这样守卫脚本能用 esbuild 把它单独打成 ESM 在 Node 里跑**真实断言**，不必搭组件测试环境。

| 导出 | 说明 |
|------|------|
| `validateTripDateRange(start, end)` | 返回 `{ ok, code, startMs, endMs, days, exceedsPlanningLimit }`；原因码 `MISSING_START` / `MISSING_END` / `INVALID_START` / `INVALID_END` / `END_NOT_AFTER_START`。要求**严格递增**，同一时刻也拒绝（空区间排不出活动） |
| `parseDateTimeLocal(value)` | 手工拆字段后用 `new Date(y, mo-1, d, h, mi, 0, 0)` **回读比对**确认未溢出；无效返回 `null` |
| `calendarDays(startMs, endMs)` | 自然日 0 点相减再 `Math.round`（夏令时切换日只有 23/25h，直接除一天 ms 会得到 0.958/1.04） |
| `buildTripTitle(raw, {city, rawInput, fallback})` | 四级兜底：用户输入 → 显式城市 → 描述首句（≤20 字、按标点截断、不留尾标点）→ i18n 兜底；一律截断到 `MAX_TITLE_LENGTH` |
| `endMinAttribute(start)` | 结束时间输入框的 `min` 取值 |
| `isTripPlanningBlocked(check)` | 「开始规划」路径是否被拦下 |
| `MAX_PLANNING_DAYS` / `MAX_TITLE_LENGTH` | 60 / 200，分别与后端 `TripDateUtils.MAX_PLANNING_DAYS`、`CreateTripRequest.title` 的 `@Size(max=200)` 同值 —— **由守卫脚本长期对账** |

**为什么不用 `new Date(value)` 直接解析**：它会静默接受 `2026-02-31T10:00`（溢出到 3 月 3 日）
与 `2026-01-01T24:00`（滑到次日零点）。反向验证里实测 `new Date('2026-02-31T10:00')` 返回
`1772503200000`，正是 3 月 3 日。

### 2. TripForm.vue

- `dateCheck` 参与提交判断，并拆成两级：
  - `basicReady` = 描述非空 && 日期合法（**保存草稿**的底线）
  - `canSubmit` = `basicReady && !tooLongForPlanning`（**开始规划**）
- 结束时间输入框绑定 `:min="endTimeMin"`，日期选择器直接禁掉早于开始的选项；手输绕过由校验兜住。
- `handleSubmit` / `handleSaveDraft` 各自再做一次校验，失败时 `toast.error(describeInvalid())`
  给出具体原因；输入框下方同步显示红色行内错误 / 天数 / 上限提示。
- `buildPayload` 的 `title` 改用 `resolvedTitle.value.title`，不再 `form.title.trim()`。
- 标题框加 `:maxlength="MAX_TITLE_LENGTH"`，标题为空时行内显示「留空将自动命名为『…』」。
- 新增中英文 `tripForm.validation.*` / `defaultTitle` / `autoTitleHint` 文案。

### 3. TripCard.vue（issue 里点名的连带影响）

`dayCount` 改为 `Math.max(1, calendarDays(startMs, endMs))`，非法区间兜底到 1；
`new Date(...)` 结果加 `Number.isNaN` 判空。

### 为什么「超 60 天」不算校验失败

后端真就接受这种行程，`TripDateUtils.planningDays()` 也只做截断到 60。一律禁掉会误伤
「先存个 90 天草稿、之后再分段规划」的合法用法 —— 因为**草稿不触发规划**。所以做成：
草稿可存、规划拦下并说明理由。

## 回归守卫

新增 `scripts/verify-trip-form-validation.mjs`，**25 项**：

- **行为测试 14 项**：esbuild 打包真实 `tripValidation.ts` 后执行 —— 正常区间 3 天、跨午夜
  不足 24h 算 2 天、同日 1 天、倒挂被拒、零长被拒、缺失码区分、7 种非法格式全部 reject、
  秒/毫秒变体可解析、60/61 天边界、min 取值、四级标题兜底、超长标题截断到 200。
- **契约测试 11 项**：`TripForm.vue` 的 6 项 + `TripCard.vue` 1 项 + i18n 2 项 +
  **前后端常量对账 2 项**（`MAX_PLANNING_DAYS` ↔ `TripDateUtils`，`MAX_TITLE_LENGTH` ↔
  `CreateTripRequest` 的 `@Size`）。

### 反向验证

**A. 组件还原到 HEAD**（`git checkout HEAD -- TripForm.vue TripCard.vue`）：25 项中 **8 项红**
—— 取证：`TripForm 未引入校验工具`、`timeEnd 输入框没有 min 约束`、`没有 toast 兜底提示`、
`缺少草稿专用判据`、`仍在把可能为空的标题原样发后端`、`标题没有长度上限`、
`TripCard 未复用统一口径`、`TripForm 未传 days/max 两个插值参数`。

**B. `tripValidation.ts` 语义退化**（去掉顺序检查、天数改回 `Math.ceil` 时长口径、日期改用
`new Date`、上限恒 false、标题退回朴素 trim）：**9 项行为红** —— 取证：正常区间 `4` 天（应 3）、
同日区间 `2` 天（应 1）、倒挂区间通过校验、`2026-02-31T10:00` 被误判合法（`1772503200000`）、
`buildTripTitle` 返回空串、61 天不触发上限。

恢复后 **25/25 全绿**。

## 验证结论

- `node scripts/verify-trip-form-validation.mjs` → **25/25 通过**
- `npm run build`（`vue-tsc --noEmit` + vite）通过，产物 robocopy 同步到
  `gateway/src/main/resources/static`
- 全仓 `mvn -B clean test` 通过（本次只改前端源码与脚本，后端测试数不变）

## 遗留 / 未覆盖

- 本次未改服务端。`CreateTripRequest` 仍缺 `@Future` / 跨度校验，绕过前端直接调 API
  依旧能写入倒挂区间 —— 建议后续给服务端补一道（可作为独立 P2 issue）。
- 若日后后端调整 `MAX_PLANNING_DAYS`，守卫脚本会立刻报出前后端不一致。
