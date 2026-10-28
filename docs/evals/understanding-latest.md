# 助手理解能力评测报告

- 时间：2026-10-28T09:41:16.630Z
- 接口：`http://localhost:8083/api/agent/parse-edit-intent`（真实服务，未 mock）
- 语料：40 条（固定北京 3 天行程 fixture，可复现）

## 总体

| 指标 | 数值 |
|---|---|
| 总准确率 | **36/40 (90.0%)** |
| LLM 路径（fallback=false） | 14 条 |
| 规则兜底路径（fallback=true） | 26 条 |
| 解析延迟 P50 / P95 / max / avg (ms) | {p50:1262,p95:4387,max:15918,avg:2434} |

## 按句式分层

| 句式 | 通过 | 说明 |
|---|---|---|
| 直接替换 | 3/4 (75.0%) | 把第三天的天坛公园换成北海公园 |
| 直接删除（倒装/把字句/口语动词） | 4/5 (80.0%) | 帮我把第三天的天坛公园去掉 |
| 新增具名 | 4/4 (100.0%) | 全过 |
| 改时长/搬动 | 4/4 (100.0%) | 全过 |
| 语义诊断（太赶/太满） | 3/4 (75.0%) | 第二天太满了 |
| 交通方式批量改稿 | 4/4 (100.0%) | 全过 |
| 上下文指代（它/这个/再来一个） | 4/4 (100.0%) | 全过 |
| 量词防御（负例） | 3/3 (100.0%) | 全过 |
| 泛指类别 → 点选闸门 | 3/4 (75.0%) | 换个博物馆 |
| 寒暄/非改稿 → 转对话 | 4/4 (100.0%) | 全过 |

## 失败明细

- **[replace]「把第三天的天坛公园换成北海公园」**：期望 target=天坛公园，实际 "第三天的天坛公园"
  - 实际：`{"action":"replace","targetName":"第三天的天坛公园","newName":"北海公园","day":3,"needChoice":false,"fallback":true,"confidence":0.8,"notice":null}`
- **[remove]「帮我把第三天的天坛公园去掉」**：期望 target=天坛公园，实际 "第三天的天坛公园"
  - 实际：`{"action":"remove","targetName":"第三天的天坛公园","newName":null,"day":3,"needChoice":false,"fallback":true,"confidence":0.75,"notice":null}`
- **[diagnose]「第二天太满了」**：期望 day=2，实际 null
  - 实际：`{"action":"diagnose","targetName":null,"newName":null,"day":null,"needChoice":false,"fallback":false,"confidence":1,"notice":null}`
- **[vague-choice]「换个博物馆」**：期望 needChoice=true，实际 false
  - 实际：`{"action":null,"targetName":null,"newName":null,"day":null,"needChoice":false,"fallback":true,"confidence":0,"notice":"没能理解这句改稿指令"}`

## 全量明细

