# ISSUE-061 「把所有的行程的工具 都换成地铁」被解析成「把「都」换成地铁」

- **优先级**：P1
- **模块**：common-module / plan-service / trip-service
- **状态**：✅ 已关闭（1.46.0，含 E2E 追加的量词守卫）
- **日期**：2026-10-18（发现）→ 2026-10-18（关闭）

## 现象（用户截图）

> 用户：请你帮我把所有的行程的工具 都换成地铁
> 助手：没找到要替换的景点「都」。换个说法再试试？
> 这一次没有改动行程

## 根因（三层叠加）

1. **交通方式改稿这个动作根本不存在**：解析层只有 replace/remove/add/retime/diagnose
   五类，而行程数据里每段交通有 `transport_mode`、路线服务支持
   transit/drive/walk/bike 四种模式 —— 能力在，链路没接。
2. **REPLACE 的懒惰匹配把量词抽成地名**：「把所有的行程的工具都换成地铁」
   走 REPLACE 会把「都」抽成目标景点（`{1,20}?` 贪吃路径恰好停在量词后），
   报出「没找到要替换的景点「都」」。
3. **语音转写**：原句里没有「交通」二字（「交通工具」被转成「工具」），
   就算加了 transport 分支、只认「交通」话题词也照样漏。

## 修法

- 新增 `common-module.TransportModeRules`（单一真源）：话题词（覆盖「行程的工具」）、
  方式词表、动作词表、原词→规范模式归一化（认不出返回 null）。
- `EditIntentRules`：新动作 `transport`，三件套判据（话题+方式+动作）且排在
  REPLACE 之前；`stripQuantifier` 量词防御（replace/remove 目标剥掉 所有的/全部/都，
  剥空 → 不完整，请用户说清楚）；`isComplete`/`describe`/`resolveAnaphora`/
  buildPrompt 同步。
- `AlternativeService`：`transportByCommand`（写 `forced_mode` → 全量重算 →
  顺延受影响当天 → 统一 `commitVersion`）；`applyLeg` 一票优先采用 forced_mode，
  路线接口返回不再覆盖；跨天段与指定天以外的段不动。

## 守卫

`TransportModeRulesTest` 7 + `EditIntentTransportTest` 7 + `TransportCommandTest` 4
+ `IntentParserServiceTest` +3 + `scripts/verify-transport.mjs` 31 项契约。

E2E 追加发现：「把所有的都删了」被 LLM 猜成删第一天的午餐并真删了 →
`IntentParserService.quantifierBatchGuess`（强量词句里删除/替换目标必须在原话里，
否则退回规则兜底）。

## 反向验证（5 组语义退化全红）

| 退化 | 红 |
|---|---|
| parse 不认交通改稿（`if (false && …)`） | 3 |
| applyLeg 忽略 forced_mode | 2 |
| transportByCommand 不写 forced_mode | 3 |
| stripQuantifier 不剥量词 | 1 |
| 契约脚本反向（去掉 `from.put("forced_mode", …)`） | 1 |
| 不拦 LLM 猜目标（`quantifierBatchGuess` 退化为恒 false） | 1 |

恢复后全绿；全仓 `mvn -o clean test` **1185 全绿**（1164 + 21）。

## 教训

1. **探针要能探出退化**：fixture 的段间距离 >1km 时默认模式就是 transit，
   「换成地铁」退化后照样全绿 —— 用例改用与默认值不同的「步行」才探得出
   applyLeg 忽略 forced_mode。
2. **语音输入要在判据层兜**：转写丢字（交通工具→工具）不是用户的错，
   话题词表必须覆盖常见转写形态；但裸「工具」不认（误伤风险大）。
3. forced_mode 留在新版本 JSON 是故意的：它记录用户偏好，后续局部重算
   不得悄悄改回默认。
