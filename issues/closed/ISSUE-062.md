# ISSUE-062 「第二天太赶了，把故宫删了，再加个咖啡馆」只执行第一个意图

- **优先级**：P1
- **模块**：plan-service / trip-service / frontend-new
- **状态**：✅ 已关闭（1.60.0）
- **日期**：2026-12-10（发现）→ 2026-12-10（关闭）

## 现象

> 用户：第二天太赶了，把故宫删了，再加个咖啡馆
> 助手：只回了诊断结论（或只删了故宫），「再加个咖啡馆」被静默丢掉。

用户发一句话说了三件事：诊断（太赶）+ 删除（故宫）+ 添加（咖啡馆）。
解析层产出**一个** `EditIntent`，编排层只调**一次** `applyEditIntent`，后两句根本没有执行。
这是记忆里长期挂着的「多意图顺序 apply」未做项。

## 根因

1. `IntentParserService.parse` 只产一个意图，整句喂给规则时一串 `else if` 只命中第一个动作。
2. `EditIntent` 没有承载多意图的字段，Feign 响应只有一个 action。
3. `TripChatService.send` 把意图映射成一条 `ItineraryEditCommand` 后只落地一次。
4. 前端 `shouldShowCards` 见到 `applied=true` 就隐藏卡片；即使多意图里还有一步待挑地点，用户也看不到候选卡。

## 修法

- **分句**：新增 `MultiIntentSplitter`，只按 `,，;；` 切，顿号不切
  （「把故宫、颐和园删了」是一次动作，切开就变成两次删除）；小句开头的
  「然后/再/另外」等连接词剥掉。
- **解析**：`IntentParserService.parseMulti` 逐小句走 `resolve(null, segmentRequest)`，
  LLM 守卫 / 指代补全 / 泛指闸门仍在唯一出口；凑够两个完整意图才走多意图，
  否则退回原单意图解析（`intents` 字段保持 null，老响应形状不变）。
  多意图路径刻意只用规则：本机 LLM 429 是常态，逐句再调三次只会拖到超时。
- **自引用陷阱**：顶层字段镜像第一个意图，但必须是 `copy()` 出来的副本。
  直接把 `parts.get(0)` 塞进它自己的 `intents`，Jackson 序列化报
  `Document nesting depth (1002) exceeds the maximum allowed (1000)`（B3 反向验证实测）。
- **落地**：`TripChatService.applyMulti` 按用户说的顺序逐条调用
  `AlternativeService.applyEditIntent` 唯一入口；诊断不写版本、只读当时那步的活动；
  任一步失败不阻断后续；结果合成一条助手消息，`resultJson.steps` 逐条记成败。
  待挑候选/待决策的步骤把候选上浮到顶层，并保存那条可执行意图供 `choose` 继续落地。
- **前端**：`ChatDrawer` 新增 `pendingDecision`，多意图已部分落地（`applied=true`）时，
  剩余待点卡片照常显示。

## 守卫与验证

- 新增 `MultiIntentParserTest` 6 项、`TripChatMultiIntentTest` 3 项、
  `scripts/verify-multi-intent.mjs` 23 项契约（分句口径、唯一出口、顺序执行、
  候选上浮、点选意图、卡片共存）。
- **两级反向验证**：
  - A 级：5 个已有文件退回 HEAD → 守卫 19 项红；
  - B1：只执行第一个意图（`intents.subList(0,1)`）→ 守卫红 1 项 + 单测红 2 项；
  - B2：分句误切顿号 → 守卫红 1 项；初版单测仍全绿（退化没打到最危险输入），
    换成「把故宫删了、加个天坛」用例后单测也红；
  - B3：顶层自引用 → 守卫红 1 项 + `multiIntentResponseSerializes` 红（深度 1002 溢出）。
- `npm run build` 通过并 robocopy 到 gateway 静态目录；
  全仓 `mvn -o -B clean test` **1364 项全绿**（1 skipped）。

## 已知边界

- 顿号不作为分句标志：「把故宫删了、加个天坛」仍按单意图走，只做删除。
  要执行两个动作请用逗号/分号。
- 多意图路径只用规则兜底（不逐句调 LLM）；复杂句式若规则认不出，该小句被跳过，
  其余小句照常执行。
- 每一步各自提交一个版本（复用唯一落地入口），一句话拆两步会产生两个新版本；
  待选择时 `applied=false` 直到点选完成，点选后前端一次性刷新。
