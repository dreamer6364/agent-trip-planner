# ISSUE-035 · 行程拖拽排序三宗罪：不落库 / setData 缺失导致移错对象 / 天号 NaN 导致活动翻倍

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-035 |
| 优先级 | **P1** |
| 模块 | frontend-new |
| 类型 | 前端-功能 |
| 状态 | **CLOSED**（已修复 1.38.35） |
| 修复人 | 开发 |
| 修复日期 | 2026-10-12 |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |

## 位置

frontend-new/src/views/TripDetailPage.vue:339-370、354-364；frontend-new/src/components/timeline/DayTimeline.vue:49-51、129、132；frontend-new/src/api/trip.ts:70

## 问题描述

1) handleDrop 只改内存中的 currentVersion.activities 并弹成功提示，唯一能写回顺序的 tripApi.saveActivities 全库无调用点；
2) handleDragStart 从不调用 event.dataTransfer.setData()，因此 drop 里 getData('text/plain') 恒返回空串，被 ToInteger 转成 0，恒删除当天第 1 个活动（正确下标其实在 dragFromIndex 里却被忽略）；
3) 重建列表时用 new Date("09:00") → Invalid Date → NaN → `NaN !== dayNumber` 恒 true → otherDays 变成全部活动，activities 被写成 [...全部原活动, ...重排当天活动]，活动翻倍。

## 代码证据

```
TripDetailPage.vue:339-370  handleDrop 只改内存，saveActivities 无调用
DayTimeline.vue:129/132  @dragstart 未 setData；@drop 用 getData('text/plain')
TripDetailPage.vue:354-362  new Date(a.scheduledStart) 对 "09:00" → Invalid Date → NaN
```

## 影响

拖拽排序功能形同虚设且给用户『已保存』的假象；移位对象错误（越拖越乱）；纯时间格式行程拖动后界面出现大量重复卡片，若后续触发写回会把脏数据提交到后端。

## 复现 / 触发条件

1) 打开行程详情拖动活动 → 刷新后顺序复原；
2) 拖动第 4 个活动到第 3 位 → 实际是第 1 个被移动；
3) 对 scheduledStart 为 "09:00" 格式的行程拖动 → 活动数翻倍

## 修复建议

1) handleDrop 后调用 tripApi.saveActivities 落库（并处理失败回滚 UI）；
2) handleDragStart 补 event.dataTransfer.setData('text/plain', String(index))；
3) 重建列表统一使用 activity.day 口径（与 days 分组逻辑一致），对日期解析加 Number.isFinite 校验；
4) 建议直接用 dragFromIndex 而非 dataTransfer 传值。

---

## 修复记录（1.38.35）

### 实际改动

| 文件 | 改动 |
|---|---|
| `frontend-new/src/utils/reorder.ts` | **新增**：`dayNumberOf()` / `sortDayItems()` / `reorderActivities()` 三个纯函数，天号与重排口径收敛到唯一实现 |
| `frontend-new/src/views/TripDetailPage.vue` | `days` 分组改用 `dayNumberOf` + `sortDayItems`；`handleDrop` 改为 async，重排 → 落库 → 回拉 / 失败回滚；源下标取 `dragFromIndex` |
| `frontend-new/src/components/timeline/DayTimeline.vue` | `dragstart` 写入 `dataTransfer`；`drop` 不再把 `getData` 结果硬转成 number |
| `frontend-new/src/i18n/zh-CN.json`、`en-US.json` | 新增 `tripDetail.reorderFailed` |
| `scripts/verify-drag-reorder.mjs` | 新增校验脚本（21 项） |

commit 见 `docs/CHANGELOG.md` 1.38.35 / `docs/BUGFIX.md` 1.38.35。

### 四条缺陷（issue 原文只点出三条）

1. **排序不落库**（原文第 1 条）：`handleDrop` 是同步函数，改完内存直接
   `toast.info('活动顺序已调整')`。全库唯一能写回顺序的 `tripApi.saveActivities`
   （`api/trip.ts:87`）**零调用点**。用户看到成功提示、刷新后复原 —— 假阳性的成功
   反馈比报错更糟。类型检查完全查不出"没调接口"这类缺陷。
2. **移错对象**（原文第 2 条）：`DayTimeline.handleDragStart` 从不 `setData`，
   drop 端 `getData('text/plain')` 恒为空串，再被 `as unknown as number` 硬转成 0
   → 无论拖第几个，移动的永远是当天第 1 个活动。真实下标就躺在 `dragFromIndex` 里。