| # | 句式 | 语料 | 结果 | action | target | new | day | needChoice | 路径 | ms |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | replace | 把故宫换成颐和园 | ✅ | replace | 故宫 | 颐和园 | 1 |  | llm | 3540 |
| 2 | replace | 颐和园换成圆明园 | ✅ | replace | 颐和园 | 圆明园 |  |  | rule | 1557 |
| 3 | replace | 王府井大街换成南锣鼓巷 | ✅ | replace | 王府井大街 | 南锣鼓巷 | 1 |  | llm | 3961 |
| 4 | replace | 把第三天的天坛公园换成北海公园 | ❌ | replace | 第三天的天坛公园 | 北海公园 | 3 |  | rule | 1548 |
| 5 | remove | 去掉圆明园 | ✅ | remove | 圆明园 |  |  |  | rule | 1199 |
| 6 | remove | 故宫不要了 | ✅ | remove | 故宫 |  |  |  | rule | 1243 |
| 7 | remove | 把五道营胡同删了 | ✅ | remove | 五道营胡同 |  | 2 |  | llm | 3999 |
| 8 | remove | 删了前门大街 | ✅ | remove | 前门大街 |  |  |  | rule | 1127 |
| 9 | remove | 帮我把第三天的天坛公园去掉 | ❌ | remove | 第三天的天坛公园 |  | 3 |  | rule | 1180 |
| 10 | add | 加上什刹海 | ✅ | add |  | 什刹海 |  |  | llm | 3287 |
| 11 | add | 增加雍和宫 | ✅ | add |  | 雍和宫 |  |  | llm | 3224 |
| 12 | add | 加个景山公园 | ✅ | add |  | 景山公园 |  |  | rule | 1213 |
| 13 | add | 想看京剧，加个梨园剧场 | ✅ | add |  | 梨园剧场 |  |  | rule | 1210 |
| 14 | retime | 故宫待 2 小时 | ✅ | retime | 故宫 |  |  |  | rule | 1188 |
| 15 | retime | 颐和园只留 90 分钟 | ✅ | retime | 颐和园 |  | 2 |  | llm | 3552 |
| 16 | retime | 天坛公园提前一小时 | ✅ | shift | 天坛公园 |  | 3 |  | llm | 2404 |
| 17 | retime | 把故宫挪到下午 | ✅ | move | 故宫 |  |  |  | rule | 1262 |
| 18 | diagnose | 太赶了 | ✅ | diagnose |  |  |  |  | rule | 1043 |
| 19 | diagnose | 第二天太满了 | ❌ | diagnose |  |  |  |  | llm | 4104 |
| 20 | diagnose | 行程太累了，帮我看看 | ✅ | diagnose | 行程 |  |  |  | rule | 1097 |
| 21 | diagnose | 故宫太赶了 | ✅ | diagnose | 故宫 |  | 1 |  | llm | 4173 |
| 22 | transport | 请你帮我把所有的行程的工具 都换成地铁 | ✅ | transport |  | 地铁 |  |  | rule | 1265 |
| 23 | transport | 交通全部换成打车 | ✅ | transport |  | 打车 |  |  | rule | 1244 |
| 24 | transport | 把第二天的交通换成步行 | ✅ | transport |  | 步行 | 2 |  | rule | 1102 |
| 25 | transport | 所有出行方式都换成地铁 | ✅ | transport |  | 地铁 |  |  | rule | 1215 |
| 26 | anaphora | 把它删了 | ✅ | remove | 颐和园 |  | 2 |  | llm | 3321 |
| 27 | anaphora | 这个不要了 | ✅ | remove | 颐和园 |  |  |  | rule | 1189 |
| 28 | anaphora | 把它换成北海公园 | ✅ | replace | 颐和园 | 北海公园 |  |  | rule | 1136 |
| 29 | anaphora | 再来一个 | ✅ | add |  | 再来一个 |  | Y | llm | 3336 |
| 30 | quantifier-guard | 把所有的都删了 | ✅ | remove |  |  |  |  | rule | 1113 |
| 31 | quantifier-guard | 全部不要了 | ✅ | remove | 全部 |  |  |  | rule | 1217 |
| 32 | quantifier-guard | 把所有的行程都换成颐和园 | ✅ | replace | 行程 | 颐和园 |  |  | rule | 1342 |
| 33 | vague-choice | 加个咖啡馆 | ✅ | add |  | 咖啡馆 |  | Y | llm | 3932 |
| 34 | vague-choice | 换个博物馆 | ❌ | null |  |  |  |  | rule | 1207 |
| 35 | vague-choice | 加点特色美食 | ✅ | add |  | 特色美食 |  | Y | llm | 4387 |
| 36 | vague-choice | 推荐个老字号涮肉 | ✅ | add |  | 老字号涮肉 |  | Y | llm | 3735 |
| 37 | chat | 你好呀 | ✅ | null |  |  |  |  | rule | 1241 |
| 38 | chat | 今天天气怎么样 | ✅ | null |  |  |  |  | rule | 1201 |
| 39 | chat | 谢谢你 | ✅ | null |  |  |  |  | rule | 1140 |
| 40 | chat | 北京有什么好玩的 | ✅ | null |  |  |  |  | rule | 15918 |

> 复跑：`node scripts/eval-understanding.mjs [baseUrl] [outFile]`
