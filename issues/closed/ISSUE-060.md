# ISSUE-060 · 助手听不懂"半句话"：指代、省略与中文口语变体

| 状态 | **CLOSED**（已修复） |
|------|---------------------|
| 优先级 | P2（体验：助手可对话性） |
| 模块 | common-module / plan-service / trip-service |
| 修复版本 | 1.45.0 |
| 修复日期 | 2026-10-18 |

---

## 问题描述

用户第二轮说下面这些话，助手一律回「没能理解这句改稿指令」：

| 用户说的 | 期望 | 实际 |
|----------|------|------|
| 把它删了 | 删掉上一轮提到的景点 | 没能理解 |
| 这个不要了 / 故宫不要了 | 去掉它 | 没能理解 / 抽出「了」再被剥成 null |
| 把故宫删了 | 删故宫 | 没能理解（动词在名字后面） |
| 再来一个 | 再加一个上一轮说的那类 | 没能理解 |
| 故宫提前一小时 | 改故宫的时间 | 判成 diagnose（看成一句抱怨） |
| 挪到下午 | 改时段 | 判成"没能理解" |
| 故宫待 2 小时 | 故宫改为 120 分钟 | 名字捞不出来 |
| 故宫太赶了 | 诊断故宫那天 | 诊断的是全局最满那天 |

共同点：**用户每句话都得把地名重新说全**，否则助手就像失忆。

## 根因

1. **解析是单句无上下文的**：`TripChatService.parseIntent` 只发 `rawInput` + `city` +
   `activities`，不带对话历史，解析层看到「把它删了」就是一串代词加半个动词。
2. **动词表只认书面说法**：只有「删掉 / 去掉」，没有最口语的「删了」；把字句
   （动词在后）、倒装句（名字在前）、复述句（没给名字）三个句式一个都不认。
3. **「挪 / 提前 / 改成 N 小时」没有归属**：`RETIME` 词表里没有搬动类说法，
   于是这类真指令要么落进 diagnose（被当成抱怨），要么直接判"没能理解"。
4. **诊断的点名被忽略**：`diagnoseByCommand` 只有"说了第几天"和"挑最满那天"两条路。

## 修复

- `common-module.UtteranceRules`（新）：`hasPronoun` / `isRepeatRequest` /
  `stripPronoun` / `needsContext` / `lastMentionedName` / `lastCategoryPhrase`。
  锚点**只看 user 消息**（助手的话里常同时有新旧两个名字），必须能在活动清单里
  精确对上，一句话里多个名字取最后出现的那个，补不出来返回 `null`。
- `EditIntentRequest` 新增 `history`；`TripChatService.send()` 在落库当前这句
  **之前**取历史；`EditIntentRules.buildPrompt` 把最近对话写进提示词。
- `EditIntentRules.resolveAnaphora` 放在**解析唯一出口**（`IntentParserService.resolve`
  只有一个 `return`），LLM 与规则兜底两条路径都过；补不出来把代词清掉；
  补全发生在 `describe` 之前。
- 动词表：新增 `REMOVE_BA`（把字句）、`REMOVE_PREFIX`（倒装句，先 `stripScene`）、
  `REPEAT_ADD`（复述，名字组 `{0,20}`）；`REMOVE` 补「删了 / 撤掉 / 划掉 / 拿走」。
  倒装句规则必须排在 `REMOVE` 之前。
- 新增 `MOVE` 词表与 `NAME_BEFORE_DURATION`（名字在时长/搬动词前面）。
- `AlternativeService.diagnoseByCommand` 选天口径：说了第几天 → 点名的景点所在那天 →
  最满那天；点名不存在时如实说明。
- `nearestName` 先 `stripScene` 再抽名（否则「第二天下午太赶了」会把「第二天下午」
  当成景点名）。

## 验收（DoD）

- [x] `common-module.UtteranceRulesTest` 11 项全绿
- [x] `plan-service.EditIntentAnaphoraTest` 17 项全绿（每条"能补上"都配"没上下文就该失败"）
- [x] `trip-service.DayLoadDiagnosisTest` +2（点名选天 / 点名不存在回落）
- [x] `trip-service.TripChatServiceTest` +2（解析请求带历史、历史不含当前这句）
- [x] `scripts/verify-anaphora.mjs` 12 项契约全绿
- [x] 反向验证：6 组语义退化全部变红，恢复后全绿
- [x] 全仓 `mvn -B clean test` **1164 全绿**（1130 + 34）

## 反向验证记录

| 退化 | 红的项数 |
|------|----------|
| 把助手的话也算进锚点 | 1（`UtteranceRulesTest.ignoresAssistantWhenItMentionedAnotherName`） |
| 不做指代补全（`if (false && needsContext)`） | 4 |
| 诊断恒挑最满那天 | 1（`diagnoseHonorsNamedTarget`） |
| 不认倒装句「故宫不要了」 | 3 |
| 不认搬动说法与"名字+时长" | 3 |
| 唯一出口去掉补全 | 契约脚本 1 项 |