3. **活动翻倍**（原文第 3 条）：重建侧用 `new Date(a.scheduledStart)` 反推天号，
   `"09:00"` → Invalid Date → `NaN !== dayNumber` 恒真 → 其它天活动被整个保留、
   再拼上重排后的当天活动 → 列表翻倍。
4. **"第四宗罪"（issue 未提，修复过程中发现）**：`days` 里天内排序无条件按
   `scheduledStart` 比较。拖拽改的是 `seq`，列表立刻又被按时间排回去 ——
   就算前三条全修好，松手瞬间顺序也会复原，用户看到"拖了没反应"。
   改为 **seq 主键 / 时间兜底**：未改动的行程 seq 本就是行程顺序，两种口径结果一致，
   因此这个改动对既有数据无副作用。

> **两个 bug 互相掩盖**：第 2 条让"拖第 4 个却动了第 1 个"非常扎眼，
> 但即便补上 `setData`，只要第 3 条的 NaN 天号还在，列表就已经翻倍了 ——
> 修一条不修另一条，现象只会从"移错"变成"翻倍"，不会消失。

### 设计取舍：为什么抽一个 `utils/reorder.ts`

同一个"活动属于第几天"，`days` 分组用 `activity.day`、`handleDrop` 用时间反推 ——
两套算法本身就是 bug 温床（`normalizeActivity` 又保证 `day` 恒为有限正数，
时间反推那条路根本没必要存在）。抽成纯函数后：

- 两侧共用 `dayNumberOf()`，口径漂移在源码层面被杜绝；
- `reorderActivities()` 是纯函数（先 `normalizeActivity` 拷贝、不修改入参、
  非法参数返回 `null`），可以在没有前端测试框架的情况下被脚本直接跑源码验证。

另：`seq` 改为**全局**连编（按天号升序 1..N）。旧实现只重编当天 → 跨天 seq 撞号，
一旦落库，全局排序就会错乱。

### 验证

新增 `scripts/verify-drag-reorder.mjs`（21 项，退出码即结论，`VERBOSE=1` 看细节）。
前端无测试框架（`package.json` 无 vitest/jest），故分两层：

- **行为测试 10 项**：用 esbuild 把 `utils/reorder.ts`（连带 `utils/activity.ts`，
  `@/i18n` 打桩）打成可执行 JS 后**真实执行源码**，断言
  "拖第 4 个到第 2 位得到 A,D,B,C"、"活动总数守恒且无重复"、
  "纯时间判为第 1 天而非 NaN"、"seq 全局连续唯一"、"只动目标天"、
  "越界/原地返回 null"、"不修改入参"、排序主键与兜底；
- **契约测试 11 项**：断言 `setData` 存在、`as unknown as number` 消失、
  源下标取 `dragFromIndex`、调用了 `saveActivities`、失败回滚、成功后回拉、
  `new Date(a.scheduledStart)` 消失、`days` 用 `dayNumberOf`、`sortDayItems`、
  `api/trip.ts` 暴露 `saveActivities`、i18n 双语键齐全。

**反向验证**：4 个源文件 `git show HEAD:` 还原、并移走新增的 `reorder.ts` 后
**1/21 通过**（20 项变红），恢复修复版本后 **21/21**。

`npm run build`（vue-tsc 类型检查 + vite 构建）通过；产物已 robocopy 到
`gateway/src/main/resources/static`（exit 3）；全仓 `mvn -o test` **BUILD SUCCESS**。

### 遗留

1. 后端 `TripService.saveActivities` **每次调用都新建一个版本**（versionNum+1）
   并切换 `currentVersionId`。连续拖 5 次就产生 5 个版本，版本下拉迅速膨胀。
   若希望"微调顺序不产生新版本"，需后端改为覆盖当前版本（另开 issue，本轮不动后端语义）。
2. 拖拽只改顺序、**不重算时间**：移动后各活动仍带原来的 `scheduledStart`。
   "拖动后时间顺延"涉及营业时间窗约束，当前未做。
3. 未做真实浏览器拖放端到端验证（无前端测试框架、本机未起 trip-service）。
   建议上线前手工回归：拖第 4 个到第 2 位 → 顺序正确、数量不变 → 刷新后保持。
