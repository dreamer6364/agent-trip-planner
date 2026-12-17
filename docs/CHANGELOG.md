# 版本更新日志

TripForge 的所有重要变更都会记录在此文件中。

**重要：每次功能改动都必须在此文件中记录，包括新增功能、优化、重构等。新记录追加在最上方，格式为 `## [版本号] - YYYY-MM-DD`。**

**版本号规则**：采用 `主.次.修订` 三段十进制（基线 1.11.0）。功能新增/增强 → 次版本 +1（如 1.11.0 → 1.12.0）；修复/部署/文档等非功能性变更 → 修订号 +1（如 1.12.0 → 1.12.1）。**每次会话内的功能变化都必须当场写入本文件（纯修复类同时写 `docs/BUGFIX.md`），不得留到以后补记。**

> **基线说明**：本文件于 2026-09-25 重置，此前的历史版本记录已按要求舍弃，不作为追溯依据。
> 当前基线版本为 **1.11.0**，其后所有变更以此为起点递增。

---

## [1.63.0] - 2026-12-17

### 功能：兜底策略升级——素材增强的二次 LLM 生成（enhanced-fallback）

旧行程兜底是「LLM 失败 → 直接确定性拼装」：目的地在静态表就用静态景点排程，
不在则退化成「市中心/当地美食街/城市公园」占位行程，质量断崖。现在兜底前先补素材、
再给 LLM 一次机会（只调一次），失败仍回落原确定性兜底，保证行程必出。

**分层设计**（两级兜底全部升级）：

- **plan-service 本地回退**：`TripPlanningAgent.planDetailedItinerary` 的 catch 回退处，
  落 `generateLocalItinerary` 之前新增 `tryEnhancedLlmGeneration`——
  目的地命中 `CITY_ATTRACTIONS` 静态表 → 静态景点作素材（`materialSource=static`）；
  未命中 → `PoiSearchService.searchCityDiverse` 高德在线检索真实 POI 作素材
  （`materialSource=amap-poi`）。ctx 已有解析景点（含用户必去 must）优先保留，
  素材去重补位（上限 40 条防 token 爆炸），产物走完整 postPipeline，与主路径质量对齐。
- **plan-service 新端点**：`POST /api/agent/plan-itinerary/enhanced-fallback`，
  供 trip-service 兜底链路回调；成败语义沿用 ISSUE-020 信封口径。
- **trip-service 兜底链路**：`TripService.createTrip` 兜底 catch 里，内联静态兜底之前
  新增 `tryEnhancedFallbackPlanning`——经 Feign 调上述端点做素材增强二次生成
  （用户勾选景点透传、city 由 plan-service 从 rawInput 现场识别），成功按主路径同一套
  映射/校验落库，`planner=enhanced-fallback` 如实暴露来源；字段映射抽成
  `mapPlanServiceActivities` 供主路径与兜底共用。
- **预算控制**：素材增强生成只调一次 LLM、不重试（主路径已含调用层 2 次 + 解析层 2 轮重试），
  仍失败即回落确定性兜底——避免把创建链路拖成多轮 LLM 串行等待。
- **边界**：换版规划（variant）不走素材增强——其自带排除/修复机制，混入静态素材会破坏
  「同主题不同内容」语义；目的地未识别出、静态表与高德 POI 双双为空时直接跳过回落，
  行为与旧兜底一致。

## [1.62.0] - 2026-12-10

### 功能：口语简称智能补全 + 礼貌前缀剥离（ISSUE-064）

用户说「请你把博物馆换成咖啡店」，行程里真实景点叫「警察局博物馆」时，老口径只做
**精确 + 前缀**匹配——「博物馆」是后缀子串而非前缀，定位不到，整轮改稿静默失败。

- **`EditIntentRules.matchActivityName`**：匹配优先级从「精确 → 前缀」扩成
  **精确 → 互为前缀 → 包含**。包含匹配**仅当行程里只有一个候选含该词时才采用**；
  多个候选（如同时有"警察局博物馆"和"中国丝绸博物馆"）交回用户说清楚，不替用户猜。
  保留早期"博物馆 ≠ 中国丝绸博物馆"的谨慎，只是把"永不匹配"改成"唯一命中才匹配"。
- **`IntentParserService.resolve` 唯一出口**：指代补全之后、泛指闸门之前新增
  `resolveShortName`，用行程真实活动名补全 `targetName`（及 swap 的 `newName`），
  LLM 与规则两条解析路径都覆盖；摘要同步替换，用户看到的解释与真正改的对象一致。
  三条硬约束：只补原话里确实写出来的词（防 LLM 幻觉目标坐实）、只补要定位的对象
  （`replace`/`add` 的 `newName` 是用户要写入的新地点，绝不改写）、多候选不猜。
- **`EditIntentRules.parse` 入口**：统一调 `stripLead` 剥句首礼貌前缀（请你/请帮我/帮我/麻烦…）。
  原先只在 swap 路径剥，REPLACE 的懒惰名字组会把"请你把博物馆"整个吞成 `targetName`，
  简称补全也就无从下手。放在入口让 replace/remove/move/shift 一次全受益。
- 守卫 `scripts/verify-short-name.mjs`（7 项）、单测 +7 项；两级反向验证：
  A 级旧实现守卫 6/6 红，B 级七种语义退化（不做包含/不查唯一/出口不补/不校验原话/
  补 newName/不同步 summary/不剥前缀）全部被守卫与单测探出。
- 全仓 **1374 项测试全绿**；真实 parse 接口对原句返回 `targetName=警察局博物馆`；
  端到端对话「请你把博物馆换成咖啡店」→ 新版本 feedback「替换景点: 警察局博物馆 -> 咖啡店」。

## [1.61.0] - 2026-12-10

### 功能：通用多意图——无标点连接词、顿号条件拆分、任意动作按序完成（ISSUE-063）

1.60.0 只解决了「用逗号分开的三件事」。用户实际还会说「把故宫删了再加个天坛」（没有逗号）或
「把故宫删了、加个天坛」（顿号）。现在一次输入里的任意多个、任意类型请求都会按顺序解析并落地。

- **`plan-service`**：`MultiIntentSplitter` 新增连接词分隔（然后/接着/再/另外/并且/同时/还有…），
  不用标点也能拆；顿号先作候选分隔，再由解析侧的"完整意图"判定决定是否真的拆两步。
  「把故宫、颐和园删了」切开后凑不够两个完整意图，`parseMulti` 自动整句回退单意图，
  不会变成两次半截删除。`IntentParserService.parseSegment` 统一做完整性过滤、指代补全与候选查询回填，
  每个小句仍走 `resolve` 唯一出口，LLM 守卫/泛指闸门一处不绕。
- **`trip-service`**：`applyMulti` 不对动作类型设白名单，`move/transport/undo/shift/swap` 与
  `diagnose/remove/add` 一视同仁，按用户说的顺序逐条调用 `AlternativeService.applyEditIntent`。
- **守卫**：`MultiIntentParserTest` 8 项、`TripChatMultiIntentTest` 4 项、
  `scripts/verify-multi-intent.mjs` 27 项契约。
  两级反向验证：A 级 6 文件退 HEAD → 守卫 6 项红 + 单测 2 项红；
  B1 只执行首个意图 → 守卫 2 项 + 落地单测 3 项红；
  B2 连接词/顿号不切 → 守卫 1 项 + 单测 2 项红；
  B3 动作白名单 → 六类动作用例红（期望 6 实得 3）。
- **验证**：全仓 `mvn -o -B clean test` **1367 项、1 skipped，全绿**。
  真实链路验证：解析接口一句返回 5 个意图（remove/add/move/transport/undo）；
  网关对话「第二天太赶了，把锦里删了再加个茶馆」一次返回 diagnose → remove → add 三步且已落地；
  五条请求版本 remove → add → move → transport → move，`resultJson.steps` 逐步记录成败。

## [1.60.0] - 2026-12-10

### 功能：一句话多意图顺序执行（ISSUE-062）

用户原句「第二天太赶了，把故宫删了，再加个咖啡馆」过去只解析出第一个动作，后两句被静默丢掉。
现在按说的顺序拆成诊断（只读）+ 删除 + 添加三步执行，合成一条助手回复。

- **`plan-service`**：新增 `MultiIntentSplitter`（只按逗号/分号分句，顿号不切——
  「把故宫、颐和园删了」是一次动作）；`IntentParserService.parseMulti` 逐小句走
  `resolve` 唯一出口（LLM 守卫/指代补全/泛指闸门不绕开），凑够两个完整意图才走多意图路径，
  否则原单意图解析一字不改；不足两意图时 `intents` 字段保持 null。
  `EditIntent` 新增 `intents` 字段和 `copy()`——顶层字段镜像第一个意图，但必须是副本，
  否则 JSON 序列化与 `toString()` 自引用递归（反向验证实测栈溢出）。
- **`trip-service`**：`TripChatService.send()` 检测到 `intents` ≥2 后交给 `applyMulti`：
  按用户说的顺序逐条调用 `AlternativeService.applyEditIntent` 唯一落地入口，
  诊断建议按当时那一步的活动算，任一步失败不阻断后续；
  结果聚合到一条助手消息（`resultJson.steps` 可复盘每步成败），
  待挑地点/待决策的步骤把候选浮到顶层并保存那条可执行意图供点选继续落地。
  单意图响应没有 `intents`，这条分支对老行为无感。
- **`frontend-new`**：`ChatDrawer.shouldShowCards` 认 `pendingDecision`——
  多意图已经落地一部分（`applied=true`）时，剩余待点卡片不能被隐藏。

### 守卫与验证

- 新增 `MultiIntentParserTest` 6 项、`TripChatMultiIntentTest` 3 项、
  `scripts/verify-multi-intent.mjs` 23 项契约（分句口径、唯一出口、顺序执行、
  候选上浮、点选意图、卡片显示共存）。
- 两级反向验证：A 级 5 个已有文件退回 HEAD → 守卫 19 项红；
  B 级 3 组语义退化（只执行第一个意图 / 分句误切顿号 / 顶层自引用）→ 守卫与单测均红。
  B2 初版单测全绿暴露了"退化没打到最危险输入"，补了顿号用例后才真正探出。
- 全仓 `mvn -o -B clean test` **1364 项全绿**（1 skipped）；前端 `npm run build` 通过，
  产物已同步到 gateway 静态目录。

## [1.59.2] - 2026-12-09

### 文档：量化评测复测与快照同步

- `docs/evals/understanding-latest.md`：40 条语料复测（1.59.1），总准确率仍 90.0%
  （本机 LLM 不可用，40 条全走规则兜底）；语义诊断 4/4、改时长 3/4。
- `docs/evals/quantitative-report-2026-10-28.md`：追加 2026-12-09 复测段——
  三处解析缺陷仍在（「第 N 天的」前缀不剥、`NAME_BEFORE_DURATION` 贪婪回溯、
  泛指替换不走 needChoice），LLM 丢 day 仅限 LLM 路径；parse 规则路径
  P50 964ms / avg 2064ms；头部注明测试规模现状以 TESTING.md（1364 项）为准。
- 删除空的 `docs/生成记录/` 目录（正式目录为 `docs/generation-log/`）。

## [1.59.1] - 2026-12-09

### 文档：按 as-built 现实重写架构/模块/API/PRD/测试/README

功能与代码未变，本轮只修正文档与实现脱节的问题。旧文档仍在描述未落地的设计
（独立 `geo-service`、Socket.io、8080 端口、异步创建任务、CP-SAT 精确求解、
`code/message/timestamp` 响应格式），会把读者和面试讲解带到错误结论上。

- **`docs/架构设计.md`**：重写为 as-built 架构。明确 7 模块、8081–8086 端口、
  “创建行程同步 Feign、反馈重规划异步 Kafka”两条链路、Redis 分库、Flyway、
  安全与可观测性；新增“已知边界”和“设计取舍”。
- **`docs/后端模块架构.md`**：按实际包结构重写各模块职责、关键类、对外/内部接口、
  Kafka topic、数据库表归属与依赖方向；删除不存在的 `geo-service`/`Solver Engine` 描述。
  按代码校正包内类名（`AuthUserClient`、`TripAccessProvider`、`PlanTask` 等），并把
  `pois`/`audit_logs`/`system_configs` 标注为“只建表、当前无代码读写”，不再归给具体服务。
- **`docs/API.md`**：基础地址改为 `http://localhost:8086`；统一响应改为
  `success/data/error/meta/requestId`；补齐 `/api/auth`、`/api/users`、`/api/trips`、
  `/api/plan`、`/api/agent`、`/api/notifications` 与 STOMP `/ws/notify` 的真实契约；
  增加“前端轮询兜底”“导出仅 json/ics/pdf/template”等实况说明；`POST /api/trips/{id}/plan`
  标注为同步阻塞执行（202 仅为历史状态码），`POST /api/trips/{id}/versions` 才是 Kafka 异步；
  WebSocket 目的地统一为 `/user/queue/progress`、`/user/queue/notification`。
- **`docs/需求文档.md`**：保留产品需求，补充 ✅/🟡/⬜ 实现状态；超时口径修正为
  前端澄清 60s / 后端 45s、规划前端 300s / 后端 180s；明确未实现范围
  （游客本地存储、CP-SAT、多人协作、前端 STOMP、Prometheus 等）。
- **`TESTING.md`**：改为实际测试结构（标准 `src/test`、无 `unit|integration|e2e` 分层）、
  `StubDownstreamServers`、网关 `@SpringBootTest` 隔离方式、3 个 CI 工作流、
  当前 172 个测试类 / 1364 项测试基线；注明 Testcontainers 依赖已声明但未使用。
- **`README.md`**：技术栈更新为 Spring Boot 3.5.16 / Spring Cloud 2025.0.3 /
  LangChain4j 0.35.0；快速开始改为“只建空库，Flyway 自动迁移”，移除手工执行
  `init-sql/01~04`；演示账号口令修正为 `Test@123`；补充文档索引与同步/异步链路说明。
- **`AGENTS.md`**：同步后端版本表（Boot 3.5.16 / Cloud 2025.0.3 / LangChain4j 0.35.0 等）、
  服务职责边界（plan-service 只写自己的任务/缓存表）、Kafka topic 与内部接口示例、
  实际测试目录结构、`mvnw` 命令与 Docker 端口示例；不再把“分层测试目录”“Plan Service
  禁止直接写库”等与现实现冲突的规则留在规范里。
- **`docs/generation-log/README.md`**：新增说明，把早期生成记录标记为历史资料，
  明确其中 Socket.io / 8080 / 独立 geo-service 等设计不是当前契约，并指向 as-built 文档。

**涉及文件**：`docs/架构设计.md`、`docs/后端模块架构.md`、`docs/API.md`、
`docs/需求文档.md`、`TESTING.md`、`README.md`、`AGENTS.md`、
`docs/generation-log/README.md`、本文件。

**验证方式与结果**

| 验证项 | 结果 |
|--------|------|
| 端口/路径与 `RouteConfig`、各 `application.yml` 核对 | 8081–8086 一致 |
| 响应结构与 `ApiResponse`/`GlobalExceptionHandler` 核对 | `success/data/error/meta/requestId` 一致 |
| 数据库表与 `db/migration/V1~V5` 核对 | 13 张表一致；`pois`/`audit_logs`/`system_configs` 确认无 Java 读写点 |
| 计划任务/地理编码/通知/认证字段与实体、DTO 核对 | 字段名与枚举值一致（含 `REPLAN_COMPLETED`/`REPLAN_FAILED`） |
| 网关路由与 `RouteConfig` 核对 | 6 条路由、限流阈值、公开路径一致 |
| `AGENTS.md` 版本/命令/目录与实际 `pom.xml`、`src/test` 核对 | 一致；命令改用 `mvnw` |
| Markdown 相对链接检查 | 0 个断链 |
| 测试基线与 `target/surefire-reports` 统计 | 172 类 / 175 报告 / 1364 项，0 失败 / 0 错误 / 1 跳过 |
| `git diff --check` | 无行尾/空白错误 |

---

## [1.59.0] - 2026-11-23

### 功能：架构边界自动守卫与高德地图 Canvas 警告降级开关

- **架构边界（P2-13）**：新增 ArchUnit 依赖与 `ServiceBoundaryTest`（gateway 模块），
  自动校验 trip/plan/gateway/notification/worker 之间不存在跨服务内部包依赖；
  放在最后构建的 gateway 模块，保证 sibling `target/classes` 已就绪。
- **地图警告（P2-14）**：新增 `VITE_AMAP_ENABLE_SATELLITE` 构建开关（默认 true）。
  设为 false 时隐藏卫星图层按钮并禁用切换，减少高德 JS API 内部 Canvas `getImageData`
  读回带来的 `willReadFrequently` 控制台警告；该警告来自第三方 SDK，不影响功能。
- README 补充「已知前端警告」说明。

**验证结果**：`npm run build` 通过；全仓测试 1355 项，0 失败 / 0 错误 / 1 跳过
（新增 4 项架构测试）；打包 BUILD SUCCESS；8081–8086 全部 UP。

---

## [1.58.0] - 2026-11-23

### 功能：数据库迁移接入 Flyway，版本化与校验由框架接管

此前建库完全依赖手工按顺序执行 `init-sql/*.sql`，多环境容易漏执行或顺序错乱。
本轮把脚本转换为 Flyway 版本化迁移，并指定 trip-service 为唯一迁移执行方，
避免多个服务启动时并发迁移同一库。

- `init-sql/01~06` 原样复制为 `trip-service/src/main/resources/db/migration/V1__schema.sql`
  至 `V5__migration_20261022.sql`，脚本内容不变。
- `trip-service/pom.xml` 增加 `flyway-core` 与 `flyway-mysql`；Spring Boot BOM 管理版本。
- `application.yml` 配置 `baseline-on-migrate=true`、`baseline-version=5`：存量库只写历史表、
  不重放 V1~V5；全新空库仍按 V1~V5 顺序执行。可用 `FLYWAY_ENABLED=false` 关闭。
- `init-sql/` 保留为脚本来源与 CI `init-sql-check.yml` 的输入；后续新增迁移需同时更新
  `init-sql/` 与 `db/migration/`，并递增版本号。

**涉及文件**：`trip-service/pom.xml`、`trip-service/src/main/resources/application.yml`、
`trip-service/src/main/resources/db/migration/V1~V5`（新增）、本文件。

**验证结果**：`mvn -o -pl trip-service -am compile` 通过；`mvn -o -pl trip-service test`
341 项通过；全仓测试与打包见本轮 CI 记录。离线构建需先在线解析一次
`jackson-dataformat-toml`（Flyway 传递依赖），已缓存。

---

## [1.57.0] - 2026-11-22

### 功能：Agent 轻量可观测指标，并修正澄清链路重试导致的预算膨胀

此前只能靠日志排查「澄清慢」「MCP 不可用」「工具失败」。本轮增加零依赖的进程内指标，
并通过指标发现了 1.56.2 尚未覆盖的超时边界问题。

- **指标端点**：新增 `GET /api/agent/observability`，返回澄清调用量/成功率/降级数/超 30s 次数、
  澄清耗时 avg/p95/max、MCP 与工具调用成功率。指标在 `AgentObservability` 中用原子计数与有界样本实现，
  进程重启后归零，不引入 Micrometer/Prometheus 依赖。
- **埋点**：`AgentController.clarify`、`AmapMcpService.callTool`、`AgentToolSession.execute`
  分别记录对应指标；新增 `AgentObservabilityTest` 覆盖计数与分位数。
- **预算膨胀修正（重要）**：1.56.2 把后端单次 LLM 超时收敛到 45s，但 `ZhipuChatModel`
  默认对瞬时故障重试 2 次，实测最坏耗时 **93.9s**，仍会超过前端 60s。现新增
  `maxAttempts` 构造参数：澄清链路用 1 次尝试，离线规划仍保留 2 次；
  `ZhipuChatModelRetryTest` 验证两种模式。
- 冒烟：修复后再调用 `/api/agent/clarify`，耗时 **4.47s**，success=true、
  candidates=6；`/api/agent/observability` 同步显示 total=1、slowOver30s=0。

**涉及文件**：
`plan-service/.../agent/AgentObservability.java`（新增）、
`plan-service/.../controller/AgentController.java`、
`plan-service/.../agent/mcp/AmapMcpService.java`、
`plan-service/.../agent/tool/AgentToolSession.java`、
`plan-service/.../agent/ZhipuChatModel.java`、
`plan-service/.../agent/clarify/PoiClarifyService.java`、
测试 `AgentObservabilityTest`、`ZhipuChatModelRetryTest`（新增）。

**验证结果**：定向 16 项通过；全仓测试 1349 项，0 失败 / 0 错误 / 3 跳过；
`mvn -o package -DskipTests` 8 模块 BUILD SUCCESS；8081–8086 全部 UP；
运行态冒烟通过（见上）。

---

## [1.56.2] - 2026-11-22

### 修复：澄清接口前后端超时边界错配

`/api/agent/clarify` 是提交规划前同步等待的交互接口。前端 Axios 全局默认 30s，
而后端允许 60s，且 LLM 还会重试；实测一次澄清耗时 30.68s，前端已抛出
`ApiError: 请求超时，请重试` 并降级为直接规划，后端却仍在继续调用 LLM + 高德 POI，
造成白跑与误导性提示。

- 后端 `plan.clarify.timeout-seconds` 由 60s 收敛到 45s，保证服务端预算早于客户端。
- 前端 `planApi.clarify` 单独设置 60s 超时（全局仍为 30s），留出网络与排队余量。
- 澄清超时捕获后改为 `toast.info`：明确告知「智能挑选超时，已按原需求继续规划」，
  不再显示「请求超时，请重试」这种看似失败的文案；中英文案同步。

**涉及文件**：`plan-service/src/main/resources/application.yml`、
`frontend-new/src/api/plan.ts`、`frontend-new/src/components/trip/TripForm.vue`、
`frontend-new/src/i18n/{zh-CN,en-US}.json`。

**验证结果**：`npm run build` 通过；全仓测试 1347 项，0 失败 / 0 错误 / 1 跳过；
`mvn -o package -DskipTests` 8 模块 BUILD SUCCESS；8081–8086 全部 UP；
冒烟登录 + `/api/agent/clarify` 耗时 40.8s，success=true，candidates=4，未再触发 30s 超时。

---

## [1.56.1] - 2026-10-23

### 修复：从介绍页登录后被带入新建规划页

未登录用户从介绍页点击主 CTA「开始规划」时，原本直接跳 `/trips/create`，
守卫重定向到 `/login?redirect=/trips/create`，登录成功后回到新建规划页而不是主页。
现改为未登录时跳 `/login`，登录成功默认进入 `/dashboard`；直接访问受保护页仍保留原路返回。

**涉及文件**：`frontend-new/src/views/LandingPage.vue`。

---

## [1.56.0] - 2026-10-23

### 功能：统一 Agent Tool 层（ReAct / 对话 / MCP 共用一套工具治理）

ReAct、对话天气查询和 MCP 调用原本各自维护工具清单和调用边界。本轮抽出统一工具注册与执行层，
`TripPlanningAgent` 主规划流水线保持不变。

- 新增 `AgentTool`、`AgentToolSpec`、`AgentToolContext`、`AgentToolResult`、`AgentToolTrace`、
  `ToolScope`、`ToolSource`、`ToolPolicy`、`AgentToolRegistry`、`AgentToolExecutor` 等 16 个类，
  统一目录生成、参数校验、只读约束、预算、超时、去重、截断与 trace。
- 内置 `geocode`、`distance`、`search_restaurants` 接入真实服务；`McpAgentTool` 适配 MCP。
- 场景策略：`REACT_PLAN` 6 次总调用 / 15s；`CHAT` 2 次总调用 / 8s 且白名单仅 `maps_weather`；
  `EDIT` 禁止工具调用。
- `ReActAgent` 与 `AgentChatService` 改用 registry + executor；保留 `mcp` 别名与 JSON 字符串参数；
  结果新增 `toolTrace` / `toolSummary`；`plan.react.max-iterations` 可配置。
- MCP `isError=true` 与空结果统一映射为失败 observation，补充对应测试。

**验证**：定向 39 项、Plan Service 382 项、全仓 1355 项通过；打包成功；6/6 UP；
天气对话与 ReAct 冒烟通过。

---

## [1.55.0] - 2026-10-22

### 功能：行程助手动作记忆（记得用户改过什么）

新增 `assistant_memories` 表与 `AssistantMemoryService`，只记录已成功落地的改稿动作；
`TripChatService` 四条成功链路统一写记忆，新增确定性记忆问答与软删除清除；
`ChatRequest` / `EditIntentRequest` 注入最近 8 条记忆作为理解上下文；
新增 `GET/DELETE /api/trips/{tripId}/chat/memories`；前端 `ChatDrawer` 增加记忆面板与二次确认清除。

**验证**：trip 定向 57 项、plan 定向 39 项、全仓 1369 项通过；打包与 6 服务重启通过；
记忆写入/问答/否定清除/清除冒烟通过。

---

## [1.54.0] - 2026-10-22

### 功能：接入高德 MCP，为 Agent 增加实时天气与地图能力

新增 Streamable HTTP MCP 客户端与 `AmapMcpService`，复用 `amap.api-key`，支持工具发现缓存、
会话过期重连与整体降级；ReAct 工具目录动态拼入 MCP 工具，支持 `mcp` 动作别名；
天气对话注入 `maps_weather` 真实预报，LLM 失败时用预报拼兜底文案；
新增只读 `/api/agent/mcp/status` 状态端点，不暴露 key。

**验证**：MCP 定向 39 项通过；真实高德 MCP 发现 15 个工具；全仓 1326 项通过；打包与重启通过。

---

## [1.53.0] - 2026-10-20

### 功能：公开面脱敏 + 分享密码强度与爆破锁

`/api/trips/public` 不再返回 `rawInput`、`parsedInput`、`preferences` 与 `shareToken`，
改用 AI 摘要 `summary`；公开详情与分享读取不再回显 `shareToken`。
新增 `SharePasswordPolicy`（至少 8 位、字母+数字、UTF-8 ≤72 字节）与
`SharePasswordAttemptService`（token+IP 与 token 两级计数，达阈值返回 429）。
`ClientIpResolver` 上移 common-module，auth-service 与 trip-service 共用同一 IP 口径。

**验证**：全仓测试通过；密码强度与爆破锁定单测通过；前端分享弹窗/分享页回归通过。

---

## [1.52.0] - 2026-10-20

### 功能：私密链接/密码分享闭环，分享配置与导出权限全面收口

真实用户排查发现分享链路存在三处互相放大的问题：密码分享仍会被写成 `isPublic=true`，
公开列表和按 ID 访问都能绕过密码；撤销分享只把 token 置空，但 MyBatis-Plus 跳过 null，
旧链接继续有效；分享配置里的密码哈希随行程详情/导出文件外泄。本轮把「公开」与
「持链接可访问」拆成两个独立概念，并补齐密码存储、导出授权和前端展示。

- **分享语义拆分**：`isPublic=true` 只表示进入公开列表/可按 ID 匿名访问；
  `shareToken` 表示持链接可访问。设置密码时强制 `isPublic=false`，未设密码时由
  调用方决定是否公开；`isPublic=false + shareToken` 即「私密链接分享」，
  `GET /api/trips/shared/{token}` 不再要求 `is_public=true`。
- **密码安全**：分享密码改为 BCrypt 存储，兼容旧明文并在首次成功访问后原地升级；
  响应、日志、行程详情、分享页和 JSON/模板导出均不返回密码哈希。
- **存量数据兜底**：读取侧把「`shareConfig.password` 非空」一律视为不可公开，
  `TripService.getTrip`、`TripAccessProvider`、`TripExportService` 三处同时收紧；
  公开列表/搜索/计数 SQL 排除带密码行程，修复前被写成公开的存量密码分享不再泄露。
- **导出授权**：非属主导出公开行程时同时检查 `isPublic`、密码保护与
  `shareConfig.allowExport`；密码分享/私密分享/关闭导出的公开行程一律 403。
- **撤销彻底化**：改用显式 `UpdateWrapper` 执行
  `is_public=false, share_token=NULL, preferences 去掉 shareConfig`，
  不再依赖会跳过 null 的 `updateById`。
- **分享链接与前端展示**：后端 `share.base-url` 默认改为网关 `http://localhost:8086`；
  分享弹窗以当前站点 `origin` 生成 `/s/{token}`，避免旧域名；分享页根据服务端
  实际 `isPublic` 展示「公开分享/私密分享」；创建密码分享后开关状态以服务端返回为准。
- **公开页稳定性**：未登录时不再挂载通知铃铛，避免轮询 401 把 `/`、`/explore`
  等公开页重定向到登录页；分享页同时兼容 `ApiError.status` 与旧 axios 错误结构，
  修复密码错误时无法正确进入解锁态的问题。

**涉及文件**：`trip-service/.../service/TripShareService.java`、
`trip-service/.../service/TripService.java`、`trip-service/.../service/TripExportService.java`、
`trip-service/.../security/TripAccessProvider.java`、`trip-service/.../repository/TripRepository.java`、
`trip-service/src/main/resources/application.yml`、
`gateway/.../config/RevocationAwareReactiveJwtDecoder.java`、
`frontend-new/src/components/layout/AppNavbar.vue`、
`frontend-new/src/components/share/ShareDialog.vue`、`ShareView.vue`、
`frontend-new/src/views/SharePage.vue`、`frontend-new/src/i18n/{zh-CN,en-US}.json`；
测试：`TripShareServiceAccessPolicyTest`、`TripExportServiceTest`、
`TripServiceShareTokenDelegationTest`、`TripAccessProviderTest`、
`TripServiceListQueryCountTest`、`RevocationAwareReactiveJwtDecoderTest`。

**验证方式与结果**

| 验证项 | 结果 |
|--------|------|
| `trip-service` 全量测试 | **309/309 通过** |
| `gateway` 全量测试（停服运行） | **107/107 通过**，BUILD SUCCESS |
| API E2E `p0-share-e2e.ps1` | **43/43 通过**：密码强制私有、错误/缺失密码 401、正确密码 200、公开列表不含密码分享、非属主导出 403、撤销后 404、旧公开密码分享不可读、登出令牌 401 |
| 浏览器 E2E | **9/9 通过**：匿名 `/`、`/explore` 不跳登录；密码提示/错误/解锁；私密标签；分享链接 origin |
| 数据库抽查 | 撤销后 `is_public=0`、`share_token=NULL`、`shareConfig` 已清除；密码字段为 BCrypt |
| 重启后 health | 8081–8086 全部 UP |

> 测试注意：`gateway` 的 `ActuatorSecurityTest` / `RateLimiterMountTest` 默认下游未启动；
> 若 8081–8086 正在运行，真实下游会返回 401/403，导致这两条断言误报。全量网关测试须先停服。

---

## [1.51.0] - 2026-10-19

### 功能：助手支持「挪到某天/某时段」「整体提前/推迟」「撤销上一步」；新增每日安排/行程总览/哪天最松问答

用户实测「把颐和园挪到第三天」「故宫提前一小时」要么被判失败、要么语义反转——
后者被当成「游览时长改成 30 分钟」，把 3 小时压成半小时；「撤销上一步」则完全没有入口。
本轮把改稿动作从七种扩到十种（move/shift/undo），并给「第二天怎么安排 / 行程总览 /
哪天最松」三类高频问题补上确定性回答（本地规则，不调 LLM）。

- **move 动作（挪到某天/某时段）**：解析侧新增 `MOVE_SENTENCE` 判定与
  `moveTargetName / extractMoveDay / extractMoveTimeOfDay / extractSourceDay`
  （目的地天/时段只在谓语之后找；「把第三天的故宫移到第一天」用来源天消歧）；
  `IntentParserService` 增加 `moveMisreadAsEdit` 守卫——原话是挪动却返回
  replace/remove 时弃用 LLM（「第三天」会被当成新景点名）。落地侧 `moveByCommand`：
  同天且没给时段明确拒绝（「已经在第 N 天」）；目的地超过 max(已排最后一天,
  行程起止天数)+1 拒绝（「行程目前只有 N 天」）；按时段插入边界（morning 06:00 /
  afternoon 12:00 / evening 17:00），目的地当天无活动时按时段定锚
  （08:00/13:00/18:00，默认 09:00），日期由 `dateForDay` 按相邻天推算；
  移动后新旧两天各自重排时间与路线，summary 说明「把 X 从第 N 天移到了第 M 天…」。
- **shift 动作（整体提前/推迟）**：`SHIFT_VERB`（提前/提早/推迟/延后/往前/往后）+
  明确时长才成立，提前为负、推迟为正；时长的中文数字表补齐「半、两」
  （「半小时」= 30 分钟）。`shiftTargetName` 剥「把」与「的时间/安排」尾缀，
  「整体/全部/当天…」视为整天（targetName 为空）。守卫 `shiftMisreadAsRetime`
  拦「提前半小时」被当成「只留半小时」。落地侧三种范围：点名景点（提前撞上前一项时
  压到「前项结束 + 路程」，推迟后按路程顺延后续活动）、某天整天、某天的某个时段
  （`DayLoadRules.ofTimeOfDay` 切分）。
- **undo 动作（撤销上一步/回到某版本）**：识别「撤销/回退/恢复到 vN」；守卫
  `undoMisreadAsEdit` 拦 LLM 把「恢复到 v3」的 v3 当景点删除/替换。落地侧
  `undoByCommand`：不带版本号回当前版本之前最近的一版；版本不存在/已是当前/
  已是最早分别给明确提示；恢复是**生成新版本**（历史不删，还能再撤销回来）；
  仅 undo 允许在空活动行程上执行（其他动作仍拒绝）。
- **提示词与 JSON 口径**：动作说明从七种扩到「十种」，补第 8/9/10 条（move/shift/
  undo）与字段说明（sourceDay/shiftMin/versionNum）；`fromJson` 白名单扩到十动作
  并解析新字段；`ItineraryEditCommand` 与 `TripChatService.toCommand` 同步透传。
- **确定性问答（AssistantInsightService）**：分流顺序 version → insight → transport。
  「第二天怎么安排」→ day_summary（每天各项活动、游览/交通耗时与时间区间）；
  「行程总览」→ trip_overview（每天活动数、游览/交通/合计）；「哪天最松」→
  least_loaded_day（按游览+交通总负载选最轻的一天）。交通问句、改稿词、负荷抱怨
  （太赶/太累…）不抢答，仍走原链路。前端无需扩展（新 kind 按普通气泡渲染）。
- **解析硬化（冒烟发现，详见 BUGFIX 同版本条目）**：① `resolveAnaphora` 对整天范围的
  shift/retime（target 为空且意图已完整）不再从历史补景点名——否则
  「把第二天整体推迟半小时」会被补成「把西湖推迟半小时」；② 新增
  `shiftTargetNotInRaw` 守卫——LLM 给 shift 填了原话里没有的景点名时弃用
  （实测被填成「杭州动物园」，整天平移悄悄缩成单点平移）。

**涉及文件**：`plan-service/.../agent/edit/EditIntentRules.java`、
`plan-service/.../agent/edit/IntentParserService.java`、
`plan-service/.../dto/response/EditIntent.java`、
`trip-service/.../service/AlternativeService.java`、
`trip-service/.../service/AssistantInsightService.java`、
`trip-service/.../service/TripChatService.java`、
`trip-service/.../dto/request/ItineraryEditCommand.java`；
测试：`EditIntentRulesTest`（TC-16..22）、`IntentParserServiceTest`（TC-16..21）、
`EditIntentAnaphoraTest`（TC-13/14 语义更新 + TC-18）、`MoveShiftUndoTest`（新增）、
`AssistantInsightServiceTest`（TC-09..13）；`scripts/verify-chat-edit.mjs`
（白名单扩到十动作 + 新增 move/shift/undo 端到端断言）。

**验证方式与结果**

| 验证项 | 结果 |
|--------|------|
| 定向测试（plan：`EditIntentRulesTest` / `IntentParserServiceTest` / `EditIntentAnaphoraTest`） | **63/63 通过** |
| 定向测试（trip：`MoveShiftUndoTest` / `AssistantInsightServiceTest` / `SwapPlacementTest`） | 全部通过 |
| 后端全仓 `mvn -o test`（8 模块，停服运行） | **1265/1265 通过**（plan 344、trip 297），BUILD SUCCESS |
| `mvn -o package -DskipTests` | BUILD SUCCESS |
| `node scripts/verify-chat-edit.mjs` | **15/15 通过** |
| 重启后 health | 8081–8086 全部 OK |
| 冒烟「把雷峰塔挪到第二天下午」（smoke 行程 v9） | v10 落地，summary「把 雷峰塔 从第 1 天移到了第 2 天下午」；第二天按下午边界落位，日期跟随 11-02 |
| 冒烟「西湖提前半小时」 | v11 落地，11:29 → 11:14（撞上灵隐寺 11:00 结束 + 14 分钟路程，按「前项结束+路程」兜底不重叠） |
| 冒烟「撤销上一步」 | v13 落地：回到 v11 快照，版本号继续增长、历史不删 |
| 冒烟「把第二天整体推迟半小时」（硬化后复测） | v14 落地，summary「把第 2 天的安排推迟了 30 分钟」；第二天全天 +30（09:30–12:30 / 12:57–14:27 / 14:47–16:47 / 18:39–20:09），第一天不动 |
| 冒烟三问答：「第二天怎么安排」「行程总览」「哪天最松」 | 分别返回 `day_summary` / `trip_overview` / `least_loaded_day`，含逐项时间区间与负荷汇总，均与行程一致 |

---

## [1.50.0] - 2026-10-19

### 功能：行程助手支持「交换两个景点的位置」；改稿链路统一 camelCase/snake_case 双口径

用户实测两句都失败：「通过 agent 新增的行程没有显示几点到几点的时间区间」、
「请你帮我交换颐和园和国家博物馆的位置」。第二句此前没有对应动作，被 LLM 判成
`replace`，把颐和园静默换成了国家博物馆的重复副本（真实行程 v18 被破坏）。
本轮补齐 swap 动作，并修掉改稿链路只读写 snake_case、与真实 planner 输出的
camelCase 数据不一致的问题。

- **swap 动作（解析侧）**：`EditIntentRules` 新增 `SWAP_LEAD / SWAP_BA_LEAD / SWAP_TAIL`
  三组谓语（「交换/互换/对调/调换」在前、把字句、谓语在后），先剥离「请你/帮我/麻烦」
  等引导语与场景词，再在「和/与/跟」每个切分点打分（命中活动名 +4/边、两侧≥2 字 +2、
  右侧不含连接词 +1），命中 `ACTION_NOISE`（换成/改为/去掉/删除/新增…）即弃，
  同名返回 null。提示词改为「七种」动作并补第 7 条 swap 说明，`fromJson` 白名单
  补回 `swap` 与原先漏掉的 `transport`。
- **误判守卫**：`IntentParserService` 在 LLM 返回 `replace` 且原文含
  「互换/交换/对调/调换」时弃用 LLM 结果，回落到规则解析，避免再出现「换位置」被
  落地成「换景点」。
- **swap 落地（trip-service）**：`swapByCommand` 交换列表引用（跨天时 `day` 一起换，
  第二个名字不按 day 过滤），重算 a、b 两处邻接段，按「交换前当天最早开始时间」为
  锚点重排整天时间（时间跟着位置走），最后全局重排 seq。失败文案区分「没找到 X」与
  「是同一个景点，不用交换」。
- **字段口径统一**：真实版本 JSON 是 camelCase + ISO 时间
  （`scheduledStart: 2026-11-01T09:00:00`），而改稿链路只读写 snake_case +
  `HH:mm`，导致「顺序换了、时间没换」。`AlternativeService` 新增
  `readStart/readEnd/putStart/putEnd/putLeg` 与 ISO 感知的 `parseClock`：
  camelCase 优先读取、按活动已有字段与格式回写（ISO 保留/替换日期），跨天交换时
  日期跟着天走；`applyLeg` 只更新已有口径，不再给真实数据额外造出双份字段。
- **新增活动补 end 且双口径**：`addByCommand` 落位后按最终 start + duration 补
  `scheduled_end`，并同时写 camelCase（`scheduledStart/End`、`durationMin`），
  因为 planner 的真实版本用 camel、旧代码/诊断按 snake 读（前端只有 start+end 齐
  才显示「几点到几点」）。
- **诊断规则同口径**：`DayFitRules` / `DayLoadRules` 读取时间/时长/路程时改为
  camelCase 优先并支持 ISO datetime，避免对真实数据算错空档与负载。

**涉及文件**：`plan-service/.../agent/edit/EditIntentRules.java`、
`plan-service/.../agent/edit/IntentParserService.java`、
`plan-service/.../dto/response/EditIntent.java`、
`trip-service/.../service/AlternativeService.java`、
`common-module/.../util/DayFitRules.java`、`common-module/.../util/DayLoadRules.java`；
测试：`EditIntentSwapTest`（新增，8 项）、`IntentParserServiceTest`（+2）、
`SwapPlacementTest`（新增，5 项，fixture 对齐真实 camelCase + ISO）、
`AddFitPlacementTest`（+end 断言）；`scripts/verify-chat-edit.mjs`（新增 swap 端到端断言）。

**验证方式与结果**

| 验证项 | 结果 |
|--------|------|
| 定向测试 `SwapPlacementTest` / `AddFitPlacementTest` / `TransportCommandTest` / `DayLoadDiagnosisTest` / `AssistantInsightServiceTest` | **32/32 通过** |
| `mvn -o -pl trip-service,plan-service -am test` | trip **278/278**、plan **330/330**，BUILD SUCCESS |
| 后端全仓 `mvn -o test`（8 模块，停服运行） | **全部通过**，BUILD SUCCESS |
| `mvn -o package -DskipTests` | BUILD SUCCESS |
| `node scripts/verify-chat-edit.mjs` | **14/14 通过** |
| 重启后 health | 8081–8086 全部 UP |
| 运行态冒烟：真实行程 v5 → 「请你帮我交换西湖和灵隐寺的位置」 | v6 落地，`intent.action=swap`（fallback=false，confidence 1.0）；顺序变为 西湖(09:00-11:00) → 雷峰塔(11:31-13:01) → 灵隐寺(13:31-15:31)，时间随位置重排，字段只有 camelCase 一套 |
| 运行态冒烟：同行程「帮我加一个杭州动物园」（camel 双写后复测） | v9 落地，第 2 天 18:30–20:00 新增；`scheduledStart/scheduledEnd`（camel）与 `scheduled_start/scheduled_end`（snake）都齐全，`durationMin=90`（前端可显示时间区间） |

---

## [1.49.0] - 2026-10-19

### 功能：行程助手支持版本对比、版本列表与交通耗时问答

「行程助手」过去只能改稿和闲聊，问「对比最近两个版本」「第二天交通要多久」会被送进
LLM 对话，答案不可核对，还可能被意图解析误判成 `diagnose`。这轮在 trip-service 增加
确定性技能 `AssistantInsightService`（本地规则，不调 LLM），并把分流改成「本地技能优先」：

- **分流顺序**：`TripChatService.send` 落库用户消息后先调
  `assistantInsightService.tryAnswer(trip, message, currentActivities, cityOf)`；
  命中即落一条 `applied=false` 的助手消息（`intentJson={action:null,kind}`，结构化结果
  原样写 `resultJson`）并直接返回；未命中才走 `parseEditIntent`，不影响原有改稿/闲聊链路。
- **版本对比**：默认取最近两个有活动内容的版本；支持 `v2`、`版本2`、`第二版`（含中文数字）、
  单版本引用（与相邻版对比）与两版引用；按名称匹配、餐段 slot（早/午/晚/下午茶/夜宵）兜底；
  输出新增/移除/调整/不变、游览与交通分钟差、按天统计；结构化 added/removed/changed/days。
- **版本列表**：`有哪些版本`/`版本历史` 输出 vN、状态、创建时间、活动数、最新标记，
  并给出「对比 vN 和 vM」引导。
- **交通耗时**：第 N 天只统计相邻活动之间已落库的 `travel_duration_min`（当天最后一项的
  travel 不计入）；缺时长且有经纬度时按 Haversine ×1.35 估算并标注「估算」；
  全程只读落库并给出逐天分解；两地按打车/开车→drive、地铁/公交→transit、步行→walk、
  骑行→bike，未指定方式则 4 种全算，transit 透传 city。
- **前端**：`ChatDrawer` 解析 `resultJson` 渲染版本对比、版本列表、交通耗时三类卡片
  （复用 `formatDurationText`）；试说法新增「对比最近两个版本」「第二天交通要多久」；
  i18n 新增 `chat.insight`（中英各 14 键）。
- 随功能修掉两处问题（详见 `docs/BUGFIX.md` 1.49.0）：LLM 误判绕过技能、路线部分估算文案。

**涉及文件**：`trip-service/.../service/AssistantInsightService.java`（新增）、
`trip-service/.../service/TripChatService.java`；
测试：`AssistantInsightServiceTest`（新增，9 项）、`TripChatChatTest`（+2 项分流/误判）、
`TripChatDiagnosisTest`/`TripChatFitDecisionTest`/`TripChatNeedChoiceTest`/`TripChatServiceTest`（注入新依赖）；
前端 `components/trip/ChatDrawer.vue`、`i18n/{zh-CN,en-US}.json`；
`scripts/verify-assistant-insights.mjs`（新增，14 项）。

**验证方式与结果**

| 验证项 | 结果 |
|--------|------|
| 后端全仓 `mvn -o test`（7 模块，停服运行） | **1217/1217 通过**（common 228/auth 106/trip 273/plan 320/worker 100/notification 83/gateway 107），BUILD SUCCESS |
| 定向测试 `AssistantInsightServiceTest` / `TripChatChatTest` | **通过**（技能 9/9） |
| `node scripts/verify-assistant-insights.mjs` | **14/14 通过** |
| `npm run typecheck` + `npm run build`（vue-tsc + vite） | 通过（299 模块） |
| robocopy dist → gateway static `/MIR` | exit=3（成功） |
| 后端重打包 + 重启（`start-all.ps1`） | BUILD SUCCESS，6 服务 health 全 UP |
| 运行态冒烟（gateway 8086，真实行程 v1–v4） | 「对比最近两个版本」→ `version_compare`（v3→v4，调整 2/不变 3）；「有哪些版本」→ `version_list`（4 版）；「第二天交通要多久」→ 1 段 30 分钟/13.5 km；「从西湖到灵隐寺怎么走」→ 4 种方式，骑行估算并提示「部分方式地图服务不可用，已标注估算」 |

---

## [1.48.0] - 2026-10-19

### 功能：加景点按当天空闲落位；放不下时先问「替换 or 仍要放入」

对话加景点过去一律接在当天末尾，明明上午/中午有空档也要排到晚上。这轮把落点判断
抽成纯规则（`DayFitRules`），并在「一个位置都放不下」时先问用户，而不是硬塞：

- **落位规则**（common-module `DayFitRules`）：窗口 09:00–21:00、换场缓冲 30 分钟、
  未说时长默认 90 分钟；判定顺序 空天(09:00) → 头段 → 中段最早空档 → 末尾；
  中段空档按「前项结束 + 真实路程 + 新活动时长 + 缓冲 ≤ 后项开始」计算；末尾必须
  在 21:00 前结束；时间字段缺失的老数据静默退回接末尾。
- **放不下时的询问**：返回 `needFitDecision + dayFit`（天数/地名/时长/坐标/当天结束时间/
  预计结束/候选/「仍要放入」按钮文案），**不落版本、不改任何活动**；候选最多 3 个，
  餐次/赶路/住宿不参与替换，排序 可选项 → 常规 → 必去（同级短的优先）。
- **落地侧**：`addByCommand` 先判空档；`force=true`（用户点「仍要放入」）才接末尾、
  后续顺延；正常落地摘要改为「新增了 X，放在第 N 天 HH:mm」，并返回 day/placedStart/dayEnd。
- **选择端点**：`POST /api/trips/{tripId}/chat/{messageId}/fit-choice`
  （`FitChoiceRequest{choice: replace|insert, targetName?}`，trip:write）；服务端回读
  待处理回复里的 dayFit，替换目标必须在当时存下的候选里；insert 走 force 并如实告知
  「会排到 HH:mm，超过 21:00 的舒适上限」。
- **前端**：`tripApi.chooseChatFit`；`ChatDrawer` 渲染决策卡片（替换候选 + 仍要放入），
  与候选/建议卡片共用 `shouldShowCards`（点过即收起），`fittingId` 防连点，点击走
  `scope.run`；i18n 新增 `chat.fitAsk`。
- 测试：新增 `DayFitRulesTest`（9）、`AddFitPlacementTest`（4）、`TripChatFitDecisionTest`（8）；
  新增契约脚本 `scripts/verify-day-fit.mjs`（19 项）。

**涉及文件**：`common-module/.../util/DayFitRules.java`（新增）及其测试；
`trip-service`：`AlternativeService`、`TripChatService`、`TripChatController`、
`ItineraryEditCommand`（+force）、`FitChoiceRequest`（新增）及三份测试；
前端 `api/trip.ts`、`components/trip/ChatDrawer.vue`、`i18n/{zh-CN,en-US}.json`；
`scripts/verify-day-fit.mjs`（新增）、`scripts/verify-chat-edit.mjs`（契约兼容 1.47.0 写法）。

**验证方式与结果**

| 验证项 | 结果 |
|--------|------|
| 定向测试（DayFitRules/DayLoadRules/AddFitPlacement/EditIntentLanding/TripChatFitDecision/TripChatNeedChoice/TripChatChat/VagueNameGate） | **49/49 通过** |
| 后端全仓 `mvn -o test`（7 模块） | **1206/1206 通过，BUILD SUCCESS** |
| `node scripts/verify-day-fit.mjs` | **19/19 通过** |
| 回归：`verify-chat-edit` / `verify-chat` / `verify-chat-scroll` / `verify-task-disposal` / `verify-chat-recommend` | 13/13、14/14、11/11、25/25、21/21 |
| `npm run build`（vue-tsc + vite） | 通过 |
| robocopy dist → gateway static `/MIR` | exit=3（成功） |
| 后端重打包 + 重启（`start-all.ps1 -Action restart -Build`） | BUILD SUCCESS，6 服务 health 全 UP |
| 运行态产物核对 | gateway 已托管 `trip-CGJ_P74N.js`，内含 `/fit-choice` 路径（curl 实测 200） |

---

## [1.47.0] - 2026-10-18

### 优化：行程助手抽屉体验 —— 打开定位最新消息、Esc 关闭、自动聚焦、回到底部

行程详情页「行程助手」（`ChatDrawer`）打开时停在历史顶部，用户要手动滚才看得见最新
回复（缺陷根因与修复见 `docs/BUGFIX.md` 同版本条目）。这一轮把抽屉的滚动与键盘体验
一并补齐：

- **打开即定位最新消息**：`loadHistory` 的滚动时机后移到 `loadingHistory = false`
  渲染完整列表之后，并用 `scope.isActive()` 防护（时序细节见 BUGFIX 同版条目）。
- **Esc 关闭**：`onMounted`/`onUnmounted` 成对注册与移除 `keydown` 监听，仅在打开时响应。
- **焦点管理**：打开后 `nextTick` 聚焦输入框（打开即打字）；关闭后焦点还给悬浮按钮，
  键盘用户不丢位。
- **「回到底部」按钮**：离底超过 `BACK_TO_BOTTOM_THRESHOLD`（48px）浮出，点击平滑回底
  并立即收掉；`@scroll` 维护显隐，滚回底部自动隐藏。
- **消息 key 稳定化**：`:key="msg.id ?? index"`，历史重渲染不再错位。
- **重开不闪加载占位**：占位条件收敛为 `loadingHistory && messages.length === 0`，
  已有消息时重开直接见列表。
- i18n 新增 `chat.backToBottom`（中「回到底部」/ 英「Back to bottom」）。

**涉及文件**：`frontend-new/src/components/trip/ChatDrawer.vue`、
`frontend-new/src/i18n/{zh-CN,en-US}.json`、`scripts/verify-chat-scroll.mjs`（新增）。

**验证方式与结果**

| 验证项 | 结果 |
|--------|------|
| `scripts/verify-chat-scroll.mjs`（Vue 调度器时序模拟 + 契约断言） | **11/11 通过** |
| 时序模拟：修复前停在占位高度 → 修复后落底 | scrollTop=40/900 → 900/900 |
| 反向验证：ChatDrawer.vue 还原 HEAD → 恢复修复版 | **4/11（7 项红）→ 11/11 全绿** |
| `npm run build`（vue-tsc + vite，299 模块） | 通过 |
| robocopy dist → gateway static `/MIR` | exit=3（成功，35 复制 / 242 清旧） |
| 后端全仓重打包（停服后 `-Build`） | BUILD SUCCESS（23.4s） |
| restart 后 6 服务 `/actuator/health`（8081–8086） | 全部 UP（手工核验） |
| gateway 首页产物指向 | `index-BRxDoWPz.js`（与本次 vite 产物一致） |

---

## [1.46.0] - 2026-10-18

### 功能：交通方式改稿 ——「把所有的行程的工具 都换成地铁」不再报「没找到要替换的景点「都」」

线上截图事故：用户说「请你帮我把所有的行程的工具 都换成地铁」，REPLACE 的懒惰匹配
把量词「都」抽成了目标景点，回复「没找到要替换的景点「都」」。这句话其实是两条
能力缺口叠加：① 交通方式改稿整个动作不存在；② 量词混进名字没人拦。

**解析层**（`EditIntentRules` + 新增 `common-module.TransportModeRules`）

- 新动作 `transport`：话题词（交通/坐车/出行/**行程的工具** —— 语音输入常把
  「交通工具」转写掉「交通」二字，只认「交通」会漏）+ 方式词（地铁/公交/打车/
  驾车/步行/骑行）+ 动作词（换成/改成…）三件套同时在场才判 transport，
  且**必须抢在 REPLACE 之前**。说第几天就带上 day。
- `TransportModeRules` 是解析与落地共用的单一真源：原词 → 规范模式
  （transit/drive/walk/bike，与路线服务的四种支持对齐）；认不出返回 null，绝不蒙默认值。
- 量词防御：replace/remove 抽到的目标先 `stripQuantifier`（所有的/全部/都），
  剥完剩不下真名 → 走不完整路径请用户说清楚，绝不拿「都」当地名。
- **LLM 路径同样要拦**（E2E 真出过）：「把所有的都删了」被 LLM 猜成删第一天的午餐
  并真删了。`quantifierBatchGuess`：强量词（所有的/全部/全都，刻意不含裸「都」，
  「成都不要了」会误伤）句子里，删除/替换的目标必须是用户原话里写出来的名字，
  否则退回规则兜底 —— 猜错了还执行，比没听懂更糟。
- `isComplete`/`describe`/`resolveAnaphora`/LLM 提示词同步认 transport。

**落地层**（`AlternativeService`）

- 新分支 `transportByCommand`：给选中的每段交通写 `forced_mode`，再全量重算
  邻接段并顺延受影响当天的后续起点，走统一 `commitVersion` 出口。
- `applyLeg` 尊重 `forced_mode`（一票优先）：真实路线请求按该模式发、
  估算按该模式算、**路线接口的返回不再覆盖用户指定的方式**。
  `forced_mode` 留在新版本 JSON 里，之后的删/换触发局部重算时不会被悄悄改回默认。
- 跨天交界段（多为回酒店/城际移动）与指定天以外的段一律不动；认不出的方式
  明确拒绝并列出支持的选项。

**守卫**：`TransportModeRulesTest` 7 + `EditIntentTransportTest` 7 +
`TransportCommandTest` 4 + `IntentParserServiceTest` +3 + `scripts/verify-transport.mjs` 31 项契约。
**反向验证 6 组语义退化全红**（不认交通改稿 3 / applyLeg 忽略 forced_mode 2 /
不写 forced_mode 3 / 不剥量词 1 / 契约反向 1 / 不拦 LLM 猜目标 1）。
全仓 `mvn -o clean test` **1185 全绿**（1164 + 21）。

---

## [1.45.0] - 2026-10-18

### 功能：助手听得懂「半句话」—— 指代、省略与中文口语变体

用户第二轮说「把它删了」「这个不要了」「再来一个」「故宫提前一小时」，
以前一律回一句"没能理解这句改稿指令"。人对话里第二轮省略主语是常态，
补不上这一课，助手就永远是"每句话都得把地名重新说全"的机器人。

#### 根因一：解析是单句无上下文的

`TripChatService.parseIntent` 只把 `rawInput` + `city` + `activities` 发给 plan-service，
**不带对话历史**。解析层看到的「把它删了」就是一串代词加半个动词，
再聪明的模型也只能瞎猜。

**修法**：`EditIntentRequest` 新增 `history`（最近对话，`role` + `content`）；
`TripChatService.send()` 在**落库当前这句之前**取历史（否则历史里会包含这句自己，
「它」永远指向不到上一个话题）；`EditIntentRules.buildPrompt` 把最近对话写进提示词，
并明确要求"补不出来就返回 `{\"action\": null}`，不要猜"。

#### 根因二：补全必须可追溯，否则宁可不做

指代消解最危险的不是"没补上"，而是"补错了还执行"—— 用户说删它，系统删了别的地方，
全程不报错。新增 `common-module.UtteranceRules`（与 `PlacePhraseRules` 同套路，
判据只有一份，两个调用点共用）：
- 锚点**只看 user 角色的消息**：助手的话里常同时出现新旧两个名字
  （「已把故宫换成颐和园」），拿它当锚点有一半概率选中被换掉的那个旧名字；
- 必须能在当前活动清单里精确对上，一句话里出现多个名字时取**最后出现**的那个；
- 补不出来一律返回 `null`，上层据此放弃 —— 绝不退回"行程里第一个景点"蒙一个。

`EditIntentRules.resolveAnaphora` 放在**解析的唯一出口**（`IntentParserService.resolve`
只有一个 `return`），LLM 与规则兜底两条路径都从这儿过，不可能出现"LLM 那条忘了补"。
补不出来时把代词**清掉**（留着「它」当名字，落地侧会去找一个叫「它」的景点，
回一句"行程里没有它"）。补全发生在 `describe` 之前，否则摘要会是「去掉 null」。

#### 根因三：动词表只认书面说法

原表只有「删掉 / 去掉」，而中文口语里最常说的是**「删了」**；且三个句式一个都不认：
- 把字句「把故宫删了」——动词在名字**后面**，原正则要求动词在前；
- 倒装句「故宫不要了」——名字在动词**前面**，原正则会把「不要」+「了」当成一次匹配，
  抽出「了」再被 `clean` 剥成 `null`，用户明明说了故宫却要靠上下文去猜；
- 复述句「再来一个」——一个名字都没给，说的是上一轮那一类。

**修法**：新增 `REMOVE_BA`（把字句）、`REMOVE_PREFIX`（倒装句，匹配前先 `stripScene`
剥掉「第二天下午的」否则懒惰匹配会把「第二天故宫」整个当成名字）、`REPEAT_ADD`
（复述，名字组 `{0,20}` 允许为空 —— 写死至少 1 个字符会让「再来一个」整个落空）；
`REMOVE` 补「删了 / 撤掉 / 划掉 / 拿走」。倒装句规则必须排在 `REMOVE` **之前**。

#### 附带修掉的三处「听不懂」

1. 「故宫提前一小时」「挪到下午」被判成 diagnose（抱怨）：新增 `MOVE` 词表
   （挪 / 提前 / 推迟 / 延后 / 改到…），这类是**改时段**的真指令，不该变成
   "我看下安排合不合理"；且 `NAME_BEFORE_DURATION` 现在能从「故宫待 2 小时」
   「故宫提前一小时」「颐和园挪到下午」里捞出名字（原来只认"太赶/太累"后缀）。
2. 「故宫太赶了」诊断的是**全局最满那天**而不是故宫所在那天：
   `diagnoseByCommand` 的选天口径升级为 ① 说了第几天听用户的 → ② 点名了景点看它
   所在那天 → ③ 才退回最满那天；点名的景点行程里没有时如实说，不假装用户在问最满那天。
3. `nearestName` 会把「第二天下午」当成景点名：先 `stripScene` 再抽名。
4. 又说了第几天又点名了景点时（「第二天灵隐寺太赶了」），诊断会误报
   「行程里没有「灵隐寺」」—— E2E 抓到的。根因是"按名字找"只在 `day` 为空时才做，
   于是明明找得到也走进"不存在"分支。**查找必须无条件做，只有选天才分优先级。**
5. 补不出来时摘要会输出「新增 null」；失败原因与「换个说法再试试？」之间缺句号，
   拼成「第 2 天还没有安排任何活动换个说法再试试？」。

### 守卫

- `common-module.UtteranceRulesTest` 11 项：fixture 刻意让"第一个活动 / 最早提到的 /
  助手说的"都是错误答案，实现退化成偷懒写法就会红。
- `plan-service.EditIntentAnaphoraTest` 17 项：每条"能补上"都配一条"没上下文就该失败"。
- `trip-service.DayLoadDiagnosisTest` +2（点名选天 / 点名不存在时的回落）。
- `trip-service.TripChatServiceTest` +2（解析请求带历史、历史不含当前这句）。
- `scripts/verify-anaphora.mjs` 12 项契约：断言 `resolve` 只有**一个**出口、
  补全真的读了历史、补全在 `describe` 之前、四个正则真的参与了匹配、
  `lastMentionedName` 里没有 `names.get(0)` 这种偷懒写法。
- **反向验证**：5 组语义退化全部变红（① 把助手的话也算进锚点 → 红 1；
  ② 不做指代补全 → 红 4；③ 诊断恒挑最满 → 红 1；④ 不认倒装句 → 红 3；
  ⑤ 不认搬动说法与"名字+时长" → 红 3；⑥ 出口去掉补全 → 契约脚本红 1）。
- 全仓 `mvn -B clean test` **1164 全绿**（1130 + 34）。

### 踩坑

- `EditIntentRules.java` 是 **CRLF**，而 `verify-*.mjs` 里通用的 `bodyOf` 找的是
  `\n    }\n` —— 带着 `\r` 永远找不到方法体结尾，报错还写成"方法体没有正常收尾"，
  看上去像源码坏了。新脚本的 `readJava` 先把 CRLF 归一成 LF。
- Java 里 `return` 放在方法中间会编译成"无法访问的语句"，做反向验证的语义退化时
  不能靠提前 return，改用 `if (false && …)`。

## [1.44.1] - 2026-10-18

### 修复：推荐「特色美食」却给出护肤店和超市；对话偶发「发送失败」

线上实测（用户截图）暴露两个缺陷：

#### 缺陷一：类别需求被当地名做模糊检索

用户说「请你给我推荐几个特色美食」，返回的候选卡片是「美骆护肤造型」「美立方」
「美廉美超市」「味多美」—— 全是带"美"字的店铺，类型还都标着"attraction"。

**根因**：推荐第一级把类别词「美食」喂给了 `PoiSearchService.searchByKeyword`。
那是给<b>专有地名</b>设计的模糊检索（原词路 + 全国路 + 单字切片路 + 编辑距离重排）。
「美食」的原词召回不足时，单字切片路拿「美」去查全城，再用滑窗编辑距离放行一切
带"美"字的店铺（`fuzzyScore("美骆护肤造型","美食")=70`）。地名搜索这套机制本身是对的
（「西胡」→「西湖」），错在<b>类别需求根本不该走这条路</b>——相关性应来自高德大类
（050000 餐饮服务里全是吃的），而不是名称模糊匹配。

**修法**：
- `PoiSearchService` 新增 `searchByCategory(keyword, city, limit)`：类别词 → 高德
  大类 types 直查（餐饮 050000 / 风景名胜 110000 / 科教文化 140000 / 购物 060000，
  键与 `PlacePhraseRules.searchKeyword` 的归一输出对齐），<b>不做任何名称模糊匹配</b>；
  关键词+类型组合查不到时退到纯类型检索，仍空才落到原有第二、三级兜底。
- `PlaceRecommendService` 第一级改调 `searchByCategory`，并禁止再触碰 `searchByKeyword`。
- `mapType` 补餐饮映射 → `restaurant`（前端已有「餐厅」文案），不再把餐厅标成
  "attraction"；`durationOf` 补 restaurant=90 分钟。

#### 缺陷二：对话偶发「发送失败，请稍后重试」

**根因**：一句话要串「改稿意图解析 + 助手回复」两次 LLM 调用。意图解析默认 30s 超时
且失败重试一次，实测一次解析拖了 36.5s —— 前端默认 30s 超时先到，直接报「发送失败」，
而后端其实还在干活。

**修法**：
- 前端 `sendChatMessage` / `chooseChatPlace` / `applySuggestion` 超时放宽到 300s
  （与规划接口一致）：慢可以等，但不能谎报失败。
- 意图解析超时降到 15s（`plan.edit-intent.timeout-seconds`）：解析有规则兜底，
  LLM 慢了就把机会让给兜底，别让用户干等。

#### 冒烟中连环揪出的另外两个理解缺陷

**「推荐个老字号涮肉」被整句当成地名落地**：LLM 把这句请求解析成 `add`，更糟的是
冒烟时它擅自把已有店名「壹条龙涮肉(前门大街店)」填进 newName 直接写进行程——
用户明明在征询，行程却被静默塞进一个景点。

**修法**（解析唯一出口 `IntentParserService.resolve()`）：
- `PlacePhraseRules` 新增 `isRequestSentence()`（推荐/介绍/安利/帮我找/哪里有……
  这些词在任何真实 POI 名字里都几乎不出现，判据安全），并补 19 个菜系/吃法类别词
  （涮肉/烤鸭/日料/川菜/烧烤……，与高德 050000 对齐）与「老字号/地道/正宗」等泛指前缀。
- 请求句 + 新地名**不是用户原话里的词** = LLM 在编地名 → 拒绝该 LLM 结果，
  交给对话/推荐链路；新名字确实是用户写的词（如「老字号涮肉」）→ 保留意图、
  走泛指候选，不误伤。
- 落地侧 `vagueNameGate` 与解析侧 `markNeedChoice` 同步受益（同一份 `isVague`）。

**needChoice 回复拼接病句**：「给你找了这几个地方，点一个就行换个说法再试试？」——
候选提示本身已是可操作的下一步，`buildReply` 又硬接了一句「换个说法再试试？」。
已修：needChoice 场景直接返回提示语。

#### 验证

- 新增 `PoiSearchCategoryTest`(5)：餐饮词映射 050000；
  **`PlacePhraseRules.searchKeyword` 的每个可能输出都必须有类型映射**（反射对账，漏一个
  那个类别的推荐整级失效）；并用 `fuzzyScore("美骆护肤造型","美食")>0` 钉死
  「模糊检索会放行垃圾」这一事实，警示后来者。
- `PlacePhraseRulesTest` 补请求句式/菜系词/不误杀真店名用例；
  `IntentParserServiceTest` 补 TC-08/09/10（编地名拒绝、用户原话保留、非请求句不误伤）。
- 契约 `verify-chat-recommend.mjs` 补结构断言：推荐服务不得出现 `searchByKeyword`
  调用行（注释除外）、必须走 `searchByCategory` 且经过 `queryByTypes`；解析层必须保留
  「请求句 + 编地名」守卫。退化回旧实现契约变红。
- 端到端复验：「推荐几个特色美食」→ 5 个真实餐饮（豆汁/炸酱面/卤煮，type=餐厅）；
  「推荐个老字号涮肉」→ 5 个真实涮肉馆且**不改行程**；「加个咖啡馆」→ 真实咖啡馆、
  病句消失；「你好」→ 自然问候；诊断/改稿回归正常。

---

## [1.44.0] - 2026-10-17

### 功能 3：对话助手——抽屉里终于能正常聊天，不再每句话都当"改稿指令"

**修复的真实缺陷**：改稿对话（v1.41.0 起的侧边抽屉）只有一条路径 ——
把用户的话送去解析成 `replace/remove/add/retime` 四类改稿意图，解析不出来就回一句
"没能理解这句改稿指令"。于是「你好」「给我推荐一个博物馆」「这趟行程怎么样」
全都会撞上这句话。用户要的是能沟通的助手，不是一个只认四种句式的命令框。

**现在的行为**：先判这句话是不是改稿指令；不是就转交对话助手 ——
它会带着这趟行程和最近几轮对话去回话。求推荐时先去检索真实地点，把结果随回复
一起返回成卡片，用户点一张卡就加进行程（加在最松的那天）。改稿指令照旧走原链路，
两边互不干扰。

#### 新增能力

- **对话路由（`trip-service.TripChatService`）**：解析结果 `action == null` 时转交
  `chatTurn()`。对话轮**只落消息、不落版本**（`applied` 恒 false）——
  只是聊天，一行都不改行程，也不会冒出一个新版本。
- **对话助手（`plan-service.AgentChatService`）**：拼装「行程 + 最近对话 + 用户原话
  + 推荐候选」的提示词交给大模型；**LLM 不可用时规则兜底接住**（本机限流是常态，
  对话不能因为上游抖动就整体不可用）。兜底按四种处境分别给话：寒暄介绍自己能做什么、
  有候选请用户点、没检索到如实说没找到、其他给一句能力清单 ——
  不是塌成一句"没听懂"。
- **求推荐（复用 2A 的 `PlaceRecommendService`）**：先判 `ChatPhraseRules.isRecommendation`
  才去拉候选；拉失败只降级、不让整轮崩。候选是**兜底来源**时（没检索到正好对得上的、
  离线顶上），原因会写进提示词要求模型如实说明 —— 用户要咖啡馆却看到天坛，
  不说明白就是误导。
- **点选推荐卡片落地**：`choose()` 认出对话轮消息后合成 `add` 指令，**加在最松的那天**
  （`DayLoadRules.leastLoadedDay`，占比最低、打平取较早）—— 加在最满的那天等于把
  推荐变成添乱；替用户决定了加哪天，就在回复里如实说"加在了第 N 天"。

#### 端到端揪出的真实缺陷：为省 token 的瘦身列表被算账复用，"挑最松"变成了"挑项最少"

冒烟时发现的矛盾：诊断说第 3 天最满（游览 720 分钟、overload），点推荐卡片却把新景点
加在了第 3 天并声称"这天安排最松"。

**根因**：`currentActivities()` 原本是给提示词写的，只保留 `day` + `poi_name`
（整份活动 JSON 有十几个字段，全塞进提示词浪费 token）。`leastLoadedDay` 复用了它 ——
没有 `duration_min`，`DayLoadRules.durationOf` 就把缺失值按默认时长顶上，于是
**每天算出来一样重**，「挑最松的一天」静默退化成「挑项最少的那天」。而那天恰好是
上一轮刚被删掉一项、游览时长却最满的一天。

**修法**：`currentActivities()` 改为返回**完整**列表；瘦身另拆成 `slimForPrompt()`，
只允许用在拼提示词那一处。契约加了反向断言：算账处出现 `slimForPrompt` 即失败。

#### 工程决策

- `leastLoadedDay` 与 `mostLoadedDay` 同住 `common-module.DayLoadRules`，判据对称。
- 对话轮与 2A 候选卡片**完全同构**（同一个 `candidates` 字段、同一套渲染与点选链路），
  前端一行渲染代码不用改。

#### 验证

- 单测：`ChatPhraseRulesTest`(10) + `AgentChatServiceTest`(10) + `TripChatChatTest`(10)，
  `DayLoadRulesTest` 补 `leastLoadedDay` 用例；全仓测试全绿。
- 契约脚本 `scripts/verify-chat.mjs`（14 项）。
- **反向验证 7 条语义退化全部被抓**：① 去掉对话路由（测试 5 红）；② 点选不挑最松的天；
  ③ 兜底塌成一句"没听懂"；④ `leastLoadedDay` 恒返回第一天；⑤ 提示词不带对话历史；
  ⑥ 候选不塞进结果；⑦ 算账喂瘦身列表。**其中④⑤⑥⑦第一轮守卫没抓住**，分别补强：
  fixture 里最松的恰好都是第 1 天（补一个最松在第 2 天的用例）、行级活性断言、
  "断言包裹调用的条件也是活的"、以及"算账处不许出现瘦身"。
- 端到端：你好 → 助手正常回话（`applied=false`，不改行程）；「给我推荐一个博物馆」→
  5 个真实候选 → 点一个落地并如实告知加在第几天；改稿指令「把故宫换成天坛」回归正常。

---

## [1.43.0] - 2026-10-17

### 功能 2B：对话改稿支持「语义诊断与建议」——说"太赶了"不再只换回一句"请说清时长"

**修复的真实缺陷**：用户说「太赶了」「第二天太满了」，v1.41.x/1.42.x 只能回一句
"调整时间需要说清想要的时长，例如「故宫只留 1 小时」"——把该由系统算的账推回给用户，
用户还得自己决定删哪个、缩到多久。

**现在的行为**：系统自己算当天的负荷（几项、游览多久、路上多久、排到几点），
给两条**能直接落地**的建议（删掉哪个景点 / 谁缩到多少分钟），在对话气泡里渲染成卡片，
用户点一下就改完。

#### 新增能力

- **负荷计算（`common-module.DayLoadRules`）**：纯逻辑，输入当天活动、输出
  `{count, visitMin, travelMin, totalMin, ratio, level}`。分级口径显式写死：
  一天有效游览窗口 09:00–21:00（720 分钟），占用 ≥ 80% 判 `busy`、超 100% 判
  `overload`。`mostLoadedDay` 用**严格大于**挑最满的一天，打平取较早的 ——
  判据确定，同样输入永远给出同样答案。
- **可执行建议**：每条建议带齐 `{id, action, targetName, durationMin, label}`，
  落地侧拿到就能当改稿指令执行。三条取向：① 删掉**最短的可删项**（体验损失最小；
  餐次/赶路/住宿不可删，再满也不劝用户删掉一顿饭）；② 最长的一项缩到一半
  （按 30 分钟取整、不低于 1 小时）；③ 仍超载且项够多时再删一个次短的。
  **安排合理（`ok`）时一条都不给** —— 没抱怨满就不要主动劝人删景点。
- **诊断落地（`trip-service`）**：`applyEditIntent` 唯一入口新增 `diagnose` 分支。
  用户说了第几天就听他的；没说就挑最满的那天，并如实告知"你没说哪天，看了下安排
  最满的这天"。说了时段（「下午太赶了」）就只算那一段的账。诊断轮**只读不写** ——
  用户还没挑建议，一行都不落库（`diagnoseByCommand` 内结构上不可能出现 insert）。
- **建议点选（`trip-service`）**：`POST /{tripId}/chat/{messageId}/apply-suggestion`，
  **只传建议 id**：动作/目标/时长全部以服务端算出的建议为准。让客户端把「删掉故宫」
  这种指令拼出来再传回去，等于开了一个伪造改稿指令的口子；且建议是照着当时那个
  版本算的，客户端手里的字段可能早已过期。非诊断结论的消息、对不上的 id 一律明确拒绝。
- **前端建议卡片**：`ChatDrawer` 在助手气泡里渲染建议卡片，点选后刷新行程；
  与 2A 候选卡片共用 `shouldShowCards` 判据与 `scope.run` 异步收口、`applyingId` 防连点。
- **解析层（`plan-service`）**：`EditIntent` 新增 `diagnose` 动作（规则兜底、LLM
  白名单、提示词三处同步）。规则口径：**说了太赶/太满这类词、且没给目标时长**
  才是 diagnose；明确给了时长（「故宫延长两小时」）仍是 retime —— 诊断不抢明确指令的活。

#### 顺带修正

- 删掉 `EditIntentRules.activitiesOfDay`：它是死代码（trip-service 不依赖 plan-service，
  根本调不到），且与新的 `DayLoadRules.ofDay` 是同一件事的各抄一份。按天取活动收敛到
  common-module 一份。
- 2A 契约脚本补强：`candidatesOf` 原来只被断言"存在"，把函数体退化成 `return []`
  契约照样全绿（用户侧表现为"没有卡片"）。现在断言函数体真的读了
  `resultJson.candidates`；2B 的 `suggestionsOf` 同理。这正是"只匹配文本存在拦不住
  语义退化"的教训，反向验证时实测复现了一次。

#### 守卫

- `DayLoadRulesTest`（14 项）—— 负荷分级、建议生成（删最短/跳过餐次/缩半取整/
  超载再删一条/ok 级零建议）、选天确定性、时段过滤、缺字段不炸
- `DayLoadDiagnosisTest`（7 项）—— 诊断不改行程（只读不写）、选天口径、
  时段过滤、建议可直接当改稿指令执行（删得掉、缩得动）
- `TripChatDiagnosisTest`（7 项）—— diagnose 意图传到落地侧、诊断轮不算改动、
  点建议只按 id 执行（含时长透传）、非诊断结论/瞎编 id 明确拒绝
- `EditIntentRulesTest` 新增 TC-05/TC-05b/TC-14/TC-15 —— 规则分流
  （有词无时长→diagnose，有时长→retime）、LLM 白名单、提示词写明 diagnose 用法
- `scripts/verify-diagnose.mjs`（20 项跨服务契约）—— 含 4 条反向契约：
  诊断轮不写新版本、删建议跳过餐次、ok 级不劝删、点选校验不被 `false &&` 短路
- 反向验证（6 条语义退化全部被抓）：ok 级硬给建议 → TC-01 红；不过滤餐次 →
  TC-05/TC-07 红（开始劝删午餐）；diagnose 分支失效 → 规则 TC-05 红；
  选天恒为第 1 天 → 诊断 TC-01 红；`findSuggestion` 不按 id 匹配 → TC-03/TC-06 红
  （点 sg-2 会执行 sg-1 的删除）；`suggestionsOf` 恒空 → 契约红（先补强判据才抓住）

---

## [1.42.0] - 2026-10-17

### 功能 2A：对话改稿支持「地点推荐」——说需求不再造出假地点

**修复的真实缺陷**：用户说「加个咖啡馆」「第二天加个安静的地方」「把故宫换成别的博物馆」
时给的是**一类需求**，v1.41.x 却把它当成**地名**直接写进行程，行程里凭空多出一个名叫
「咖啡馆」「安静的地方」的活动——没有坐标、没有营业时间，**而且全程不报错**。

**现在的行为**：识别出这是需求而非地名时，系统搜出一批真实候选（带名称/类别/评分），
在对话气泡里渲染成卡片，用户点一下就落地。

#### 新增能力

- **泛指判定（`common-module.PlacePhraseRules`）**：单一来源判定「咖啡馆 / 安静的地方 /
  别的博物馆 / 有特色的」是需求而非地名，并抽出搜索关键词。判据取向**宁可保守、不误杀
  真地名**——「中山公园」「中国国家博物馆」这类带类别词的真地名必须照常落地。
- **地点推荐服务（`plan-service`）**：`POST /api/agent/recommend-places`，三级兜底：
  ① 类别关键词走高德检索（最准，带坐标与评分）→ ② 该城多元热门（用户没说清偏好时）
  → ③ 内置地标表（高德超时/无 key 时的离线兜底）。高德接口有 3 秒超时降级，**返回空
  列表是常态**，所以后两级不是锦上添花而是这个功能能不能用的分界线。候选来源
  （`amap` / `builtin`）如实标注，用户有权知道是不是在线检索的结果。
- **落地硬闸门（`trip-service`）**：`applyEditIntent` 唯一入口处拦截泛指词，返回
  `needChoice=true`。放在唯一入口而不是 add/replace 各自分支里——两处各判一次必然漏
  一处。**闸门之后，「咖啡馆」在结构上不可能变成行程里的活动。**
- **候选点选（`trip-service`）**：`POST /{tripId}/chat/{messageId}/choose`，复用原意图
  只把 `newName` 换成用户挑的真实地名（坐标一起带上，省一次地理编码），并记一条
  「选：XX」的用户消息，翻历史时看得见自己选了什么。
- **前端候选卡片**：`ChatDrawer` 在助手气泡里渲染候选卡片（名称/类别/评分），点选后
  刷新行程；走 `createTaskScope` 防幽灵任务，`choosingId` 防连点并发落地。

#### 顺带修正

- 解析层 `needChoice` 标记收敛到**唯一出口** `markNeedChoice`，LLM 路径与规则兜底路径
  都经过它——写成两条分支各判一次，必然出现「LLM 那条忘了判」的漏项。
- 推荐查询只从原话抽**类别词**，不再把整句需求（「第二天加个安静的地方」）当关键词：
  那样既搜不出东西，还会让「没太听出具体偏好」的提示失效。
- 关键词没命中而给了通用推荐时，如实告知「没找到正好对得上的」——用户要咖啡馆却给了
  天坛，不说明白就是误导。

#### 端到端冒烟时发现并修复：推荐城市整个空掉

真实行程「海南3日游，**目的地海口**」发「加个咖啡馆」，返回的是「没找到合适的地方」。
根因是城市表 `CityOwnershipUtils.CITIES` **漏了海口**（省会却不在表里），景点归属表
`PLACE_TO_CITY` 也没覆盖海南景点，于是 `extractCity` 返回 null，三级兜底全部空转。

修复（两处，都不改既有行为）：

1. **补数据**：`CITIES` 增加「海口」。
2. **多城市逐个尝试**：新增 `CityOwnershipUtils.extractCities(rawInput)` 返回全部识别出的
   城市（按出现顺序）；`extractCity` 实现改为「取第一个元素」，**行为完全不变**。
   推荐侧 `candidateCities()` 把主城市排在前面、其余依次跟上，第一个搜不到就试下一个 ——
   跨城行程（「三亚出发，最后去昆明」）不再因为出发地搜不到而整个空掉。

> 端到端验证：直连 `/api/agent/recommend-places`（city=北京，query=加个咖啡馆）返回高德
> 真实咖啡馆（要潮人民咖啡馆、糖房咖啡…，带地址与坐标）；`/api/agent/parse-edit-intent`
> 对「加个咖啡馆 / 把故宫换成别的博物馆 / 第二天加个安静的地方」均标 `needChoice=true`，
> 对真地名「加个天坛」为 `false`。

#### 守卫

- `PlacePhraseRulesTest`（14 项，含「不能误杀真地名」边界）
- `VagueNameGateTest`（6 项）——**关键反向验证**：拆掉闸门后「咖啡馆」「别的博物馆」
  「安静的地方」三条用例如实变红，而真地名/remove/retime 三条保持绿色
- `PlaceRecommendServiceTest`（9 项）——三级兜底各拆一级均变红
- `TripChatNeedChoiceTest`（9 项）——拆掉「拉候选」步骤后三条用例如实变红
- `IntentParserServiceTest`（7 项）——LLM 半成品走兜底（isComplete 判据可反向验证）
- `TripChatNeedChoiceTest` TC-10/TC-11 —— 成功回复用落地侧摘要（病句锁）
- `CityOwnershipUtilsTest`（新增 5 项 `extractCities` 用例，含「extractCity 行为兼容」）
- `scripts/verify-chat-recommend.mjs`（19 项跨服务契约）——短路闸门、只试第一个城市，
  两种退化均如实报红

### 验证

全仓 **1062 项测试全绿**（1013 + 49），8 模块 BUILD SUCCESS；`npm run build` 通过；
`verify-chat-recommend.mjs` 19/19。

### 端到端冒烟时发现并修复：LLM 半成品让整轮改稿失败

真实场景：发「加个咖啡馆」，回复「没能理解这句改稿指令」。根因是本机 LLM 抖动时
会返回「有 action 但缺 newName」的**半成品**，而 `parse()` 只判了「非空就采用」——
规则本来能解析出来，却没人去用。

修复：`IntentParserService` 把选择逻辑收敛到 `resolve(llmIntent, request)`，
**LLM 结果必须 `isComplete()` 才采用**，否则走规则兜底。该判断抽成包级可见方法，
使「半成品要走兜底」成为可直接测试的契约（否则 apiKey 置空的测试根本摸不到这条路径，
退化后全绿 —— 又一次 no-op 退化风险）。端到端复现：LLM 抖动时走规则兜底
（`fallback:true, confidence:0.7`）仍能正确解析并给出候选。

### 顺带修正：成功回复不再出现病句

`buildReply` 原来盲目给**解析侧**摘要加「已」前缀，而解析侧摘要是「用户想在行程中新增
一个咖啡馆活动」这种意图描述 → 产出「已用户想在行程中新增一个咖啡馆活动」。
改为优先用**落地侧**摘要（「新增了 X」「把 A 换成了 B」，本身就是完成态），
没有时再退回解析侧。

---

### 修复：改稿对话表建表脚本的排序规则与全库不一致

`init-sql/05_migration_20261016.sql` 新建 `trip_chat_messages` 时把排序规则写成了
`utf8mb4_unicode_ci`，而项目里**每一张表**都是 `utf8mb4_0900_ai_ci`。后果是：

- 迁移里「清孤儿行」的 `trip_id NOT IN (SELECT id FROM trips)` 跨表比较直接抛
  `ERROR 1267 Illegal mix of collations`，迁移**在 docker 全新环境里也会中断**；
- 连带 `fk_chat_trip` 外键加不上（外键要求两侧列排序规则一致）。

修法两处，缺一不可：

1. 建表语句显式声明 `COLLATE=utf8mb4_0900_ai_ci`。**这一条不能省** —— 省略的话新表会继承
   **数据库默认**排序规则，而库默认随部署环境而变（本机 `unicode_ci`、docker 里
   `0900_ai_ci`），问题只在特定环境才暴露，属于最难复现的一类缺陷。
2. 加**自愈**步骤：`CREATE TABLE IF NOT EXISTS` 对「已按错误规则建过的存量表」不会再生效，
   所以用 `information_schema.TABLES` 比对后再决定是否 `CONVERT TO`，一致时是纯查询、零开销。
   已经跑过坏版本的库不用手工干预，再跑一次迁移即可收敛。

### 加固：init-sql 排序规则守卫

`scripts/verify-init-sql.sh` 新增两道检查：

- **静态契约**（全新环境回放之前）：逐个文件比对「`CREATE TABLE` 出现次数」与
  「`COLLATE=utf8mb4_0900_ai_ci` 出现次数」，不等即失败退出。省略和写错值**都能拦住**。
- **运行时断言**（回放之后）：查 `information_schema.TABLES`，列出任何排序规则不是
  `utf8mb4_0900_ai_ci` 的表。对 SQL 文本里看不出来的存量漂移兜底。

反向验证：把 05 退化成「省略 COLLATE」与「写成 `utf8mb4_unicode_ci`」两种形态，
守卫**均如实报错并退出 1**；还原后全新环境回放 + 幂等复跑 + 存量漂移收敛全绿。

---

## [1.41.0] - 2026-10-16

### 新增：功能 2「规划后对话改稿」

行程生成后，用户在详情页用自然语言直接改行程（"把故宫换成颐和园"、"第二天下午太赶了"、
"加个咖啡馆"、"故宫只留 1 小时"），改动落地为新版本并实时刷新。入口是详情页右下角的
悬浮按钮 + 右侧抽屉；对话记录**落库持久化**。

**链路设计（解析与落地分离）**：plan-service 只负责"这句话是什么意思"，trip-service 负责
"怎么落到行程上"。解析错了不会污染行程数据，落地失败了意图仍在、可重试。

- **plan-service 侧**：新增 `EditIntent` / `EditIntentRequest` DTO、`IntentParserService`
  （LLM 主路径 + `EditIntentRules` 规则兜底）、端点 `POST /api/agent/parse-edit-intent`。
  四类动作：`replace` / `remove` / `add` / `retime`。规则和澄清功能一样必须有离线兜底 ——
  LLM 会超时、会被限流（本机 Zhipu 反复 429），没有兜底的话 LLM 一挂整个功能就消失。
  未知动作一律返回空意图，不让瞎猜的动作流到落地侧。
- **trip-service 侧**：`AlternativeService.applyEditIntent()` 作为四类动作的**唯一落地入口**
  （版本落库、邻接路程重算、当天时间顺延、routes 重建都只有这一条链路，避免"改完忘了重建
  routes"这类漏项）；replace 复用已实战检验过的 `replaceActivity`。
  `TripChatService` 负责编排：**用户的话先落库再解析** —— 否则解析抛异常时用户会遇到
  "我明明发了，聊天记录里却没有"。`TripChatController` 暴露
  `POST/GET /api/trips/{tripId}/chat`（写/读权限分开）。
- **DB**：`init-sql/05_migration_20261016.sql` 新增 `trip_chat_messages` 表
  （带 intent_json / result_json / applied / error_msg），幂等可重复执行。
- **前端**：新增 `ChatDrawer.vue`（悬浮按钮 + 右侧抽屉，消息流 + 输入框，Enter 发送、
  Shift+Enter 换行，中文输入法组字期间不误发），接入 `TripDetailPage.vue`；异步全部走
  `createTaskScope()`，卸载后不再写状态/弹 toast。i18n 双语齐备。

**一处刻意不做的事**：`retime` 拒绝"太赶了"这种没给目标时长的说法 —— 把它翻译成"缩短 20%"
纯属瞎猜，改错行程比没改更糟；这种情况返回失败并请用户给个具体时长。

**守卫**：新增 `EditIntentRulesTest`（13 项）、`EditIntentLandingTest`（10 项）、
`TripChatServiceTest`（6 项）；前端 `scripts/verify-chat-edit.mjs` 13 项契约。

**反向验证**：`AlternativeService` 是既有类且我新增了方法、新测试绑定了新签名，
A 级还原会编译失败（与 v1.40.2 同因），故全部采用 B 级语义退化：
删除动作改空操作 → 落地守卫红；跳过 routes 重建 → TC-10 红；
用户消息不在解析前落库 → 聊天守卫 2 项红；规则链整体失效 → 意图解析 9/13 红。
- 过程中**又抓到一条空测**：TC-10 原断言"routes 不是空串"，而 `[]` 也非空 →
  "压根没重建 routes"这种退化会全绿。已改为断言段数与端点真的对应删完后的活动列表才如实变红。
  （与 v1.39.0、v1.40.2 同源教训：**退化后先确认它真的改变了被测行为**。）

## [1.40.2] - 2026-10-16

### 修复：澄清弹窗勾过的景点在生成行程时丢失

用户反馈：澄清弹窗里勾了景点，出来的行程里却没有（「要求景点丢失」）。

根因是**用户勾选只被当成自由文本的软提示**。前端把勾选合成为「想去：故宫博物院、颐和园」拼进 `rawInput` 就完事，而两条规划链路都拿不到结构化约束：

- **LLM 路径**：只把 LLM 自己从自由文本里解析出的 `places` 发出去，而这段合成文本极易被漏抽；
- **内联回退路径**（本机 LLM 不稳时实际走这条）：`InlinePlanningService` 完全不接收用户选择，只从一张写死的「每城 10 个景点」静态表里取、每天限 3–5 个 —— 用户勾的「故宫博物院 / 八达岭长城 / 恭王府」要么不在表里、要么字面不同，于是被整批丢弃，出来的永远是一份千篇一律的模板行程。

修复思路：把用户勾选升级为**硬约束（must）**，两条链路都必须排进行程。

- **前端**：`ClarifyModal` 确认时回传完整候选对象（含坐标/时长/分类），`TripForm` 除了合成文本外，额外构造 `places`（`priority: must`，带 `lat/lng`/`preferredDurationMin`）随 `CreateTripRequest` 下发。跳过澄清的路径不附带 must。
- **trip-service**：`TripService.createTrip` 新增 `mergeMustPlaces()`，把用户 must 并入下发给 plan-service 的 `places`（同名则升级为 must，不覆盖 LLM 已解析项）；内联回退调用改为 `inlinePlanner.planTrip(trip, request.getPlaces())`，把用户选择原样透传。
- **InlinePlanningService**：重写排程 —— 必去景点优先排、**保证全部排进**；按节奏算出的「每天 N 个」装不下时，把每天容量撑到刚好装得下（丢景点比一天密一点严重得多）。排完必去，剩余空位才用静态表补位。只认 `priority=must`，未勾选的候选不会被强行塞进行程。
- **去重口径收敛**：必去与静态表近义重名（「故宫博物院」vs「故宫」）只排一次。原先 `TripService` 里还手抄了一份后缀剥离表（且多了「公园/博物馆」两项），已改为复用共享的 `common-module/NameNormalizer`，消除第四处副本。
- **守卫**：新增 `InlinePlanningMustPlacesTest`（8 项：必去全排进/近义重名只排一次/未勾选不强制/坐标透传/必去优先/跨天铺开/无勾选时不冒出 must/重复勾选合并）与 `TripServiceMustPlacesPropagationTest`（2 项：用 ArgumentCaptor 抓真实下发载荷，验证两条链路都接住了 must）；前端 `verify-clarify-selection.mjs` 新增 4 项契约（29/29）。
- **反向验证**：`InlinePlanningService` 是既有类且方法签名变了（新增参数），A 级还原会导致新测试编译失败，故采用 B 级语义退化 —— 退化「无视用户勾选」后 8 项中 6 项如实变红；`TripService` 两处改动分别退化后，对应守卫各自变红。
  - 过程中发现 TC-02（近义重名只排一次）在退化下仍是绿的：没有 must 时静态表里的「故宫」本来就只出现一次，退化成了 no-op。已补一条「必去必须真的排进来」的前置断言，避免这条用例变成空测。

## [1.40.1] - 2026-10-16

### 修复：功能 1 对"城市写在描述里、没填城市框"的模糊输入不弹窗

用户反馈：输入"我想去北京 想看历史文化"这类把城市写进描述、却没填独立「目的城市」框的需求时，理应弹澄清窗却没有。根因是 `city` 这个字段**从不从描述文本里提取**——它要么来自表单的城市框（用户没填），要么来自 LLM 的返回（LLM 一旦失败/超时，比如本机 Zhipu 反复 429）。于是 LLM 一失败，`city` 始终为空，连降级用的高德 POI 搜索都因拿不到城市而空手而归，最终 `success=false` → 前端不弹窗，功能形同虚设。

- **从描述文本识别城市**：新增 `ClarifySupport.extractCity`（离线、纯函数，覆盖主流旅游城市，长名优先匹配），在 `PoiClarifyService.clarify` 里当城市框为空时从 `rawInput` 兜底解析，并写回给 LLM 提示词与响应。
- **城市兜底驱动降级**：有了城市，即便 LLM 不可用，高德 `searchCityDiverse` 也能给出该城市真实景点候选 → 弹窗正常出现。
- **内置最后兜底**：万一高德也抖动，新增 `ClarifySupport.builtinLandmarks`（主要城市的代表性地标库），保证"模糊需求"一定有东西可挑，且 `fallback`/`notice` 如实标注这是离线建议。
- **守卫**：`ClarifySupportTest` 新增 TC-33~37（城市识别 + 内置地标）；`PoiClarifyServiceTest` 新增 TC-10（城市框留空 + LLM 不可用 → 文本识别城市驱动高德出候选）、TC-11（城市框留空 + 高德也不可用 → 内置地标兜底）、TC-12（描述无城市且无高德 → 诚实返回无候选）。
- 复跑确认：plan-service clarify 两套测试 46 项全绿；全仓 `mvn -o clean test` 8 模块 BUILD SUCCESS。

## [1.40.0] - 2026-10-16

### 完善：功能 1「规划时模糊语言筛选」改为自动弹窗 + 景点去重

把 v1.39.0 的内联澄清面板换成"规划时自动弹窗"的交互（用户原话：换一种表达）：点「开始规划」时先调后端 `/api/agent/clarify` 检测模糊语言，有歧义才弹出选择框（多选候选景点 + 答偏好问题 + 自由补充），确认后把勾选与补充**合成进需求描述并继续规划**；描述清晰或无候选时直接规划、不弹窗。旧的手动「开始澄清 / 应用」内联面板（`ClarifyPanel.vue`）已删除。

- **候选剔除已点名景点**：后端 `ClarifySupport.excludeMentionedByText` 用归一化比较，描述里写了"西湖"则候选"西湖风景区"一并剔掉，避免废话候选与最终行程里重复排期。
- **去重口径统一下沉**：新增 `common-module` 的 `NameNormalizer.normalizeName`（只剥不改地点身份的行政后缀），`ClarifySupport` 与 `planning-worker` 的 `ItinerarySanitizer` 共用同一规则 —— 最终行程里「西湖」与「西湖风景区」同天视为同一处合并（修复原先 `raw name.trim()` 字面比较漏掉近义同名的问题）。
- **守卫**：`ClarifySupportTest` 新增 TC-24（描述已点名剔除）、`ItinerarySanitizerTest` 新增近义同名同天去重用例；前端 `scripts/verify-clarify-selection.mjs` 契约测试从 `ClarifyPanel` 切到 `ClarifyModal` 与新集成点（25 项全过）。
- **两级反向验证**：A 级还原 `ItinerarySanitizer` 到 HEAD → 近义去重用例如实变红；B 级 `excludeMentionedByText` 退化成空操作 → TC-24 如实变红。

## [1.39.1] - 2026-10-16

### 修复：依赖版本线混装导致 6 个服务 jar 启动即崩（ISSUE-059）

ISSUE-039 把 Boot 3.1.5 → 3.5.16 时只对齐了 Spring 官方那几条线，漏掉了两类"贴着 Spring 走"
的构件。两处都**只在打包后真正运行时**才暴露，单测与打包全程无感：

- **MyBatis 这条线没跟上**：6 个服务引的都是 `mybatis-plus-boot-starter`（Boot 2 线构件），
  它传递进来的 `mybatis-spring` 是 **2.1.2**。Spring Framework 6.2 起 `factoryBeanObjectType`
  只接受 `Class`/`ResolvableType`，旧版写的是接口名字符串 → 上下文刷新直接抛
  `BeanDefinitionStoreException`，端口都来不及监听。改用 `mybatis-plus-spring-boot3-starter`，
  版本 3.5.5 → **3.5.10.1**（带 mybatis-spring 3.0.4）。
  连带：3.5.9+ 给 `BaseMapper` 新增集合重载，测试里 3 处 `insert(any())` / `updateById(any())`
  变成引用不明确，已补实参类型。
- **planning-worker 把 httpclient5 写死在 5.3.1**：越过 BOM 之后，Boot 3.5 的
  `HttpClientAutoConfiguration` 会按 classpath 探测 HttpClient5，其构造器引用 5.4 才有的
  `org.apache.hc.client5.http.ssl.TlsSocketStrategy` → `NoClassDefFoundError`。
  删掉版本号交回 BOM（5.5.2）。
- 新增守卫 `MyBatisStarterAlignmentTest`（4 项）：除构件名与"模块不得自行写版本"外，
  把**运行期真实生效的 mybatis-spring 版本**与 **Spring Framework 大版本**绑成一条因果
  （6.2 → ≥ 3.0.4），以后 Framework 再升线会自己红。

详见 `docs/BUGFIX.md` 的 1.39.1 条目与 `issues/closed/ISSUE-059.md`。

### 优化：一键启动脚本重写（Windows + Linux/macOS）

- `start-all.ps1` 重写，新增 `start-all.sh`，两侧能力对齐：基础设施检查 → 缺 jar 自动构建 →
  按依赖分 4 层启动（每层 `/actuator/health` 真的 UP 才启动下一层）→ 汇总状态 → 打开浏览器
- 构建改为**离线优先、失败自动联网重试**：首次 `package` 必须联网补齐
  `spring-boot-maven-plugin` 的 repackage 依赖（`mvn test` 不走 repackage，所以"测试全绿"
  不代表能打包），补齐之后仍走离线
- **环境自愈**：环境块里存在仅大小写不同的重复变量（如同时有 `http_proxy` 与 `HTTP_PROXY`）时，
  PowerShell 的 `env:` 驱动器会整体抛错、`Start-Process` 一个子进程都建不起来；脚本启动前先做
  进程级去重（系统/用户级设置不动）
- **Redis 口令按探测结果注入**：本机 Redis 无 `requirepass` 时注入口令会让服务发 AUTH 被拒
  （`ERR Client sent AUTH, but no password is set`），health 直接 DOWN
- **健康探测显式禁用代理**：机器上存在 `http_proxy` 时，localhost 请求会被发给代理，
  造成"服务明明 UP、脚本一路判 DOWN"
- 服务启动即崩时立刻报"JVM 已退出"并指向日志，不再等满整层超时

## [1.39.0] - 2026-10-16

### 新功能：模糊需求澄清 —— 把"想找个安静点的古镇"摊开成可勾选的候选

用户创建行程时往往只给一句模糊描述，直接交给规划器得到的是一个"猜"出来的行程。
本次把"猜"这一步摊开给用户：先给候选 + 澄清问题，用户勾选 / 补充之后再规划。

- **后端 `plan-service` 新增 `POST /api/agent/clarify`**（不生成行程，只做多轮收敛）
  - `PoiClarifyService`：拼提示词 → 问大模型 → 解析 → 去重排除 → 高德 POI 回填坐标 → 不足则降级
  - `ClarifySupport`：零依赖纯逻辑层（提示词构造 / LLM JSON 容错解析 / 去重排除 / POI 详情合并 / 降级关键词）
  - **多轮收敛**：`round` + `selected` + `answers` + `exclude` 一并写进提示词，第 2 轮起在已有选择上收窄，
    而不是重新猜一遍；用户"再补充一句"不需要重新描述整个需求
  - **降级必须存在**：大模型超时 / 未配 key / 返回不可解析时，用 POI 搜索拿真实存在的地点兜底，
    并如实置 `fallback=true` 由前端提示 —— 不做"catch 一下返回空面板"
- **前端新增 `ClarifyPanel`**（挂在创建行程的描述框下方，点按钮触发，非自动轮询）
  - 候选卡片**多选**、每个都带"为什么是它"的推荐理由；未核实坐标的候选标注"位置待核实"，不作为可导航地点展示
  - 澄清问题既可点预设选项，也可自由补充（自由补充优先于选项，避免两条互斥信息同时进模型）
  - 「换一批」把展示过的名字全部纳入排除（累积式，不是只换当前批次）
  - 「应用到描述」把勾选与补充**幂等地**写回描述框：重复点击不会把景点名单堆成好几段
- 纯逻辑抽到 `utils/clarifySelection.ts`（不 import vue/pinia/i18n），可被 esbuild 打包后在 Node 里真实执行
- 新增守卫：后端 JUnit 41 项（`ClarifySupportTest` 27 / `PoiClarifyServiceTest` 9 / `ClarifyEndpointContractTest` 5）、
  前端 `scripts/verify-clarify-selection.mjs` 24 项

---

## [1.38.58] - 2026-10-15

### 修复（ISSUE-058，P2）：让 gateway 的 actuator 权限用例与外部依赖解耦，终结"全仓红一次、人工分辨一次"

- **切断 health 端点的外溢探测**：`ActuatorSecurityTest` 所在的测试上下文关掉
  `management.health.defaults.enabled` 与 `spring.cloud.discovery.enabled` —— 该端点默认会把
  Redis、磁盘、SSL、服务发现全探一遍，依赖不可达时要等连接失败才返回（本机实测单次连接
  尝试 ~0.5s，`localhost` 还要先试 `::1`），而 `WebTestClient` 默认只给 5 秒。
- **补一个确定性替身组件**：关掉真实指示器后，用一个瞬间返回的 `HealthIndicator`
  （`healthIsolationProbe`）替代，`show-details=when_authorized` 的区分度仍在 —— 匿名响应
  里没有 `components`，ADMIN 响应里有 —— 被测语义没有被"删干净"。
- **业务转发改为快速失败**：`/api/trips` 会真的转发到未启动的下游，主配置连接超时 10s、
  响应超时 300s，光这一条就能撞穿 5 秒。测试上下文把二者收紧到 500ms / 1s。
- **显式放宽响应超时**：`@AutoConfigureWebTestClient(timeout = ...)` 在 Boot 3.5 里**没有人消费**
  （`SpringBootWebTestClientBuilderCustomizer#setTimeout` 找不到调用方），故改用
  `WebTestClientBuilderCustomizer` bean 把 `responseTimeout` 设为 30 秒作为兜底。
- **新增守卫 `ActuatorHealthIsolationTest`（4 项）**：反射读取上述声明并套到真实上下文，断言
  health 注册表里不存在任何外部指示器、两条逃逸路径都有开关、替身组件与显式超时都还在、
  health 请求 < 2s 且匿名响应不含组件明细。
- 效果：`ActuatorSecurityTest` 单类耗时从 11.96s 降到 6.08s，且不再受本机 Redis 起没起、
  下游起没起影响。

---

## [1.38.57] - 2026-10-15

### 修复（ISSUE-057，P1）：plan-service 的消费失败不再无声无息（补上 ISSUE-029 漏掉的一环）

- **新增容器级错误处理**：`plan-service/.../config/KafkaConsumerConfig` 现在定义
  `CommonErrorHandler` bean（`DefaultErrorHandler` + `DeadLetterPublishingRecoverer`），
  退避与死信命名复用 common-module 的 `KafkaRetryBackOff` / `KafkaDlqTopics`，
  与 planning-worker、notification-service 完全同口径；同时补上本服务原先完全没有的
  生产者配置（`acks=all` + 重试），否则连投递死信的能力都不存在。
- **两个容器工厂都显式装配错误处理器**：本服务的工厂是自己 `new` 的（名字与 Boot 自动
  配置同名，自动配置会退让），而 Boot **只会把 `CommonErrorHandler` 装到它自己造的工厂上**
  —— 不手动 `setCommonErrorHandler`，上面那一整套死信配置只是看起来齐了。
- **消费端不再吞异常**：`PlanEventConsumer` 的 `catch` 由「只打一行日志 + 注释写着让 Kafka
  重试」改为记录后原样抛出，由容器决定退避重投（最多 `kafka.retry.max-retries` 次）
  还是投递 `planning.events.DLT` / `planning.jobs.DLT`。
- **结构性坏消息一步进死信**：事件体为 null/空（反序列化失败）、`eventType` 缺失、
  `taskId` 缺失 → 抛 `NonRetryableMessageException`，不再白白重投三次；
  `handlePlanningJob` 先判空再取字段（原先 `job` 为 null 时 `job.get("taskId")` 直接 NPE）。
- **顺带修掉一处配置错位**：消费端此前读 `kafka.bootstrap-servers`，而 yml 里配的是
  `spring.kafka.bootstrap-servers` —— 该 key 从未存在，地址一直落在兜底值上。
  现在优先取 yml 里那份，死信才投得到真实集群。
- 新增守卫 20 项：`plan-service/.../config/KafkaConsumerConfigTest` 11 项（重试上限、
  退避曲线、不可重试零等待、死信主题命名与真实投递、**容器工厂确实装配了错误处理器**）、
  `PlanEventConsumerErrorHandlingTest` 9 项（含 5 项回归）。

---

## [1.38.56] - 2026-10-15

### 修复（ISSUE-056，P2）：来源 IP 不再由客户端说了算

- **新增 `gateway/util/ClientIpResolver`**（不可变、零框架依赖）：只有 TCP 对端落在
  `gateway.client-ip.trusted-proxies`（默认只含回环）时才解析 `X-Forwarded-For` /
  `X-Real-IP`；解析时**从右往左找第一个不可信的跳**（追加语义下最右才是代理亲眼所见），
  最多回溯 `max-trust-depth` 跳；多个同名 XFF 头视为可疑、整条不采信；所有入参按 IP
  字面量校验，非法值直接丢弃 —— 既防日志注入，也防 Redis key 投毒。
  **刻意不用 `InetAddress.getByName`**（遇到非字面量会做 DNS 查询，会阻塞 reactor 线程）。
- **三个使用点统一接入**：`JwtAuthenticationFilter`（先删后写，把认定结果写进
  `X-Forwarded-For` / `X-Real-IP` / 新增的 `X-Client-IP`，下游不会因头缺失回落到
  网关地址而把所有人算进同一个桶）、`RequestLoggingFilter`（日志 `remoteAddr`）、
  `RateLimiterConfig`（限流 key）。
- **`auth-service` 的 `ClientIpResolver` 同步加固**：优先读网关写入的 `X-Client-IP`；
  XFF 由"取第一跳"改为"取最后一跳"（第一跳正是客户端任意填写的位置），纵深防御绕过
  网关直连的情形。
- 新增守卫 28 项（gateway：`ClientIpResolverTest` 15 + `ClientIpPropagationTest` 13，
  含"契约：网关源码里不再有手写的取 XFF 第一跳"）；auth-service 既有用例同步更新并补 3 条。

---

## [1.38.55] - 2026-10-14

### 修复（ISSUE-055，P2）：构建引导 jar 入库 + 补上 mvnw 入口

- **`.mvn/wrapper/maven-wrapper.jar` 入库**：`.gitignore` 的「编译输出」段有 `*.jar`
  （以及早期一条针对该 jar 的专项规则），把它一并忽略掉了。文件只存在于某个人的
  磁盘上，全新克隆里没有它 —— 没装 Maven 的机器两条构建入口同时失效。现于
  `.gitignore` 末尾（必须在 `*.jar` 之后，否则例外不生效）为它开例外并入仓，
  60KB 出头，是构建入口的一部分而非构建产物。
- **新增 `mvnw` / `mvnw.cmd`**：此前仓库只有 jar 与 properties，没有标准 wrapper 入口
  （`start-all.ps1` 是自己拼 `java -cp` 调 `MavenWrapperMain`）。现在 `mvnw.cmd -o test`
  / `./mvnw -o test` 用法与 `mvn` 完全一致，脚本自身不下载任何东西，由 Wrapper 按
  `maven-wrapper.properties` 准备 Maven 3.9.6（仅首次联网，之后缓存在
  `~/.m2/wrapper/dists`）。两个脚本均**全 ASCII**（cmd.exe 按系统 ANSI 码页解码，
  UTF-8 中文注释会变乱码甚至破坏解析）。
- **`start-all.ps1`**：`Build-Backend` 在动用 wrapper 之前先 `Test-Path` 引导 jar，
  缺失时明确告知"装 Maven 3.8+ / 设 `$env:MVN_CMD` / `git checkout` 恢复 jar"，
  不再退化成一句 `Could not find or load main class`。
- **README**：环境要求写清 Maven 3.8+ 与 `mvnw` 这条免装路径；测试段补
  `.\mvnw.cmd -o test`。
- **`.gitattributes`**：补 `mvnw text eol=lf` / `mvnw.cmd text eol=crlf`。`mvnw` 没有
  扩展名，不受既有 `*.sh` 规则保护，而本机 `core.autocrlf=true` 会把它检成 CRLF，
  Linux 上 shebang 变 `#!/bin/sh^M` 直接 bad interpreter —— 恰好毁掉它最该派上用场的
  环境；`mvnw` 在索引里也带上了 100755 可执行位。
- 新增 `scripts/verify-build-bootstrap.mjs`（20 项：8 行为 + 12 契约），含"模拟干净
  克隆：只带 `.mvn` + `pom.xml` + `mvnw` 也能起 Maven"。

---

## [1.38.54] - 2026-10-14

### 修复（ISSUE-054，P2）：软删除策略对齐、重复索引收敛、补齐核心外键

- **软删除**：`auth-service` / `trip-service` 的 `mybatis-plus.global-config.db-config`
  里删掉 `logic-delete-field: deleted` 等三行。全库没有任何一张表有 `deleted` 列、
  也没有任何实体声明该字段或 `@TableLogic` —— 这段配置从未生效，却让人误以为
  `deleteById()` 是逻辑删除（实际是物理删除）。软删除实际由业务代码按
  `users.status='deleted'` / `trips.status IN ('deleted','archived')` 实现，
  已在原位置注释写明，并说明"将来若要改回 MP 逻辑删除必须先补列"。

- **重复索引**：`users.idx_email`（与 `email` 的 UNIQUE 重复）、
  `trips.idx_share_token`（与 `share_token` 的 UNIQUE 重复）从 `01_schema.sql` 移除；
  存量库由 `04_migration_20260926.sql` 新增的 `tp_drop_index_if_exists` 收敛。

- **外键**：`04_migration` 新增 `tp_add_fk_if_absent`，补上
  `trips.current_version_id → trip_versions(id)` 与 `audit_logs.user_id → users(id)`，
  均为 **ON DELETE SET NULL**（删行程会级联删掉它的所有版本，RESTRICT 会让最基础的
  删除操作直接失败）；加约束前先清孤儿行，否则存量库会 ERROR 1452 中断迁移。
  `activities.poi_id` **有意不建外键**（pois 是缓存表，POI 行可能未缓存或被清理，
  activities 已冗余 poi_name/address/location），理由写在 `01_schema.sql` 里。

- 新增 `common-module` 的 `SchemaIndexAndDeletePolicyTest`（9 项）：软删除配置与
  `deleted` 列同真同假、UNIQUE 与普通 INDEX 不得重复（含列级 UNIQUE）、02 不得有裸
  `CREATE INDEX`、外键必须存在且先清孤儿、裸 `ADD CONSTRAINT`/`DROP INDEX` 一律禁止、
  poi_id 的豁免必须写明理由。

- 验证：`scripts/verify-init-sql.sh` 实跑通过（全新环境 + 幂等复跑 + 存量漂移收敛）；
  另在临时库上实测——孤儿 `current_version_id` 现在被 ERROR 1452 拒绝，删除版本后
  `trips.current_version_id` 自动置 NULL。

---

## [1.38.53] - 2026-10-14

### 修复（ISSUE-053，P2）：演示账号换成真 BCrypt 哈希，并移出自动初始化层

- **`init-sql/03_test_data.sql` → `init-sql/manual/03_test_data.sql`**：MySQL 镜像只
  执行 `docker-entrypoint-initdb.d/*` 这一层的文件，子目录因扩展名不匹配被忽略。
  演示账号是弱口令，不该随任何一次建库被自动灌入，改为按 `init-sql/README.md`
  手工执行（编号 03 保留，维持 01 → 02 → 03 → 04 的阅读顺序）。

- **三个演示账号的 `password_hash` 换成 BCrypt(rounds=10) 真值**，各自独立加盐
  （原先是同一条手写占位串：总长非 60、base64 主体非 53，`matches()` 恒为 false，
  三个账号**根本登不进去**）。口令明文从 SQL 注释里删除，只留在
  `init-sql/README.md` 与守卫测试中。

- 新增 `init-sql/README.md`（哪些文件自动执行、如何手工灌演示数据、账号表）与
  `scripts/demo-password-hash.java`（重新生成哈希的单文件工具）。

- 新增 `auth-service` 的 `DemoAccountPasswordTest`（10 项）：逐条用
  `BCryptPasswordEncoder(10).matches()` 验证哈希、断言三哈希互不相同且 salt 不同、
  演示数据不在自动初始化层、SQL 里无明文口令、全目录无旧伪哈希残留、
  `verify-init-sql.sh` 与仓库 `README.md` 的路径已同步。

- `scripts/verify-init-sql.sh`：漂移库基线改从 `manual/` 取演示数据（否则基线初始化
  那一步会失败）；`README.md` 的加载命令同步更新。

---

## [1.38.52] - 2026-10-14

### 修复（ISSUE-052，P2）：规划完成后「3 秒自动跳转」的承诺一定会兑现

- **新增 `utils/autoRedirect.ts`**（不依赖 vue，可被 esbuild 单独打包后在 Node 里
  真实执行）：把「倒计时 → 跳转」收成一个对象，组件只有 `arm()` / `cancel()` 两个
  动作；**剩余秒数由它回传给模板**，因此"文案显示几秒"与"真的会跳"不可能再对不上
  （原状是文案里写死 `seconds: 3`，定时器却在另一条分支上排）。
  倒计时定时器挂在 `taskScope` 上，卸载即作废。

- **`PlanningPage`**：新增 **进完成态的唯一入口 `markCompleted()`**（置完成态 + 推阶段到
  `SAVE_RESULT` + `stopMonitoring()` + `autoRedirect.arm()`）。原先三条完成路径各自手抄
  一遍状态赋值，其中两条漏排定时器：
  - 「行程本就已完成」分支（本 issue 的主犯）—— 只设状态就 return；
  - 「从任务列表恢复出的已完成任务」分支 —— 同源，同样永不跳转。
  失败分支顺带补上 `stopMonitoring()` 与错误文案。

- **模板**：倒计时文案改为 `v-if="autoRedirectIn !== null"` 条件渲染，秒数取自倒计时
  对象（真实递减 3 → 2 → 1），不再无条件承诺。

- **守卫**：新增 `scripts/verify-auto-redirect.mjs`（19 项，8 行为 + 11 契约）。

## [1.38.51] - 2026-10-14

### 修复（ISSUE-051，P2）：通知未读数持续刷新，面板不再"第一次打开后定格"

- **新增 `utils/notificationRefresh.ts`**（刻意不 import vue / pinia，可被 esbuild
  单独打包后在 Node 里真实执行）：
  - `createUnreadPoller(host, intervalMs)` —— 周期性拉取未读数；页面不可见时**跳过当次
    请求但链条不断**，单次失败被吞掉后继续排下一轮；`stop()` 之后连已排好的那一轮都
    不再执行；`pollNow()` 立即取一次并重新起算下一轮。
  - `shouldRefresh(lastAt, now, intervalMs)` —— 「从没拉过」一律判定为需要刷新，这是
    本次的根因：旧代码没有时间戳可依，只能用"列表是不是空的"来决定拉不拉。
  - `decrementUnread()` / `isDocumentHidden()` —— 未读数不会减成负数；拿不到
    `document` 或宿主对象畸形时判定为**可见**（宁可多打一次请求，也不因探测失败停轮询）。

- **`NotificationBell`**：未读数与列表改为以 `notificationStore` 为唯一数据源（与通知页
  共享同一份计数）；挂载时取一次 + 每 **30s** 轮询一次；**路由变化**、**标签页重新
  可见**、**每次打开面板**都会立刻取一次。轮询定时器挂在 `taskScope` 上（沿用
  ISSUE-050 的约定），卸载时停轮询 + 释放作用域 + 摘 `visibilitychange` 监听。

- **`stores/notification.ts`**：新增 `lastListFetchAt`（只在**成功**拉取后写入）与
  `refreshList()` —— 每次开面板都刷，但 2s 内不重复打接口；`markAsRead` /
  `markAllAsRead` 在本地乐观更新后**回服务端对账**，不再只改本地计数；
  `fetchUnreadCount` 对空响应兜底为 0。

- **守卫**：新增 `scripts/verify-notification-refresh.mjs`（25 项，13 行为 + 12 契约）。

## [1.38.50] - 2026-10-14

### 修复/资源泄漏（ISSUE-050，P2）：组件卸载后不再有幽灵任务

- **新增 `utils/taskScope.ts`**：把「延时任务」与「异步任务」收进一个作用域对象，
  卸载时一次性作废。原先的防抖写法要在**四个**地方同时写对（排新任务前清旧的、
  `onUnmounted` 里清、`await` 后判活再写状态、`catch` 里同样判活），漏一处就是一个
  bug，而第 2、3 条在开发环境几乎看不出来。

- **`ExplorePage`**：原先 `debounceTimer` 只在 `searchNow` / `onSearchInput` 里清，
  组件本身**没有 `onUnmounted`** —— 「输入关键词后 300ms 内点卡片跳走」，定时器照样
  触发、请求照样发、回来照样写 `trips` / `error`。现在统一走作用域，结果只在存活时
  经 `onSuccess` / `onError` 回写。

- **`SwapPanel`**：`onUnmounted` 原本只清了 keydown 监听与 body overflow，唯独漏了
  `clearTimeout(searchTimer)`。而 `doSearch` 里的 `!props.open` 守卫在「面板随父级
  `v-if` 一起卸载」时**拦不住** —— props 停在运行时的最后一帧，`open` 仍是 `true`。
  现在加了「面板已关闭 + 作用域已释放」双重守卫，卸载后不再弹全局 toast。

- **同源清扫**（扫描全仓定时器时发现，同一写法另有四处）：`NotificationPanel` 的延时
  挂监听与 `onUnmounted` 存在竞态（监听器可能在摘除之后才被加上，永久残留在 document
  上）；`PlanningProgress` 的撒花收尾、`ShareDialog` 的「已复制」复位、`TripDetailPage`
  的时间线高亮摘除，三处定时器均无回收。

- **顺带**：`SwapPanel` 里硬编码的 `Failed to load alternative attractions` 改为 i18n
  （新增 `swap.loadFailed` / `swap.loadFailedToast`，中英双语）。

## [1.38.49] - 2026-10-14

### 功能/一致性（ISSUE-049，P2）：深色模式收敛到单一数据源

- **删除导航栏的本地状态**：`AppNavbar` 原本自己持有一个 `ref(false)` 的 `darkMode`，
  点击时只 `document.documentElement.classList.toggle('dark')` —— 既不改 store 也不写
  `localStorage`。于是在「个人资料 → 偏好设置」里选了深色并刷新后：页面确实是深色，
  导航栏图标却显示「当前浅色」，点一下还会把页面切回浅色，**与图标语义正好相反**。
  现在图标显示与点击行为都只认 `appStore.darkMode` 这一份数据。
- **新增 `src/utils/themeManager.ts`**（不依赖 vue / pinia，可被 esbuild 单独打包执行），
  把三件此前分散各处的事收口：读取持久化偏好、跟随系统 `prefers-color-scheme`、
  把状态落到 `<html>` 的 class。两处关键取舍：
  - `classList.toggle(name, force)` 用**两参**形式：不带 `force` 的 `toggle` 依赖
    「当前是否已带该类」来翻转，历史上导航栏自己翻转过一次之后方向就反了；
  - `localStorage` / `matchMedia` 不可用时（隐私模式、老浏览器、返回值畸形）
    一律静默降级到浅色，**不让主题问题拖垮整个应用启动**。
- **消除首帧闪白**：`darkMode` 的初值改为 `ref(resolveInitialTheme())`，一上来就是
  正确值；原先是 `ref(false)` + `onMounted` 里 `initTheme()` 纠正，中间那一帧是浅色。
  `initTheme()` 也改为幂等（只落 DOM、不再重解析存储），否则它会把本次会话内
  手动切换过的主题用旧存储值覆盖回去。
- **设置页改用幂等 `setTheme()`**：原先是「先比较当前值、不同才 `toggle()`」，
  正确性依赖比较口径与翻转方向严格互补，写反就等于反向切换；现在按表单值直设。
- 新增 `scripts/verify-theme-sync.mjs` **19 项**：10 项用 esbuild 打包真实
  `themeManager.ts` 在会抛异常的假 `localStorage` / 缺失的 `matchMedia` 上执行；
  9 项扫全仓源码，确认没有第二份暗色状态、没有绕过收口直接改 `<html>` class 的地方、
  也没有第二套主题持久化键。

## [1.38.48] - 2026-10-14

### 健壮性（ISSUE-048，P2）：行程表单起止时间前置校验 + 天数口径统一

- **日期范围校验（新增 `frontend-new/src/utils/tripValidation.ts`）**：`TripForm` 的
  `canSubmit` 原先只判断三个字段非空，**不比较先后**，于是「开始 10/10、结束 10/01」
  能一路提交到服务端（`CreateTripRequest` 只有 `@NotNull`、没有跨度校验），落库后
  `TripCard` 算出的天数是负数。现在 `validateTripDateRange()` 同时校验缺失、格式与
  **严格递增**（同一时刻也拒绝 —— 空区间排不出任何活动）。「结束时间」输入框
  绑定 `:min`，让日期选择器直接禁掉早于开始的选项（手输绕过的情况由校验兜住）。
- **规划天数上限前置提示**：超过后端 `TripDateUtils.MAX_PLANNING_DAYS`（60 天）的行程，
  天数本身仍然合法 —— 但**只有「保存草稿」放行**，「开始规划」按钮置灰并说明原因。
  因为后端 `planningDays()` 会静默截断到 60 天：用户点规划会拿到一份只有前 60 天活动、
  与行程天数对不上的半成品，而这个落差此前没有任何提示。
- **标题不再留白落到后端**：标题为空时按「显式城市 → 描述首句 → 兜底文案」在
  **前端**就把名字定下来，并即时显示「留空将自动命名为『…』」，补齐了 placeholder
  一直承诺、此前并未真正生效的行为；输入框同时限制 `maxlength`（对齐后端
  `CreateTripRequest.title` 的 `@Size(max = 200)`）。
- **天数口径统一（顺带修 `TripCard`）**：卡片上的 `dayCount` 原本是
  `Math.ceil(时长/24h) + 1`，与 ISSUE-044 收敛后的**日历日**口径不是一回事 ——
  5/1 22:00 → 5/2 10:00 后端算 2 天，卡片显示 1 天；脏数据还会渲染成 «-3 天»。
  改用同一个 `calendarDays()`，非法区间兜底到 1。
- 提交 / 存草稿前统一做一次前置校验，失败时 `toast.error` 给出具体原因 + 输入框下方
  红色行内提示（天数/error 文案新增中英双语 `tripForm.validation.*`）。
- 新增 `scripts/verify-trip-form-validation.mjs`，**25 项**：14 项用 esbuild 打包真实
  `tripValidation.ts` 在 Node 里执行；11 项做源码/常量对账（含把前端
  `MAX_PLANNING_DAYS` 与后端 `TripDateUtils`、`MAX_TITLE_LENGTH` 与 DTO `@Size`
  逐一对账，防止两端再次各自定义一套数字）。

## [1.38.47] - 2026-10-14

### 安全/健壮性（ISSUE-047，P2）：令牌不再明文存 localStorage，401 兜底改为 SPA 跳转

- **令牌介质分层（新增 `src/utils/tokenStorage.ts`）**：access token 与 refresh token
  原先双双写进 `localStorage`（全标签页共享、关浏览器也不失效，任意 XSS 或恶意扩展
  `getItem('tf_token')` 就能整份拿走，refresh 同处存放还能长期换票）。现在 access 落在
  `sessionStorage`（标签页级，关闭即失效），**refresh token 只存内存**，不落到任何
  可被脚本枚举的持久化介质。`localStorage` / `sessionStorage` 不可用时（隐私模式、
  配额异常）自动降级到内存副本，不会让登录流程崩掉。
- **旧令牌迁移**：新增 `migrateLegacyTokens()` 并在 `main.ts` 启动时执行 —— 把旧写入
  `localStorage` 的两张票搬到新介质后**删干净**。不清理的话，老用户登录过一次，
  令牌就永远留在 localStorage，这次等于没修。
- **401 兜底（新增 `src/utils/authRedirect.ts`）**：拦截器不再执行
  `window.location.href = '/login'`（整页刷新丢光 SPA 状态与未提交表单、硬编码根路径
  在非根 base 部署直接 404、并发 401 还会重复跳转）。改为通知注册进来的路由处理器，
  由 `router.push({ name: 'login', query: { redirect } })` 完成跳转，并带**并发去重闸门**
  （同一轮失效只触发一次，登录成功或路由推进后解锁）。
- **登录后回跳**：`AuthPage` 的 `redirectTarget()` 按 `redirect` 回到被 401 打断的页面，
  只接受站内相对路径（`//evil.com` / 绝对 URL 一律落到 `/dashboard`，防开放重定向）；
  路由守卫访问受保护路由时也补上了 `redirect` 参数。
- 依赖面：`api/index.ts`、`api/auth.ts`、`stores/auth.ts`、`router/index.ts` 全部改为
  经由 `tokenStorage` 存取，全源码除 `tokenStorage.ts` 自身外不再直连 `localStorage`。

---

## [1.38.46] - 2026-10-14

### 数据正确性（ISSUE-046，P2）：落库活动时长恒为正，被剔除的活动不再写库

- **时长下限（`ResultPersistService`）**：`durationMin = latestMin - earliestMin` 没有任何
  保护，时间窗一倒挂就落库负数，且 `scheduledEnd` 直接用 `latestMin`，库里出现
  "结束早于开始"的卡片；新增 `resolveDurationMin()`，倒挂/零长时依次回退到
  `minDurationMin` → `preferredDurationMin` → 默认 60 分钟，结束时刻改为
  "开始 + 修正后时长"，保证 `scheduledEnd` 永不早于 `scheduledStart`。
- **剔除活动不落库**：`mergeSolutions` 把被移除的活动标记成 `earliestMin = -1 /
  latestMin = -1`，旧代码照写不误，只是 status 打成 `removed` —— 前端照样渲染
  （1970 年时间戳 + 0 时长）。现在落库/统计用同一个 `isPersistable()` 口径过滤，
  被剔除的活动直接不发往 trip-service，丢弃数量记 WARN 日志。
- **统计口径（`buildStats`）**：`mapToLong` 直接累加差值，一条倒挂活动就能把
  `totalDurationMin` 拉成负数；现在与落库口径一致，只统计真正落库的活动且时长非负。
- **LLM 时间解析（`PlanningJobConsumer`）**：`parseTimeToMinutes` 解析不出就返回 0，
  调用方分不清"真的 00:00"和"字段缺失" —— 缺 `endTime` 的活动拿到 `endMin = 0`，
  再被"跨午夜"逻辑回绕成 `+1440`，凭空多出 15 小时。改为返回 `Integer`（缺失/非法
  返回 `null`），缺 `endTime` 时按声明的 `durationMin` 补齐；LLM 给 0/负时长兜底成 60，
  负的 `travelTimeMin` 归零。

---

## [1.38.45] - 2026-10-14

### 健壮性/安全（ISSUE-045，P2）：外部地图 API 异常响应不再 NPE，批量缓存查询消除 SQL 注入点

- **路线解析（`RouteService`）**：`response == null` 分支里取 `response.get("info")` 的 NPE 修掉，
  空响应给出明确文案；`status != 1` 且无 `info` 时兜底 `UNKNOWN_ERROR`（原来是 `null`，
  外层 catch 记下来就是"高德骑行规划失败: null"，限流/key 失效的真实原因被彻底盖掉）；
  `route` / `paths` / 首条路径逐层判空。
- **地理编码解析（`GeocodeService`）**：高德/百度各两个解析方法统一加判空 —— 响应为 null、
  `geocodes` 为空、`location` 缺失 / 只有一个坐标 / 非数字、`result` / `location` 缺失
  等一律转成明确的失败原因，不再抛 NPE / 数组越界 / `NumberFormatException` /
  `ClassCastException`；新增 `splitLngLat` 与 `toDoubleOrNull` 两个安全取值辅助。
- **SQL 注入（`GeocodeCacheRepository.findByHashes`）**：`WHERE query_hash IN (${hashes})`
  是 MyBatis 的文本替换，参数原样拼进 SQL —— 这些哈希由用户输入的地点名算出，
  一旦接上批量地理编码就是真实注入点（同文件 `findByHash` 用的是预编译 `#{}`，
  说明是笔误）。改为 `<foreach>` + `#{}`，入参从 `String` 收紧为 `List<String>`
  （原来是让调用方自己拼好 `'a','b'`，正是注入的温床）；空列表退化成 `1 = 0`，
  不再生成语法非法的 `IN ()`。
- **附带修掉的缺陷（issue 原文未提，写守卫时暴露）**：`GeocodeResponse.of(...)` 有 11 参
  （带 location）与 10 参（不带 location）两个重载，百度地理编码与两个逆地理编码的调用
  少传了参数，匹配上 10 参重载造成**省/市/区整体错位一位**（逆地理编码的 province 永远是
  空串、district 被塞进 poiType 后丢失），百度地理编码还顺带**把经纬度传反了**。

---

## [1.38.44] - 2026-10-14

### 正确性（ISSUE-044，P2）：行程天数统一为「日历日」口径，回退规划不再少算一天

- **新增公共工具 `TripDateUtils`（common-module）**：天数一律按
  `DAYS.between(start.toLocalDate(), end.toLocalDate()) + 1` 计算（起止各算一天）。
  此前至少三处各自实现过天数计算，其中两处用 `Duration.toDays()` /
  `ceil(Duration.toHours() / 24)` 按时长折算，跨日但不足 24 小时的行程会少算一天。
- **内联回退规划（`InlinePlanningService.planTrip`）**：改用统一口径。
  5/1 10:00 → 5/3 18:00 原先算 2 天（正确 3 天），5/1 22:00 → 5/2 10:00 原先算 1 天
  （正确 2 天）；同时删掉 `hours >= 4 ? 1 : 1` 这行两个分支恒等的死代码。
- **plan-service 本地回退（`generateLocalItinerary`）**：与同文件的
  `calcTotalDays` 口径不一致的问题一并修正为日历日口径，两处现均走 `TripDateUtils`。
- **规划天数截断（新增防御）**：`TripDateUtils.planningDays()` 把按天循环展开的规划
  天数截断到 `MAX_PLANNING_DAYS = 60`。起止时间由用户提交且服务端只校验非空，
  未截断时一个"100 年后"的跨度会循环产出约 3.6 万天的活动直接撑爆内存
  （反向验证里旧代码实测 `totalDays = 36524`）。统计口径不受影响，仍返回真实天数。

---

## [1.38.43] - 2026-10-14

### 性能（ISSUE-043，P2）：行程列表消除 N+1 版本查询，摘要字段能不算就不算

- **批量加载当前版本**：`listTrips` / `listPublicTrips` 原先对每条行程各查一次
  `trip_versions`（`toResponse → enrichListMeta → findById`）并整行取出含
  `activities` / `routes` / `conflicts` / `solver_meta` 的大 JSON 再全量反序列化 ——
  size=20 就是 1 + 20 次查询与 20 次解析，而 `/api/trips/public` 免登录可达，
  这个放大面可被匿名请求直接利用。现在改为先 `loadCurrentVersions()`
  一次 `where id in (...)` 拿回全部版本，再内存映射（共享同一版本的多条行程只查一次）。
- **只取用得上的三列**：批量查询显式 `select(id, stats, activities)`，不再把
  `routes` 等无关大列拖进内存。列名提为常量并有对账用例，防止与实体 `@TableField` 漂移。
- **活动数优先取 `stats.totalActivities`**：列表卡片只要一个数字，不必为此把整个
  `activities` 反序列化一遍；`stats` 缺该字段时才回退按 activities 长度实算。
- **超大行程跳过解析**：单个 `activities` 超过 512KB 时不再解析地标 ——
  列表不该为一条超长行程付出整页变慢的代价。
- **批量失败 fail-open**：批量查询异常时回退逐条查询并记 WARN，列表功能不受影响。
- **附带修掉三处**（issue 原文未提）：
  1. 单次详情请求对同一行 `trip_versions` 查了**两次**（`toResponse` 里的
     `enrichListMeta` 查过一次，`toResponseWithLatestVersion` 又查一次）；
  2. `Map.of().get(null)` 会抛 NPE —— 草稿行程（`current_version_id` 为空）
     进列表会让整个接口 500；
  3. 空白的 `current_version_id` 也会被拿去查一次库（判空口径与批量加载不一致）。
- 新增守卫 `TripServiceListQueryCountTest`（12 项）：直接数 repository 调用次数，
  断言"20 条行程 = 1 次批量查询、0 次 findById"，并覆盖映射不串味、共享版本去重、
  批量失败回退、超大行程跳过、列名对账等。

---

## [1.38.42] - 2026-10-13

### 前端性能（ISSUE-042，P1）：TripMap 大行程不再串行补 POI、不再无上限打爆路径规划

- **POI 兜底补全并发化**：`fillMissingCoordsByPlace` 原来是 `for + await new Promise`
  逐个串行搜高德 POI —— 30 个缺坐标活动就是 30 × RTT。现在先按查询名聚合成 `jobs`
  （同名活动只发一次请求），再用 `mapWithConcurrency(pending, POI_CONCURRENCY=3, ...)`
  有限并发；结果写入模块级有界缓存 `poiCoordCache`，**命中缓存一次请求都不发**。
- **单次搜索带超时兜底**：新增 `searchPoiCoord`，把回调式 SDK 包成 Promise 并加
  8s 超时 —— 高德 JS SDK 在鉴权失败 / 网络异常时可能**永不触发回调**，
  旧写法会让整条补全流水线永久挂住（界面一直转圈）。
- **路径规划加并发上限与段缓存**：`loadRealRoutes` 原来是 `Promise.all(pairs.map(...))`
  一次性把 N-1 个请求全发出去（30 个活动 = 29 并发），打爆 `/api/plan/map/route`。
  现在每段先算 `routeSegmentKey`（坐标量化到 1 米 + 出行方式归一），
  命中 `routeLineCache` 直接复用；未命中的按 segKey 去重后交给
  `mapWithConcurrency(pending, ROUTE_CONCURRENCY=3, ...)`，同段只请求一次。
- **watcher 去 deep + 防抖**：`watch(() => props.activities, ..., { deep: true })`
  改为比对 `activitySignature`（只看 id / seq / 名称 / 坐标），评分等无关字段变化
  不再触发整套重算；命中后经 `createDebouncedRunner(300ms)` 合并，
  连续变更只跑最后一次，组件卸载时 `geoRunner.cancel()` 清定时器。
- **新增 `frontend-new/src/utils/mapPerf.ts`**：`mapWithConcurrency`（保序、失败隔离）、
  `BoundedCache`（FIFO 有界，默认 500）、`routeSegmentKey` / `normalizeRouteMode` /
  `poiCacheKey` / `activitySignature` / `createDebouncedRunner` 全部为不依赖 Vue 的纯函数，
  便于守卫脚本直接构建执行。
- **新增守卫脚本 `scripts/verify-tripmap-throttle.mjs`（27 项）**：行为测试用 esbuild
  打包真实 `mapPerf.ts` 执行（并发峰值、顺序、失败隔离、有界淘汰、段键量化与方向、
  指纹稳定性、防抖合并与取消、30 活动模拟），契约测试锁定 TripMap.vue 的四处修复。

---

## [1.38.41] - 2026-10-13

### 启动脚本可靠性（ISSUE-041，P1）：清除三处"假就绪"，未就绪不再批量启动

- **健康判定只认 `/actuator/health`**：原来依次试 `/actuator/health` 与 `/`，
  只要 2xx/3xx 就判 UP；而 gateway 的 `spaFallbackFilter` 对任意非
  `/api|/ws|/actuator` 路径恒返回 200 + index.html —— **health 返回 503 时回退到 `/`
  拿到 200，熔断开路、后端全挂时 gateway 照样被判 UP**。现在只请求 health 一条路径、
  状态码必须 200、响应体必须解析出 `"status":"UP"`（解析不出判 `NO_STATUS`）。
- **状态展示细分**：`UP` / `LISTEN(health=DOWN)` / `DOWN`；`Wait-Health` 超时后
  逐个报出"端口未监听"还是"监听中，health=DOWN" —— 原来只说一句"未就绪"。
- **MySQL 就绪改为真连**：新增 `Invoke-MySqlRows` / `Wait-MySqlReady`（90s 内轮询
  `SELECT 1`）与 `Test-MySqlSchema`（校验库存在 + 表清单**直接从
  `init-sql/01_schema.sql` 解析**，表结构演进无需同步改脚本）。口令走
  `MYSQL_PWD` 进程环境变量，不用 `-p<口令>` / `--password=`（会进命令行）。
- **未就绪即中止启动**：`Ensure-Infra` 返回布尔值，主流程 `if (-not $infraOk)`
  时停止并提示可用 `-SkipInfra` 强制；缺表只告警不阻断（缺表能起来、只是运行期报错，
  而"连不上"才是连锁启动失败的那一个）。
- **按依赖分层启动**：新增 `$StartTiers`：auth → trip/plan → worker/notification →
  gateway，每层 `Wait-Health -Names` 等到真 UP 才继续，未就绪则停止后续依赖层。
  原来 6 个服务只隔 700ms 一起丢出去，谁先崩全看运气。
- **日志归档而非删除**：新增 `Archive-Log` / `Prune-Archives`，旧日志按
  `yyyyMMdd-HHmmss` 移入 `logs\archive\`（同一秒重复归档加序号，覆盖＝又变成删证据），
  按文件名分组只留最近 5 份。
- **附带修掉三处**：① 端口被别的进程占用同样算假就绪 —— 新增 `Test-PortIsOurs`
  校验监听 PID 的命令行，查不出来返回 `$null` 而非 `$false`，并把"就绪"与"归属"
  分成两个事实呈现为 `UP(端口归属可疑)`；② Redis 同样只看端口 —— 新增
  `Test-RedisPing` 真发 `PING`（`+PONG` 或 `-NOAUTH` 都算就绪）；③ ISSUE-040 的守卫
  `everyEarlyExitMustRestoreSecretsFirst` 会把注释里的 "exit 0" 当成提前退出报红，
  已改为跳过 `#` 开头的行。

---

## [1.38.40] - 2026-10-13

### 启动脚本安全（ISSUE-040，P1）：API 密钥不再进入 java.exe 命令行，改为进程环境变量注入

- **删除三处密钥型 `-D` 参数**：`-Damap.api-key=` / `-DLLM_API_KEY=` / `-DZHIPU_API_KEY=`。
  `-D` 会进入完整命令行，任务管理器 / `Get-CimInstance Win32_Process` / `wmic`
  都能读到明文。`Start-Services` 现在只注入与密钥无关的 `-Dfile.encoding` /
  `-Dsun.jnu.encoding` / `-Dlogging.file.name`。
- **密钥改走进程环境变量**：`Set-InjectedEnv` 写进 Process 作用域，`Start-Process`
  创建子进程时由 CreateProcess 复制一份环境快照 —— 不进命令行、不落盘。
- **注入窗口收窄**：智谱 Key（`$llmOnlyKeys`）只在 plan-service 的启动窗口内注入，
  `Start-Process` 一返回就撤掉，保留"只有 plan-service 拿得到 LLM Key"的隔离性。
- **用完即撤**：新增 `Restore-InjectedEnv`，还原成注入前的值（原本不存在则删除，
  不会误删用户自设的同名变量）；主流程收敛为**单一出口**，4 条构建失败的提前退出
  路径也补上了还原，避免交互式会话里跑完脚本后密钥一直挂着。
- **白名单补齐 4 个漏配的密钥**：`AMAP_API_SECRET`、`BAIDU_API_KEY`、
  `BAIDU_API_SECRET`、`LLM_API_KEY`（plan-service 的 `llm.api-key: ${LLM_API_KEY:}`
  一直在读一个从没被注入的变量）；并做 `ZHIPU_API_KEY` ↔ `LLM_API_KEY` 双向补齐 ——
  两者本就是同一个智谱 Key，`.env` 常常只写其一。
- 新增 `StartScriptSecretLeakTest`（common-module，10 项）：静态扫描启动脚本 +
  Windows 实跑（解析语法、验证子进程继承、跑一遍 `status` 后断言零残留）。

---

## [1.38.39] - 2026-10-13

### 依赖升级（ISSUE-039，P1）：Spring Boot / Spring Cloud 大版本线统一，消除同应用混装两个 Boot 线

- **Spring Boot `3.1.5` → `3.5.16`**，**Spring Cloud `2022.0.5` → `2025.0.3`**，
  实测解析结果收敛为一条线：`spring-boot 3.5.16 / spring-framework 6.2.19 /
  spring-security 6.5.11 / spring-kafka 3.3.16 / spring-cloud-gateway 4.3.5 /
  spring-cloud-openfeign 4.3.3`。3.1.x 已停止开源支持，此前无法获得任何安全补丁。
- **删除全部 BOM 覆盖属性**：`<spring-boot-starter-data-redis.version>`、
  `<spring-boot-starter-test.version>`、`<spring-kafka.version>`、`<spring-security.version>`
  连同 `dependencyManagement` 里对应的 4 个条目**整块删除**（不是改成"写死正确版本" ——
  留着就一定会再次漂移，这正是本缺陷的成因）。
- **清理三个孤儿 pin**：`lettuce-core 6.3.0.RELEASE`（Boot 3.1 线）、以及全仓无人引用的
  `<kafka.version>3.6.1</kafka.version>` 与 `<hikari.version>5.1.0</hikari.version>`。
- **springdoc 版本收敛到父 POM**：6 个模块各自硬编码的 `2.3.0` 统一为
  `${springdoc.version}` = `2.8.17`。springdoc 对 Boot 版本线极敏感，不匹配时是
  **静默失效**（`/v3/api-docs` 变空文档）而非报错。
- **接入依赖漏洞扫描**：新增 `security-scan` profile（默认不激活，需下载 NVD 库）
  —— `mvn -Psecurity-scan org.owasp:dependency-check-maven:check`，`failBuildOnCVSS=7`。
- **代码侧唯一改动**：`gateway` 的 `Utf8EncodingFilter` 改用 `HttpMethod.POST.equals(...)`，
  Spring Framework 6.2 已移除 `HttpRequest#getMethodValue()`。
- **新增守卫** `common-module` → `DependencyVersionAlignmentTest`（9 项）：静态解析
  父/模块 POM（禁止 BOM 覆盖、Boot↔Cloud train 成对、插件必须 pin、springdoc 必须集中、
  Nimbus pin 必须等于 Security 实际依赖版本）+ 读取 classpath 上**真实生效**的
  Boot / Framework / Security 版本确认同属一线。

> ⚠️ **本次升级连带暴露并修掉的两个缺陷**（issue 原文未提及）：
> 1. **7 个模块的 `spring-boot-maven-plugin` 都没写 `<version>`**，Maven 对未声明版本的插件
>    按元数据 LATEST 解析 —— 本地仓库里已经躺着 `4.0.7 / 4.1.0 / 4.1.1`，远端 `<latest>`
>    已是 `4.2.0-M2`。平时不炸只因为日常跑的是 `mvn test`，`repackage` 目标没被执行，
>    一旦打包就可能用一个与运行期 3.x 完全不同源的 4.x 插件。已在父 POM
>    `pluginManagement` 显式对齐 `${spring-boot.version}`。
> 2. **`nimbus-jose-jwt` 的 pin 与 Spring Security 实际要求不一致**：Boot 3.5 与 Security
>    两条 BOM 都不管辖它（删掉 pin 后 Maven 直接报 `version is missing`），只能保留 pin；
>    而原值 `9.37.3` 与 Security 6.2.4 实际依赖的 `9.24.4` 不一致，升级后应为 `9.37.4`。
>    这类不匹配不在编译期报错，只在 JWK 解析路径上以 `NoSuchMethodError` 形式出现。

## [1.38.38] - 2026-10-13

### 安全修复（ISSUE-038，P1）：docker-compose 中间件对外裸奔、root 运行、挂载 docker.sock

- **所有对外端口改为只监听回环**：`mysql` 3307、`redis` 6379、`kafka` 9092/29092、
  `victoria-metrics` 8428、`jaeger` 16686/4317/4318 全部写成 `127.0.0.1:HOST:CONTAINER`。
  此前一律省略 IP，等价于绑定 `0.0.0.0`（所有网卡），开发机接入局域网/公网时
  MySQL / Kafka 可被直连、Redis 可被无口令任意读写。
- **Redis 启用 `--requirepass`**：口令由 `REDIS_PASSWORD` 环境变量注入，
  且**刻意写成 `$$REDIS_PASSWORD` 交给容器内 shell 展开** —— 若写成单个 `$`，
  Compose 会在本机就地替换，明文口令将被烧进 `docker inspect` 的 `Cmd` 字段。
- **jaeger 移除 `user: root`**：该镜像本身以 `USER 10001` 运行（已查镜像 Dockerfile 确认），
  删掉这行即落到非 root，无需额外配置。
- **vector 挂 `docker.sock` 改为按需启用**：`docker_logs` 源确实必须挂
  `/var/run/docker.sock`，但拿到它就约等于拿到宿主机 root，且 `:ro` 对套接字毫无意义
  （约束的是文件权限，不是 Docker API）。因此把 vector 放进 `observability` profile，
  **默认不启动**，需要日志收集时 `docker compose --profile observability up -d`；
  同时加 `security_opt: no-new-privileges`。生产环境应改用 socket proxy
  （如 tecnativa/docker-socket-proxy，仅开放 `CONTAINERS=1`）。
- **MySQL 健康检查不再携带口令**：改为 `mysqladmin ping -h 127.0.0.1`。
  依据 MySQL 文档，ping 只要服务器有响应就退出 0（`Access denied` 也算"活着"），
  不可达才退出 1 —— 实测三种情形确认。原先 `-p${MYSQL_ROOT_PASSWORD}`
  会把 root 口令明文留在容器命令行，`ps` / `docker inspect` 均可读取。

> ⚠️ **本次修复连带暴露并修掉的另一个缺陷**：6 个服务的 `application.yml` 都把 Redis
> 配置写在 `spring.redis.*` 下，而 Spring Boot 3 的 `RedisProperties` 绑定前缀是
> `spring.data.redis`（已用 `javap` 读字节码确认）。结果是这些配置**被静默忽略** ——
> 不报错、不告警，**各服务的 `database` 隔离（auth=0 / gateway=5 / ...）从未生效**。
> 若不先统一前缀就给 redis 加口令，所有服务会立刻连不上。详见 `docs/BUGFIX.md`。

- **新增静态守卫** `common-module/.../deploy/DockerComposeSecurityTest`（9 项）：
  不需要 Docker 守护进程，直接解析 `docker-compose.yml` 与各服务 `application.yml`，
  断言「端口只绑回环」「redis 带 requirepass 且口令走环境变量」「无 user: root」
  「挂 docker.sock 的服务必须 profile 门控」「健康检查不含明文口令」
  「Redis 配置必须在 `spring.data.redis` 前缀下」。
- 环境变量与启动脚本同步：`REDIS_PASSWORD` 写入 `.env` / `.env.example`（含生成方式说明），
  并加入 `start-all.ps1` 的 env 白名单，否则服务进程根本拿不到口令。

## [1.38.37] - 2026-10-13

### 功能修复（ISSUE-037，P1）：init-sql 与实体双向漂移 —— 缺 2 张表、缺 3 个 version 列、几何列口径三方不一致

- **补上两张完全缺失的表**：`notifications` 与 `geocode_cache` 此前在 01/02/03/04 四个脚本里
  **连一句 DDL 都没有**，而 `Notification` / `GeocodeCache` 实体是存在的（线上库手工建）。
  按 init-sql 全新建库后，通知列表 / 未读数 / 标记已读 / WebSocket 写历史一律
  `ERROR 1146 Table 'trip_planner.notifications' doesn't exist`；地理编码缓存同理，
  表现为每次规划都打高德、QPS 打满限流。列定义与线上现存表对齐，索引按
  `NotificationRepository` / `GeocodeCacheRepository` 的真实查询补齐。
- **补上 3 个缺失的乐观锁列**：`users` / `trips` / `trip_versions` 三张表此前都没有 `version`，
  而 `User` / `Trip` / `TripVersion` 三个实体都声明了 `@TableField("version")`。
  MyBatis-Plus 生成的 SELECT/UPDATE 必带该列 → 全新建库后注册 / 登录 / 行程查询全部
  `Unknown column 'version'`。线上虽有该列，类型却是 int / bigint / int 三种，
  统一 `MODIFY` 成 `BIGINT`。
- **几何列口径收敛**：`activities.poi_location`、`user_preferences.home|work_location`
  实体是 `String`，DDL 却是 `POINT SRID 4326`。字符串写 GEOMETRY 列会被 MySQL 拒绝
  （`Cannot get geometry object from data you send to the GEOMETRY field`），
  读回来则是一段实体解析不了的二进制 —— **两侧都不成立**。统一按真正使用者（Java 实体）
  的口径改为 `VARCHAR(100)`。
  - 顺带纠正一处**注释误导**：实体上写的 `// WKT POINT` 是错的。真正的格式是
    `lat,lng` 逗号串 —— `ResultPersistService#toActivityMap` 写 `lat + "," + lng`，
    `PlanningOrchestrator#parseLocation` 按逗号切成 `[lat, lng]`。测试数据里的
    `ST_PointFromText('POINT(...)')` 也据此改成 `'lat,lng'`。
  - `pois.location` 保持 `POINT` —— 该表无 `@TableName` 实体映射，且有 SPATIAL INDEX。
- **04 迁移新增两个幂等过程**：`tp_ensure_column`（类型不符则 MODIFY，幂等）与
  `tp_convert_point_to_latlng` —— 后者**不能直接 MODIFY**，MySQL 会拿 GEOMETRY 既有二进制
  当字符串校验，只要表里已有坐标就 `ERROR 1366`、迁移中断且库停在半吊子状态；
  正确顺序是：建临时列 → `CONCAT(ROUND(ST_X()), ',', ROUND(ST_Y()))` 转 `lat,lng`
  → 删旧列 → 改名。**转换目标必须是 `lat,lng` 而非 WKT**，否则 `parseLocation`
  切不出逗号返回 null、坐标在规划时静默丢失，迁移却照样"成功"。
- **新增静态守卫** `common-module/.../SchemaEntityConsistencyTest`（5 项）：把
  `init-sql/*.sql` 里 CREATE TABLE + 两个补列过程的最终形态，与所有 `@TableName`
  实体的 `@TableField` / `@TableId` 逐个对账，缺表缺列立刻变红 —— 本类缺陷的通用回归网。
- **`scripts/verify-init-sql.sh` 增加第 3 段**：在一次性库上人为制造「缺表 / 缺 version 列 /
  poi_location 是 POINT 且已有坐标数据」的线上漂移态，只跑 04 migration，断言收敛结果。
- 既有守卫 `InitSqlPlanningTasksColumnsTest.schemaShouldNotPutSpatialIndexOnNullableColumn`
  里夹了一条 `contains("`poi_location` POINT")` 的类型断言，与本 issue 的收敛结论冲突，
  已保留原「可空列不得有 SPATIAL INDEX」不变量、把类型断言改为 `VARCHAR(100)`。

## [1.38.36] - 2026-10-12

### 功能修复（ISSUE-036，P1）：通知『查看全部』跳到不存在的路由，且全站无 404 兜底

- **新增通知中心页面与路由**：`views/NotificationPage.vue` + `/notifications`
  （复用此前零引用的孤儿组件 `NotificationList.vue`）。原实现
  `router.push('/notifications')` 推的是一个路由表里根本不存在的地址 →
  URL 变了、`<router-view>` 匹配不到任何组件 → 白屏，且没有任何返回入口。
- **新增全站 404 兜底**：`views/NotFoundPage.vue` + catch-all 路由
  `/:pathMatch(.*)*`（作为 `DefaultLayout` 的**最后一个**子路由，保证不会吃掉
  其它路由）。挂在 DefaultLayout 下所以导航栏还在 —— 用户就算直接敲错 URL
  进来也一定有出路。此前任意非法地址都是纯白屏。
- **跳转改按路由名**：`NotificationPanel` 改为 `router.push({ name: 'notifications' })`，
  路由改名/删除时是显式的 undefined，而不是一个静默白屏的裸字符串。
- **顺带修掉侧边栏两个坏入口**（原文未提）：`AppSidebar` 的 `/trips/new` 会被
  `/trips/:id` 吃掉（id 字面量 `"new"`）→ 打开的是「id 为 new 的行程详情」，后端 404；
  `/trips` 则根本没有对应记录。现改为按名字跳 `trip-create` / `dashboard`，
  并顺手把重复 key（两项都指向 dashboard，`:key="link.to"` 会告警）改成 `link.label`。

---

## [1.38.35] - 2026-10-12

### 功能修复（ISSUE-035，P1）：行程拖拽排序三宗罪 —— 不落库 / 移错对象 / 活动翻倍

- **排序真的落库了**：`handleDrop` 现在调用 `tripApi.saveActivities` 并 `await`，
  失败时把 `activities` 回滚成拖拽前的快照、提示"保存失败"，成功后回拉行程与版本列表
  （后端每次保存都会新建版本并切换 `currentVersionId`，不回拉就会出现视图与库不一致）。
  此前只改内存里的 `currentVersion.activities` 就弹"活动顺序已调整"，刷新即复原。
- **拖动谁就移动谁**：`DayTimeline` 的 `dragstart` 补上
  `dataTransfer.setData('text/plain', String(index))`（此前从不写，drop 端恒读到空串）；
  `TripDetailPage` 的源下标改取 `dragFromIndex`（dragstart 时记录的真实下标），
  不再相信事件里那个可能被强转出来的 0。此前无论拖第几个，移动的永远是当天第 1 个活动。
- **活动不再翻倍**：新增 `utils/reorder.ts`，把天号判定收敛成唯一的 `dayNumberOf()`，
  `days` 分组与拖拽重建共用同一口径。此前重建侧用 `new Date(a.scheduledStart)` 反推天号，
  纯时间字符串（`"09:00"`）解析成 Invalid Date → `NaN !== dayNumber` 恒真 →
  其它天活动被整个保留、再拼上重排后的当天活动 → 列表翻倍。
- **重排后顺序不再被时间排序打回**：天内排序改为 `seq` 主键、时间兜底（此前无条件按
  `scheduledStart` 排序，改完 seq 又被按时间排回去，松手瞬间顺序复原）。
- **`seq` 全局重新编号**：按天号升序连编为 1..N。此前只重编当天，跨天 seq 撞号，
  一旦落库，全局排序就会错乱。

---

## [1.38.34] - 2026-10-12

### 功能修复（ISSUE-034，P1）：密码保护的分享链接 100% 打不开

- **分享密码真的发出去了**：`tripApi.getSharedTrip` 新增 `password` 参数；
  `SharePage.fetchSharedTrip(pwd)` 与 `submitPassword()` 不再丢弃用户输入。
  此前函数签名收了 `pwd`、函数体里却完全没用，密码保护功能形同虚设。
- **密码走 `X-Share-Password` 请求头而不是 URL**：不进浏览器历史、网关访问日志和
  Referer。含非 Latin-1 字符（如中文）的密码会自动退回 query 参数 ——
  Tomcat 按 ISO-8859-1 解析请求头，中文会变乱码，此时宁可牺牲"不进 URL"也不能让功能失效。
- **状态码按后端语义分流**：401 = 需要密码/密码错误 → 弹出密码框或提示"密码错误"；
  404/403 = 链接失效或无权 → 显示"链接无效"。此前把 403 当成"需要密码"、
  又把 401 和 404 一律报成"密码错误"，用户输入对了也永远进不去。
- **分享的 401 不再触发令牌刷新**：响应拦截器此前见到 401 就尝试刷新令牌，
  匿名访客会被 `window.location.href = '/login'` 直接弹走，连"密码错误"都看不到。
- **网关 CORS 允许 `X-Share-Password`**：`CorsPolicyConfig.ALLOWED_HEADERS` 补上该头，
  避免将来前端改成跨域部署时，自定义头被预检拦下而服务端完全无感。

---

## [1.38.33] - 2026-10-12

### 功能修复（ISSUE-033，P1）：路径优化（2-opt）结果全部丢失且行程时间自相矛盾

- **2-opt 的顺序改进现在真的会写回解**：`tryTwoOpt` 此前取 `solution.getScheduled()`
  的防御性拷贝、只反转副本、从不 `setScheduled`，顺序改进 100% 丢失 —— 优化跑完之后
  路径和贪心构造的结果一模一样。改为找到严格更优的区段反转后写回。
- **试算不再污染共享的活动对象**：`recomputeSchedule` 此前直接 `act.setEarliestMin(...)`
  修改入参里的 ActivityVar，而这些对象同时被 `solution.scheduled` 和
  `problem.getActivities()`（transit/buffer 是按引用加入的）持有。一次被放弃的试算
  也会把"试算顺序"的时刻写进真实解，**行程时间点前后倒流**。改为纯函数：返回新对象
  列表，入参一个字段都不动。
- **时间窗统一取原始快照**：求解过程中 `earliestMin/latestMin` 被复写为"排定时刻"
  （`earliestMin` = 开始、`latestMin` = 结束），原实现拿这些被污染的值当时间窗重算，
  导致任何换序都判定为不可行 —— 这是 2-opt 即使写回也推不动的第二层原因。
  新增 `Solution.baseWindow()` 保存 `problem.getActivities()` 的原始窗口快照。
- **"改进"改为真实判断**：`tryTwoOpt` / `tryRelocate` 此前只要"能换/能插"就返回
  `true`，而目标函数只累加优先级权重、与顺序无关，于是改进恒为假、局部搜索反复
  `continue` 空转到 `MAX_ITERATIONS=1000`。改为按**总在途时间**严格下降才接受。
- **模拟退火对齐 `SolverConfig.maxTimeSeconds`**：此前只等温度从 100 降到 0.1
  （约 1378 档 × 10 次邻域试算），与该配置完全脱节。局部搜索与模拟退火现在共用
  同一个 wall-clock 截止时间，并在 stats 中新增 `timeBudgetExceeded` 便于观测。

---

## [1.38.32] - 2026-10-12

### 稳定性修复（ISSUE-032，P1）：worker 无界缓存与无限阻塞

- **两个缓存改为有界**：`geocodeCache` / `matrixCache` 由无 TTL、无淘汰、无上限的
  `ConcurrentHashMap` 换成 Caffeine（容量上限 + 写入后过期）。矩阵缓存按**格子数**
  而不是条目数限容 —— `TravelMatrix` 的内存是 O(n²)，按条目数限容等于没有上限。
- **矩阵缓存 key 改为"请求本身"的稳定哈希**：此前拼的是活动 id，而活动 id 在
  `PlanningOrchestrator` 里默认是 `UUID.randomUUID()`，每个任务都是全新 key ——
  缓存一边无限增长、一边命中率恒为 0。改为按（坐标 + 城市 + 出行方式）取 SHA-256，
  跨任务稳定，重规划同一批 POI 能真正命中。
- **所有外部调用补超时**：`GeocodeClient` 三处（批量地理编码 / 距离矩阵 / 路线详情）
  与 `ResultPersistService` 三处 `.block()` 前都加 `.timeout()`。
  下游挂起时 `block()` 原本会无限阻塞，消费线程卡过 `max.poll.interval.ms`（10 分钟）
  就会触发反复重平衡。超时后走既有降级分支，不影响主流程。
- 新增 Caffeine 依赖（版本由父 pom 的 Spring Boot BOM 管理；
  `spring-boot-starter-cache` 只把它列为 optional，不会传递进来）。

---

## [1.38.31] - 2026-10-12

### 安全修复（ISSUE-031，P1）：通知越权（IDOR）+ 调试端点可向全体用户广播

- **通知标记已读带上了属主条件**：`NotificationRepository.updateReadByIds` 的 UPDATE 语句
  增加 `AND user_id = #{userId}`，`NotificationService.markAsRead` / `markAllAsRead` 透传
  userId 并返回实际更新条数。此前只按 `id IN (...)` 更新，任意登录用户传入他人通知 id
  就能把别人的告警静默置为已读。
- **未命中的 id 一律忽略**：不返回 403/404 —— 那会让接口变成"枚举任意通知 id 是否存在"
  的探测器；只记 warn 日志，便于发现越权探测。
- **`/api/ws-test/**` 收口到管理员**：`SecurityConfig` 加 `hasRole("ADMIN")`，
  控制器方法入口再判一次权限。其中 `/broadcast` 可向 `/topic/system` 广播系统公告
  （伪造公告）、`/kickout` 可踢掉用户全部会话，此前只要求"登录"。
- **调试端点默认不注册**：`WebSocketTestController` 加
  `@ConditionalOnProperty(name = "ws.test.enabled", havingValue = "true", matchIfMissing = false)`，
  需要时显式 `ws.test.enabled=true`（或环境变量 `WS_TEST_ENABLED=true`）。
- **附带修掉一处 NPE**：该控制器的 `@AuthenticationPrincipal` 参数原本是 `UserDetails`，
  而网关透传的认证对象是 `JwtAuthenticationToken`（`getPrincipal()` 返回自身），
  类型不匹配时 Spring 注入 null，`getUsername()` 直接 NPE —— 这些端点其实一直是 500。
  已改为 `JwtAuthenticationToken`，与 `NotificationController` 保持一致。

---

## [1.38.30] - 2026-10-12

### 功能修复（ISSUE-030，P1）：WebSocket 实时进度推送真正上线

- **会话开始被登记**：新增 `WebSocketSessionLifecycleListener`，在
  `SessionConnectEvent` / `SessionDisconnectEvent` 上调用 `registerSession` /
  `unregisterSession`。此前 `registerSession` 全仓无调用点，`userSessions` 恒空，
  `isUserOnline()` 恒 false，所有"实时推送"分支从未执行过。
- **进度消息带上归属用户**：`ProgressPublisher` 的进度、完成、失败事件一律写入 `userId`；
  `userId` 由 trip-service 下发任务时写进消息体（`TripEventPublisher`），
  planning-worker 两个消费端透传。此前发布体里根本没有这个字段。
- **归属可兜底反查**：消息缺 `userId` 时按 `taskId` 反查 —— 映射由**推送侧**
  （`TaskUserResolver`）记录。注意 planning-worker 用 Redis db 3、notification-service
  用 db 4，映射不能由发布方写，写了也读不到。
- **监听器真正挂上容器**：`ProgressEventListener` 实现了 `MessageListener` 却从未被注册到
  任何 `RedisMessageListenerContainer`，`onMessage` 一次都没被调用过；新增
  `RedisProgressListenerConfig` 完成挂载。
- **握手阶段绑定 Principal**：`/user/**` 按会话 Principal 名字路由，名为空就静默丢弃。
  改为直接采用握手阶段已验签的 userId 作为 Principal，不再依赖 Spring Security
  恰好设好身份（绕过网关直连、网关漏转发时都会设不上）。
- **修掉 `/user` 被注册成 broker 前缀**：`enableSimpleBroker` 里多了一个 `/user`，
  导致订阅注册在 `/user/queue/progress`、推送却发往 `/queue/progress-user{sessionId}`，
  消息全部落进空订阅 —— 日志干净、连接正常、用户在线，客户端一条都收不到。

## [1.38.29] - 2026-10-11

### 可靠性修复（ISSUE-029，P1）：Kafka 消费失败进死信队列，重试有上限

- **失败消息有了终点站**：容器装上 `DefaultErrorHandler` +
  `DeadLetterPublishingRecoverer`，重试用完仍失败的消息原样转发到 `<原主题>.DLT`
  （沿用原分区，保留原始 key/value）。修复前只有两种下场 —— 无限重投（毒丸消息堵死分区）
  或 `ack.acknowledge()` 后彻底消失。
- **重试有上限**：指数退避 1s / 2s / 4s，最多 3 次（可用 `kafka.retry.*` 覆盖），
  用完即转死信。不可重试的（消息体反序列化失败、必填字段缺失）一次都不等，直接进死信。
- **判定不再靠猜**：原先靠 `e.getMessage()` 里有没有 timeout / connection / unavailable
  三个关键字区分，于是永久性错误被无限重投、"Read timed out"（不含 timeout）这类真·抖动
  反而被判成不可重试直接丢弃。改为显式标记 `NonRetryableMessageException` +
  `LlmPlanningException.isRetryable()`，其余默认重试 —— 宁可多试几次，不要错杀。
- **三个服务共用一套口径**：common-module 新增 `KafkaDlqTopics`（`.DLT` 后缀）、
  `KafkaRetryBackOff`（退避策略）、`MessageRetryClassifier`（判定口径）。
  一边重试 3 次、另一边无限重试的话，"服务在重试"仍然是个谎。
- **消费端不再吞异常**：`PlanningJobConsumer` / `ReplanJobConsumer` /
  `PlanningEventConsumer` 的失败分支全部改为原样抛出交给容器；
  notification-service 补上对 null 事件体、空 `eventType`、缺 `userId` 的防御
  （缺 userId 由 ISSUE-030 跟踪上游根因）。
- notification-service 补了死信投递所需的生产者（`acks=all`）：
  死信是失败消息唯一的留痕，自己再丢一次就真的查无此人了。

## [1.38.28] - 2026-10-10

### 安全修复（ISSUE-028，P1）：改密码让该用户所有设备的会话立即失效

- **用户级「令牌代次」**：新增 `UserTokenVersionService`，签发时把该用户当前代次
  （`tver` 声明）写进 access token，校验时与 Redis 中的当前代次比对，落后即失效。
  改密 / 「退出所有设备」只需自增一次，此前签发的整批令牌全部作废 ——
  不需要知道任何一张 jti。键名与比较口径放在 common-module `TokenBlacklistKeys`，
  与 jti 名单同一份契约。
- **为什么 jti 名单不够**：ISSUE-026 的名单只能吊销"已知"的令牌。登出时令牌就在请求里，
  改密时服务端却根本不知道攻击者手上那张是谁 —— 它能一路用到自然过期，会话被固化住，
  改密码这个最后的补救手段形同虚设。
- **三处接收端同步**：auth-service `validateToken`、gateway
  `RevocationAwareReactiveJwtDecoder`、notification-service WS 握手（`isStaleGeneration`），
  否则 HTTP 封了、推送照发。
- **失败策略**：读取 fail-open（Redis 抖动不放大成全站 401）；自增 fail-closed
  （改密却没踢掉其它会话必须抛错暴露，不能静默报成功）。
- 只判"落后"不判"超前"：Redis 代次数据回退时最多退回改密前的状态，
  不会把全体用户永久锁在门外。令牌缺代次声明按第 0 代处理 —— 升级前的旧令牌
  在该用户改过密码后立即失效，正是期望行为。

## [1.38.27] - 2026-10-10

### 安全修复（ISSUE-027，P1）：CORS 改为白名单，不再反射任意 Origin

- **删除手写 CORS 过滤器**：`StaticResourceConfig.corsWebFilter` 把请求里的 `Origin`
  原样回写成 `Access-Control-Allow-Origin`，并配 `Allow-Credentials: true`、
  `Allow-Headers: *`；Origin 缺失时甚至回写字符串 `null`。改为由
  `CorsPolicyConfig` 提供 `CorsConfigurationSource`，交给 Spring Security 自带的
  `CorsWebFilter` 处理（挂在安全链最前面，预检在这里短路）。
- **白名单为唯一授权口径**：`gateway.cors.allowed-origins`（逗号分隔精确值，默认空
  = 不允许任何跨域来源）。未命中来源 403 且一个 CORS 头都不给；配置里出现 `*`
  直接启动失败 —— `*` 与 `Allow-Credentials: true` 是非法组合，浏览器静默拒绝而
  服务端毫无察觉，属于典型的假修复。
- **请求头收敛**：`Allow-Headers` 由 `*` 改为 `Authorization / Content-Type / Accept /
  X-Device-Id / X-Refresh-Token / X-Requested-With`，内部身份头（`X-User-Id` 等）
  不在其中，预检声明它们会被拒绝。
- **移除 `OPTIONS /** → permitAll`**：预检的放行不该由鉴权规则开全站通行证，
  现在由 CORS 过滤器按白名单应答；受保护端点的预检对非白名单来源同样 403。

## [1.38.26] - 2026-10-10

### 安全修复（ISSUE-026，P1）：登出真的能让会话下线 + refresh token 轮换与重放检测

- **Access Token 吊销名单**：新增 `common-module` `TokenBlacklistKeys`（键名与 TTL 契约）
  与 auth-service `TokenBlacklistService`。`logout` / 改密时把当前令牌的 `jti` 记进名单，
  TTL = 令牌剩余有效期 + 120s clock skew，到期自动消失，无需清理任务。
  `JwtTokenService.validateToken` 在验签之后补一次名单查询 —— 无状态 JWT 想提前失效
  只能靠这一步，签名和 exp 都拦不住"用户已经登出"这件事。
- **三处接收端同步生效**：auth-service 自身过滤器、gateway
  （新增 `RevocationAwareReactiveJwtDecoder` 装饰在验签解码器外层）、
  notification-service（WebSocket 握手也会查名单，否则 HTTP 封了推送照发）。
- **独立 Redis 连接**：名单是"auth 写、gateway / notification 读"的共享数据，而三个服务
  现有的 `spring.data.redis.database` 分别 0 / 5 / 4，复用主连接就是"登出了却查不到"。
  改为 database 可配（默认 0，`TOKEN_BLACKLIST_REDIS_DB`）的专用连接工厂。
- **Refresh Token 轮换 + 重放检测**：`/api/auth/refresh` 不再原样回传同一个 token，
  而是作废旧 token 并签发新的；旧 token 留下"墓碑"，二次使用即判定泄露并
  **吊销该用户全部设备的会话**（家族吊销）。
- **反向索引取代 KEYS 全表扫描**：新增 `auth:refresh:idx:{token} → userId|deviceId`，
  刷新一次 GET 定位；撤销全部设备改为遍历设备集合，不再 `KEYS refresh_token:*:device`。
- **改密路径的空实现补上**：`revokeRefreshToken("", null)` 换成
  `revokeAllRefreshTokens(userId)`，并吊销当前 access token。
- 技术债：名单依赖 Redis，Redis 不可用时**fail-open**（放行 + ERROR 日志）——
  名单是安全增益而非凭据本身，宁可短暂回到修复前状态，也不让全站已登录用户集体 401。

## [1.38.25] - 2026-10-10

### 安全修复（ISSUE-025，P1）：JWT 接收端开始真正校验 iss / aud

- **新增 `common-module` `JwtClaimValidators`**：把「默认时间戳校验 + issuer 校验 + exp 必填 +
  audience 校验」收口成一处，并提供 `strictDecoder(publicKey, issuer, audience)` 连解码器装配一起收口 ——
  本 issue 的漏洞正是"装配时漏调 `setJwtValidator`"，不该让三个服务各写一遍。
  gateway 原本依赖 common-module（仅排除了 starter-web），因此三处共用同一份实现。
- **签发端补 `aud`**：`JwtTokenService.generateAccessToken` 此前只写 `iss` 不写 `aud`，
  接收端一开 audience 校验就会把自家签的令牌全拒，必须同步补；`JwtConfig` 新增 `jwt.audience`。
- **三处接收端挂校验器**：auth-service `JwtConfig`、gateway `SecurityConfig`（此前
  `NimbusReactiveJwtDecoder.build()` 后完全没 setJwtValidator）、notification-service `JwtConfig`。
- **配置**：三个服务的 `jwt.issuer` / `jwt.audience` 改为 `JWT_ISSUER` / `JWT_AUDIENCE` 可覆盖，
  默认值仅供本地开发。**注意**：两环境共用同一把 key 且 issuer 也相同时令牌仍可跨环境互认，
  真正的隔离需要各环境独立的密钥 + 独立的 issuer；kid / JWKS 密钥轮换记为技术债。

## [1.38.24] - 2026-10-10

### 安全修复（ISSUE-024，P1）：登录失败计数 + 临时锁定，堵住无门槛密码爆破

- **新增 `auth-service` `LoginAttemptService`**：两级 Redis 计数 —— 「邮箱 + 来源 IP」
  （5 次 / 15 分钟窗口，触发后锁定 15 分钟）与「仅邮箱」跨 IP 聚合（20 次 / 30 分钟窗口，
  超过则锁定账号本身）。分两级的原因：只用 email 计数 → 攻击者拿任意 IP 就能把受害者账号反复
  锁死；只用 email+IP → 换 IP 轮换爆破即可绕过。Redis 不可用 **fail-open**（放行登录、只记 ERROR），
  计数是防御增益而非唯一凭据。
- **`UserService.authenticate` 接入计数**：`assertNotLocked` **早于**任何查库与 BCrypt 比对
  （BCrypt 是有意设计为慢的，被拿来持续攻击会白白烧 CPU）；密码错误 **和邮箱不存在**都记一次失败，
  避免用失败计数行为差异做用户枚举；账号禁用/注销属终态不记失败；登录成功清零两个维度的计数。
  保留两参重载（无请求上下文时按 IP=unknown 兜底分桶）。
- **新增 `ClientIpResolver`**：`X-Forwarded-For`（取最左一跳）→ `X-Real-IP` → `getRemoteAddr()`，
  未知返回常量 `unknown` 而非 XFF 原值（该头可伪造，伪造者被归到同一个 unknown 桶反而更安全）。
- **新增 HTTP 429 错误码 `TOO_MANY_ATTEMPTS`**：details 带 `retryAfterSeconds` 供客户端展示倒计时。
- **阈值全部可配**：`application.yml` 新增 `auth.login.max-attempts` / `lock-minutes` /
  `attempt-window-minutes` / `distributed-max-attempts` / `distributed-window-minutes`。

## [1.38.23] - 2026-10-10

### 修复（ISSUE-023，P1）：@Transactional 内做同步 LLM 调用 —— 长事务占满数据库连接

- **移除 `TripService` 类级 `@Transactional`**，改为方法级按需标注，`createTrip` /
  `triggerPlanning`（内含 parseInput + planItinerary 两次串行 LLM 调用）与 `listTrips` /
  `listPublicTrips`（内含 auth-service Feign 富化）一律不占事务；
  `getTrip` / `getByShareToken` / `updateTrip` / `deleteTrip` / `saveActivities` 保留
- 新增 `markFailed(trip, cause)`：兜底写 `failed` 终态自身出错只记日志不外抛
  （原先靠类级事务兜底，一失败就把最开始插入的 trip 行一并回滚，留不下任何失败记录）
- 移除 `agent-fallback-debug.txt` 本地调试文件写入，改为结构化日志；同步删除失效的
  `getStackTrace` 助手
- `FeignConfig` 读超时 **300s → 60s** 并改为可配（`trip.feign.connect-timeout-ms` /
  `trip.feign.read-timeout-ms`，默认 10s / 60s）；`application.yml` 的 `readTimeout`
  同步 180000 → 60000
- **验证**：新增 11 例（事务边界 5 / Feign 超时 3 / 终态兜底 3）。修复前真实 Spring
  事务代理测得 `parseInput` 执行时 `TransactionSynchronizationManager` 显示**事务活跃**，
  列表接口在 auth Feign 调用处同样活跃，readTimeout 实测 300000ms，且跑一次单测就在
  `trip-service/` 留下 8311 字节的调试文件；修复后 trip-service **149/149** 全通过，
  全仓库 `test-compile` BUILD SUCCESS，打包启动（8082 连本机 MySQL）健康检查 UP、
  公开列表正常返回

## [1.38.22] - 2026-10-10

### 修复（ISSUE-022，P1）：分页 size 无上限、offset 整数溢出 —— 免登录接口可触发 OOM

- 新增 `com.tripplanner.trip.util.PageGuard`（含 `PageSpec(page, size, offset)`），统一三处列表的参数约束：
  - `size` 钳到 `[1, 100]`（`MAX_PAGE_SIZE`），堵死"一次请求把整表拉进内存"
    （每条还要走 N+1 的作者名富化，`/api/trips/public` 是 permitAll、免登录可达）
  - `page` 钳到 `[1, …]`，`offset` 改 **long 运算**并对 `MAX_OFFSET=1_000_000` 校验上界，
    超限抛 `BizException.validationError`（**400**）并带 scene/page/size/offset/maxOffset 详情
- 接入点：`TripService.listTrips`、`TripService.listPublicTrips`、`TripVersionService.getVersionHistory`
- **验证**：新增 16 例（PageGuard 7 / 公开列表 5 / 版本历史 4）。修复前 Mockito 抓到实际传入 SQL 的是
  **`findPublicTrips(-2, 2147483647)`** 与 **`findByTripId(trip, -2, 2147483647)`**（offset 溢出为负）；
  HTTP 冒烟（免登录路径）：`page=3&size=2147483647` → **200 且 `size` 已被收敛到 100**，
  `page=2000000&size=100` → **400 VALIDATION_ERROR**。trip-service **138/138**

## [1.38.21] - 2026-10-10

### 修复（ISSUE-021，P1）：listTrips 分页错乱 —— status 过滤下沉 SQL

- **TripRepository**：`findByUserId` / `countByUserId` / `searchByKeyword` / `countSearchByKeyword`
  四个方法（唯一调用方就是 `listTrips`）合并为 `searchTrips(userId, keyword, status, offset, size)`
  与 `countTrips(userId, keyword, status)`，用 `<if>` 动态谓词保证**列表与计数同源**
- **TripService.listTrips**：删掉「先 LIMIT 再 stream 过滤」的内存过滤和 `total = trips.size()` 改写，
  total 一律来自 `countTrips`；新增 `normalizeStatusFilter` —— null / 空白 / `all` 统一转 null，
  其余去空白后作为 SQL 等值条件
- **未改动**：`listPublicTrips` 的 `status='completed'` 本就在 SQL 里、keyword 也走同一组谓词，无同类问题
- **验证**：新增 11 例（service 行为 6 + 动态 SQL BoundSql 5）；修复前临时用例实跑失败
  （`expected: <2> but was: <1>`）；MySQL 临时库 `tp_iss021`（100 行 = 20 completed + 80 draft）真实验证：
  旧写法 `LIMIT 0,20` 后内存过滤只剩 **4** 行且 total 被写成 4，另 16 条不可达；
  新写法 count=20 / 第 1 页 20 行 / 第 2 页 0 行，keyword+status 组合同样正确。
  trip-service 122/122，全仓库 `test-compile` 通过

## [1.38.20] - 2026-10-10

### 修复（ISSUE-020，P1）：规划彻底失败不再被伪装成功，空行程一律标记 failed

- **plan-service（AgentController）**：新增 `itineraryEnvelope` / `parseEnvelope`。此前
  `/api/agent/plan-itinerary` 无论 `TripPlanningAgent` 返回什么都用
  `ApiResponse.success(result)` 包装，把内层 `success = !activities.isEmpty()` 覆盖掉，
  外层恒 true。现在 `result == null` → `PLAN_FAILED`；`success != true` 或
  `activities` 为空 → `PLAN_NO_ACTIVITIES`；解析接口失败 → `PARSE_FAILED`。
  **HTTP 仍返回 200**（保持既有调用契约），失败由 `success=false` + `error.code` 表达，
  `data` 保留原始 result 供下游读 `fallback` 等诊断字段
- **trip-service（TripService）**：新增 `requireUsableItinerary`，创建与重规划两条路径都改走
  「外层 `isSuccess()` → 内层 `data.success == true` → `activities` 非空」三级校验；
  内联回退 `inlinePlanner` 结果为空时抛 `IllegalStateException`，落到既有 catch 置 `status=failed`，
  不再 `updateVersionResult(..., "completed")`
- **planning-worker（InputParsingClient）**：连带修复 —— 这里把 plan-service 的 `ApiResponse`
  信封 `{success, data:{...}}` 直接当业务体读，外层 `success` 恒 true、`activities` 根本不在外层，
  于是 `PlanningJobConsumer` 拿到的 `activities` 永远是空列表、**LLM 结果从未被真正使用过**，
  每次都静默降级到启发式求解。新增 `unwrap` 剥信封（内层无 `success` 才回落外层），
  扁平结构原样返回以保持向后兼容
- **验证**：新增 15 例（Controller 契约 6 / 空行程 4 / 解包 5）。修复前真实失败证据：
  Controller 4 例「expected false but was true」、TripService 3 例「expected failed but was completed」、
  解包 4 例（含 `activities` 恒缺失导致的 NPE）；修复后三模块全量通过
  （trip-service 111/111、plan-service 124/124、planning-worker 45/45），
  并对 8083 做了 HTTP 冒烟确认成功路径未被误判

## [1.38.19] - 2026-10-09

### 修复（ISSUE-019，P1）：分享链接的过期时间与访问密码真正生效

- **TripService**：`getByShareToken(token)` 改为 `(token, password)`，统一走
  `TripShareService.validateShareAccess` —— 此前它直接查库、只校验 `isPublic`，
  而唯一实现了过期/密码校验的 `validateShareAccess` **全仓没有任何调用点**
  （`git grep validateShareAccess <HEAD>` 只有它自己的声明一行）。校验通过后才累加浏览量，
  失败则原样抛出（404 过期 / 401 密码），不再先写 `<code>viewCount</code>` 再返回
- **TripShareService**：
  - `validateShareAccess` 依次校验「未公开/已软删除/已归档 → 404」、「过期 → 404」、
    「密码缺失或错误 → 401」；过期判定先于密码
  - `getExpiresAt` 的**静默吞异常**修掉：原写法在 `preferences` 为 null 时必 NPE，异常被
    `catch (Exception ignored)` 吞掉 → 过期时间"永远读不到"。现在抽出 `shareConfigOf`，
     null / 非 JSON / 非对象一律返回 null 并打 WARN
  - 密码改用**恒定时间比较**（`MessageDigest.isEqual`），替换首个不同字节即返回的 `String#equals`
  - `createShare` 的 `expiresAt` 显式序列化为 **ISO 字符串**，不再依赖 ObjectMapper 是否注册
    `JavaTimeModule`；`expireDays <= 0` 直接拒绝
  - 过期时间解析失败按**已过期**（fail-closed）处理：病灶就是"过期从不生效"，宁可误杀格式异常的老链接
- **TripController**：`/api/trips/shared/{token}` 支持 `?password=` 与 `X-Share-Password` 两种传法
- **验证**：新增 `TripShareServiceAccessPolicyTest` 13 例（过期/未过期/到期+正确密码仍拒绝/
  密码缺失 401/错误 401/中文密码放行/preferences 为 null 不再崩/软删除归档 404/createShare 落盘
  ISO 过期时间且与 Response 一致）+ `TripServiceShareTokenDelegationTest` 5 例；
  trip-service **107/107**、common 61/61，8 模块 compile BUILD SUCCESS

## [1.38.18] - 2026-10-09

### 修复（ISSUE-018，P1，分支行程整体不可用）

- **trip-service / ActivityRepository**：`insertBatch` / `deleteByVersionId` 补齐 SQL 绑定。
  这两个方法此前既无 `@Insert`/`@Delete` 注解、项目里也没有任何 mapper XML（resources 下
  只有 `application.yml`），而 MyBatis-Plus 的 `BaseMapper` 不含 `insertBatch`；MyBatis 懒解析
  让它在启动期完全静默，只在 `forkFromVersion → copyActivities` 调用时抛
  `BindingException: Invalid bound statement` → **POST /api/trips/{id}/versions/{n}/fork 必现 500**。
  - `insertBatch` 写成一条多值 `INSERT`（`<script><foreach>`），列清单与 `Activity` 实体、
    `activities` 表逐列对齐；`created_at` 交给列的默认值 `CURRENT_TIMESTAMP(6)`
  - `deleteByVersionId` 补 `@Delete`
- **init-sql**：`activities` 补 `slogan VARCHAR(500)` 列（01_schema + 04 幂等迁移第 4 节）。
  实体有该字段而建表脚本没有，缺列时任何批量写入都会 `Unknown column 'slogan'`（与 ISSUE-037 同源）
- **回归闸门**：新增 `MapperSqlBindingGuardTest`，扫描 repository 包下所有 `@Mapper` 接口并逐个
  断言方法已注入语句 —— 把"写了方法却没 SQL"这类启动期隐身缺陷永久钉死
- **验证**：修复前同一组用例 3 例全失败/报错、修复后通过；全新库按 init-sql 建库后真实执行
  3 行批量插入与按版本删除（created_at 自动填充、删除后 0 行）；新增
  `ActivityRepositorySqlBindingTest` 3 例 + `TripVersionServiceForkActivitiesTest` 3 例
  （换 id / 换 versionId / 顺序不变 / 空列表不批插）；trip-service 89/89、common 61/61，
  8 模块 compile BUILD SUCCESS

## [1.38.17] - 2026-10-09

### 修复（ISSUE-017，P0，前端资源泄漏）

- **frontend-new / PlanningPage**：`stopMonitoring()` 在 `ws.close()` 前先摘掉
  `onopen/onmessage/onerror/onclose`（`close()` 是异步的，不摘回调则 onclose 会在
  `onUnmounted` 之后把 `startPolling()` 重新拉起，产生永不停止的 2 秒轮询）；
- 新增 `isUnmounted` 标志位：`startPolling` / `startTripStatusPolling` / 两个 interval 回调 /
  WS 回调 / `handleProgressMessage` 一律先判断，卸载后不再建定时器、不再写 store、
  不再排自动跳转；
- `onUnmounted` 兜底再清一次 `pollingTimer` 与 `autoNavigateTimer`；
- 新增 `scripts/verify-planning-ws-unbind.mjs`（控制流模拟，修复前 4 次请求 → 修复后 0 次）。

## [1.38.16] - 2026-10-09

### 修复（ISSUE-016，P0）

- **planning-worker**：新增 `PlanningIdempotencyService`，以 taskId 为幂等键在 Redis 上打
  "运行租约 + 完成标记"。Kafka `MANUAL_IMMEDIATE` 下的重投（崩溃/重平衡）命中 `DONE:*`
  即跳过并 ack（连 LLM 都不再调用）；失败时释放自己的租约，保证可重试错误能真正重试。
  `PlanningJobConsumer` 与 `ReplanJobConsumer` 均接入；Redis 不可用 fail-open。
- **planning-worker**：活动 ID 改为内容寻址（新增 `ActivityIds`，
  `SHA-256(tripId|day|startMin|name)`），替换 `convertLlmActivities` /
  `buildActivitiesFromParsed` / `ItinerarySanitizer.buildMeal` 三处 `randomUUID`，
  重复消费产出逐字节一致的活动。
- **trip-service**：`InternalController.createVersion` 按 `solver_meta.$.taskId` 幂等 ——
  同一任务已有版本时返回原版本（带 `idempotent=true`）而不 INSERT，作为 Redis 守卫之外的
  数据库级兜底；无新增列、无需迁移。

## [1.38.15] - 2026-10-09

### 功能正确性修复（ISSUE-015，P0）：多天行程不再塌缩到第 1 天

- **day 偏移 + 行程起点基准**：`parseTimeToMinutes` 把 "HH:mm" 直接转成当天分钟数、完全没有 day 偏移，
  而落库侧是 `tripStart.plusMinutes(x)` —— 第 3 天 10:00 会被算成第 1 天 10:00，多日游所有活动
  压在同一天互相重叠、第 2 天起全空。现在按 `(day-1)*1440 + HH:mm - tripStartAbsMin` 换算
- **跨午夜保护**：结束早于开始时（23:30 → 00:30）顺延一天，不再出现负时长
- **健壮性**：新增 `parseTripStart`（空值/非法值回退今天 0 点）与 `toDayIndex`（day 可能是数字或字符串，
  缺失按第 1 天）；`convertLlmActivities` 的 `tripStart` 形参不再闲置
- **降级路径同样按天处理**：新增 `ItinerarySanitizer.sanitizeByDay` 按分钟数反推所属天，
  降级产物也享受 21:00 截断与每日餐次保底
- **验证**：新增 `PlanningJobConsumerMultiDayTest` 4 例（3 天行程 → 0 / 1440 / 2940 分钟，
  换算回 ISO 落在 2026-05-03；day 缺失回退；跨午夜）+ `ItinerarySanitizerTest` 新增 2 例；
  planning-worker 26/26、common-module 61/61 通过

## [1.38.14] - 2026-10-09

### 功能正确性修复（ISSUE-014，P0）：LLM 规划结果落库前校验 + 降级，不再把空行程当成"规划完成"

- **校验 success 标志**：`InputParsingClient` 超时/异常返回 `{success:false, activities:[]}` 也会
  被原样落库并发布 COMPLETED 100% —— 用户看到"规划完成"却是空白行程。现在先看 success 再看结果是否为空
- **新增降级求解**：LLM 不可用时退回启发式求解器重排已地理编码的景点；两边都无结果才判定失败。
  新增 `LlmPlanningException(retryable)` —— LLM 超时属暂时性故障，显式可重试，不再靠
  `getMessage().contains("timeout")` 判断
- **新增 `ItinerarySanitizer`**：同天同名去重；21:00 收尾硬约束（超时压缩、压不进或 21:00 后开始则剔除）；
  每天午/晚餐保底；按时间重排 seq
- **修正餐次奖励匹配**：`HeuristicSolver` 原来只匹配 `breakfast/lunch/dinner` 三个英文子串，
  中文餐次名（"午餐"）恒走 -300 惩罚 —— "排餐次有罪"。现中英文都认，名称无线索时按时间窗兜底
- **stats.method** 由写死的 `llm-direct` 改为实际使用的求解方式（便于统计降级比例）
- **验证**：新增 `ItinerarySanitizerTest` 11 例 + `PlanningJobConsumerLlmFailureTest` 3 例，
  planning-worker 20/20、common-module 61/61 通过

## [1.38.13] - 2026-10-09

### 数据修复（ISSUE-013，P0）：planning_tasks 补齐 updated_at / retry_count / version，任务状态更新不再报 Unknown column

- **建表补三列**：`PlanTask` 实体声明了 `retry_count`、`updated_at`（FieldFill.INSERT_UPDATE）、
  `@Version version`，而 01_schema.sql 里一列都没有 —— MetaObjectHandler 写 `updated_at` 时直接
  `Unknown column`，5 处 `updateById` 全炸，任务进度推不动、重试与死信全废
- **04 迁移新增存量补列**：`CREATE TABLE IF NOT EXISTS` 对已存在的表不补列，故用 ISSUE-012 的
  幂等守卫 `tp_add_column_if_absent` 单独补三列（本机 trip_planner 库即为该场景，已实际执行）
- **Java 侧给确定初值**：`createTask` 显式 `setVersion(0L)`（`version` 不在自动填充列表里，
  不设就是 NULL）；`incrementRetryAndReset` 对 `retry_count` 为 NULL 的存量行不再 NPE
- **超时扫描口径改进**：`planning_tasks` 有了 `updated_at` 后，看门狗改用
  `COALESCE(updated_at, created_at)` 判定卡死 —— 仍在推进的任务不会被误判，pending 照样能扫到
- **验证**：修复前用旧列清单建表复现 `ERROR 1054 Unknown column 'retry_count'`；修复后 04 迁移
  在本机真实库补列成功（三列 NOT NULL），并模拟 MP 的 insert + updateById 全链路跑通；
  新增 `InitSqlPlanningTasksColumnsTest` 3 例 + `PlanTaskSchemaFieldsTest` 4 例，plan-service 12/12 通过

## [1.38.12] - 2026-10-09

### 部署修复（ISSUE-012，P0）：init-sql 全新环境初始化不再必然失败，并加 CI 门禁

- **04 迁移改为幂等**：`user_preferences` 的 6 个补列在 01_schema.sql 里已存在，裸 `ALTER ADD COLUMN`
  在全新环境必然 ERROR 1060。现改走 `information_schema.COLUMNS` 守卫的存储过程
  `tp_add_column_if_absent`（用完即 DROP）—— 全新库跳过、存量漂移库照常补列，迁移能力不丢
- **01_schema.sql 补 `version` 列**：`UserPreference` 实体有 `@TableField("version")`，而建表脚本里没有，
  全新库建出来的表缺列；存量库已有该列，无需额外 DDL
- **顺带修掉第二个初始化硬阻断**：`activities.poi_location` 可为 NULL 却建了 `SPATIAL INDEX`，
  MySQL 8.0 要求空间索引列 NOT NULL → ERROR 1252。全库无任何空间查询，去掉该索引
- **02_indexes.sql 一并幂等化**：裸 `CREATE INDEX` 重复执行 ERROR 1061 会打断整串初始化，
  改为查 `information_schema.STATISTICS` 的守卫写法
- **新增 `scripts/verify-init-sql.sh`**：在一次性临时库上按序回放整个 init-sql 目录，
  任一步失败即退出；成功后再复跑一轮验证幂等，最后自动回收临时库。支持 `USE_DOCKER=1` 走容器
- **新增 `.github/workflows/init-sql-check.yml`**：init-sql / docker-compose / 脚本任一改动即在
  `mysql:8.0` service 上跑上述脚本，把"全新环境能否初始化"变成 CI 门禁（issue 建议第 3 条）
- **验证**：修复前真实复现 `ERROR 1060 at line 37` 与 `ERROR 1252 at line 85`；修复后 9 张表建齐、
  `user_preferences` 含 `version`，连续两轮回放全通过（详见 `docs/BUGFIX.md` 1.38.12）

## [1.38.11] - 2026-10-09

### 功能修复（ISSUE-011，P0）：规划完成/失败事件真正投递 Kafka，并补任务超时补偿

- **worker 事件不再只打日志**：`PlanningJobConsumer` / `ReplanJobConsumer` 各自的私有 `publishCompletedEvent` / `publishFailedEvent` 构造完 event Map 后只 `log.info`（注释写着"这里简化"），Kafka 从未发送 → `planning.events` 恒为空、任务状态机卡在 running、前端进度条不动。现统一委托 `ProgressPublisher` 真正投递
- **`ProgressPublisher` 支持事件类型**：新增带 `eventType` 的重载与 4 个事件常量。重规划必须保留 `REPLAN_COMPLETED` / `REPLAN_FAILED` —— notification-service 与 plan-service 都按事件类型分支，混用会对不上终端通知与状态落库
- **plan-service 补消费 REPLAN_\* 事件**：`PlanEventConsumer` 原本只认 `PLANNING_COMPLETED` / `PLANNING_FAILED`，重规划事件会落进 default 分支。worker 修好后若这里不改，重规划任务仍会卡在 running
- **新增超时补偿 `PlanningTaskTimeoutWatchdog`**：每 5 分钟扫描 `status IN ('pending','running')` 且 `created_at` 早于 `now - 15 分钟` 的任务，标记 failed。plan-service 开启 `@EnableScheduling`。此前卡死任务没有任何恢复路径
- **未额外双写终态**：issue 建议的 `resultPersistService.updateTaskStatus` 是 HTTP 调 trip-service 的空实现（只打日志 return 200）；而 plan-service 的 `PlanEventConsumer` 已经消费事件落库（`markCompleted` / `markFailed`），事件一通终态即通，故不再引入双写
- **验证**：新增 `ProgressPublisherEventTest` 6/6（断言事件真的进了 `planning.events`、事件类型、null 安全、Kafka 故障不中断主流程）+ `PlanEventConsumerReplanTest` 5/5 + `PlanningTaskTimeoutWatchdogTest` 5/5（详见 `docs/BUGFIX.md` 1.38.11）

## [1.38.10] - 2026-10-09

### 安全修复（ISSUE-010，P0）：/api/internal/** 由 permitAll 改为内部令牌鉴权，网关侧同步拒绝转发

- **新增 `InternalServiceAuthFilter`（common-module）**：只作用于 `/api/internal/**`，校验 `X-Internal-Token`（定长比较、不打印明文），缺失/不匹配/**服务端未配置**一律 401 且不进入后续链路；通过则授予 `ROLE_INTERNAL`
- **`trip-service` SecurityConfig**：`/api/internal/**` 由 `permitAll()` 改为 `hasRole("INTERNAL")`。此前 `InternalController` 自身也零鉴权，任何能直达 trip-service 的来源都能按 tripId 读写任意行程、覆盖 `current_version_id` 与 `status`
- **planning-worker 内部调用补令牌**：`ResultPersistService`（3 处）与 `TripServiceClient`（1 处）的请求头加 `X-Internal-Token`，取值 `gateway.internal-token`；未配置时该值为空、调用会被拒（fail-closed），部署须注入 `GATEWAY_INTERNAL_TOKEN`
- **网关侧拒绝转发**：`RouteConfig` 新增 `internal-deny` 路由（排在 trip-service 之前），对 `/api/internal/**` 直接 404。此前它与 `/api/trips/**` 同路由，任何带合法 JWT 的用户都能从公网打进来
- **验证**：新增 `InternalServiceAuthFilterTest` 6/6 + `InternalRouteDenyTest` 3/3；真实 trip-service before/after 对照：无令牌读行程/版本与 POST 建版 **200（含成功插入"攻击者插入的景点"版本并改写 current_version_id）→ 401**，错误令牌 200 → 401，正确令牌 200 不受影响（详见 `docs/BUGFIX.md` 1.38.10 与 `issues/closed/ISSUE-010.md`）

## [1.38.9] - 2026-10-09

### 安全修复（ISSUE-009，P0）：版本历史 / 版本详情补属主校验，并把可见性口径收敛到一处

- **新增 `AccessGuards`（common-module）**：把"本人或已公开可读 / 仅本人可写 / 匿名一律拒绝"的判定收敛成 `requireReadable` 与 `requireOwnership` 两个静态方法。此前每个 Service 各写一遍属主校验，`TripService.getTrip` 判了而 `TripVersionService` 没判 —— 漏写即越权，这是 ISSUE-007/008/009 共同的根因
- **`getVersionHistory` / `getVersionByNum` 增加 userId 入参并校验**：原来入参只有 tripId、SQL 也只带 trip_id，绕过 `TripService.getTrip` 的"本人或公开"判定，知道 tripId 就能拿到 activities / routes / stats 全量 JSON
- **`AlternativeService` 改用同一份口径**：`loadOwnedTrip` 内部改为委托 `AccessGuards`，行为不变但不再各写一遍
- **验证**：新增 `AccessGuardsTest` 8/8 + `TripVersionServiceVisibilityTest` 7/7；真实 trip-service 回归：B 读他人私有行程版本历史/详情 403、B 读公开行程 200、属主读与回滚（201）完全正常、匿名 403（详见 `docs/BUGFIX.md` 1.38.9 与 `issues/closed/ISSUE-009.md`）

## [1.38.8] - 2026-10-09

### 安全修复（ISSUE-008，P0）：forkFromVersion 补属主校验，并恢复被误伤的"克隆公开行程"

- **`TripVersionService#forkFromVersion` 补属主校验**：同文件的 `createVersionFromFeedback` / `rollbackToVersion` 都做了校验，唯独这个漏了 —— 传入他人私有 tripId 即可把整份行程（rawInput / parsedInput / activities / routes / stats）复制到自己名下。口径为「本人 或 已公开」，匿名拒绝
- **新增版本归属校验**：`sourceVersion.getTripId()` 必须等于入参 tripId，否则可用"自己的 tripId + 他人行程的 versionId"套取任意版本内容、绕过属主校验
- **fork 的权限声明由 `trip:write` 改为 `trip:read`**：fork 不修改原行程任何字段，只是读其内容生成一份属于调用者的新行程，语义上是"读"。改回 `trip:read` 后，**公开行程可被他人 fork（克隆）**，私有行程仍拒绝 —— 此前 ISSUE-006 切面按 `trip:write` 判定，把这个功能一起误伤了
- **验证**：新增 `TripVersionServiceForkOwnershipTest` **6/6**；真实 trip-service before/after 对照：B fork A 的私有行程 403 → 403（保持）、B fork A 的**公开**行程 **403（误伤）→ 201（恢复）**、属主 fork 201 → 201、匿名 403 → 403（详见 `docs/BUGFIX.md` 1.38.8 与 `issues/closed/ISSUE-008.md`）

## [1.38.7] - 2026-10-09

### 安全修复（ISSUE-007，P0）：换景点 / 备选景点接口补属主校验 —— 他人行程不再可读可改

- **`AlternativeService` 新增 `loadOwnedTrip`（ISSUE-007）**：`getAlternatives` / `replaceActivity` 此前只查"行程是否存在"，任何拿到 tripId 的登录用户都能读取他人行程的活动明细，或改写活动并插入新版本、把 `current_version_id` 指向自己造的版本。与 `TripService#updateTrip` / `#deleteTrip` 对齐口径
- **读 / 写分级**：读操作允许「本人 或 已公开」（与 `TripService#getTripById` 一致）；写操作**必须本人** —— 公开只意味着可读，不意味着可写。匿名（userId 为空）一律拒绝
- **控制器层加 `@RequirePermission`**：`POST /{tripId}/alternatives` 声明 `trip:read`、`POST /{tripId}/replace` 声明 `trip:write`，`resourceId = "#tripId"`，由 ISSUE-006 的切面在入口拦一层；Service 层属主校验作为第二道防线
- **版本号不再撞号**：新增版本取 `max(当前版本, 库中最新版本) + 1`。行程回退到历史版本或并发替换后，`current_version_id` 未必是最大号，原来直接 `+1` 会写入重复版本号
- **验证**：`mvn -o -pl trip-service -am test` 新增 `AlternativeServiceOwnershipTest` **9/9**；真实 trip-service before/after 对照：B 用户读他人私有行程备选项 **200 泄露 → 403**、换景点 **200 改写成功（版本一路涨到 v7）→ 403**、匿名读写 **200 → 403**；属主路径与公开只读路径完全不变（详见 `docs/BUGFIX.md` 1.38.7 与 `issues/closed/ISSUE-007.md`）

## [1.38.6] - 2026-10-09

### 安全修复（ISSUE-006，P0）：@RequirePermission 从未被消费 —— 补切面 + 资源属主真实校验，RBAC 从"装饰"变为可用

- **新增切面 `RequirePermissionAspect`**（common-module，`com.tripplanner.common.aspect`）：全仓库此前没有任何 `@Aspect` 消费 `@RequirePermission`，注解里的 `resourceId` SpEL 从未解析。切面同时覆盖方法级（`@annotation`）与类级（`@within`），各服务 `scanBasePackages = "com.tripplanner"` 自动装载
- **resourceId 解析**：按目标类的**真实方法**取参数名（CGLIB 代理下 `MethodSignature#getMethod()` 可能指向代理类、取不到参数名元数据，故用 `AopUtils.getMostSpecificMethod` 回退），再交给 `SpelUtils` 求值；支持 `#id`、`#request.tripId` 等写法
- **全程 fail-closed**：取不到 `JwtAuthenticationToken`（匿名/身份头不可信）→ 拒绝；声明了 `resourceId` 但解析不出值 → 拒绝（而不是"跳过资源校验"）；评估不通过 → 抛 `AccessDeniedException`，由 `GlobalExceptionHandler` 转 403
- **新增资源属主查询 SPI**：`ResourceAccessProvider` + `ResourceAccess`。common-module 不认识业务表，由 trip-service 的 `TripAccessProvider` 提供 `trips.user_id` / `is_public`，权限评估才有取数来源
- **`PermissionEvaluationService` 重写为三段式**：角色权限 → 管理员放行 → 资源级校验。旧实现角色集一命中就 `return true`，资源分支永远走不到；且 `checkResourcePermission` 恒 `true`、`isAdmin` 恒 `false`
- **`isAdmin` 接真实来源**：读认证对象中的 `ROLE_ADMIN`（网关从 JWT `roles` 声明透传 `X-User-Roles`，`GatewayHeaderAuthFilter` 加 `ROLE_` 前缀）。注：`users` 表**没有 role 字段**，原 issue 建议的"查用户表 role"不可行
- **公开行程口径**：非属主仅允许"已公开 + 读动作"，写/删/分享仍限属主，与 `/api/trips/public`、`/shared/{token}` 保持一致
- **清理死代码**：`TripService` 注入的 `permissionService` 从未被调用，已移除（同步更新 4 个测试的构造调用）
- **装配健壮性**：用 `ObjectProvider` 而非 `List<ResourceAccessProvider>` 注入 —— 后者在"零实现"时判定依赖不满足直接抛异常，会让 auth-service / plan-service 这类无业务资源的服务起不来
- **验证**：`mvn -o -pl common-module,trip-service -am test` **47 + 56 通过**（新增 `PermissionEvaluationServiceTest` 17 例、`RequirePermissionAspectTest` 9 例、`TripAccessProviderTest` 5 例）；真实 trip-service before/after 对照：B 用户访问 A 的私有行程**版本历史/版本详情由 200 泄露 → 403**，匿名访问同样 200 → 403，属主与公开只读路径 200 不变（详见 `docs/BUGFIX.md` 1.38.6 与 `issues/closed/ISSUE-006.md`）

## [1.38.5] - 2026-10-09

### 安全修复（ISSUE-005，P0）：网关限流真正挂载并生效 —— 三档令牌桶 + 自实现 Redis 限流器

- **路由挂载**：`RouteConfig` 5 条路由逐条挂 `requestRateLimiter`（`default-filters` 只对 YAML 路由生效，Java DSL 必须逐条挂）—— auth-service 用 auth 档（10/s，authKeyResolver）、trip/plan（含 `/api/agent/**`）用 api 档（50/s，userKeyResolver）、notification 与 `/ws/**` 用默认档（100/s，ipKeyResolver）
- **不再使用 SCG 自带 `RedisRateLimiter`**：新增 `RedisTokenBucketRateLimiter` + `scripts/token_bucket.lua`。原因是该组件在 Redis 3.x 上有**两处硬性不兼容且失败方式为静默放行**：① 内置脚本首行 `redis.replicate_commands()` 是 Redis 3.2+ 才有的函数；② `isAllowed()` 固定把 `now` 传空串，脚本只能回退 `redis.call('TIME')`，而 Redis 3.0 禁止脚本调用非确定性命令（"Write commands not allowed after non deterministic commands"）。两者叠加 → 限流永远 fail-open，日志零告警
- **时间戳由应用侧传入**：脚本内不再调用 TIME，每请求仍只一次 Redis 往返；代价是多节点时钟偏移会影响补充速率（令牌桶为近似语义，秒级偏差可接受）
- **失败不再静默**：底层异常不在限流器内部吞掉，统一交给 `ResilientRateLimiter` 做 fail-open 并**降频告警**（30s 一条）；限流属"尽力而为"防护，Redis 故障应放行而非拒绝全部流量，但必须可见
- **验证**：`mvn -o -pl gateway -am test` **39/39**（新增 `RedisTokenBucketRateLimiterTest` 7 例 + `RateLimiterMountTest` 7 例 + `RateLimiterConfigTest` 10 例）；真实网关 before/after 对照（并发 20 × 260 次）：修复前三档 **429=0**，修复后 **429=240 / 219 / 168**（详见 `docs/BUGFIX.md` 1.38.5 与 `issues/closed/ISSUE-005.md`）

## [1.38.4] - 2026-10-09

### 安全修复（ISSUE-004，P0）：网关 Actuator 收敛为「仅 health 匿名 + 其余 ADMIN」，并关闭 gateway 路由读写端点

- **访问控制**：`SecurityConfig` 的 `.pathMatchers("/actuator/**").permitAll()` 改为 —— `/actuator/health`（含子路径）保持匿名（`start-all.ps1` 探活依赖），其余全部 `.hasRole("ADMIN")`
- **补上角色映射（关键点）**：新增 `jwtAuthenticationConverter()`，`JwtGrantedAuthoritiesConverter` 设 `roles` 声明 + `ROLE_` 前缀后经 `ReactiveJwtAuthenticationConverterAdapter` 装配；默认转换器只认 `scope/scp`，不配置则 `hasRole("ADMIN")` 恒为 false
- **端点侧收紧**：`management.endpoints.web.exposure.include` 移除 `gateway` / `circuitbreakers` / `ratelimiters`，三者再显式 `enabled: false`（防止被环境变量重新 include 复活）；`health.show-details` 由 `always` 改为 `when_authorized`
- **影响**：匿名不再能 `GET /actuator/gateway/routes` 枚举内部拓扑（此前响应还回显 `X-Internal-Token` 明文），也不能 `POST /actuator/gateway/routes/{id}` 注入转发到外网的路由；`metrics` / `prometheus` 仍可用但需 ADMIN
- **验证**：`mvn -o -pl gateway -am test` **15/15**（新增 `ActuatorSecurityTest` 10 例）；真实网关 before/after 对照：拓扑枚举 200 → 401/403/404、路由注入 201 → 401、health 明细 `components` → 仅 `{"status":"UP"}`；业务链路无回归（详见 `docs/BUGFIX.md` 1.38.4 与 `issues/closed/ISSUE-004.md`）

## [1.38.3] - 2026-10-08

### 安全修复（ISSUE-003，P0）：WebSocket 握手强制 RSA 验签 + Origin 白名单 + STOMP 订阅鉴权

- **握手验签**：新增 `JwtConfig`（RSA 公钥 + 强校验 `JwtDecoder`，强制 exp，与 auth-service 1.38.2 同口径），`JwtHandshakeInterceptor.beforeHandshake` 删除手写 base64 payload 解析（原注释「不验证签名，仅作演示」），改为 `jwtDecoder.decode()`；验签失败 / 缺 sub 一律 401 fail-closed，通过后仅把 userId 写入 WebSocket 会话属性（不存令牌）
- **Origin 白名单**：`setAllowedOriginPatterns` 由硬编码 `"*"` 改为读 `websocket.allowed-origins`（trim / 去尾斜杠 / 去重，**显式拒绝并记录 error 日志拦截 `*` 通配**，留空退化为仅同源）；`application.yml` 默认登记 3000 / 5173 / 8086 六个来源，支持 `WEBSOCKET_ALLOWED_ORIGINS` 覆盖
- **订阅鉴权真正生效**：`configureClientInboundChannel` 的 `registration.interceptors()`（无参取值器，等于没注册）改为 `registration.interceptors(jwtHandshakeInterceptor)`；CONNECT 要求已验签身份、SUBSCRIBE 按目的地白名单放行（`/user/queue/**`、`/user/topic/**`、本会话 `/user/{sessionId}/**`、`/topic/system`），拒绝跨会话私有队列与任意业务 topic；SEND fail-closed 拒绝
- **踩坑修正**：初版在 `preSend` 写 `accessor.setUser(...)` 触发 `IllegalStateException: Already immutable` —— Spring 6.0.13 的 `StompSubProtocolHandler` 在入站拦截器链之前已 `setImmutable()`（项目未注册 `ImmutableMessageChannelInterceptor`）；改为只读会话属性取身份，不改写消息头
- **验证**：`mvn -o -pl notification-service -am test` **17/17**（新增 `JwtHandshakeInterceptorTest`）＋ common-module 21/21；真实链路脚本对照：修复前握手 3/6、订阅 3/7（伪造令牌 / 恶意 Origin / 越权订阅全部放行）→ 修复后 **6/6、7/7** 全拒绝；全 8 模块 `compile` BUILD SUCCESS（详见 `docs/BUGFIX.md` 1.38.3 与 `issues/closed/ISSUE-003.md`）

## [1.38.1] - 2026-10-08

### 安全增强（ISSUE-001，P0）：网关身份头注入链修复 —— 入口清洗 + JwtDecoder 验签 + 下游内部令牌校验

- **网关入口无条件清洗**：`JwtAuthenticationFilter` 在注入身份头之前剥离客户端传入的 `X-User-Id` / `X-User-Roles` / `X-User-Email` / `X-User-Name` / `X-Internal-Token`；`application.yml` 的 `default-filters` 由 `[]` 改为 5 条 `RemoveRequestHeader`（仅对 YAML 路由生效的防御层，Java DSL 路由以过滤器内剥离为准）
- **改用 `ReactiveJwtDecoder` 验签**：注入 `SecurityConfig` 已有 bean，`decode().flatMap(...).onErrorResume(...)` 异步验签（无 `.block()`），删除手写 base64 payload 解析；验签失败不注入身份头、不拦截请求
- **下游来源可信（fail-closed）**：`RouteConfig` 5 条路由注入 `X-Internal-Token`（`${GATEWAY_INTERNAL_TOKEN}`）；`GatewayHeaderAuthFilter` 定长比对内部令牌，未配置/缺失/不匹配则忽略全部 `X-User-*`，使「绕过网关直连下游 + 伪造 X-User-Id」失效
- **配置登记**：`start-all.ps1` 的 `.env` 白名单新增 `GATEWAY_INTERNAL_TOKEN`（含缺失告警）；`.env.example` 登记 `openssl rand -hex 32` 生成命令；`trip` / `plan` / `notification` 三个下游服务 `application.yml` 新增 `gateway.internal-token: ${GATEWAY_INTERNAL_TOKEN:}`
- **测试**：新增 `JwtAuthenticationFilterTest`（5 例：伪造头剥离 / 无令牌 / 无效签名 / 有效签名注入 / 非 Bearer）、`GatewayHeaderAuthFilterTest`（6 例：令牌缺失 / 不匹配 / 放行 / 未配置 / 匹配 / 无身份头）
- **验证（2026-10-08）**：`mvn -o -pl gateway,common-module -am test` **26/26 通过**；`mvn -o -DskipTests compile` 全 8 模块 BUILD SUCCESS；复现 curl 静态复核无法重现（详见 `docs/BUGFIX.md` 1.38.1 与 `issues/closed/ISSUE-001.md`）

## [1.38.0] - 2026-10-06

### 优化（规划页：下线「AI 智能解析」徽标 + 无用代码清理 + 重复逻辑去重 + 暗色模式适配 + 全站无用 i18n 键清理）

- **下线输入框「AI 智能解析」徽标**：`TripForm.vue` 描述框右下角的灯泡徽标为纯装饰（无点击、无解析行为，真正的 AI 解析发生在点击「开始智能规划」后的后端 `parseInput`），按需求删除
  - 同步删除**仅此一处引用**的 i18n key `tripForm.aiParse`（zh-CN + en-US）
- **清理无用代码与无用文案**（全仓静态扫描复核零引用）
  - 删除 `TripForm` 从未被传入的 `initialData` prop 及其 `watch` 同步逻辑（全仓唯一使用方 `TripCreatePage` 只传 `@submit` / `@draft` / `:loading`）
  - 删除模板从未引用的死函数 `setToday()` / `setTomorrow()`
  - 删除 i18n `tripForm.defaultTitle`（1.36.0 起默认命名改由服务端生成，前端不再使用；zh + en）
  - 结果：`tripForm`（8 键）、`tripCreate`（23 键）两块 **unused = 0**
- **全站无用 i18n 键清理（55 键，zh + en 同步删除）**
  - 扫描口径：遍历 `src/**/*.{vue,ts}` 中被引号包住的字面量键 + 已知动态前缀（`t(\`prefix.${x}\`)`）逐项复核；**77 个未引用键中 22 个属动态使用必须保留**（`transport.*` 7、`landing.features.*` 6、`landing.stats.*` 3、`compare.meal.*` 6），其余 **55 个零引用键全部删除**
  - 分块：nav 4、dashboard 2、trip 10、timeline 3、activity 2、swap 5、planning 1、share 5、export 3、notification 3、profile 10、common 6、parseSummary 1
  - 删除后复核：zh/en 各 **491 键**、无单边键；其中 469 个仍被源码引用、22 个为上述动态键；序列化保真校验通过（`JSON.stringify(obj,null,2)` 与原文件逐字节一致，diff 纯删除无重排）
- **重复代码去重（行为不变）**
  - 新增 `canSubmit` computed，替换 4 处重复的 `loading || !form.rawInput.trim() || !form.timeStart || !form.timeEnd`（两个按钮的 `:disabled` 与高亮分支），并使按钮样式分支不再依赖书写顺序
  - 新增 `fieldClass` 常量，替换 4 个输入框（起止时间 ×2、行程标题、目的城市）各约 230 字符的重复 class 串（Tailwind `content` 扫描 `src/**/*.{vue,js,ts}`，脚本内字符串照常被提取，样式零变化）
  - `buildPayload()` 标题取值 `(form.title || '').trim()` → `form.title.trim()`（类型恒为 string）
- **规划页暗色模式适配（详见 `docs/BUGFIX.md` 同版本条目）**：`TripCreatePage.vue` 补齐 `dark:` 变体（页面根背景、表单卡片、技巧面板、序号圆点、提示块、移动端折叠面板），与 `DashboardPage` 的 `dark:from-surface-900 dark:to-surface-800` / `dark:bg-surface-800` 约定一致，浅色模式 class 完全不变
- 涉及文件：`frontend-new/src/components/trip/TripForm.vue`、`frontend-new/src/views/TripCreatePage.vue`、`frontend-new/src/i18n/zh-CN.json`、`frontend-new/src/i18n/en-US.json`

### 验证方式与结果（2026-10-06）

| 项 | 结果 |
|---|---|
| `npm run build`（`vue-tsc --noEmit && vite build`） | exit 0 ✅ |
| i18n 扫描（`i18nscan.js` / `purge_i18n.js`，比对 zh/en 键集 + 源码字面量引用） | 清理前 zh/en 各 546 键（77 个未引用，含 22 个动态键）→ 清理后 zh/en 各 **491 键**、无单边键、保留的 22 个动态键仍被 `t(\`prefix.${x}\`)` 使用 ✅ |
| i18n 冒烟（`smoke138.js`，遍历 `/dashboard` `/trips/create` `/explore` `/profile`） | **PASS（exit 0）**：console 0 条 vue-i18n 缺失键告警，页面正文无裸露的 `block.key` 原文 ✅ |
| `robocopy frontend-new\dist gateway\src\main\resources\static /MIR` | exit 3 ✅ |
| stop → `mvn -o package -DskipTests` → start → health | BUILD SUCCESS / **6/6 UP**（8081-8086）✅ |
| E2E `verify138.js`（puppeteer-core + 本机 Chrome headless，新注册账号，浅色/深色两轮） | **PASS（exit 0）**：两轮 DOM 均**不含**「AI 智能解析」；标题「AI 智能规划」、「开始智能规划/保存为草稿」、「规划小技巧」均在；5 个输入框 `border-radius=12px`（`fieldClass` 生效）；浅色卡片 `rgb(255,255,255)`、深色卡片 `rgb(52,69,99)` ✅ |
| 截图对比（1440×980 与 820 宽移动视口） | 浅色与改动前一致（仅徽标消失）；深色由「白卡片 + 浅底 + 深色输入框」变为整体深色统一，移动端折叠面板同样适配 ✅ |

---

## [1.37.0] - 2026-10-06

### 功能（负向偏好：用户「我不喜欢博物馆」→ 行程尽量不出现博物馆）

- **需求**：让规划 Agent 理解自然语言里的**负向表达**（类别级 `我不喜欢博物馆` / 点名级 `不想去武侯祠`），行程**目标为 0 推荐**被避免的内容，同时保留「不喜欢博物馆，但必去故宫博物院」这类**原文点名例外**
- **新增 `AvoidSpec`（`plan-service` agent 包，纯函数工具集）**：类别码 `museum/temple/park/shopping/scenic/other`
  - `fromRawInput`：按 `，。；、！？` 分句 → 负向触发词（`不喜欢/不想去/避开/别安排/不感兴趣…`）→ 否决词优先（`必去/不得不去/一定要去…` 触发即视为必去，不避免）
  - 类别判定**分两档**：明确类别词（长度 ≥2：博物馆/商场/公园…）恒生效；单字宽泛词（山/湖/岛/滩/庵）**仅在无具体点名时**生效——避免「避开寒山寺」被 `山` 扩成整类风景负向
  - 非类别负向分句截取**点名地名**（`不想去武侯祠` → 武侯祠、`武侯祠不考虑` → 武侯祠）；纯类别词与泛指短语（`山里的景点`）回退类别判定；并列多类别（`不喜欢博物馆和商场`）全部命中
  - `of(tokens)` 跨服务还原：仅**纯类别词**归类别，含类别字的具体地名（`寒山寺`）归名称，token 往返安全
  - `shouldDrop` **优先级 = 点名排除（无例外）> 原文点名保留 > 类别判定**；`removeFrom/removeFromPlaces` 原地剔除、`promptLines/toTokens` 供提示词与透传
- **四道防线**
  1. **解析层 `TripPlanningAgent.parseInput`**：`buildParsePrompt` 规则 5 改为「avoid 含博物馆类时改用历史街区/名人故居/古城墙凑多元、含购物类时改用自然景观/夜景」，新增**规则 12**（负向偏好硬约束 + 输出顶层 `"avoid":[]`），输出格式加 `,"avoid":[]`；`parseInput` 内 `fromRawInput` + LLM `avoid` + `priority=excluded` places **三源合并**，关键词/POI 补充后再洗一次，主路径与回退/catch 路径都写 `result.put("avoid", tokens)`
  2. **规划提示词 `buildItineraryPrompt`**：新增 `=== 负向偏好（用户不喜欢，硬约束）===` 块（类别标签 + 点名项 + 「规则 5 被禁类别不得用于补景点/凑多元」+ 系统会强制清洗说明 + 原文点名例外），规则 5 动态追加 `%s` 改写句
  3. **候选池过滤**：`buildCityPool` / `growPoolOnline` / `fillDayGaps` / `fillPaceGaps` / `refillPaceGaps` / `ensureCompleteItinerary` / `replaceNonPlaceVisits` 全链路加 `AvoidSpec` 参数（池构建后 `removeFrom`，在线补充逐条 `shouldDrop`）——兜底与缺口填充不再补回违例
  4. **产出清洗 `enforceAvoidStep`**：管线**两处**挂载（`sanitizeActivityNames` 之后 + `enforceVariantStep` 之后）——违例游览活动**先替换**（池中合规候选，保住时间轴与节奏）、**无候选再删除**（由后续 fillPaceGaps/ensureComplete 补位）；餐次/交通/休息不参与；**无 avoid 时零开销直返**
- **管道上下文 `PlanningContext`**：新增 `avoid` 字段（`@AllArgsConstructor` 末位），`MealWindowEnforceTest` 构造同步
- **跨服务透传**：`AgentController.planItinerary` 读 `avoid`（`List` → `AvoidSpec.of`）传新重载；`TripService.createTrip` 与重规划路径把 `parseData.get("avoid")` 放进 `itineraryRequest`（**plan 层仍会 `fromRawInput` 兜底**，不依赖传参）
- **边界**：不做前端 UI（纯自然语言路径，无需 `npm run build`/robocopy）；`InputParserService`（`/parse-preview` 独立预览路径）本次不改，plan 层兜底保证其不受影响

### 修复（前端：首页行程分页删除末页唯一一条后误显示「还没有行程」）

- **现象**：首页第 2 页仅 1 条行程，删除后整页显示「还没有行程」且不回上一页（分页控件同时消失）
- **根因**：`deleteTrip` 本地清空列表触发 Vue flush，卡片组件在 `emit('deleted')` 之前已被卸载，Vue `emit()` 首行 `if (instance.isUnmounted) return` 把事件**静默丢弃** → `onTripDeleted` 未执行（无页码回退、无重新拉取），`trips=[]` 而 `total>0` 命中空态分支；`ExplorePage` 另有 `<TripCard>` 未绑 `@deleted` 的同类问题
- **修复**：`stores/trip.ts` 新增 `deleteSeq` 计数作为**可靠刷新信号**（watch 刷新 + `@deleted` 兜底、按序号去重）；`clampPage()` 把页码收敛到 `max(1, ceil(total/pageSize))`；`fetchTrips` 增加**空页回退循环**（本页 0 条但 `total>0` 且 `page>1` 则 -1 重取，guard ≤10）；`handlePageChange` 页码 clamp；模板改为**仅 `totalCount===0` 才显示「还没有行程」**，`totalCount>0` 而本页为空时显示「这一页没有行程」+「回到第一页」（新增 i18n key `dashboard.emptyPageTitle/emptyPageDesc/backToFirstPage`，zh+en）；`ExplorePage` 补 `@deleted`
- 涉及文件：`frontend-new/src/stores/trip.ts`、`views/DashboardPage.vue`、`views/ExplorePage.vue`、`i18n/zh-CN.json`、`i18n/en-US.json`（详见 `docs/BUGFIX.md` 同版本条目）

### 验证方式与结果（2026-10-06）

| 项 | 结果 |
|---|---|
| `mvn -o clean test`（停服务后全量） | **177/0**（common 15、auth 10、trip 51、plan 101；+ 新增 `AvoidSpecTest` 14、`AvoidEnforcementTest` 7，`MealWindowEnforceTest` 随 `PlanningContext` 加参更新）✅ |
| `mvn -o -q -DskipTests package` | exit 0 ✅ |
| 部署 | stop → start → **6/6 UP**（8081-8086）✅ |
| E2E（`avoid137.js`，网关 API） | **9/9 PASS**：① 北京「我不喜欢博物馆」→ 解析 `avoid` 含 `museum`、19 个活动**零博物馆类**、长城/颐和园均保留、行程未被清空；② 成都「不想去武侯祠」→ 解析 `avoid` 含 `武侯祠`、13 个活动无武侯祠、大熊猫/宽窄巷子保留 ✅ |
| 测试数据 | 2 个 E2E 行程已 `DELETE`（HTTP 200）清理 ✅ |
| 前端 `npm run build` → robocopy → `mvn -o package -DskipTests` → `start-all.ps1 -Action start` | exit 0 / exit 3 / BUILD SUCCESS / **6/6 UP**（8081-8086）✅ |
| 前端 E2E `pagefix_final.js`（puppeteer-core + 本机 Chrome headless，新注册测试账号） | **4/4 PASS**：A 10 条/第 2 页删 1 → 回第 1 页 9 条且无空态；B 19 条/第 3 页删 1 → 回第 2 页（`activePage=2`）9 条；C 新账号 0 条仍显示「还没有行程」；全程无 console error ✅ |
| 前端修复前对照 | 同链路修复前 **FAIL**（显示空态 + DELETE 后 0 次列表请求）✅ |
| 前端测试数据 | 验证账号行程已全部 `DELETE` 清理 ✅ |

---

## [1.36.0] - 2026-10-05

### 功能（新建行程默认名称：城市名 + 同一用户名下同城序号）

- **规则（已确认）**：标题留空时默认名称 = **规划城市**；该用户名下已有完全同名的行程则序号后排（`银川` → `银川2` → `银川3`）；序号格式 `城市+数字`（无空格/括号）；**仅对新建生效**，存量旧标题不改
- **后端 `TripService`**
  - `CreateTripRequest.title` 去掉 `@NotBlank`（保留 `@Size(max=200)`），空/blank/null 均视为「未命名」
  - 新增 `earlyCity(request)`：显式 `city` → `CityOwnershipUtils.extractCity(rawInput)` → `extractCityFromText`，在 `insert` 前先算出默认名（草稿路径无 AI 解析，也需有名字；DB `trips.title` 为 `NOT NULL`）
  - 新增 `defaultTitle(userId, city, excludeTripId)`：查 `TripRepository.findTitlesByUserCity`（`title LIKE '城市%'`，排除 `deleted/archived`，**排除自身 ID**），存在与城市名完全相同的标题才追加序号，序号 = 「城市+纯数字后缀」最大值 +1；`杭州` 与 `杭州2` 并存 → `杭州3`；只有 `杭州2`（`杭州` 已改名）→ 回填 `杭州`；识别不出城市 → 兜底 `未命名行程`
  - 完整规划路径在解析落库时以**解析出的更权威城市**重算默认名（AI 解析前的猜测名被覆盖），`title` 变更与 `parsedInput` 同一次 `updateById` 落库
- **前端 `TripForm.vue`**：`buildPayload` 不再用 `tripForm.defaultTitle`（AI 行程规划/AI Trip Plan）兜底，改传 `form.title.trim()`（可为空）交后端命名；标题输入占位符改为「留空则按规划城市自动命名」（zh/en 同步）
- **序号统计范围**：`user_id` 维度（跨用户互不影响）

### 验证方式与结果（2026-10-05）

| 项 | 结果 |
|---|---|
| `mvn -o clean test` | **156/0**（+ 新增 `TripServiceDefaultTitleTest` 9 例）✅ |
| `npm run build`（vue-tsc + vite） | 通过 ✅ |
| robocopy dist → gateway static → `mvn -o -q -DskipTests package` | exit 0，占位符文案已进 `gateway/.../static/assets/index-oSoMuo93.js` ✅ |
| 部署 | stop → start → **6/6 UP** ✅ |
| E2E（`title136.js`，网关 API） | **8/8 PASS**：空标题草稿 → `银川`；再建 → `银川2`、`银川3`；显式标题 `我的银川专属名` 原样保留；无城市 → `未命名行程`；完整规划（AI 解析城市）→ `银川4` 且终态非 `AI 行程规划` ✅ |
| 重复执行（数据已占用） | 第二轮得到 `银川5~银川8`，序号继续接排符合预期 ✅ |
| 测试数据 | 12 个 E2E 测试行程（`银川*`/`未命名行程`/`我的银川专属名`）已全部 `DELETE` 清理，存量行程标题未改动 ✅ |

---

## [1.35.0] - 2026-10-04

### 功能/优化（餐厅「上一景点就近」推荐 + 餐段真实路网补正管线步骤）

- **背景**：用户要求「优先推荐距离上一景点近的餐厅」，并反馈「距离时间仍不准确，特别是餐食部分」。根因链与实证见 `docs/BUGFIX.md` 1.35.0
- **就近推荐（`RestaurantSearchService`）**：
  1. 有参考点走高德 **`/v3/place/around`**（`location=lng,lat`、`radius`、`sortrule=distance`、`types=050000`），无参考点/无结果回退 `/v3/place/text`；新增 `MapApiConfig.amap.around-url` 配置
  2. 打分距离优先：新增 `nearbyScore(distKm, rating) = d + (5 - (rating==null?4.5:rating))`（**评分只折算 0~5km**，替掉 `d - rating*1000`）；`MAX_ANCHOR_KM=40` 过滤远离参考点的候选
  3. `pickRestaurant`：`score = dist + (tagMatch ? 0 : 1500)`（口味只折算 1.5km 优势，替掉 50km 惩罚）；`lookupExact` 同样走 around + 距离过滤，**exact 缓存 key 增加参考点坐标**避免 text/around 结果互相污染
- **餐段真实路网补正（`TripPlanningAgent`）**：管线末位新增 `correctMealLegsStep` —— 结构与餐窗定稿后，按天锚点配对（仅相邻锚点、承载体=起点）真实算路，覆盖终末补餐写入的旅行切分估算值；**距离直接采纳，时间会让正餐出窗时回退（1.31.0/1.34.1 餐窗口径不变）**；串城餐点按 `MEAL_COORD_TRUST_KM=60` 以邻近景点为圆心就地重定位，重定位失败则跳过该腿（毒坐标不入库）
- **配套**：`coordBefore` 缺坐标回退 `estimateCoord` 本地坐标（补餐参考点不再恒 null）、`annotateMealRestaurants` 跨天重置参考点
- 详细根因链与验证见 `docs/BUGFIX.md` 1.35.0（mvn **147/0**、宁夏重规划修正 4 段、海南跨城 E2E **18/18**）

### 验证方式与结果（2026-10-04）

| 项 | 结果 |
|---|---|
| 全量 `mvn -o test` | **147/0**（+ MealTravelCorrectionTest 7、RestaurantNearbyScoreTest 3）✅ |
| 部署 | stop → package → start → **6/6 UP** ✅ |
| 重规划宁夏 trip `6f183b3a` | `餐段路程补正完成: 修正 4 段`、`CHECK_MEALS 0->0`、餐窗 `all meals in window` ✅ |
| 新建海南跨城 E2E | **18/18 PASS**：餐点距最近活动 ≤1.0km（原 214km）、餐厅距上一景点 0.05~0.98km、进餐段里程与估算一致 ✅ |
| `node check-meals.js` | **violations=0 PASS** ✅ |

---

## [1.34.1] - 2026-10-04

### 调整（餐次时间窗口径：午餐任何情况 ≤14:00 + 首日 floor 与日程对齐）

- **口径**：应用户要求「午餐 14:00 前、晚餐 20:00 前」——午间首日晚出发**退化右缘 15:00 → 14:00**（常规右缘 13:30/19:30 与晚餐退化 20:00 不变），`DailyMealPlanner` / `mealWindowViolations` / `MealWindowGuard` / `check-meals.js` 门禁四处同口径
- **配套修复**：`timeStart`（用户未指定时分=创建时刻，如 16:57）与 day1 日程（08:00 起）脱节时，餐窗守卫 floor 以日程为准（`alignFirstFloor`），根治「退化分支恒判空 → 出窗午餐无法回收」的宁夏案例（15:45 → 12:35）
- 详细根因链与验证见 `docs/BUGFIX.md` 1.34.1（mvn **137/0**、黄金重规划 `CHECK_MEALS 0->0`、门禁 violations=0）

### 验证方式与结果（2026-10-04）

| 项 | 结果 |
|---|---|
| 全量 `mvn -o test` | **137/0** ✅ |
| 部署 | stop → package → start → **6/6 UP** ✅ |
| 黄金重规划（原 15:45 出窗单） | 午餐 15:45 → **12:35**、`CHECK_MEALS 0->0`、`check-meals.js 20` **violations=0** ✅ |

---

## [1.34.0] - 2026-10-04

### 功能（行程草稿：新建页一键存草稿跳过 AI 规划 + 列表移除「规划中」筛选）

- **背景**：`draft` 状态基础设施早已就位（`TripStatusBadge` 草稿徽章、i18n `filterDraft`/`tripStatus.draft`、列表 `?status=` 过滤、`POST /{id}/plan` 再规划入口），但 `TripService.createTrip` 硬编码 `status="planning"` 并立即触发 AI 规划——用户无法先把行程存下来稍后再规划；同时筛选栏「规划中」项按用户要求移除
- **改动（后端 trip-service）**：
  1. `CreateTripRequest` 新增可选 `status` 字段：`"draft"`（大小写不敏感）= 仅保存草稿
  2. `TripService.createTrip`：`status=draft` 时 `trip.status="draft"`，创建 Trip + 初始版本后 **early return 跳过全部 AI 规划**（解析/生成/内联回退均不触碰，`planServiceClient`/`inlinePlanner` 零交互）；缺省值保持原完整规划流程（planning → completed/failed），非 draft 路径零改动
  3. 草稿后续出路复用既有链路：详情页「更多 → 重新规划」或直接进 `/trips/:id/planning`，`PlanningPage.initPlanning` 对无任务的非 planning 行程自动 `triggerNewPlan()`（PlanningPage.vue:99-101，既有逻辑）
- **改动（前端）**：
  1. `TripForm.vue`：抽出 `buildPayload()`，新增 `draft` 事件与**「保存为草稿」次按钮**（与主按钮「开始智能规划」并排 `flex sm:flex-row`，共用必填校验/loading 禁用；草稿按钮灰色描边样式，主按钮渐变不变）
  2. `TripCreatePage.vue`：`@draft="handleSaveDraft"`——绕过 `AIPlanIntroModal` 确认弹窗直接 `createTrip({...form, status:'draft'})` → toast「已保存为草稿，可随时从行程列表开始规划」→ 跳转 `/dashboard`
  3. `TripFilters.vue`：**移除「规划中」筛选项**（筛选栏 = 全部/草稿/已完成）；`dashboard.filterPlanning` i18n key 保留（Dashboard「继续行程」chip 仍引用）
  4. `api/types.ts` `CreateTripRequest` 加 `status?: string`；i18n zh/en 新增 `tripForm.saveDraft`、`tripCreate.toasts.draftSuccess`
- 涉及文件：`trip-service`（`dto/request/CreateTripRequest.java`、`service/TripService.java`、新增 `test/.../TripServiceCreateDraftTest.java`）、`frontend-new`（`components/trip/{TripForm,TripFilters}.vue`、`views/TripCreatePage.vue`、`api/types.ts`、`i18n/{zh-CN,en-US}.json`）
- 设计取舍：草稿仅跳过规划、不跳过初始版本创建（后续规划直接复用 rawInput/parsedInput 链路）；「规划中」只删筛选 tab，`planning` 状态本身保留（进行中行程徽章/轮询不受影响）；已存在 planning 状态的行程在「全部」中照常展示

### 验证方式与结果（2026-10-04）

| 项 | 结果 |
|---|---|
| 全量 `mvn -o test` | **133/0**（基线 130 + 新增 TripServiceCreateDraftTest 3：draft 跳过规划零交互/大小写不敏感/缺省走完整规划至 completed）✅ |
| `npm run build`（vue-tsc + vite） | EXIT=0，2.46s ✅ |
| 部署 | robocopy dist→gateway static(exit=3) → stop → `mvn -o -q -DskipTests package` → start → **6/6 UP（8081-8086）** ✅ |
| `draftcheck.js` E2E（puppeteer-core + Edge，`/plan` 请求拦截 abort 不实跑） | **pass=21 fail=0**：双按钮渲染；填表点「保存为草稿」→ toast + 跳 `/dashboard`（未弹 AI 确认弹窗）；卡片带「草稿」徽章；列表/详情接口 `status=draft`；筛选栏=全部/草稿/已完成（**无「规划中」**）；点「草稿」触发 `status=draft` 过滤请求且目标卡片在、无「已完成」徽章；草稿详情页可打开、更多菜单含「重新规划」；草稿进规划页自动发起 `POST /plan`（已拦截）；DELETE 清理无残留 ✅ |
| 截图人工核对 | `draft-create.png`：底部并排「开始智能规划」（渐变主按钮）+「保存为草稿」（灰色次按钮）；`draft-dashboard.png`：筛选栏仅 全部/草稿/已完成、草稿卡片右上「草稿」徽章、绿色 toast 文案正确 ✅ |

---

## [1.33.0] - 2026-10-04

### 功能（从磁盘上传头像：multipart 上传 → 本地磁盘存储 → 公开读取 → 文件自动回收）

- **背景**：1.32.0 只做了「选择」（12 预设 + 外部 URL），明确把文件上传留作后续——本轮补上用户需求「从磁盘添加头像」。全仓库无 multipart 先例，关键约束：axios 浏览器默认 **xhr 适配器**对 FormData 处理不可靠（实例默认 `application/json` 头会把 FormData 序列化掉；`AxiosHeaders`/`defaults.transformRequest` 已核源码），故上传改用**原生 fetch**
- **改动（后端 auth-service）**：
  1. 新增 `service/AvatarStorageService`：本地磁盘存储，目录 `app.storage.avatar-dir: ${AVATAR_DIR:${user.home}/.tripforge/avatars}`（不污染仓库）；服务端生成 UUID 文件名（客户端名不落盘）、`FILENAME_PATTERN` 白名单（UUID+png/jpe?g/webp/gif）、`root.resolve().startsWith(root)` 防路径穿越、魔数嗅探（89504E47/FFD8FF/GIF8/RIFF..WEBP）防 Content-Type 伪造、5MB 上限、空文件拒绝，非法一律 `BizException` 400；`load()` 非法/缺失返回 null；`deleteIfManaged()` 仅删除本服务 URL 格式的自有文件
  2. 新增 `controller/AvatarController`：`POST /api/auth/me/avatar`（multipart → save → `userService.assignAvatar` 直接落库，返回完整档案；auth==null → 401）；`GET /api/auth/avatars/{filename}` 公开读取（缺失 404、`image/*`、`max-age=2592000, public, immutable`、nosniff）
  3. `UserService`：新增 `assignAvatar(userId, url)`（更新 + `deleteIfManaged(旧)`）；`updateProfile` 变更/清空头像时回收旧上传文件；抽 `buildProfile()` 去重
  4. 两层放行（`<img>` 直连不带 Authorization）：auth `SecurityConfig` 加 `GET /api/auth/avatars/**` permitAll；gateway `SecurityConfig` allowlist 加 `pathMatchers(HttpMethod.GET, "/api/auth/avatars/**")`；网关 `RouteConfig` `/api/auth/**` 原有路由复用
  5. `auth-service/src/main/resources/application.yml` 加 `app.storage.avatar-dir`；新增 auth-service 首个测试 `AvatarStorageServiceTest`（10 用例：保存回环/魔数定扩展/伪图片 400/空文件 400/超限 400/load 合法与穿越与非白名单 null/回收自有与跳过外链/嗅探四格式）
- **改动（前端）**：
  1. `api/index.ts` 导出 `API_BASE`；`api/auth.ts` 新增 `uploadAvatar(file)`：**原生 fetch + FormData**（不走 axios），Bearer 头，401 时 `tf_refresh`→`POST /api/auth/refresh`→写回 localStorage 后重试一次，错误经 `toApiError` 归一为 `ApiError`
  2. `AvatarPicker.vue`：新增「从磁盘上传」按钮 + 隐藏 file input（accept png/jpeg/webp/gif）；选择后前端校验（`image/*`、≤5MB）→ `canvas` 等比压缩至最长边 256px、白底合成转 JPEG q0.88（防透明变黑）→ 上传成功 toast、`emit('update:modelValue')`、**即时同步 `authStore.user.avatarUrl`**（导航栏/侧边栏无需保存即刷新）；网格新增「当前头像」格（非预设值时显示，img `@error` 自动隐藏回退）；loading 态禁用按钮；重复选同一文件可再次触发
  3. i18n zh/en 新增 `profile.avatarUpload/avatarUploading/avatarUploadSuccess/avatarUploadFailed/avatarTypeInvalid/avatarTooLarge/avatarUploadHint/avatarCurrent` 共 8 键
- 涉及文件：`auth-service`（新增 `service/AvatarStorageService.java`、`controller/AvatarController.java`、`test/.../AvatarStorageServiceTest.java`，改 `service/UserService.java`、`config/SecurityConfig.java`、`resources/application.yml`）、`gateway/config/SecurityConfig.java`、`frontend-new`（`api/{index,auth}.ts`、`components/ui/AvatarPicker.vue`、`i18n/{zh-CN,en-US}.json`）
- 设计取舍：上传端点直接落库生效（无需点保存，前端 store 同步规避不一致）；替换/清空自动回收磁盘旧文件（`deleteIfManaged` 只认自有 UUID URL，预设/外部 URL 不误删）；本地磁盘存储为 v1（`AVATAR_DIR` 可外置，后续可平移对象存储）；压缩在客户端做，服务端只存不转码

### 验证方式与结果（2026-10-04）

| 项 | 结果 |
|---|---|
| 全量 `mvn -o test` | **130/0**（基线 120 + 新增 AvatarStorageServiceTest 10）✅ |
| `npm run build`（vue-tsc + vite） | EXIT=0，2.48s ✅ |
| 部署 | robocopy dist→gateway static(exit=3) → stop → `mvn -o -q -DskipTests package` → start → **6/6 UP（8081-8086）** ✅ |
| `avupload.js` E2E（puppeteer-core + Edge，`page.$('input[type=file]').uploadFile`） | **pass=22 fail=0**：上传按钮/提示/file input 渲染；上传 1×1 PNG → toast + 导航栏/URL 框/头部预览三处回填 `/api/auth/avatars/{uuid}.jpg`；`/api/auth/me` 持久化；无鉴权 GET 200 + `image/jpeg` + nosniff + 30 天 immutable；刷新存活；二次上传新 UUID 且旧文件 404（服务端回收）；`.txt` 前端拦截 toast 且不落库；6MB 前端拦截 toast；伪图片/超限直连接口均 400；默认清空落库 '' 且磁盘文件 404 ✅ |
| 截图人工核对 | `profile-upload.png`：当前头像格选中高亮、URL 回填、上传按钮+压缩提示、绿 toast「头像上传成功」、顶部头像即时同步，均符合设计 ✅ |
| 已知说明 | `X-Content-Type-Options` 值为 `nosniff, nosniff`（gateway+auth 两层 Spring Security 默认头各自追加，系统性行为全接口一致），E2E 断言取包含式 |

---

## [1.32.0] - 2026-10-04

### 功能（个人头像选择：12 款预设头像 + 头像渲染层全站接入）

- **背景**：后端链路早已就绪（`users.avatar_url` 列 → `User.avatarUrl` → `GET/PUT /api/auth/me` → `stores/auth.ts updateProfile`），但前端 `UserAvatar` 只渲染「首字母+渐变」从不读 `avatarUrl`，导航栏/侧边栏还硬编码 `User`/`user@example.com`，头像形同虚设；资料页只有裸 URL 输入框。本次做**选择**（非上传，规避存储设计）：预设头像 + 保留自定义 URL
- **改动**（纯前端，后端零改动，无 DDL）：
  1. **12 款预设头像** `frontend-new/public/avatars/{fox,cat,panda,frog,penguin,bear,rabbit,lion,owl,monkey,chick,koala}.svg`：手绘扁平动物 SVG（clipPath 圆形裁切 + 渐变底），随 dist 进网关静态包，存相对路径 `/avatars/xxx.svg`
  2. `UserAvatar.vue`：新增可选 `src` prop——有值渲染 `<img>`（`@error` 失败自动回退首字母渐变，`watch(src)` 重置失败态），所有调用点自动受益
  3. 新增 `components/ui/AvatarPicker.vue`：「默认头像（首字母）」+ 12 预设网格（选中 ring 高亮，`grid-cols-7` 两行）+ 自定义 URL 输入（复用 UIInput）共用同一 `v-model`——选预设即回填 URL、手输 URL 自动取消预选中
  4. `ProfilePage.vue`：URL 输入框替换为 `AvatarPicker`；头部大头像改为绑定编辑中的 `profileForm.avatarUrl` 即时预览；保存语义改为 `avatarUrl: trim()` 恒传（空串=清除自定义头像，后端 `null` 跳过/空串覆盖语义打通，原 `|| undefined` 兜底导致无法清空）
  5. `AppNavbar.vue`：头像接 `authStore.userName` + `user.avatarUrl`（修复硬编码 `name="User"`）
  6. `AppSidebar.vue`：同样接入真实用户名/邮箱/头像（修复硬编码 `User`/`user@example.com`）；顺手修复死链 `/settings` → `/profile`（router 无 settings 路由）
  7. i18n zh/en 新增 `profile.avatarPresets`（选择头像/Choose an avatar）、`profile.avatarDefault`（默认头像/Default avatar）
- 涉及文件：`frontend-new/public/avatars/*.svg`（新增12）、`src/components/layout/{UserAvatar,AppNavbar,AppSidebar}.vue`、`src/components/ui/AvatarPicker.vue`（新增）、`src/views/ProfilePage.vue`、`src/i18n/{zh-CN,en-US}.json`
- 设计取舍：v1 只做预设+URL 选择，不做文件上传（全仓库无 multipart 上传先例、存储方案未定）；公开卡片 `authorAvatarUrl` 批量接口留作后续扩展（`UserController` 现只回昵称，网关也未配 `/api/users/**` 路由）

### 验证方式与结果（2026-10-04）

| 项 | 结果 |
|---|---|
| `npm run build`（vue-tsc + vite） | EXIT=0，18.14s，dist 含 12 张 avatars ✅ |
| 部署 | robocopy dist→gateway static → stop → `mvn -o -q -DskipTests package` → start → **6/6 UP（8081-8086）** ✅ |
| `avcheck.js` E2E（puppeteer-core + Edge） | **pass=13 fail=0**：12 预设渲染/默认按钮/标签/URL 框；选中 fox → 输入框与头部预览联动；保存 toast；导航栏=fox；`GET /api/auth/me` 持久化；刷新存活；默认清空后 avatarUrl='' 且导航栏回退首字母 ✅ |
| 截图人工核对 | `profile-picker.png`（13 项网格 + SVG 观感）、`profile-saved.png`（头部/导航栏 fox 即时回显 + toast）均符合设计 ✅ |

---

## [1.31.0] - 2026-10-04

### 功能（正餐时间窗强制入窗 + CHECK_MEALS 管线检查节点 + 休息交通展示修正）

- **背景**：两项已批准合并实施——A：出窗午餐（复现 `47cb48d9` 午餐 15:11）根因是 LLM 排满日 `DailyMealPlanner.plan()` 判空后「保留原位」，餐次落出作息窗口无人再校验；B：rest 节点携带真实路程（统计依赖，后端语义禁止改动），但展示层把它当作「休息卡自身」与「休息后地点」的行程显示，出现 0 分钟/错位 pill。用户确认取舍：① 直达展示「提示+pill 都放休息前」；② A+B 同轮合并、同一版本号、一次部署
- **改动 A（餐次强制入窗，plan-service/trip-service）**：
  1. `DailyMealPlanner` 新增 `planForced()`：与 `plan()` 同候选、同窗口右缘硬约束（午 13:30/晚 19:30，首日晚出发退化 15:00/20:00），仅级联放开 21:00 收口（`planInternal(items, lunch, floor, allowOverrun)`，`tryPosition`/`cascadeFits` 同步传参）
  2. `TripPlanningAgent.ensureDailyMeals`：`plan()` 判空 → `planForced()` 重试（WARN「强制入窗」），当日置 `forcedDay`；落位/右推后调用 `fixTimeOverlaps` 按既定规则收口裁尾（**保餐不删景**：尾部游览截断至 21:00，放不下才移除；正餐被挤出时优先剔其前游览保住正餐）；强制仍失败（落位晚于右缘）才 WARN 保留原位/跳过；首日 floor 抽取为 `firstDayFloor()`
  3. 新增管线末位检查节点 `checkMealWindowsStep` + `mealWindowViolations`：逐天校验午餐/晚餐**存在性**与**窗口**（与 `windowCap` 同口径含首日退化），违规 → `ensureDailyMeals` 修复 → 复验 → 仍违规 fail-loud WARN；无论是否修复输出 `CHECK_MEALS: 违规 X -> Y` 汇总日志；注册于 postPipeline 末位（`ensureDailyMealsStep` 之后）
  4. trip-service 落库侧告警守卫（新增 `MealWindowGuard`，仅 WARN 不拦截）：接入 `TripService` create/update 两处与 `InternalController` target-update/new-version 两分支，双侧防线
  5. 进度阶段 `CHECK_MEALS(88)`：`ReplanJobConsumer` 插于 VERIFY_CITY(85)/PERSIST(90) 之间；`PlanTaskService.buildStageMessage` 加 case；前端 `PlanningPage`（STAGE_KEYS/STAGE_ALIASES/阶段列表 🍽️/applyTripStatus 轮询推进）与 `PlanningProgress`（stages/描述/别名）同步；i18n zh「餐次校验」/en「Check Meals」+ 描述文案
  6. **回绕防护**（强制级联可能把结束推过 24:00）：`fixTimeOverlaps` 判超改分钟运算（`start+dur > 21:00`，LocalTime `plusMinutes` 跨零点回绕会漏检）；`pullDayLeft` 改分钟运算并封顶 23:59（防后续活动被回绕值前拉到凌晨）
- **改动 B（休息交通展示，纯前端，统计/地图/导出不动）**：
  1. `utils/activity.ts` 新增 `TravelLeg` + `legToNext()`：rest → null；相邻非 rest → 旧行为；rest 链 → **聚合直达段**（Σ rest travel、mode 取链上有意义值、分钟缺省按首尾坐标估算）
  2. `ActivityCard`：新增 `leg` prop；`transportHint` 重构（rest 卡恒空；`leg` 提供时优先用聚合数据；未传 leg 走旧传参回退）——**休息卡无任何交通信息，提示显示「休息前 → 休息后」直达段**
  3. `DayTimeline`：`legs` computed + `TransitConnector` 条件改 `legs[index]`——**休息前显示聚合直达 pill（可导航），休息后 pill 隐藏**
  4. `ShareView`：`travelLeg`/`hasLeg`/`legModeLabel`/`navTargetIndex`（跳 rest 链）——分享页与时间轴同口径，rest 行无交通 chip、休息前行带聚合 chip 可导航
- 涉及文件：`plan-service`（`agent/DailyMealPlanner.java`、`agent/TripPlanningAgent.java`、`service/PlanTaskService.java`、`test/.../DailyMealPlannerTest.java`、新增 `test/.../MealWindowEnforceTest.java`）、`trip-service`（新增 `service/MealWindowGuard.java`、`service/TripService.java`、`controller/InternalController.java`）、`planning-worker`（`consumer/ReplanJobConsumer.java`）、`frontend-new`（`utils/activity.ts`、`components/timeline/{ActivityCard,DayTimeline}.vue`、`components/share/ShareView.vue`、`views/PlanningPage.vue`、`components/planning/PlanningProgress.vue`、`i18n/{zh-CN,en-US}.json`）、新增根目录 `check-meals.js`（餐次时间窗 DB 扫描门禁）
- 已知取舍（用户确认）：满日强制入窗后由 `fixTimeOverlaps` 裁尾（**保餐不删景**，超时尾部游览截断/移除）；强制失败 fallback 仅 WARN 保留原位不拦截；rest 后端数据语义零改动
- 版本取舍：同一轮既有功能（A 强制入窗 + B 展示修正）又有修复（回绕防护），按主要变更类型取号，`docs/BUGFIX.md` 同为 **1.31.0**

### 验证方式与结果（2026-10-04）

| 项 | 结果 |
|---|---|
| 全量 `mvn -o test` | **120/0**（基线 112 + 新增 8：DailyMealPlannerTest 20→24、MealWindowEnforceTest 4）✅ |
| `npm run build`（vue-tsc + vite） | EXIT=0，11.37s ✅ |
| 部署 | stop → robocopy dist→gateway static → `mvn -o -q -DskipTests package` → start → **6/6 UP（8081-8086）** ✅ |
| `node verify-meals.js` | **pass=60 fail=0**（4 用例全部餐次入窗、收口 ≤21:00）✅ |
| 复现 `47cb48d9`（owner 换 admin 触发→立即恢复，动态基线） | **fail=0**：4 天午餐全入窗（11:30/13:08/12:19/11:30）、晚餐全入窗、收口 19:55/18:30/18:30/20:42、无跨零点回绕 ✅ |
| plan-service 日志 | `CHECK_MEALS: 违规 0 -> 0` ×9；「强制入窗」WARN ×4（planForced 实际生效）；出窗重放 ×29 ✅ |
| `node check-meals.js`（新增门禁） | 近 120 分钟新版本 **violations=0**；历史存量 104 条 INFO（含 15:11 旧违规，可检出）✅ |
| `node verify-rest.js` | **pass=23 fail=0**（REST-1~7 全过，rest 后端语义未动）✅ |
| rest 视觉核对 `vcheck.js`（puppeteer-core + Edge，详情页+分享页） | **pass=11 fail=0**；截图人工确认：西湖卡「至下一站·驾车15分钟·7.5km」提示与橙色直达 pill 同位于休息卡上方，休息卡（上午茶歇）无任何交通信息，分享页休息行无 chip、休息前行带 `驾车 · 15分钟` 聚合 chip ✅ |

---

## [1.30.0] - 2026-10-03

### 功能增强（景区型目的地城市别名层 + 全国路候选守卫 + 跨城正餐降级保留）

- **背景**：1.29.0 收尾遗留两项——① 长白山 relaxed 每日仅 2 游览、缺午餐；② 长春 `47cb48d9` day3/4 残留旧数据。共同根因是高德不把「长白山」识别为行政区：citylimit 静默失效 → 全国污染 + 新疆毒坐标 → 21:00 级联删游览；跨城裁决因 `CITY_CENTERS` 无锚点而放行；`VERIFY_CITY` 又把外城餐厅整条删除（详见 `docs/BUGFIX.md` 1.30.0）
- **改动**：
  1. **城市别名层**（新增 `AmapCityAlias`）：`长白山 → 安图县` + 区域半径 120km；地理编码 / POI / 餐饮 / 交通检索共 **5 处调用点**的 city 参数统一走别名
  2. `GeocodeService.CITY_CENTERS` 补长白山锚点 {42.05, 128.05}：恢复 150km 跨城裁决与中心坐标兜底（此前 `center==null` 直接放行）
  3. `PoiSearchService` 新增**全国路候选守卫**（`NATIONAL_GUARD_KM=150` + `withinRadius()`）：citylimit 失效时交通候选仍按城市半径过滤；`filterByDistance` 阈值改用区域半径
  4. `TripService.verifyCityOwnership`：跨城餐厅**降级为通用餐次保留**（截名 + 清除异地坐标/地址/评分），不再删除正餐；跨城景点仍剔除；剔除过多判定仅计景点
  5. `TripPace.RELAXED` 景点数区间 2~3 → **3~4**（minVisits 2→3：此前 2 游览即「达标」，21:00 级联后保底填充不触发）；前端 i18n `relaxedVisits` 文案同步（zh/en），已 build + robocopy 随网关静态包部署
  6. 长春 `47cb48d9` 用修复后管线重生成（owner 临时切 admin 触发 `POST /plan`，完成后立即恢复原属主）
- 涉及文件：`plan-service`：`service/AmapCityAlias.java`（新增）、`service/GeocodeService.java`、`service/PoiSearchService.java`、`service/RestaurantSearchService.java`、`service/RouteService.java`、`constant/TripPace.java`、`src/test/.../service/AmapCityAliasTest.java`（新增）；`trip-service`：`service/TripService.java`、`src/test/.../service/TripServiceVerifyCityTest.java`（新增）；`frontend-new/src/i18n/zh-CN.json`、`en-US.json`
- 版本取号：同一轮以修复为主、附带检索/裁决增强，与 `docs/BUGFIX.md` 同为 **1.30.0**

### 验证方式与结果（2026-10-03）

| 项 | 结果 |
|---|---|
| 全量单测 `mvn -o -q test` | **112/0**（103 基线 + 新增 9：AmapCityAliasTest 5、TripServiceVerifyCityTest 4）✓ |
| `node verify-meals.js` | **pass=60 fail=0**——caseB 长白山补回午餐且每日 3 游览（部署前 d2 无午餐 FAIL）✓ |
| `assert-trips` 长春 `47cb48d9` 重生成版 | 新版 `e8015e5b` 21:00:19，acts=24 **OK / FAIL=0** ✓ |
| `assert-d3d4`（4h 窗口） | 部署后新批 A/B/D 全 OK；caseC d2 visits=2 为 10-01 起已知 LLM 方差问题（见 BUGFIX 1.30.0 已知问题）✓ |
| 构建部署 | stop → `mvn -o -q -DskipTests package` → start → **6/6 UP（8081-8086）** ✓ |
| 前端（RELAXED 文案） | `npm run build` → robocopy → `mvn -o package -DskipTests` → restart 已完成，`relaxedVisits` 新文案随包下发 ✓ |

---

## [1.29.0] - 2026-10-01

### 功能增强（行程空闲填充扩容 + 每日正餐保障闭环）

- **空闲填充候选扩容（A 组）** —— 解决「半天只有 1-2 个游览 / 大段空窗」：
  - `PoiSearchService`：单次检索上限 `MAX_RESULTS_PER_QUERY` 6 → 10；QueryPlan 关键词扩容 8 组（风景名胜/旅游景点/购物中心/广场/古镇/古街/观景台/湿地）
  - `buildCityPool` 候选门槛 12 → 24、`searchCityDiverse` 目标 14 → 30；新增 `FALLBACK_FILL_KEYWORDS` + `growPoolOnline()` 在线增量扩池——静态池耗尽时按关键词补真 POI 后重试，杜绝占位符（`自由活动/市区漫步` 之类会被后续清洗剔除成空闲）
  - `replaceNonPlaceVisits` / `fillPaceGaps` / `fillDayGaps` / `ensureCompleteItinerary` 全量候选池化（静态池 + 线上 POI），换版排除项/用户原文透传全部调用点
  - 填充触发：日游览时长/景点数未达节奏下限且存在 ≥120 分钟大空窗（`idleWindowMin`）才继续填，避免无休止补活动；同日守卫 12 → 16
- **每日正餐保障闭环（B 组，接续 1.23.0 保底体系）**：
  - **终末兜底（B7）**：`postPipeline` 末尾（最后一次 `fixTimeOverlaps` 之后）再挂一次 `ensureDailyMealsStep`——rest 插入/收口裁剪可能挤掉正餐；新增 `pushFromIndex` 供补餐自行完成级联右推（其后已无 fixTimeOverlaps）
  - **21:00 收口不删餐（B8）**：`fixTimeOverlaps` 此前会把被挤过 21:00 的用餐整条剔除；改为「用餐绝不优先删除」——先截断该餐到 21:00 前（≥15 分钟），不够则回溯截短其前方可截的用餐，仍不行才兜底剔除（防死循环）
  - **出窗餐回收 + 窗口右缘收紧 + 旅行切分（B11）**：详见 `docs/BUGFIX.md` 1.29.0
- **数据守卫（B9/B10）**：落库餐次 HH:mm 解析与撞名保留、地理编码跨城校验、毒路线守卫、换版地名补全——详见 `docs/BUGFIX.md` 1.29.0
- 涉及文件：
  - `plan-service`：`service/PoiSearchService.java`、`agent/TripPlanningAgent.java`、`agent/DailyMealPlanner.java`、`service/GeocodeService.java`、`src/test/.../agent/DailyMealPlannerTest.java`
  - `trip-service`：`service/TripService.java`
  - `common-module`：`util/CityOwnershipUtils.java`
  - E2E 脚本：`verify-meals.js`（新增，午/晚餐作息窗口 4 用例校验）

### 验证方式与结果（2026-10-01）

| 项 | 结果 |
|---|---|
| `DailyMealPlannerTest` | 20/20 PASS（18 → 20：新增「越 13:30 零打扰拒绝回落」「80 分钟长路程旅行切分」2 例，改造双候选用例适配窗口右缘收紧）✓ |
| plan-service 全套单测 | 56/56 PASS ✓ |
| trip-service 全套单测 | 32/32 PASS ✓ |
| `node verify-meals.js`（杭州3d / 长白山2d / 北京3d / 成都2d） | **pass=60 fail=0**——10/10 天午+晚齐全、午餐起点 ∈[11:00,13:30]、晚餐起点 ∈[17:00,19:30]、午→晚 ≥90min、收口 ≤21:00 全过（修复前 5 处窗口违规，见 BUGFIX 1.29.0）✓ |
| `node verify-rest.js` 回归 | pass=23 fail=0（旅行切分后 REST-4 相邻不变式仍全过）✓ |
| `node check-time.js`（DB 最新版本） | 本轮 5 个行程最终版本 0 FAIL ✓ |
| plan-service 日志抽查 | 出窗回收 27 条「出窗→重放」、2 条「无槽→保留原位」，0 条「保底失败」异常 ✓ |
| 部署 | stop → `mvn -o -DskipTests package` → start → 6/6 UP（8081-8086）；无前端改动跳过 npm build/robocopy ✓ |

---

## [1.28.0] - 2026-10-01

### 功能（公开行程卡片作者显示用户名）

- **背景**：Explore 公开行程卡片此前直接展示作者 `userId`（36 位 UUID），可读性差；现改为展示用户名（auth 库 `users.name`），查不到时回退 userId
- **auth-service**：
  - 新增 `UserController`：`GET /api/users/names?ids=a,b,c` → `ApiResponse<Map<String,String>>`（id → 昵称），仅返回状态有效且昵称非空的用户，单次上限 100，只暴露显示名、不返回邮箱等敏感字段
  - `UserService.getDisplayNames()`：去重 + `selectBatchIds` 批量查询
  - `SecurityConfig` 放行该端点（`GET /api/users/names` permitAll）
- **trip-service**：
  - `TripResponse` 新增 `authorName` 字段
  - 新增 `client/AuthUserClient` Feign（`auth.service.url`，默认 `localhost:8081`）+ `UserClientFeignConfig` 专属短超时（connect 1s / read 3s），避免 auth 抖动拖慢列表
  - `application.yml` 新增 `auth.service.url`（`${AUTH_SERVICE_URL:...}`）
  - `TripService.enrichAuthorNames()`：按去重 userId 批量解析并回填，**fail-open**（服务不可用仅 `log.warn` 降级，列表主流程不受影响）；接入 `listPublicTrips`（含关键词搜索分支）与 `listTrips`（我的行程，公开卡片同款徽标）
- **前端**：
  - `api/types.ts` `Trip` 新增 `authorName?: string`
  - `TripCard.vue`：`authorLabel = authorName || userId`，展示改用该值；徽标样式去 `font-mono/break-all/select-all`（不再是长 ID）改 `truncate`
  - 语言包：`tripCard.author` 占位符 `{id}` → `{name}`，`tripCard.authorId` 提示值「作者 ID / Author ID」→「作者 / Author」（zh/en 同步，仍 531 键对等）
- 涉及文件：`auth-service`：`controller/UserController.java`（新增）、`service/UserService.java`、`config/SecurityConfig.java`；`trip-service`：`client/AuthUserClient.java`（新增）、`client/UserClientFeignConfig.java`（新增）、`service/TripService.java`、`dto/response/TripResponse.java`、`application.yml`、`test/.../TripServiceAuthorNameTest.java`（新增）；`frontend-new`：`components/trip/TripCard.vue`、`api/types.ts`、`i18n/zh-CN.json`、`i18n/en-US.json`

### 验证方式与结果（2026-10-01）

| 项 | 结果 |
|---|---|
| `mvn -o -q -pl trip-service,auth-service -am test` | 全部通过（含新增 `TripServiceAuthorNameTest` 4 例：正常填充 / auth 不可用 fail-open / 昵称缺失回退 / 关键词搜索分支）✓ |
| `npm run build`（vue-tsc + vite） | 构建通过；语言包 531 键 zh/en 对等、0 缺失 ✓ |
| 匿名直连 `GET :8081/api/users/names?ids=...` | HTTP 200，返回 `{"1111...":"Admin User","2222...":"Test User"}`（permitAll 生效，未返回邮箱）✓ |
| `GET :8086/api/trips/public`（带 token，E2E） | 2 条公开行程 `authorName` 分别为 `Admin User`、`meng`，均非空且 ≠ `userId` ✓ |
| `node verify-rest.js` 回归 | pass=23 fail=0 ✓ |
| 部署 | stop → build → robocopy → `mvn -o -q -DskipTests package` → 定时启动 → 6/6 端口 UP（8081-8086）✓ |

---


### 功能（中英文切换 i18n 全站落地）

- **语言切换机制修复与统一**（此前切换按钮无效）：
  - `i18n/index.ts` 新增 `applyLocale()` 单一入口：vue-i18n locale、`html lang`、dayjs locale 三处同步并持久化 `tf_locale`；`normalizeLocale()` 兼容历史 `'zh'/'en'` 与非法值
  - `AppNavbar` 语言按钮原写入 `'zh'/'en'`，与注册的 `'zh-CN'/'en-US'` 不匹配 → 永远回退中文；改为经 `appStore.setLocale()` 全局应用（修复详见 BUGFIX 1.27.0）
  - `stores/app.ts` `setLocale` 接入 `applyLocale`；`main.ts` 启动时应用已保存语言（移除硬编码 `dayjs.locale('zh-cn')`）
- **全站 UI 迁移 vue-i18n**：45 个 `.vue`/`.ts` 文件的可见文案改为 `t()` 调用
  - 覆盖页面：Dashboard/Explore/Landing/Auth/Profile/TripCreate/TripDetail/Planning/Share 及 trip、timeline、map、planning、notification、share、swap、version 全部分量
  - 脚本内标签数组/映射统一改为 `computed(() => ... t())`，切换语言即时响应
  - `utils/activity.ts`：`formatDurationText`/`TRANSPORT_LABELS` 内部改走 `i18n.global.t`（`TRANSPORT_LABELS` 用 Proxy 保持 `Record<string,string>` API，6 个消费方零改动，枚举/展开/下标读取均返回当前语言）
  - `api/index.ts` HTTP 状态默认文案（超时/网络/4xx/5xx toast）i18n 化
  - 日期格式硬编码 `'zh-CN'` 改为跟随 `locale.value`；删除 `NotificationItem` 组件内重复 `dayjs.locale('zh-cn')`
- **语言包**：`zh-CN.json`/`en-US.json` 由 177 键扩充至 **531 键**（结构逐键对等），中文值与原界面文案保持一致，英文为对应翻译
- **切换入口**：导航栏「中/EN」按钮、个人中心「语言」偏好，选择即时生效且刷新后保留
- **保留中文的数据键**（非 UI 文案）：城市渐变键（北京/上海…）、餐次词匹配键（早餐/午餐…，用于匹配服务端中文 POI 名）、`CITY_CENTERS` 城市键、代码注释与日志
- 涉及文件：`frontend-new/src/i18n/index.ts`、`zh-CN.json`、`en-US.json`、`main.ts`、`stores/app.ts`、`utils/activity.ts`、`api/index.ts`、39 个 `.vue` 组件/视图（详见 git 提交 `fix+feat(i18n)`）

### 验证方式与结果（2026-10-01）

| 项 | 结果 |
|---|---|
| 语言包合并校验（7 组并行产出 → 脚本深合并） | 531 键 zh/en 结构对等，0 冲突 ✓ |
| `t()` 键覆盖率静态扫描（全 src） | 549 静态键 0 缺失；5 个动态键前缀逐一核对齐全 ✓ |
| 残留中文扫描 | 30 文件仅剩注释、数据匹配键与预期字符（中/EN、中文语言名）✓ |
| `npm run build`（vue-tsc + vite） | 构建通过（修复 1 处 TS7053 显式索引类型）✓ |
| 产物双语抽查（本地 + 经网关字节级 UTF-8 校验） | zh「开始规划/我的行程」与 en「Start Planning/Network error」均在服务端 JS 中 ✓ |
| 部署 | stop → build → robocopy → `mvn -o package -DskipTests` → 6/6 端口 UP，`GET /` 200 ✓ |
| `node verify-rest.js` 回归 | pass=23 fail=0 ✓ |

## [1.26.1] - 2026-09-30

### 文档

- 新增根目录 `README.md`（GitHub 项目首页），内容包括：
  - 项目简介与输入示例、功能特性（8 项）
  - 系统架构 ASCII 图、6 个服务端口/职责表、基础设施说明
  - 技术栈分层表（后端/前端/基础设施/LLM/地图）
  - 快速开始 5 步：克隆与 `.env` 配置、基础设施（本机 / 全 Docker 双方式 + `init-sql` 建库顺序）、JWT 密钥首次生成（密钥不入库）、构建启动（前端 robocopy + `start-all.ps1`）、访问地址与演示账号
  - 常用命令、测试入口、项目结构树、文档索引、开发规范速览
- 涉及文件：`README.md`（新增）、`docs/CHANGELOG.md`

### 验证方式与结果（2026-09-30）

| 项 | 结果 |
|---|---|
| 快速开始步骤与实际环境核对 | 服务端口/启动命令/init-sql 顺序/演示账号与 `start-all.ps1`、`init-sql/`、e2e 脚本实际配置一致 ✓ |
| 密钥扫描 | README 无任何真实密钥/数据库密码字面量（均为占位符）✓ |

## [1.26.0] - 2026-09-29

### 重构与仓库整理（公开发布准备）

- **启动脚本合并收敛**
  - 删除 7 个冗余脚本：`start.bat`、`stop.bat`、`start-auth-simple.bat`、`start-gw-simple.bat`、`start-plan-simple.bat`、`start-trip-simple.bat`（4 个 simple 脚本各自硬编码数据库密码，且与 `start-all.ps1` 职责重复）、`restart-all.ps1`（旧版全量重启会强杀所有 Java 进程，误伤无关项目，且未注入 Key/日志参数）
  - 统一入口：命令行用 `start-all.ps1 -Action start|stop|restart|status|tail`，双击用 `run.bat`（转发参数到 start-all.ps1）
  - 同步更新 `AGENTS.md` §8.3 前端部署链末段为 `.\start-all.ps1 -Action restart`
- **测试脚本数据库凭据统一**：新增根目录 `db-env.js`，从 `.env`/环境变量读取连接参数（缺密码时显式报错退出）；`check-time.js`、`showtrip.js`、`e2e-pace.js`、`e2e-diversity.js` 4 个直连 MySQL 的脚本改为引用 `dbEnv.args()`，全仓库代码不再硬编码数据库密码
- **运行期垃圾清理**：删除根目录与各服务目录散落的 76 个运行期文件（`trip-service-app.log`、各服务 `*.log`/`*.err.log`、`logs/` 旧轮转 `*.gz`、`e2e-*-report.txt` 等）；`logs/` 由启动脚本自动重建
- **GitHub 公开仓库**：脱敏后推送至 `dreamer6364/agent-trip-planner`（公开），推送前完成代码/历史密钥扫描
- 涉及文件：`AGENTS.md`、`docker-compose.yml`、`start-all.ps1`、`db-env.js`（新增）、`check-time.js`、`showtrip.js`、`e2e-pace.js`、`e2e-diversity.js`、5 个服务 `application.yml`（脱敏详见 `docs/BUGFIX.md` 1.26.0）、7 个删除的脚本

### 验证方式与结果（2026-09-29）

| 项 | 结果 |
|---|---|
| 全量后端单测 `mvn -o test` | 6 suites / 82 tests / 0 failures ✓ |
| 脱敏后重启 `start-all.ps1 -Action start` | 187s，6/6 服务 UP（MYSQL_PASSWORD 由 .env 注入）✓ |
| `node --check`（db-env.js + 4 脚本） | 语法全部通过 ✓ |
| `node check-time.js`（db-env 实连数据库） | ALL_PASS ✓ |
| `node verify-rest.js`（REST 全量回归） | pass=28 fail=0 ✓ |
| 代码硬编码密码扫描（HEAD） | 本地开发数据库密码在代码中出现 0 处；LLM/高德 Key、.env、私钥文件 0 处 ✓ |
| 历史提交密钥扫描（全部 8 commits） | API 密钥/私钥/.env 均 0 处 ✓ |

## [1.25.0] - 2026-09-29

### 功能增强

- **公开行程搜索框（按地点搜索）**
  - `GET /api/trips/public` 新增可选 `keyword` 参数：非空时按 **标题 / 描述 raw_input / 当前版本行程内地点名** 三路模糊匹配——地点路走 `EXISTS + JSON_SEARCH(trip_versions.activities)`，覆盖行程里的景点与餐厅名（title/raw_input 不含的地名也能搜到）；空白关键词保持原查询与索引路径
  - 新增 `TripRepository.searchPublicTrips` / `countPublicTripsByKeyword`，`TripService.listPublicTrips(page, size, keyword)` 按关键词分流
  - `ExplorePage` 标题区下方新增搜索框：300ms 输入防抖、回车即时搜索、一键清除、提示文案「支持搜索城市、景点、餐厅等地点名称」；搜索态空结果展示「未找到与「kw」相关的行程」+ 清除搜索按钮（非搜索态保留原引导文案）
  - 文件：`trip-service/.../repository/TripRepository.java`、`trip-service/.../service/TripService.java`、`trip-service/.../controller/TripController.java`、`frontend-new/src/api/trip.ts`、`frontend-new/src/views/ExplorePage.vue`
- **公开行程卡片展示作者 ID**
  - 公开行程 API 响应本就含 `userId`（`toResponse` 映射，实测 2/2 非空），但 UI 从未展示；`TripCard` 元信息区新增作者 ID 行——仅 `isPublic` 行程显示（`ri-user-3-line` 图标 + 等宽字体全量 ID + `select-all` 可整段复制），私有/草稿卡片不受影响
  - 文件：`frontend-new/src/components/trip/TripCard.vue`

### 验证方式与结果（2026-09-29）

| 项 | 结果 |
|---|---|
| trip-service 单测（`mvn -pl trip-service -am test`） | PASS ✓ |
| `npm run build`（vue-tsc 类型检查 + vite 构建） | PASS ✓ |
| `GET /api/trips/public` 作者 ID 覆盖 | 2/2 条目 `userId` 非空、`isPublic=true` ✓ |
| 标题关键词 | `验证-杭` → hits=1，结果含 userId ✓ |
| 行程内地点名关键词（title/raw_input 均不含，专走 JSON_SEARCH 分支） | 雷峰塔 / 南宋德寿宫遗址博物馆 / 深圳湾公园 / 深圳欢乐谷 / 深圳海洋世界 / 深圳博物馆 **6/6 命中** ✓ |
| 不存在关键词 / 空关键词 | 0 条 / 与基线一致（2 条）✓ |
| 前端部署 | gateway 提供新 `index-DOeqsbYy.js`（与 dist 一致）、`ExplorePage-D_2S6nCU.js` 已同步、`/explore` 200 ✓ |

## [1.24.0] - 2026-09-29

### 优化（AI 规划提速：单行程端到端典型 ~170s → 24-75s，行程 LLM 55-107s → 4-26s）

- **切换规划模型 `glm-4-flash` → `glm-4.5-flash`（禁用思考）**
  - glm-4.5 为推理模型，不关思考会烧光输出预算返回空（实测 135.5s 空输出）。新建 `ZhipuChatModel`（langchain4j 0.35 `ChatLanguageModel` HTTP 直连，须同时覆写 `chat(ChatRequest)` 与 abstract `generate(List<ChatMessage>)`），按模型名前缀（`glm-4.5/4.6/5`）注入 `thinking={"type":"disabled"}`（OpenAiChatModel builder 无 extra-body 参数）；仅记调用摘要日志（替代 logRequests/logResponses），瞬时故障（网络/429/5xx/空内容）重试 2 次，业务错误码（1113/1211）不重试
  - bench 实测：glm-4.5-flash slim+nothink 28.5s/803 tokens（glm-4-flash 同条件 69.3s/1088）
  - `AgentController /react-plan` 工具调用路径固定 `glm-4-flash`（该路径无法注入关思考参数）
  - 文件：`plan-service/.../agent/ZhipuChatModel.java`（新增）、`plan-service/.../agent/TripPlanningAgent.java`、`plan-service/.../controller/AgentController.java`、`plan-service/src/main/resources/application.yml`
- **距离矩阵本地化**：主路径 `buildRealDistanceMatrix`（108 次高德路线调用，QPS=5 限速 200ms/次、冷缓存 12-21s）→ `buildStraightLineMatrix`（本地直线距离，3ms-1.1s）；真实路网仍由 `correctStep` 统一修正（e2e-distance RECALC_OK 不变）；删除 `buildMatrixBlock`/`recommendMode`（`GeocodeService` QPS=3 须串行，并行 geocode 与 planExecutor 调优均无收益，已放弃）
  - 文件：`TripPlanningAgent.java`
- **行程 schema 瘦身 + 字段水合**：主 prompt/`planSingleDay` 输出改为 `{day,name,startTime,durationMin}` 四字段——`durationMin` 必须保留（3 字段版由水合用 parse 大时长兜底，导致日超预算、21:00 裁尾、访问数掉 band），让 LLM 自调节奏；其余字段 `hydrateActivity` 从 places/meals 水合（type/priority/travel/endTime 合成）；新增 `estimateTravelTimes` 按本地坐标（place 坐标 → geoNameCache → CITY_RESTAURANTS）预估相邻段交通供时间窗步骤使用；prompt 压缩至 2.0-3.4k 字符（原 6-8k），响应 0.4-1.6k 字符
  - 文件：`TripPlanningAgent.java`
- **行程 JSON 解析失败自动重试 1 次**：glm-4.5 偶发输出不合法 JSON（缺逗号/引号），原直接落入 inline 回退（不走 postPipeline，正餐/水合缺失）；现 `parseItineraryJson` 失败即重调 LLM 一次，仍失败才回退。验证中实际触发：attempt=1 解析失败 → attempt=2 成功（18.6s）
  - 文件：`TripPlanningAgent.java`

### 修复

- **持久层误杀嵌套名正餐**：`dedupeActivitiesForPersist` 餐食 vs 景点用 `nameContains` 包含判定，「晚餐·青岛老城海鲜馆」包含景点「青岛老城」被剔（6→5 缺晚餐）；按文档口径「等价视为重复」改为归一化后精确相等（meal-vs-visit 双向），同名餐厅全程去重与同日同餐次唯一口径不变——详见 `docs/BUGFIX.md` 1.24.0
  - 文件：`trip-service/.../service/TripService.java`
- **21:00 裁剪后每日景点数掉至节奏下限以下**：`belowPaceFloor` 只看游览时长不看景点数，时长达标但 21:00 裁剪把 visits 裁到下限以下时 `refillStep` 不触发（e2e-pace moderate day1 3→2 FAIL）；补入 `visitCount < pace.getMinVisits()` 判定（`fillDayGaps` 本身已按数量+时长双下限、21:00 窗口内插入）——详见 `docs/BUGFIX.md` 1.24.0
  - 文件：`TripPlanningAgent.java`

### 验证方式与结果（2026-09-29）

| 项 | 结果 |
|---|---|
| plan-service 单测 | 48/48 PASS ✓ |
| trip-service 单测 | 19/19 PASS ✓ |
| `e2e-pace.js` | PASS（compact 4+4、moderate 3+4、relaxed 2+2，band/cnt/预算全 OK）✓ |
| `repro-meal.js`（青岛1日+苏州3日，修复后两轮） | 全部天 lunch=Y dinner=Y ✓（「青岛老城海鲜馆」过嵌套名去重关卡）✓ |
| `e2e-dedupe.js` | PASS（无重复景点/餐食、楼外楼在、河坊街 visit+meal 共存）✓ |
| `e2e-diversity.js` | PASS（5 类目、4 天正餐全、无占位名）✓ |
| `e2e-distance.js` | RECALC_OK（西湖→雷峰塔 6.2km/55min 等真实路网修正正常）✓ |
| `verify-rest.js` / `verify-d.js` / `verify-variant.js` | 28/28、22/22、16/16 PASS ✓ |
| 耗时对比（本轮日志） | 行程 LLM 4-26s（多数 attempt=1，原 55-107s）；解析 LLM 典型 5-16s（原 13-23s）；矩阵 3ms-1.1s（原 12-21s）；e2e-pace 单行程 32s（原 ~170s，并发负载下最高 ~110s）✓ |

## [1.23.0] - 2026-09-29

### 功能增强

- **每日正餐保底（只要时间允许，每天必有午餐+晚餐）**
  - 背景：用户反馈「午餐晚餐丢失」——青岛1日 d1 仅早餐缺午晚、苏州3日 d3 全天无餐；根因链为 dedupe 跨天同名餐剔除 + ensureComplete 补餐被后续 dedupe 二次剔除 + 兜底位置过早（详见 `docs/BUGFIX.md` 1.23.0）
  - 新增纯策略类 `DailyMealPlanner`：零打扰优先落位（空隙容 60 分钟 + travel 收缩 ≤15 分钟），无空隙则按 `fixTimeOverlaps` 同构级联推演（travel 先 15 后 0）；午目标 11:30（最晚 15:00）、晚 17:30（最晚 20:00），日窗 `[dayFloor, 21:00]`，越 21:00 即判「时间不允许」放弃——宁缺餐不删景点；返回原始目标时刻，实际落位交 `fixTimeOverlaps` 顺延
  - `TripPlanningAgent` postPipeline 新增 `ensureDailyMealsStep`：插在 `applyPaceBudget` 之后、`annotateMealRestaurants` 之前（= 全流水线最后一次 dedupe 之后；其后注解/合规/校正/人性化/归一化/补时序/插休息均不删餐）；主路径与 inline 回退共用 postPipeline，故仅覆盖主路径（inline 回退自带窄窗午餐/晚餐逻辑，本轮未改，见已知限制）
  - 餐名三级生成：用户点名餐厅 → `pickRestaurant` 15 轮消费 → 泛化名候选（`city+美食/本地美食/FOOD_KEYWORDS/修饰词`）；`mealNameAvailable` 对全程活动逐一 `samePlace` 判交，保证餐名过 trip-service `dedupeActivitiesForPersist` 同名全程去重关卡
  - 餐次/餐厅识别统一 `mealBareName`（兼容前缀 `午餐·楼外楼`、后缀 `楼外楼·午餐`、裸名）与 `mealSlotOf`（餐次字优先、开始时间兜底）
  - 文件：`plan-service/.../agent/DailyMealPlanner.java`（新增）、`plan-service/.../agent/TripPlanningAgent.java`

### 修复

- **午餐晚餐丢失根因修复**：ensureComplete `usedRestaurants` 收集改用 `mealBareName` 全活动遍历（后缀式 `X·午餐` 此前只取到「午餐」，致 pickRestaurant 漏防撞名被持久层剔除）；`hasLunch/hasDinner` 改 `mealSlotOf` 槽位口径（裸餐厅名按时间判餐次，避免误判缺餐反复补餐）；`enrichMealNames` 预置全程 `mealBareName` 种子防升级撞名——详见 `docs/BUGFIX.md` 1.23.0
  - 文件：`plan-service/.../agent/TripPlanningAgent.java`

### 验证方式与结果（2026-09-29）

| 项 | 结果 |
|---|---|
| `DailyMealPlannerTest`（新增 12 用例） | 12/12 PASS ✓ |
| plan-service 全套单测（含 RestSchedulePolicyTest / VariantExclusionsTest / PoiSearchFuzzyTest） | 48/48 PASS ✓ |
| `repro-meal.js` 新建青岛1日 + 苏州3日 | 两案例全部天 `lunch=Y dinner=Y` ✓（苏州 d3 此前全天 0 餐）；日志确认保底触发（青岛补晚餐→泛化升级「肥三土菜馆」、苏州 d3 补午晚→午餐升级「端点烤翅」）✓ |
| `verify-rest.js` 回归 | 28/28 PASS ✓ |
| `verify-d.js` 回归 | 22/22 PASS ✓ |
| `verify-variant.js` 回归 | 16/16 PASS ✓ |
| `e2e-diversity.js` | PASS ✓（4 天午晚餐齐全、无占位名） |
| `e2e-pace.js` 三档 | 首轮 moderate/relaxed PASS、compact 触发既有 `applyPaceBudget` 景点数上限裁剪致 day2 410min<450 下限（LLM 方差 flake，与本改动机制无关：保底步未触发、budget 逻辑未改）；`PACE=compact` 复跑 PASS（8.1h/8.0h）✓ |
| 部署 | `mvn -o package -DskipTests` BUILD OK → 服务重启 → TCP 8081-8086 6/6 UP；无前端改动跳过 npm build/robocopy ✓ |
| 部署附带 | `trip-planner-kafka` 启动时 ZK `NodeExists` 崩溃（exit 1）→ `docker restart zookeeper` + `start kafka` 恢复，消费组全部重新注册 ✓ |

---

## [1.22.1] - 2026-09-29

### 功能增强

- **分享页交通行点击导航**：`ShareView` 行程卡片的路程行（「驾车 · 23分钟」）升级为按钮，与时间轴 pill 一致调用 `utils/navigation.ts` 打开高德导航（同天下一段有坐标走坐标导航，否则 POI 名称降级）；无下一段/非同天保留静态展示
  - 文件：`frontend-new/src/components/share/ShareView.vue`

### 修复

- **同日第二次休息被 `fixTimeOverlaps` 重排到下一活动之后（travel 归零不变式破坏）**：`RestSchedulePolicy.planDay` 的 `startMin` 含当日已接受休息偏移 `shift`，而后续活动钟点尚未偏移，按 startTime 重排时 shift(20) > 前一活动 travel(7) 即错位——`startMin` 改为**不含偏移**（= 前一活动当前钟点，恒 ≤ 下一活动现有钟点），标签仍按 `end+shift` 预估钟点取名；单测用例同步（840→820）
  - 文件：`plan-service/.../agent/RestSchedulePolicy.java`、`RestSchedulePolicyTest.java`
- **rest 被强生成泛化 slogan（「探索精彩旅程」）**：`TripVersionService.toResponse` 对缺 slogan 活动一律补生成，rest 落到默认分支；跳过 `activityType=rest`（休息节点无签名语需求）
  - 文件：`trip-service/.../service/TripVersionService.java`
- **版本对比同名活动误报新增/移除**：`VersionCompareView` 第一轮按名匹配用 `Map<name,act>`，多个同名「中场休息」仅首个入表，其余落第三轮被判 added/removed；改为 `Map<name, Activity[]>` 队列配对（同天优先、取出即消）
  - 文件：`frontend-new/src/components/version/VersionCompareView.vue`
- **地图线路 hover 光标不恢复**：`TripMap` polyline `mouseout` 的 `setCursor('')` 改 `'default'`
  - 文件：`frontend-new/src/components/map/TripMap.vue`
- **导航按钮内嵌 div 违反 HTML 语义**：`TransitConnector` button 图标容器 `div` → `span`（button 仅允许 phrasing content），修正未匹配 `</div>` 闭合
  - 文件：`frontend-new/src/components/timeline/TransitConnector.vue`
- **测试资产**：`verify-rest.js` 固化到项目根（此前仅临时目录）；`verify-variant.js` 景点名提取排除 `rest`——「午后小憩」等结构性名称非 POI，不再误报「排除生效」

### 验证方式与结果（2026-09-29）

| 项 | 结果 |
|---|---|
| `RestSchedulePolicyTest` | 9/9 PASS ✅ |
| `verify-rest.js` 连跑两轮（3 休息 / 1 休息行程） | 28/28、18/18 PASS ✅ |
| `verify-variant.js`（rest 排除后复跑） | 16/16 PASS ✅ |
| `verify-d.js` 回归 | 22/22 PASS ✅ |
| `npm run build` → `robocopy /MIR` → `mvn -o package -DskipTests` → 重启 | BUILD OK、PACKAGE OK，8081-8086 TCP 6/6 UP ✅ |
| ShareView/pill/polyline 导航人工点击 | **未人工验证** ⚠️（window.open 无法无头验证） |

---

## [1.22.0] - 2026-09-28

### 功能增强

- **交通段与地图线路点击导航（时间轴 pill / 地图 polyline → 高德导航）**：
  - 背景：时间轴中间的路程段（如「驾车 23分钟 · 9.4km」）与地图上的路线只可看不可导；本轮点击两处均打开高德新标签导航
  - 新增 `utils/navigation.ts`：**有起终点坐标** → `uri.amap.com/navigation?from=lng,lat,name&to=…&mode=…&callnative=1`（网页版路线规划，有高德 App 则唤起）；**坐标缺失** → `uri.amap.com/direction` POI 名称导航降级；出行方式映射 walk→walk、drive/taxi→car/bike、transit/subway→bus、mixed→car；两端均无有效输入不动作
  - 时间轴 `TransitConnector`：pill 由 div 升级为 `<button>`，新增 hover 上浮+阴影、聚焦 ring、外链图标、`title=点击导航此路段`；`DayTimeline` 新增 `navPointOf(index, dir)` **坐标就近吸附**——起点向前/终点向后找最近有坐标活动（rest 无坐标时「原地休息」语义：起点吸附到前一活动、终点吸附到休息节点所接管路程的下一有坐标活动）
  - 地图 `TripMap.addPolylines`：每条线路 `click` → 按该段活动起终点与出行方式打开导航；`mouseover/out` 切换 `pointer` 光标提示可点击
  - `types.ts` Activity 补充 `lat?/lng?` 显式字段（此前靠 index signature 兜底）
  - 文件：`frontend-new/src/utils/navigation.ts`（新增）、`frontend-new/src/components/timeline/{TransitConnector.vue,DayTimeline.vue}`、`frontend-new/src/components/map/TripMap.vue`、`frontend-new/src/api/types.ts`

### 验证方式与结果（2026-09-28）

| 项 | 结果 |
|---|---|
| `npm run build`（vue-tsc 类型检查 + Vite 打包） | BUILD OK ✅ |
| 发布管线：`robocopy /MIR` → stop → `mvn -o package -DskipTests` → start | 8081-8086 全 UP（TCP 探测）、gateway 首页 200 ✅ |
| 回归冒烟 `verify-d.js` | 22/22 PASS ✅ |
| 导航 URL 构造（坐标导航 / POI 名称降级 / rest 吸附端点） | 代码走查 + build 通过，**未做人工浏览器点击**（window.open 无法无头验证，需人工点一次 pill 与地图线路确认新标签打开高德页）⚠️ |

---

## [1.21.0] - 2026-09-28

### 新功能

- **智能休息节点规划（按节奏频率插入「中场休息 / 午后小憩 / 上午茶歇」）**：
  - 背景：长时段连续游览无休憩提示；本轮目标——按节奏（pace）以**不同频率**自动插入休息节点
  - 后端·调度策略 `RestSchedulePolicy`（纯函数、无 IO，可单测）：三档参数 **紧凑 150 分钟阈值/15 分钟/每日 1 次、适中 120/20/2、宽松 90/30/2**；连续游览+在途累计达阈值即在触发活动后插入；**餐食与已有休息重置连续计时**（餐即休息）；下一项是餐不插；当天最后一项不插；**21:00 作息收口预演**（插入会把当日末尾推过 21:00 则放弃该次插入）；休息名称按钟点分档：<11:30 上午茶歇、13:00-17:30 午后小憩、其余中场休息
  - 后端·管道接入：`TripPlanningAgent.postPipeline` 末尾追加两步（**20 → 22 步**）——`insertRestStep`（try/catch 失败保留原活动）→ 再跑 `fixTimeOverlaps` 收口时间轴；`insertRestNodes` 按天分组、**先按 startTime 排序对齐 List 顺序与时间轴**（否则「前一活动」travel 归零会错位），插入后按不变式传播路程——**前一活动 travel 归零（原地休息）**，休息节点接管原「前一→后一」的 travel/distance/mode，后续活动时间由 fixTimeOverlaps 自动顺延
  - 后端·落库白名单（否则 rest 会被清洗/误统计）：`isVisitActivity`、`filterActivitiesByCity`、`replaceNonPlaceVisits` visitLike、`dedupeVisitActivities`（plan-service）；`mapActivityType` 增 `case "rest"`、`dedupeActivitiesForPersist` 豁免同名去重、`buildStatsFromActivities` 新增 `restDurationMin` 统计（rest 不计 visitDuration/placeCount，计入 totalDuration）（trip-service）；`CityOwnershipUtils.filterVisitsForCity/filterActivitiesForCity` 豁免（common-module）
  - 前端：`mapTheme TYPE_THEMES`+图例、`ActivityCard` rest 配置、`VersionCompareView TYPE_LABELS`、`ShareView` 图标/中文、`activity.ts computeStats` rest 分支、`VersionStats.restDurationMin?`；**rest 卡片禁拖拽/禁换序**（`DayTimeline` `:draggable`、`ActivityCard` swap 按钮 `v-if`）
  - 单测：新增 `RestSchedulePolicyTest` 9 用例（三档参数/阈值触发/餐前不插+重置/21:00 放弃/末活动不插/每日上限/紧凑档/名称边界/类型判定）
  - 已知限制：**inline 回退路径不插休息**（仅主路径 postPipeline）；测试口径 `e2e-pace.js` 游览时长统计已排除 `rest`
  - 文件：`plan-service/.../agent/{RestSchedulePolicy.java,TripPlanningAgent.java}`、`plan-service/src/test/.../RestSchedulePolicyTest.java`、`trip-service/.../TripService.java`、`common-module/.../CityOwnershipUtils.java`、`frontend-new/src/{utils/mapTheme.ts,utils/activity.ts,api/types.ts,components/timeline/{ActivityCard.vue,DayTimeline.vue},components/version/VersionCompareView.vue,components/share/ShareView.vue}`

### 验证方式与结果（2026-09-28）

| 项 | 结果 |
|---|---|
| `RestSchedulePolicyTest` 9 用例 | 9/9 PASS ✅ |
| 后端全量单测（plan 36 + trip 19 + common 15） | `BUILD SUCCESS` 全绿 ✅ |
| `verify-rest.js` E2E（新建 3 天适中节奏行程 → rest 存在/每日 ≤2/时长 20/名称三档/时间不变式/前一活动 travel=0 且休息接管路程/无坐标/`restDurationMin` 与手工验算一致/placeCount 不含 rest/末活动 ≤21:00） | 连续 **2 轮 23/0 PASS** ✅ |
| 首轮发现的 travel 归零错位（「清河坊步行街 travel=11 未归零」）→ 根因：`insertRestNodes` 按 List 原序取「前一活动」与时间轴不一致 → 加按 startTime 排序修复，取证日志确认归零/接管正确 | 修复后全绿 ✅ |
| 回归：`verify-d` / `verify-search` / `verify-variant` / `verify-rollback` | **22/22、28/28（首轮 27/28 为高德接口波动，重跑全绿）、16/16、17/17** ✅ |
| 发布管线：`npm run build`（vue-tsc）→ `robocopy /MIR` → stop → `mvn -o package -DskipTests` → start | 8081-8086 全 UP（TCP 探测）✅ |
| 休息节点前端展示/拖拽禁用 | 仅 vue-tsc+build+代码走查，未做人工浏览器点击 ⚠️ |

---

## [1.20.0] - 2026-09-28

### 功能增强

- **换景点搜索框模糊搜索（错别字 / 字数不全 / 单字包含均能命中）**：
  - 背景：1.19.0 搜索框仅精确/包含级匹配，输错字（「西胡」）、字数不全（「杭州宋城景」）、只输特征字（「寺」）时召回不足或全部丢弃；本轮目标示例「搜『寺』弹出『红螺寺』」
  - 后端·多路召回重排：`PoiSearchService.searchByKeyword` 重写为两波召回——第一波原词并行（城市限域路 + 全国路，全国路仅在查询 ≥2 字时发，高德单字全国 `count=0` 不空耗请求）；第一波正得分数不足再发第二波单字切片路（首/尾/中/中偏前最多 4 路，仅城市限域）；每路独立 `mergeFuture`（超时/失败按空结果处理不影响他路），`Merged(item, score, cityRoad, rawRank)` 按规范化名去重、**score desc → cityRoad desc → rawRank desc** 排序，字路 `rank` 偏移 10000 保证同分时沉到原词路之后（避免切片噪声抢占头部）
  - 后端·本地模糊得分 `fuzzyScore`（0 分丢弃）：精确 100 → 双向前缀 85 → 查询⊆候选 75（「寺」→红螺寺）→ 候选⊆查询 65 → **滑窗子串编辑距离**（候选的连续子串与查询 lev=1 → 70，lev=2 且查询 ≥3 字 → 55，使「西胡」命中长名「杭州西湖风景名胜区」、「红螺寻」命中「红螺寺」）→ 整串编辑距离 1 → 70 / 距离 2 且双方 ≥4 字 → 55；单字查询不启用编辑距离（防形近字误配）；结果附 `matchType`（精确/前缀/包含/模糊匹配/近似匹配）与 `fuzzyScore`
  - 后端·结果过滤：搜索路 `SEARCH_EXCLUDE_TYPES` 豁免「地名地址」大类（「西湖」=自然地名;湖泊 是有效搜索目标），但子类剔除道路/交通站点噪声（道路名/交通地名/车站/公交）；`isNoiseName` 噪声词表增 公交站/汽车站/客运站/收费站 + 以「站」结尾或「站(」变体
  - 前端：`PoiSearchItem` 增 `matchType?/fuzzyScore?`；`SwapPanel.mapSearchItem` 将非「精确/包含」的 `matchType` 转为 tags，由既有 `AlternativeCard` 标签 chip 展示「模糊匹配/近似匹配/前缀」
  - 单测：新增 `PoiSearchFuzzyTest` 14 用例（fuzzyScore 各档位边界/滑窗子串/窗口边界/levenshtein/matchTypeOf）
  - 文件：`plan-service/.../service/PoiSearchService.java`、`plan-service/src/test/.../PoiSearchFuzzyTest.java`、`frontend-new/src/{api/types.ts,components/swap/SwapPanel.vue}`

### 验证方式与结果（2026-09-28）

| 项 | 结果 |
|---|---|
| `verify-search.js` E2E（19 基线断言 + **9 条模糊断言**：单字含字/错别字前三命中/多余字前缀/红螺寺命中/score>0 全带 matchType） | **28/28 PASS** ✅ |
| 模糊样例实测：「寺」(杭州) 6 条全含寺 `[包含75]`；「西胡」(杭州) 前三=风景名胜区/西湖/断桥残雪 `[模糊70]`；「杭州宋城景」→杭州宋城 `[前缀85]`；「红螺寻」(北京)→**红螺寺** `[模糊70]`；「宋城」(杭州) 精确前缀 6 条 | ✅ |
| `mvn -o -q test -pl plan-service`（含 `PoiSearchFuzzyTest` 14 用例） | 全绿 ✅ |
| 回归：`verify-d.js` / `verify-variant.js` / `verify-rollback.js` | **22/22、16/16（Jaccard=0.60）、17/17** ✅ |
| 回归中 `verify-d` D-6 断言调整（测试资产）：T3 的 v1 已被 `verify-variant` KEEP=6 清理窗口物理删除，「找 v1/6 活动」改为读**最早现存版本**的详情（200/slogan/活动非空），使断言抗清理、顺序无关 | ✅ |
| 发布管线：`npm run build`（vue-tsc）→ `robocopy /MIR` → stop → `mvn -o package -DskipTests` → start | 8081-8086 全 UP ✅ |
| 模糊搜索 UI 标签展示 | 仅 vue-tsc+build+代码走查，未做人工浏览器点击 ⚠️ |

---

## [1.19.0] - 2026-09-28

### 新功能

- **换景点支持搜索指定地点（搜索框换入）**：
  - 背景：换点此前只能从 16 城静态字典推荐的备选列表中选择，用户无法指定心仪地点
  - 后端·搜索端点：`PoiSearchService.searchByKeyword(keyword, city, limit)` 单次高德 `place/text` 自由关键词查询——与既有 `searchCityDiverse` 固定查询计划区分：未映射类型兜底 `attraction`（用户明确搜索的地点不因类型映射丢弃），住宿/政务/医疗大类与噪声名（售票处/停车场等）仍排除，结果去重、按 limit 截断（1-10）；`PlanController` 新增 `POST /api/plan/poi-search`（`PoiSearchRequest`：`@NotBlank keyword`/`city`/`limit=6`，空词 400），返回项含 `name/type/lat/lng/address/rating/preferredDurationMin/source`
  - 后端·换入带坐标：`ReplaceActivityRequest` 新增 `lat/lng/address`（可空）；`AlternativeService.replaceActivity` 在清旧坐标后，请求携带坐标/地址时直接写入活动 JSON（`lat/lng`、`poi_address/poiAddress`）——`resolveCoord` 首级命中免地理编码，随后既有的**邻接路网重算（前驱→新、新→后继）、当天时间后推、routes 重建、新版本落库**全链路自动生效；不带坐标时行为与原先完全一致（向后兼容）
  - 前端·SwapPanel：「当前景点」卡下新增搜索框——输入 500ms 防抖自动搜索、回车即搜、清除按钮恢复推荐列表；搜索结果以 `AlternativeCard` 复用渲染（地址作为副文本、评分/类型/建议时长照常展示，key 标 `search-*` 区分），选中后走既有 `SwapConfirm → replaceActivity` 确认流，请求附带 `lat/lng/address`；推荐列表/搜索结果/搜索空态三态互斥，关闭面板重置搜索
  - 前端·配套：`planApi.poiSearch`、`PoiSearchItem` 类型、`replaceActivity` 请求类型增 `lat/lng/address`；`TripDetailPage.mapActivityForSwap` 补传 `city: currentTrip.city`（原为 `undefined`，搜索城市限域与备选推荐均依赖）
  - 文件：`plan-service/.../{service/PoiSearchService,controller/PlanController,dto/request/PoiSearchRequest}.java`、`trip-service/.../{service/AlternativeService,dto/request/ReplaceActivityRequest}.java`、`frontend-new/src/{api/{plan,trip,types}.ts,components/swap/SwapPanel.vue,views/TripDetailPage.vue}`

### 验证方式与结果（2026-09-28）

| 项 | 结果 |
|---|---|
| `verify-search.js`（新功能 E2E 19 断言：搜索端点/坐标直写/地址写入/邻接距离重算/时间后推/routes 重建/slogan/换回数据卫生） | **19/19 PASS** ✅ |
| 关键数据：搜索「宋城」返回 5 条（杭州宋城/宋城旅游区/…）；换入后邻接段 **28.3km/81min**（真实路网）、后继时间 11:30→11:30（未到后推阈值）、slogan「给我一天，还你千年」 | ✅ |
| 空关键词校验 | 400 ✅ |
| `mvn -o -q compile/test -pl plan-service,trip-service,common-module -am` | 全绿 ✅ |
| `verify-d.js` / `verify-variant.js` / `verify-rollback.js` 回归 | **22/22、16/16（Jaccard=0.60）、17/17** ✅ |
| 前端管线：`npm run build`（vue-tsc）→ `robocopy /MIR` → `mvn -o package` → 重启 | 8081-8086 全 UP ✅ |
| 搜索框 UI | 仅 vue-tsc+build+代码走查，未做人工浏览器点击 ⚠️ |

---

## [1.18.0] - 2026-09-28

### 重构与功能增强

- **规划后处理管道重构（主/回退路径共用）**：
  - `TripPlanningAgent` 主路径与 LLM 异常回退路径原本各有一段近 125 行、顺序略有差异的后处理序列（易漂移、回退分支易漏改——1.17.0 回退路径漏清洗即为此类缺陷）；抽取 `ActivityStep`（@FunctionalInterface）+ `PlanningContext`（rawInput/places/meals/timeStart/timeEnd/city/pace/variant/excludePois/repairPool 一次性收口），统一为 `runPostPipeline(activities, ctx)` 单一 20 步 `postPipeline()`（sanitize→…→ensureComplete→enforceVariant→correct→humanize→…→applyPaceBudget），`correct`/`humanize`/`ensureComplete` 各步骤内置 try/catch 降级，回退路径外层再套兜底；`fillResult` 组装返回，fallback 标记仅回退置位
  - 文件：`plan-service/.../agent/{TripPlanningAgent,PlanningContext,ActivityStep}.java`

- **VariantSpec 换版规格收口 + 每日基准摘要进提示词**：
  - 新建 `VariantSpec`（`variant`/`excludePois`/`basePlanSummary` + `nonVariant()` 工厂 + `isActive()`），`planDetailedItinerary` 10 参（boolean+List）与 `buildItineraryPrompt` 签名收敛为 9 参（VariantSpec）；`AgentController` 解析请求体 `basePlanSummary`
  - `TripService.collectExcludePois` 升级为 `collectVariantBase(versionId)`（一次遍历）：POI 排除列表不变，新增按天聚合的**基准行程摘要**（`Day1: 西湖 → 午餐·楼外楼 → 灵隐寺；Day2: …`）经 `itineraryRequest.basePlanSummary` 透传；prompt 的 variantBlock 在排除清单后追加「上一版每日行程（须整体避开该组合与顺序）」段——LLM 换版时获得整体布局参照而非仅名称列表
  - 文件：`plan-service/.../agent/VariantSpec.java`（新增）、`{TripPlanningAgent,AgentController}.java`、`trip-service/.../service/TripService.java`

- **换版排除工具类抽取 + 单测补齐**：
  - 新建 `VariantExclusions`（public static：`variantNorm`/`stripDecorations`/`isExcludedName`/`removeExcludedFromPool`/`pickVisitRepair`/`stripStalePoiMeta`），`TripPlanningAgent` 6 个私有实现删除并改 `import static`（调用点零改动）；`ensureCompleteItinerary` 补 `excludePois`/`rawInput` 参数，其 `cityPool` 构建后同样过 `removeExcludedFromPool`——**缺口填充候选源全部贯穿排除**
  - 新增 `VariantExclusionsTest` 14 用例（等值/装饰剥离/短名前缀边界/池过滤/元数据剥离等）
  - 文件：`plan-service/.../agent/VariantExclusions.java`（新增）、`plan-service/src/test/.../VariantExclusionsTest.java`（新增）

- **换版内容差异量化（E2E Jaccard 断言）**：
  - `verify-variant.js` 新增：`Jaccard = 交集/并集 ≤ 0.75` 与 `新增景点 ≥ 1` 两断言（原仅有「集合不全同」弱断言）；清理机制同步加入（见 BUGFIX 1.18.0 数据卫生项）

- **版本对比视图增强（餐次对齐 + 变化点标注）**：
  - `VersionCompareView` 三轮匹配重构：① 按 POI 名（原逻辑）；② 未匹配餐次按「天+餐段槽位」对齐（槽位取 `早餐/午餐/晚餐` 名称词，缺省按开始时间 10:30/14:30/16:30 分界）——**换版换餐厅不再被误判为「移除+新增」两行**，正确显示为同一行的「调整·午餐换店」；③ 剩余才判 added/removed
  - 行归属改为以**旧版的天**为组浏览；状态徽标下方新增变化点小字（`时间`/`D1→D2`/`时长`/`顺序`/`午餐换店`，title 显示完整列表）
  - 文件：`frontend-new/src/components/version/VersionCompareView.vue`

- **启动脚本日志查看入口（-Action tail）**：
  - `start-all.ps1` 新增 `tail` 动作（配合 `-Service <名>` 过滤，缺省全部服务）：`Get-Content -Encoding UTF8 -Tail 60` 强制 UTF-8 解码——日志文件本身是 UTF-8（JVM 已带 `-Dfile.encoding=UTF-8`），PS5.1 缺省按 ANSI 解码会整页乱码；附带修正 `.PARAMETER Action` 文档
  - 文件：`start-all.ps1`

### 验证方式与结果（2026-09-28）

| 项 | 结果 |
|---|---|
| `mvn -o -q compile -pl trip-service,plan-service -am` | ✅ COMPILE OK |
| `mvn -o -q test -pl plan-service,trip-service,common-module -am` | **全绿**（VariantExclusions 14 + SloganService + CityOwnership）✅ |
| `verify-d.js` D 类回归（22 断言，D-2 数据无关化后） | **22/22 PASS** ✅ |
| `verify-variant.js` 换版 E2E（14 原断言 + 2 新 Jaccard 断言 + 数据卫生清理） | **16/16 PASS** ✅（47s 生成 v7；Jaccard=0.50≤0.75，新增南宋德寿宫遗址博物馆，排除生效） |
| `verify-rollback.js` 回滚/fork 回归（含 v1 保护清理） | **17/17 PASS** ✅ |
| 前端管线：`npm run build`（vue-tsc+vite）→ `robocopy /MIR` → `mvn -o package -DskipTests` → 重启 | 8081-8086 全 UP，jar 时间戳 14:13 ✅ |
| `start-all.ps1 -Action tail -Service plan-service` | 语法 0 错、BOM 保留、日志正确输出 ✅ |
| 对比视图 UI | vue-tsc+build 过；餐次对齐/变化点逻辑经代码走查，未做人工点击验证 ⚠️ |

---

## [1.17.0] - 2026-09-27

### 功能

- **创建新版本变体规划（换版：主题不变、内容不同）**：
  - 后端：`POST /api/trips/{id}/plan?variant=true` 触发换版——`TripService.triggerPlanning` 增 `variant` 参数，建新版本前 `collectExcludePois(baseVersionId)` 收集基准版本全部 `poi_name`（「午餐·餐厅」拆出餐厅名），经 `itineraryRequest`（`variant`/`excludePois`）→ `AgentController.planItinerary` 透传 → `TripPlanningAgent.planDetailedItinerary` 新 10 参重载：
    1. `applyVariantExclusions`：排除基准已用 POI，**rawInput 明确提到的景点/餐厅=主题保留**；`applyVariantMealExclusions` 同理清理餐次；
    2. `augmentVariantPlaces`：景点候选不足时补 Amap 多元真实地点，池上探至 `totalDays*maxVisits+8` 并留存 `variantRepairPool`；
    3. variantBlock 提示词硬约束（排除清单+替代要求+「系统会强制替换」告知）；
    4. `enforceVariantExclusions` 输出前硬清洗 + `removeExcludedFromPool` 过滤缺口填充候选池 + 回退路径同加清洗（详见 BUGFIX 1.17.0）
  - 前端：`tripApi.triggerPlan(id, baseVersionId?, variant?)`；`TripDetailPage`「创建新版本」改走换版（`/planning?variant=1`），版本选择器标签加日期+活动数；`PlanningPage` 识别 `variant=1`（完成态不误触发常规重规划、换版专用 toast）
  - 文件：`trip-service/.../{service/TripService,controller/TripController}.java`、`plan-service/.../{controller/AgentController,agent/TripPlanningAgent}.java`、`frontend-new/src/{api/trip.ts,views/TripDetailPage.vue,views/PlanningPage.vue}`

- **版本对比视图重构（VersionCompareView）**：
  - 新组件 `components/version/VersionCompareView.vue`：双版本下拉+换位按钮；**按 POI 名对齐的双栏 diff**（保留/内容变更/新增/移除四态着色+状态徽标列，「此版本无」占位）；统计对比（活动/游览/交通/餐次，带 ±delta 色）；差异摘要 chips；按天分组+日期头；活动名统一经 `normalizeActivities` 修 snake_case 空名 bug（见 BUGFIX 1.17.0）
  - `TripDetailPage` 对比区块替换接入，左右版本 `v-model` 双向联动
  - 文件：`frontend-new/src/components/version/VersionCompareView.vue`（新增）、`frontend-new/src/views/TripDetailPage.vue`

### 验证方式与结果（2026-09-27）

| 项 | 结果 |
|---|---|
| `verify-variant.js`（换版 E2E：触发/版本+1/主题不变/内容不同/对比数据源，14 断言） | **14/14 PASS** ✅ |
| 内容不同关键断言：v5{西湖,灵隐寺,龙井村,河坊街} → v6{西湖,断桥,灵隐寺,雷峰塔,河坊街}（交集3、淘汰龙井村、新增断桥+雷峰塔、主题三景保留） | ✅ |
| `verify-d.js` D 类回归 | **22/22 PASS** ✅ |
| `verify-rollback.js` 回归（回滚/fork 17 断言） | **17/17 PASS** ✅ |
| `mvn -o test -pl common-module,trip-service,plan-service -am` | **全绿**（Slogan 20 + CityOwnership 15）✅ |
| 前端发布管线：`npm run build` → `robocopy dist → gateway static /MIR` → `mvn -o package -DskipTests` → 重启 | 8081-8086 全 UP，产物 `TripDetailPage-2mSYR1pS.js` ✅ |
| 对比视图 UI | 无浏览器工具，仅经 vue-tsc 类型检查+build+接入代码走查验证（未做人工点击验证）⚠️ |

---

## [1.16.0] - 2026-09-26

### 功能增强

- **景点个性化签名（根据景点生成 slogan）**：
  - `SloganService` 重写为三级生成策略：
    1. **词库优先 + 同景多签**：约 200 个景点条目，热门景点配 2-3 条签名，按 `(tripId + 景点名)` 哈希稳定轮换 —— 同一行程内恒定、跨行程各不相同（如「西湖」在两行程分别出「一半湖山一半城」「淡妆浓抹总相宜」）；
    2. **名称特征模板**：词库未覆盖时按名称意象套模板（寺庙/水域/海岛/山岳/塔楼/街巷/公园/博展馆/商圈 + 餐饮专用），模板含 `{name}`；按**最长命中关键词**选择特征组，避免「青岛老城区」被「岛」、「小鱼山公园」被「山」误判；
    3. **类型兜底**：`TYPE_SLOGANS`（原逻辑保留）
  - 新增 `isGeneric(slogan, poiName)` 泛化文案判定（空/等于名称/「动词+名称」结构/动词开头或 ≤6 字且未提及景点），读取链路据此用景点专属签名**替换** LLM 泛化 notes；已提及景点或已命中词库的文案保留
  - 词库扩容：新增八达岭长城、慕田峪长城、三潭印月、苏堤、楼外楼、青岛（栈桥/八大关/五四广场/崂山/青岛啤酒博物馆/奥帆中心）、自由活动、市区漫步等条目
  - 接入点：`TripVersionService.toResponse`（所有读路径，seed=tripId，不落库、读时生成）、`AlternativeService.replace`（换点后 seed=tripId）
  - 展示沿用现有三处：时间轴活动卡、地图侧栏、分享页（前端零改动）
  - 文件：`trip-service/.../service/{SloganService,TripVersionService,AlternativeService}.java`

### 验证方式与结果（2026-09-26，`slogan-check.js` 打 API 实测）

| 场景 | 结果 |
|------|------|
| T3 杭州两次请求 | 签名完全一致（`稳定性: PASS`）✅ |
| 两行程同景点 | 西湖「一半湖山一半城」vs「淡妆浓抹总相宜」，张生记「张生记，一城风味落座」vs「把这座城市吃个明白」（同景多签轮换）✅ |
| 词库命中 | 楼外楼→「一桌杭帮菜，半部西湖史」、八大关→「八大关的秋，落叶成毯」、青岛栈桥（模糊匹配）→「飞阁回澜，青岛的序章」✅ |
| 特征模板 | 老城巷子→「烟火气里的老城巷子」、沙滩→「沙滩，海风正好」、小鱼山公园→「小鱼山公园，方寸之间的雅致」、青岛老城区→「烟火气里的青岛老城区」✅ |
| 泛化替换 | 「游览西湖」「漫步」「观海景」「了解啤酒文化」等 LLM 泛化 notes 全部被景点专属签名替换 ✅ |

本轮无前端改动（签名沿用既有展示位），仅后端 `mvn -o package -DskipTests` + 重启 6 服务验证。

---


### 新功能 / 功能增强

- **A. 餐厅推荐增强（静态优先 + 在线补评分）**：
  - 新增 `RestaurantSearchService`：先按 POI 名称精确检索，失败再按坐标就近检索（`types=050000` + `citylimit`），统一 350ms 节流 + 结果缓存，评分 < 4.0 的餐厅过滤、无评分的保留
  - `TripPlanningAgent` 两处接入 `annotateMealRestaurants`（初版规划 + 重规划），并在 coordMap 预置餐厅坐标供离线兜底
  - `TripService` 将 `rating` / `cost` 从解析结果透传到活动持久化
  - 文件：`plan-service/.../RestaurantSearchService.java`、`plan-service/.../agent/TripPlanningAgent.java`、`trip-service/.../service/TripService.java`

- **B. 反馈重规划链路修复与增强（版本原地更新）**：
  - `InternalController` 新增 `GET /internal/trips/{tripId}/versions/{versionId}` 版本详情；`createVersion` 支持 `targetVersionId` 原地更新目标版本（更新状态/parent、删除旧活动行重插），不再重复建版
  - worker 新建 `TripServiceClient` 真实加载基础版本；`ReplanJobConsumer.parseFeedback` 规则化解析用户反馈（删除动词+活动名→`REMOVE`、「X 多待 N 分钟」→`MODIFY_DURATION`），空变更早退；`persistResultToTarget` 原地落库到目标版本
  - `IncrementalReplanner`：`REMOVE` 从变量集剔除真实生效；`MODIFY_DURATION` 落地新时长且**顺延最新结束时刻与下游活动时间窗**；`ADD` 结果合并重排序；城市校验优先取基础问题城市
  - `ResultPersistService` 写入真实 `poiAddress`、数值 `lat`/`lng`、评分/人均，活动行插入抽公共方法
  - 文件：`trip-service/.../controller/InternalController.java`、`planning-worker/.../consumer/ReplanJobConsumer.java`、`planning-worker/.../solver/IncrementalReplanner.java`、`planning-worker/.../service/{TripServiceClient,ResultPersistService,PlanningOrchestrator}.java`

- **C. 跨城污染治理（城市优先级链）**：
  - `CityOwnershipUtils.extractCity` **删除「默认北京」兜底**，识别失败返回空；城市优先级：表单 `city` > LLM 解析 `city` > 正则提取 > 空（`citySource: form/llm/regex/unknown`）
  - `PlanService.parseInput` 增加 `cityHint` 参数与 `summary`/`quote` 摘要；`TripService` 建行程/触发规划传递 city 并落库 `parsedInput`；`CityOwnershipUtils.filterActivitiesForCity` 过滤非目标城市活动；城市为空时路线引擎回退 `drive`
  - 文件：`plan-service/.../util/CityOwnershipUtils.java`、`plan-service/.../service/PlanService.java`、`trip-service/.../service/TripService.java`、`planning-worker/.../consumer/ReplanJobConsumer.java`

- **D. 解析摘要 / 评分 / 距离前端呈现**：
  - 新建 `AiParseSummaryCard.vue`（城市 chip、识别失败黄条、摘要、景点/用餐 chips、原文引用、原始描述折叠），接入详情页与规划页；`TripForm.vue` 新增「目的城市」输入
  - `ActivityCard` 展示 `★评分 / 人均` 与地址行；`TripMap`/`MapPanel` info 信息增加评分与地址；`types.ts` 扩展 `ParsedInput{city,summary,citySource,quote}`、`Activity{rating,cost}`、`CreateTripRequest{city}`；中英 i18n 新增 `tripCreate.cityLabel/cityPlaceholder`、`parseSummary.*`
  - 文件：`frontend-new/src/components/trip/AiParseSummaryCard.vue`、`TripForm.vue`、`views/{TripDetailPage,PlanningPage}.vue`、`components/{timeline/ActivityCard,map/TripMap,map/MapPanel}.vue`、`api/types.ts`、`i18n/{zh-CN,en-US}.json`

### 验证方式与结果（2026-09-26，全量 E2E `verify.js`）

| 类别 | 场景 | 结果 |
|------|------|------|
| C | T1 无城市词文本 | `city=""` `citySource=unknown`，北京系活动 0 ✅ |
| C | T2 表单 city=青岛（文本含北京） | `city=青岛` `citySource=form`，北京系活动 0 ✅ |
| C | T3 杭州 | `city=杭州` `source=form`，summary/quotes 齐全 ✅ |
| A | 午餐·楼外楼 | `rating=4.5 cost=104.00 addr=四季青街道之江路1078号…` lat/lng 正确 ✅ |
| A | 晚餐·张生记 | 评分缺失保留（AMap 杭州无该餐饮 POI，属数据缺口）✅ |
| B | 反馈「不去灵隐寺，西湖多待60分钟」 | 202 建目标版本、trip 回 `completed`、版本数 1→2、`灵隐寺残留=0`、西湖 `durationMin=120→180`、无坐标活动 0 ✅ |
| D | 前端资源 | `npm run build` 通过，robocopy 后 gateway 静态包含 `parseSummary/cityPlaceholder/人均/原始描述` 等新文案 ✅ |

部署链执行：`npm run build` → `robocopy frontend-new\dist gateway\src\main\resources\static /MIR` → `mvn -o package -DskipTests` → `restart-all.ps1`，6 服务端口 8081-8086 全部就绪、gateway 返回 200。

---


### 增强

- **登录 / 注册失败提示（修复见 `docs/BUGFIX.md` 同版本条目）**：
  - 表单级错误横幅：提交按钮上方显示后端错误文案（如「邮箱或密码错误」「邮箱已被注册」），并同步弹 Toast；不再出现「整页刷新把提示刷掉」或英文 `Network Error`
  - 字段级校验错误回填：后端 `error.details` 直接标红到对应输入框（邮箱格式、密码规则、两次密码不一致等）
  - 密码规则前置提示：注册页密码框下方常显规则（8 位以上、大小写+数字+特殊字符 `@$!%*?&`），前端校验与后端 `RegisterRequest` 完全一致；登录页不再用「至少6个字符」误拦（后端仅要求非空）
  - 输入即清除该字段错误与横幅，切「登录/注册」Tab 时重置

- **API 错误统一归一化**（`frontend-new/src/api/index.ts`）：
  - 新增 `ApiError`（`message` / `code` / `status` / `details`）+ `toApiError()`，所有请求失败（含网络异常、超时、无 body 的 4xx/5xx）统一转成中文可读错误
  - 认证类接口的 401 不再触发 Token 刷新与强制跳转；Token 刷新成功后排队请求正确放行重试
  - i18n 新增 `auth.passwordHint` / `auth.loginFailed` / `auth.registerFailed`（中英双语）

### 验证结果（2026-09-26）

| 验证项 | 结果 |
|--------|------|
| `npm run typecheck`（vue-tsc） | PASS（0 错误） |
| `npm run build` | PASS，2.41s，`assets/index-4MXxMLi4.js` |
| `robocopy dist → gateway/static /MIR` | PASS，exit=3 |
| `start-all.ps1 -Action restart -Build -NoBrowser` | PASS，6 服务全部 UP，网关 200 返回新 bundle |
| 注册成功 / 重复邮箱 / 弱密码 / 密码不一致 / 错误密码 / 正常登录 | PASS ×6（200 / 401 / 400 / 401 / 401 / 200） |

## [1.14.0] - 2026-09-25

### 新增

- **行程卡片封面图（联网搜索图片）**：首页「我的行程」与公开行程卡片的纯色渐变头图升级为按「城市 + 景点」联网检索到的真实图片，检索失败/加载失败时原样保留城市渐变底图。
  - 关键词由 `city + landmarks` 生成（如 `杭州 西湖 雷峰塔`），同一关键词全站只请求一次
  - 新增后端接口 `GET /api/trips/covers?kw=<关键词>` → `ApiResponse<CoverResponse>`（`{keyword,url,title,width,height,source}`，无结果时 `data` 为 `null`）

- **trip-service 封面图搜索服务**：
  - 新增 `controller/CoverController.java`、`service/CoverImageService.java`、`dto/response/CoverResponse.java`
  - 数据源：百度图片 `acjson` 接口（免 key、UTF-8/GBK 自适应解码），**优先选横版大图**（宽高比 ≥1.2、≥400×300）适配卡片比例
  - 缓存：Redis 成功结果 7 天、明确无结果 1 小时、反爬/网络抖动等临时失败 2 分钟（`trip:cover:<md5(kw)>`）；同关键词并发用 `CompletableFuture` 去重
  - 安全：关键词去控制字符 + 60 字上限；图片直链**域名白名单**（`*.baidu.com` / `*.bdimg.com` / `*.bdstatic.com`，仅 http/https）阻断 SSRF；外部请求 5s 连接 / 8s 总超时；任何异常降级为「无封面」
  - 接口对网关与 trip-service 两侧 `permitAll`（未登录的分享页同样能出封面）
  - `trip-service/application.yml` 增加 `logging.file.name: trip-service-app.log`（cmd 重定向缓冲导致 stdout 日志滞后，改为直接落盘便于排查）

- **前端封面图渲染**：
  - 新增 `composables/useTripCover.ts`：关键词生成 + 模块级缓存 + 并发去重 + 竞态令牌
  - `TripCard.vue` 封面区叠加 `<img>`（`object-cover` + 渐入 + `loading="lazy"` + `referrerpolicy="no-referrer"`），`@error` 回退渐变底图；渐变层与原有暗色遮罩层级保持不变
  - `api/trip.ts` 新增 `searchCover(kw)`；`types.ts` 新增 `CoverResponse`

### 设计要点 / 关键坑位

| 坑 | 结论 |
|----|------|
| Java HttpClient 请求百度图片接口返回 `Forbid spider access` | **必须带 `Accept-Language: zh-CN,zh;q=0.9`**（缺该头即判定爬虫）；HTTP/1.1 与 HTTP/2 均可 |
| 响应编码不固定 | 先按 `Content-Type` charset，再严格 UTF-8 解码，失败回落 **GBK**（用 `CodingErrorAction.REPORT` 探测，避免替换字符） |
| 结果中偶发 JSON 非法转义 `\'` 导致 Jackson 解析中断（如 `hangzhou`） | 先 `body.replace("\\'", "'")` 清洗；仍失败则**正则兜底**抽取 `middleURL/hoverURL/thumbURL` |
| 临时失败若写 1 小时失败缓存会毒化关键词 | 反爬/网络抖动写 **2 分钟**短缓存，仅「确定无结果」写 1 小时 |
| 运行时 Redis 是宿主机 `D:\Redis` 服务（db0），**不是** docker `trip-planner-redis` | 应用连 `localhost:6379` 命中本机服务；`spring.redis.*` 在 Boot 3 已不绑定，实际用默认 db0，排查时勿在 docker redis 里找 key |

### 验证结果（2026-09-25）

| 验证项 | 结果 | 说明 |
|--------|------|------|
| `npm run typecheck`（vue-tsc） | PASS | EXIT=0 |
| `npm run build` | PASS | 2.45s，`TripCard.vue…-D6FexXQk.js`、`trip-EK5TLvNr.js` |
| `robocopy dist → gateway/static /MIR` | PASS | exit=3，dist 与 static `index.html` 时间戳一致 18:20:58 |
| `mvn -o package -DskipTests` | PASS | MVN_EXIT=0（含 trip-service 新控制器/服务与 gateway 安全配置） |
| `restart-all.ps1` | PASS | auth/trip/plan/notification/gateway UP（worker DOWN 为已知遗留） |
| 网关 `/` | 200 | 引用 `assets/index-DjY8yiFn.js`，与构建产物一致 |
| 静态包内含新逻辑 | PASS | `trip-EK5TLvNr.js` 含 `/api/trips/covers`；TripCard chunk 含 `coverLoaded` |
| `GET /api/trips/covers`（经网关 8086） | PASS×7 | `杭州 西湖 雷峰塔` / `杭州西湖` / `西湖` / `灵隐寺` / `河坊街` / `成都 宽窄巷子` / `北京 故宫` 均返回 `img0-2.baidu.com` 直链 |
| 图片直链可用性 | PASS | `Referer: http://127.0.0.1:8086/` 抓取 → 200 `image/jpeg` 75KB |
| 缓存生效 | PASS | 二次请求日志 `封面图命中缓存 keyword=杭州 西湖 雷峰塔` |
| 服务日志 | PASS | `trip-service-app.log` 中 `封面图搜索成功 keyword=…, url=…`（成功/命中/失败三类均可追溯） |

---

## [1.13.0] - 2026-09-25

### 新增

- **点击规划地点 → 地图跳转定位节点**（行程详情页双向联动的反向链路）：
  - 现有链路为地图 → 时间线（`TripMap` 点 marker `emit('selectActivity')` → `TripDetailPage.scrollToActivity` 滚动高亮卡片），本次补齐 **时间线 → 地图**
  - 交互：点击活动卡片（或卡片右上角「在地图中查看」按钮）→ 地图平移并缩放至该节点（16 级）、marker 放大高亮、打开信息气泡、右侧 MapPanel 展开；移动端（<640px）自动弹出浮层地图；对比视图自动切回时间线视图以露出地图
  - 卡片当前聚焦态：`border-brand-400 + ring-2 ring-brand-500` 描边高亮（`active` prop）

### 涉及文件（均为前端）

| 文件 | 改动 |
|------|------|
| `frontend-new/src/components/map/TripMap.vue` | 新增 `focusActivity` prop、`focusOnMap()`、`panToCoord()`、`geocodeAndPan()`、focus watch、`initMap` 末尾补跳转；`fitMapView()` 与 `activities` watch 增加 `lastFocusAt` 1.5s 保护，防止跳转后被 `setFitView`/`setCenter` 覆盖；无坐标节点现场地理编码并回填 marker |
| `frontend-new/src/components/timeline/ActivityCard.vue` | 新增 `focus` emit、`active` prop、整卡点击、hover「在地图中查看」按钮（保留原交换按钮） |
| `frontend-new/src/components/timeline/DayTimeline.vue` | 新增 `focus` emit 透传、`activeSeq` prop（按 `activity.id ?? seq` 比对） |
| `frontend-new/src/views/TripDetailPage.vue` | `focusActivity` 状态 + `handleFocusActivity()`；`DayTimeline` 绑定 `:active-seq` / `@focus`；三处 `TripMap`（桌面右栏、移动浮层、全屏地图）统一绑定 `:focus-activity` |

### 设计要点

- 聚焦**不**反向 `emit('selectActivity')`，避免与地图→时间线链路互触发循环
- `lastFocusAt` 时间戳屏蔽 `fitMapView()` 与 `activities` watch 中的 `setCenter`，覆盖异步地理编码/路线渲染导致的视野重置
- 地图未挂载（移动端浮层未开、tab 未切到地图）时仅记录状态，`initMap` 完成后据 `props.focusActivity` 补执行跳转
- 无坐标节点走 `planApi.geocode` 现场解析，失败回落城市中心

### 验证结果（2026-09-25）

| 验证项 | 结果 | 说明 |
|--------|------|------|
| `npm run typecheck`（vue-tsc） | PASS | EXIT=0 |
| `npm run build` | PASS | vite 构建 2.32s，`TripDetailPage-BtmizeLl.js` 94.58 kB |
| `robocopy dist → gateway/static /MIR` | PASS | robocopy exit=3（已复制），assets 时间戳 17:53 |
| `mvn -o package -DskipTests` | PASS | MVN_EXIT=0（先杀 java 进程避免 jar 锁） |
| `restart-all.ps1` | PASS | auth/trip/plan/notification/gateway UP（planning-worker DOWN 为已知遗留） |
| 网关 `/` | 200 | 引用新资源 `assets/index-D6-JSnQt.js`，chunk 文件存在 |
| 新逻辑随包可见 | PASS | `TripDetailPage-BtmizeLl.js`（内联 TripMap/ActivityCard）含 `setZoomAndCenter`、`在地图中查看`、`点击在地图中定位`、`focusActivity` |
| 后端回归 | 未触发 | 本次纯前端改动，未触及 plan/trip 服务 |

---

## [1.12.1] - 2026-09-25

### 新增

- **活动频率选择器前端正式上线**：
  - 创建页「活动频率」三选一卡片（紧凑 8~10 小时/天·约 4~6 个景点 / 适中 6~8 小时/天·约 3~5 个景点 / 宽松 3~5 小时/天·约 2~3 个景点）随构建产物对外可见、可点选，选中值随 `CreateTripRequest.pace` 提交
  - 该 UI 于 1.12.0 已在源码完成（`TripForm.vue` + `i18n/zh-CN.json` + `i18n/en-US.json`），1.12.1 才进入部署产物

### 变更

- **前端构建产物同步流程固化**：
  - `frontend-new/dist` 与 `gateway/src/main/resources/static` 必须成对更新，缺一即出现“源码有、页面无”的旧包现象
  - 本次执行链：`npm run build`（vue-tsc + vite）→ `robocopy dist → gateway/src/main/resources/static /MIR` → `mvn -o package -DskipTests` → `restart-all.ps1`（gateway 从 jar 内 `classpath:/static` 出页面，必须重打包重启）

### 流程约束（写入 AGENTS.md §8.3）

- **此后所有功能变化一律当场写入版本文档**：功能新增/增强记入 `docs/CHANGELOG.md` 次版本号；Bug 修复另记 `docs/BUGFIX.md` 同一版本号；版本号按上文规则递增，条目追加在文件最上方

### 验证结果（2026-09-25）

| 验证项 | 结果 | 说明 |
|--------|------|------|
| `npm run build` | PASS | `vue-tsc --noEmit` + vite 构建成功，2.30s |
| 网关 `/` | 200 | 引用新资源 `assets/index-Cy0ib_yl.js`（旧包为 9:56 版本） |
| index chunk i18n | PASS | 含 `活动频率`、`8~10 小时/天` 文案 |
| `assets/TripCreatePage-CYzmv36z.js` | 200 | 含 `compact` / `moderate` / `relaxed` 三档与 `pace` 提交字段 |
| gateway static 同步 | PASS | `/MIR` 镜像后 `index.html` 与 `assets` 时间戳一致（17:27） |

---

## [1.12.0] - 2026-09-25

### 新增

- **活动频率（pace）三档**：
  - 档位定义 `plan-service/.../plan/constant/TripPace.java`：

    | 档位 | code | 每日游览时长 | 每日景点数 |
    |------|------|-------------|-----------|
    | 紧凑 | `compact` | 8~10 小时（4~6 景点） | 4~6 |
    | 适中 | `moderate` | 6~8 小时（3~5 景点） | 3~5 |
    | 宽松 | `relaxed` | 3~5 小时（2~3 景点） | 2~3 |

  - 口径：**游览时长不含用餐与交通**；未知值回落 `moderate`；每日 21:00 硬上限；小时为“约”（E2E 下限容差 −30 分钟、景点数上限容差 +2）
  - `TripPace.of(code)` / `getMinDailyActivities()`（= minVisits+2）/ `getHoursLabel()` / `promptLine()`

- **数据库与 trip-service**：
  - `init-sql/01_schema.sql` `trips` 增列 `pace VARCHAR(16) NOT NULL DEFAULT 'moderate'`（宿主机 3306 已执行 `ALTER TABLE trips ADD COLUMN pace`）
  - `Trip` / `CreateTripRequest` / `UpdateTripRequest` / `TripResponse` 增加 `pace`；`TripService.normalizePace()` 白名单归一，`createTrip` / `updateTrip` / `triggerPlanning` / `toResponse` 全链路透传
  - `AgentController` `/parse` `/plan-itinerary` 接收 `pace` 并写入日志（`收到解析请求: ..., pace=relaxed`）

- **plan-service 规划按档约束（`TripPlanningAgent`）**：
  - `parseInput` 增加 5 参重载（默认 `moderate`）；`buildParsePrompt(..., pace)` 注入「活动频率硬约束」段，规则 5 景点数改为 `minVisits+2 ~ min(maxVisits+3, 8)`，返回结果带 `pace`
  - `supplementPlacesFromPoi(..., pace)` 解析阶段补点目标按档：compact `min(8, max(6, d+3))`、moderate `min(8, max(5, d+3))`、relaxed `min(6, max(4, d+1))`
  - `planDetailedItinerary` 6/7 参委托 8 参 `(..., explicitCity, paceCode)`，主/回退两路径结果均带 `pace`
  - `buildItineraryPrompt(..., pace)` 注入节奏段（`minPerDay` / `minVisits` / `maxVisits` / `minTotal` 参数化）；`planSingleDay(..., pace)` 新增规则 10「节奏硬约束」
  - `ensureCompleteItinerary(..., pace)`：`minPerDay = pace.getMinDailyActivities()`，补齐条件加入 `visitMinutes < minHours*60` 与 `cursor < 21:00`；开头对**紧凑档正餐压缩到 60 分钟**腾时间

- **节奏缺口填充与预算裁剪**：
  - `fillPaceGaps` / `fillDayGaps` / `buildCityPool` / `pickUniquePlace` / `setDurationMinutes` / `freeWindows`：结构定稿后按档补每日游览时长与景点数，候选耗尽即停、不产占位名
  - **阶段一（插入）**：`pickUniquePlace` 先 `places` 后 `cityPool`，逐候选做 `samePlace` 校验并登记 `usedNames`；起点顺延量取上一活动真实 `travelTimeMin`（兜底 30 分钟），避免插入后被推过 21:00；景点数达 `maxVisits` 即停止插入
  - **阶段二（延展）**：窗口装不下新活动时，延长其前面的**游览**活动（预留真实路程 + 30 分钟起），不新增交通、不推后当天结束时间
  - `applyPaceBudget(activities, pace)`：**时长 + 景点数双上限**裁剪，从最靠后且非 `must` 的 visit 裁起，**绝不裁午晚餐**，直到 `≤ maxHours*60` 且 `≤ maxVisits`（不低于 `minVisits`）
  - 主/回退路径收口：`fillPaceGaps` → `applyPaceBudget` → 真实路网 → 人性化 → `fixTimeOverlaps` → **二次补时（最多 3 轮，`belowPaceFloor` 判停）** → **最终 `applyPaceBudget` 收口**

- **前端**：
  - `frontend-new/src/api/types.ts`：`Trip.pace` 必填、`CreateTripRequest.pace?`、`UpdateTripRequest.pace?`
  - `TripForm.vue`：默认 `moderate`，三选一卡片（图标 + 小时区间 + 景点数），payload 携带 `pace`，文案走 i18n
  - `i18n/zh-CN.json` / `en-US.json`：`tripCreate.pace.*`（label/hint/compact/moderate/relaxed 及 Hours/Visits）
  - `TripDetailPage.vue` `handleDuplicate` 补 `transportMode` + `pace`

- **验证脚本**：`e2e-pace.js`（三档各建一条 2 日成都行程，校验 `db.pace`、每日游览时长/景点数区间、占位名、午晚餐、相邻时间约束、≤21:00）；支持 `PACE=compact|moderate|relaxed` 单档运行

### 优化

- **`fixTimeOverlaps` 增加 `pullDayLeft()` 前移回收**：处理超 21:00 之前先按 `start_i = end_{i-1} + travel_{i-1}`（用餐不早于作息窗口 7:30/11:30/17:30、首活动不早于 08:00）整体前移当日活动，回收 LLM 留下的空隙，减少因顺延溢出而整条裁掉的活动
- **`NON_PLACE_PHRASES` 扩充**：新增「行程结束 / 结束行程 / 结束」，`结束(57)` 这类 LLM 收尾占位不再被计为游览活动虚增时长（由 `replaceNonPlaceVisits` 换成真实地点或剔除）
- 新增诊断日志：`活动频率预算 dayN: 游览 X 分钟 / Y 个景点, 上限 A 分钟 / B 个景点`、`dayN 缺口填充: 无可用插入窗，窗口=...`、`dayN 缺口延展: 「...」延长到 N 分钟`、`二次节奏补时: 每日游览 X -> Y 分钟`

### 验证结果（2026-09-25）

| 验证项 | 结果 | 说明 |
|--------|------|------|
| `e2e-pace.js`（三档全量） | PASS ×3 连续 3 轮 | 紧凑 7.6~8.3h、适中 6.0~6.7h、宽松 4.0~4.5h，景点数均落在各档区间，全部 ≤21:00、午晚餐齐全、时间约束 0 违例 |
| `e2e-dedupe.js` | PASS | 杭州 1 日 6 活动，无重复/无占位/无跨城 |
| `e2e-distance.js` | PASS | `RECALC_OK`，替换后邻接段全部重算 |
| `e2e-diversity.js` | PASS | 大理 4 日 5 类别、4 天午+晚齐全、0 占位 |
| `check-time.js` | FAILURES=1 | 失败项为 `e2e-distance.js` 故意把「龙井村」换成远端「千岛湖」造成的夹具数据，非回归 |
| `mvn -o package -DskipTests` | PASS | 后端全量编译打包通过 |
| `npm run typecheck` | PASS | 前端 `vue-tsc --noEmit` 通过 |

---

## [1.11.0] - 2026-09-25

### 新增

- **高德 POI 文本搜索接入（`PoiSearchService`）**：
  - 新增 `plan-service/src/main/java/com/tripplanner/plan/service/PoiSearchService.java`
  - `MapApiConfig` 新增 `amap.place-url`（`https://restapi.amap.com/v3/place/text`）与 `getAmapPlaceUrl()`
  - `plan-service/application.yml` amap 段新增 `place-url` 配置项
  - 并行分 8 类查询：博物馆/纪念馆、步行街、夜市、公园、历史街区、文化馆、美术馆、名人故居（`QueryPlan` 列表）
  - 每次查询 3s 超时（`QUERY_TIMEOUT`），4 线程守护线程池 `poiExecutor`
  - 城市中心 `≤20km` 半径过滤（`MAX_DISTANCE_KM`），过滤县郊 POI
  - POI 名称长度限制 2~20 字符，过滤噪声结果
  - 结果按城市缓存 30 分钟（`CACHE_TTL_MS`，`MAX_CACHE_SIZE=200`）
  - `durationOf(type)` 给出建议游览时长：博物馆 120 / 步行街 90 / 夜市 90 / 公园 60 / 其它 120

- **解析阶段地点多元化补充**：
  - `TripPlanningAgent.supplementPlacesFromPoi()` + `addIfAbsent()`：解析结果不足目标数量时，按 `museum > shopping > park > temple > scenic > other` 优先级补入真实地点
  - 目标数量 `target = min(8, max(5, totalDays + 3))`，按日期跨度自适应
  - 补充后仍走 `filterPlacesByCity` + `dedupePlaces`，日志输出 `POI 补充后: N 景点 (补前 M), 新增: [...]`

- **规划兜底候选池注入 POI**：
  - `ensureCompleteItinerary()`：静态城市池不足 12 条时注入 `searchCityDiverse(city, 14)`，日志 `完整性兜底城市候选池: N 静态 + POI 补充后 M 条`
  - `planSingleDay()`：`placesInfo` 剩余不足 3 时注入 `searchCityDiverse(city, 8)`（排除已用名称）

- **非地点占位活动替换**：
  - 新增 `replaceNonPlaceVisits()` / `isNonPlaceVisit()` / `NON_PLACE_PHRASES`
  - 命中「返回酒店 / 返程 / 去机场 / 休息 / 自由活动 / 市区漫步 / 待定景点 / `(n-m)` 后缀」等占位文本的 visit 活动，替换为候选池中未使用的地点；无候选则剔除
  - 主路径与回退路径（`sanitizeActivityNames` 之后）均已接入

- **景点替换后按真实路程顺延**：
  - `trip-service` `AlternativeService.replaceActivity()` 新增步骤 `resequenceDayByTravel()`，在 `recomputeAdjacentTravel()` 之后重排同天后续活动的 `scheduled_start` / `scheduled_end`
  - 配套静态助手 `firstNonBlank` / `numToInt` / `parseClock` / `clock`

- **回归验证脚本（仓库根目录）**：
  - `e2e-dedupe.js`：杭州一日行程，校验无重复、无占位、无跨城、必备餐厅存在
  - `e2e-distance.js`：校验真实距离矩阵 + 替换后邻接路段重算（`RECALC_OK`）
  - `e2e-diversity.js`：大理 4 日行程，校验类别多样性、每餐次、时间约束、21:00 收口
  - `check-time.js`：扫描近 2 小时 `trip_versions`，批量校验占位名/餐次/时间/21:00
  - `showtrip.js <tripId>`：打印指定行程的活动明细

### 优化

- **城市景点池扩容**：
  - `TripPlanningAgent.CITY_ATTRACTIONS` 由 5 城扩至 **19 城**（北京/上海/杭州/成都/西安/大理/丽江/三亚/厦门/重庆/苏州/南京/广州/长沙/武汉/哈尔滨/青岛/昆明/洛阳），各城补入博物馆、商圈、公园类地点
  - `CITY_RESTAURANTS`：大理扩至 8 家、丽江 6 家
  - `AlternativeService.CITY_ATTRACTIONS`（trip-service，16 城）：苏州、重庆、厦门、三亚、大理、丽江、武汉、哈尔滨补入 museum 类型条目及购物点

- **提示词多元化约束**：
  - `buildParsePrompt` 规则 5：5~8 个真实地点、至少 1 个人文/文化类、至少 1 个商圈/夜市/步行街类、禁止占位名
  - `planSingleDay` 规则 5：地点必须是具体真实地名，禁止「自由活动」「市区漫步」
  - `buildItineraryPrompt` 规则 5：地点不足时用真实地名补齐，`name` 必须是具体真实地点

- **内置餐厅坐标优先于高德 API**：
  - `resolveNodeCoord()` 先查 `lookupRestaurantCoord()`（手工校准坐标），命中即返回，不再走 API 泛匹配
  - 新增 `stripPlaceSuffix()`：去掉名称尾部城市消歧括号，`南京大牌档(杭州)` → `南京大牌档`
  - 城市解析 API 调用改用 `stripPlaceSuffix(geoName)`

- **POI 半径阈值收紧**：`MAX_DISTANCE_KM` 由 35km 调整为 20km，剔除县城 POI（如「宾川中心1号商业步行街」）

### 变更

- 距离矩阵节点上限维持 `target = min(8, max(5, totalDays + 3))`
- 后处理链顺序固定为：`sanitizeActivityNames` → `replaceNonPlaceVisits` → 城市过滤 → `dedupeVisitActivities` → 归一化 → `correctActivitiesWithRealData` → `fixTimeOverlaps`（**始终为最后一步**），主路径与回退路径一致

### 验证结果（2026-09-25）

| 验证项 | 结果 | 说明 |
|--------|------|------|
| `e2e-dedupe.js` | PASS | 杭州 1 日 5 活动，无重复/无占位/无跨城 |
| `e2e-distance.js` | PASS | `RECALC_OK`，替换灵隐寺→雷峰塔后邻接段全部重算 |
| 大理 4 日行程 | PASS | 21 活动，5 个类别（scenic/temple/museum/shopping/park），4 天午+晚齐全，0 占位，全部满足 `start ≥ prevEnd + travel`，全部 ≤21:00 |
| 时间约束 SQL 巡检 | PASS | 近期行程版本全部满足时间与餐次约束 |

- 规划耗时基线：1 日行程 ~40s；4 日行程 ~130-158s（瓶颈为单次主 LLM 调用 ~118s，POI 检索 ~0.8s，距离矩阵 ~3s）

---

## 后续计划

- [ ] `InlinePlanningService`（trip-service 故障兜底）城市池补入 museum 类条目
- [ ] `RouteService` 偶发 `高德公交规划失败: Index 0 out of bounds for length 0`（已有驾车兜底，待根治）
- [ ] 天气 API 集成，用于户外活动推荐
- [ ] 用户偏好学习，基于规划历史
- [ ] rawInput 天数与前端日期区间不一致时的确认交互
