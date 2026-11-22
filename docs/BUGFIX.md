# Bug 修复日志

TripForge 的所有 Bug 修复都会记录在此文件中。

**重要：每次 Bug 修复都必须在此文件中记录，包含问题描述、原因分析、修复方案、验证方式。新记录追加在最上方，格式为 `## [版本号] - YYYY-MM-DD`。**

**版本号规则**：与 `docs/CHANGELOG.md` 使用同一版本序列（基线 1.11.0，功能新增 → 次版本 +1，修复/部署类 → 修订号 +1）。同一版本的修复与功能条目版本号保持一致，便于对齐查阅。

> **基线说明**：本文件于 2026-09-25 重置，此前的历史修复记录已按要求舍弃，不作为追溯依据。
> 当前基线版本为 **1.11.0**，其后所有修复以此为起点递增。

---

## [1.57.1] - 2026-11-22

### 修复：API 超时散落在各调用点，规划超时提示未识别 ApiError.code

**问题描述**

超时值此前直接写在各 API 调用处（30s / 60s / 300s 混用），新增接口容易漏配；
`TripCreatePage` 判断规划超时只看错误消息里是否含 `timeout`，而 `ApiError` 的中文消息是
「请求超时，请重试」，导致超时被当成普通失败提示。

**修复**

- 新增 `frontend-new/src/api/timeouts.ts`，集中定义 `default=30s`、`clarify=60s`、
  `planning=300s`、`chat=120s`，并在 `index.ts` / `plan.ts` / `trip.ts` 统一引用。
- 行程助手对话类接口从 300s 收敛到 120s（后端 LLM 30s×2 + 工具 8s 已留足余量）。
- `TripCreatePage` 改用 `error.code === 'TIMEOUT'` 或中文「超时」判断，正确显示规划超时提示。

**验证**

| 验证项 | 结果 |
|--------|------|
| 前端类型检查 + 构建 | `npm run build` 通过（300 modules） |
| 静态资源同步 | `robocopy frontend-new\dist gateway\src\main\resources\static /MIR` 完成 |
| 后端打包 | `mvn -o package -DskipTests` 8 模块 BUILD SUCCESS |
| 健康 | 8081–8086 全部 UP |
| 产物核对 | index bundle 内含 `default:3e4, clarify:6e4, planning:3e5, chat:12e4` |

---

## [1.56.4] - 2026-11-22

### 修复：代码规范禁止项没有 CI 卡点，且通知服务主代码存在 unchecked 转换

**问题描述**

`AGENTS.md` 禁止 `System.out.println`、`@SuppressWarnings`、`Thread.sleep()`，
但仓库中主代码仍有少量违规，且没有自动化检查；规范只停留在文档层。

**修复**

- `PlanningEventConsumer` 去掉 2 处 `@SuppressWarnings("unchecked")`，改用
  `asStringKeyedMap` 做安全的 Map 转换，行为保持不变。
- 新增 `scripts/check-forbidden-patterns.ps1`：扫描所有 `src/main/java` 的禁止模式，
  采用棘轮基线策略——存量写入 `scripts/forbidden-patterns-baseline.txt`，新增违规即失败。
- 新增 `.github/workflows/quality-gate.yml`，在 push/PR 时运行该门禁。

**验证**

| 验证项 | 结果 |
|--------|------|
| 禁止模式门禁 | `forbidden-patterns-ok baseline=27 current=27` |
| notification-service 定向测试 | 83 项，0 失败 / 0 错误 |
| 打包 | 8 模块 BUILD SUCCESS（沿用上一轮产物，未改前端） |

---

## [1.56.3] - 2026-11-22

### 修复：Gateway 测试依赖真实下游，必须先停服才能跑全量测试

**问题描述**

`ActuatorSecurityTest` 与 `RateLimiterMountTest` 用 `@SpringBootTest` 启动完整网关，
请求会按真实路由转发到 `localhost:8081~8085`。若这些服务处于启动状态，下游返回的
401/403 会覆盖测试断言（例如 `businessEndpoints_shouldBeUnchanged` 与
`limiterFailure_shouldFailOpen`），导致必须先执行 `start-all.ps1 -Action stop` 才能跑全量测试。

**原因**

网关路由目标在 `RouteConfig` 中硬编码为 localhost 端口，测试没有替换下游目标。

**修复**

- `RouteConfig` 的 5 个下游地址改为 `gateway.downstream.{trip,auth,plan,notification,ws}.url`
  注入，默认值仍为原有 localhost 端口，生产行为不变。
- 新增测试替身 `StubDownstreamServers`：在随机端口启动只返回 200 的 JDK HttpServer，
  两个测试类通过 `@DynamicPropertySource` 把路由指向它，请求在进程内闭环。

**验证**

| 验证项 | 结果 |
|--------|------|
| Gateway 定向测试（服务全部 UP 时） | `.\mvnw.cmd -o -pl gateway test`：107 项，0 失败 / 0 错误 |
| 全仓测试（服务全部 UP 时） | `.\mvnw.cmd -o test`：BUILD SUCCESS，1347 项，0 失败 / 0 错误 / 3 跳过 |
| 打包 | `.\mvnw.cmd -o package -DskipTests`：8 模块 BUILD SUCCESS |
| 健康 | 8081–8086 全部 UP |

---

## [1.56.2] - 2026-11-22

### 修复：`/api/agent/clarify` 前端 30s 超时早于后端 60s 预算

**问题描述**：提交规划前调用澄清接口时，前端全局 Axios 默认 30s 超时，后端配置 60s。
实测一次澄清耗时 30.68s，前端报 `ApiError: 请求超时，请重试` 并降级为直接规划，
但后端仍继续执行 LLM + 高德 POI 调用；用户既看到误导性错误文案，后端也白跑。

**原因**：前后端超时预算没有对齐，且降级提示沿用了「请求超时，请重试」这种致命错误文案。

**修复**：
- 后端 `plan.clarify.timeout-seconds` 由 60s 收敛到 45s。
- 前端 `planApi.clarify` 单独设置 60s 超时，保留 15s 网络/排队余量。
- 超时降级改为 info 提示「智能挑选超时，已按原需求继续规划」，中英文案同步。

**验证**：`npm run build` 通过；全仓测试 1347 项，0 失败 / 0 错误 / 1 跳过；
打包 BUILD SUCCESS；8081–8086 全部 UP；冒烟 `/api/agent/clarify` 耗时 40.8s，
success=true，candidates=4，未再触发前端超时。

---

## [1.56.1] - 2026-10-23

### 修复：从介绍页登录后被带入新建规划页

介绍页未登录主 CTA 原先把 `/trips/create` 预置为登录 redirect 目标，导致登录后直接进入新建规划页。
现改为跳 `/login`，登录成功由 `AuthPage` 默认进入 `/dashboard`。

**验证**：构建产物中未登录分支为 `push("/login")`，已无 `push("/trips/create")`；打包与 6/6 UP。

---

## [1.56.0] - 2026-10-23

### 修复：MCP `isError=true` 被工具层当成成功 observation

`AmapMcpService.callTool` 原先返回「工具返回错误: ...」，`McpAgentTool` 只识别「错误」/「Error」前缀，
导致 `isError=true` 被当成成功 observation。现统一补 `错误：` 前缀，并把空成功结果改为
`错误：工具没有返回内容`；`McpAgentTool` 正确返回 `MCP_ERROR` / `MCP_EMPTY`。
新增 `McpAgentToolTest` 与 `AmapMcpServiceTest` 的 `isError` 用例。

**验证**：定向 39 项、Plan Service 382 项、全仓 1355 项通过；打包与 6/6 UP；天气与 ReAct 冒烟通过。

---

## [1.53.0] - 2026-10-20

### 修复：公开列表泄露原始输入与分享凭据；分享密码无强度与防爆破限制

公开列表 `/api/trips/public` 原先返回 `rawInput`、`parsedInput`、`preferences`、`shareToken`；
分享密码没有强度要求，也没有尝试次数限制。本轮把公开响应改为摘要 `summary`，
新增密码强度策略与 token+IP / token 两级爆破锁定，并把 `ClientIpResolver` 上移 common-module 统一口径。

**验证**：全仓测试通过；密码强度/爆破锁定单测通过；前端分享页与分享弹窗回归通过。

---

## [1.52.0] - 2026-10-20

### 修复：密码分享被公开面绕过；撤销后链接仍可访问；分享配置外泄；公开页被 401 轮询踢回登录

**问题描述**

1. 设了访问密码的分享仍被写入 `is_public=true`；任何人都能通过公开列表或
   `GET /api/trips/{id}` 直接看到完整行程，密码形同虚设。
2. `DELETE /api/trips/{id}/share` 返回成功，但旧 `/s/{token}` 链接仍能打开。
3. 分享链接由后端写死为 `https://tripplanner.example.com/shared/{token}`，
   本机复制后打不开；前端也没有按当前站点生成链接。
4. 行程详情、公开列表、分享页及 JSON/模板导出会带出
   `preferences.shareConfig`，其中包含密码哈希和 `allowExport` 等内部配置。
5. 未登录用户打开 `/` 或 `/explore` 时，导航栏仍挂载 `NotificationBell`；
   轮询 `/api/notifications/unread` 得到 401 后，全局拦截器把公开页重定向到登录页。
6. 分享页拿到错误后读的是 `error.response.status`，而项目 API 客户端已归一化为
   `ApiError.status`，导致密码错误时无法正确进入「重新输入密码」状态。
7. 用户登出后，吊销名单命中时抛普通 `JwtException`，网关映射成 500 而不是 401。

**原因分析**

1. `TripShareService.createShare` 无条件 `trip.setIsPublic(true)`；读取侧只判断
   `isPublic`，没有把「存在访问密码」纳入公开可读条件。
2. `revokeShare` 用 `updateById` 把 `shareToken` 设为 null；MyBatis-Plus 默认忽略
   null 字段，生成的 UPDATE 里根本没有 `share_token=NULL`。同时
   `findByShareToken` 原先要求 `is_public=true`，改为只查 token 后这个历史 bug 才暴露。
3. `shareUrl` 的基础地址是硬编码示例域名；前端直接使用后端返回的 `shareUrl`。
4. `TripService.toResponse`、`TripExportService` 直接反序列化整个 `preferences`。
5. `NotificationBell` 没有登录态守卫，公开页也会发起需要认证的轮询。
6. `statusOf` 只兼容原始 axios 错误结构，未兼容项目自定义 `ApiError`。
7. Spring Security 的 `JwtReactiveAuthenticationManager` 只把 `BadJwtException`
   映射为 401，其他 `JwtException` 会落到 500。

**修复方案**

- `createShare`：有密码时强制 `isPublic=false`；无密码时才允许公开；
  密码写入 BCrypt，`allowExport` 未传时默认 `true`。
- 读取侧新增 `TripShareService.isPasswordProtected`：`TripService.getTrip`、
  `TripAccessProvider`、`TripExportService` 均使用
  `isPublic && !isPasswordProtected` 作为公开可读条件；公开列表/搜索/计数 SQL
  用 `JSON_TYPE`/`JSON_UNQUOTE` 排除 `shareConfig.password` 非空的数据。
- `validateShareAccess` 只认 `shareToken`，不要求 `isPublic`；旧明文密码校验成功后
  自动升级 BCrypt；过期/解析失败继续 fail-closed。
- `revokeShare` 改用显式 `UpdateWrapper`，同时清空 `share_token`、置
  `is_public=false` 并删除 `shareConfig`。
- `TripService`/`TripExportService` 统一移除 `preferences.shareConfig`；
  非属主导出增加 `allowExport` 与密码保护检查。
- `share.base-url` 默认改为 `http://localhost:8086`；前端分享链接以
  `window.location.origin + '/s/' + shareToken` 生成。
- `AppNavbar` 仅在 `authStore.isLoggedIn` 时挂载通知铃铛；分享页 `statusOf`
  同时兼容 `ApiError.status` 与原生 axios `response.status`。
- 吊销与代次校验统一改抛 `BadJwtException`，确保网关返回 401。

**涉及文件**：`trip-service/.../service/TripShareService.java`、
`trip-service/.../service/TripService.java`、`trip-service/.../service/TripExportService.java`、
`trip-service/.../security/TripAccessProvider.java`、
`trip-service/.../repository/TripRepository.java`、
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
| 定向单测（share/export/access provider/token delegation/revocation） | 全部通过 |
| `trip-service` 全量测试 | **309/309 通过** |
| `gateway` 全量测试（停服运行） | **107/107 通过**，BUILD SUCCESS |
| API E2E `p0-share-e2e.ps1` | **43/43 通过，0 失败** |
| 浏览器 E2E | **9/9 通过**：匿名公开页不跳登录、0 次通知请求；密码提示/错误/解锁；私密标签 |
| 分享弹窗 | 复制链接为 `http://localhost:8086/s/{token}`，非旧域名 |
| 数据库抽查 | 密码字段 BCrypt；属主详情无 `shareConfig`；撤销后 `share_token=NULL`、`is_public=0`、`shareConfig` 清除 |
| 运行态复测 | 撤销前分享 200，撤销后分享页/分享信息均 404；登出后旧 access token 401 而非 500 |
| 重启后 health | 8081–8086 全部 UP |

> 环境注意：`gateway` 全量测试若在 8081–8086 运行时执行，`ActuatorSecurityTest` 与
> `RateLimiterMountTest` 会收到真实下游的 401/403，出现两条环境性失败；先停服再跑即可。
> 本次已先 `start-all.ps1 -Action stop`，全量通过后再重启。

---

## [1.51.0] - 2026-10-19

### 修复：整天平移被「补」成单景点平移（历史补名 + LLM 幻觉目标）

**问题描述**

v1.51.0 冒烟时发现「把第二天整体推迟半小时」不会整天平移：

1. 带历史对话时，解析结果被补出一个景点名（「西湖」）——整天范围退化成
   「只把西湖提前/推迟」，其余活动留在原地；
2. LLM 抖动时还会填入原话里根本没提的景点名（实测「杭州动物园」），并在真实行程上
   执行（v12），一次整天平移被悄悄缩成单点平移（该次已用「撤销上一步」恢复）。

两句解析都「成功」且动作是 shift——没有任何报错，错误是静默发生的，这正是最危险的形态。

**原因分析**

1. `EditIntentRules.resolveAnaphora` 只对 retime 排除了「整天意图不补名」
   （`wholeDayRetime`）；shift 的整天形态（targetName 为空 + day 已定 =
   意图已完整）没有排除，被当成「没写名字」从历史里补上一个景点。
2. `IntentParserService` 的 shift 守卫只拦「动作判错」（shift 被 LLM 判成 retime），
   没有拦「动作对但目标编造」；`hallucinatedNameOnRequest` 只覆盖 add/replace 的
   newName，且判据是「名字是否在行程里」——填一个行程里真实存在的景点永远能过。

**修复方案**

- `EditIntentRules.resolveAnaphora`：`wholeDayRetime` 推广为 `wholeScopeIntent`
  —— retime/shift 且 target 为空、意图已完整时不补名（整天范围是完整意图，
  缺的是「没名字」而不是「名字是代词」）。
- `IntentParserService` 新增 `shiftTargetNotInRaw` 守卫：原话是 shift 句、且 LLM 给的
  targetName 不是用户原话里的词时弃用 LLM，退回规则兜底（规则能从原话稳定得出
  整天/单点范围）。

**验证方式与结果**

| 验证项 | 结果 |
|--------|------|
| 单测 `EditIntentAnaphoraTest` TC-18（带历史也不补名）、`IntentParserServiceTest` TC-20/21（拒绝编造目标 / 原话点名不误伤） | 63/63 通过（含 plan 三测试类） |
| 后端全仓 `mvn -o test`（停服运行） | **1265/1265 通过**，BUILD SUCCESS |
| 运行态复测（修复后重启，同句、同历史、同活动） | v14：summary「把第 2 天的安排推迟了 30 分钟」，第二天全天 +30、第一天不变 |

---

## [1.50.1] - 2026-10-19

### 数据修复：把被误替换破坏的真实行程恢复为 v17

**问题描述**

用户真实行程「我想去北京 想去看一看历史文化」
（`6993a60877134997ab6c36f92e921439`）的当前版本被旧逻辑写坏：
发「请你帮我交换颐和园和国家博物馆的位置」后，v18 里颐和园被替换成重复的
国家博物馆；v17 仍完好（颐和园 + 天安门）。

**修复方案**

将 `trips.current_version_id` 从 v18（`2afab4ef…`）指回 v17
（`2b20d82e…`）。历史版本全部保留，不删除任何数据，用户可在版本列表里回看 v18。

**验证方式与结果**

| 验证项 | 结果 |
|--------|------|
| `trips.current_version_id` | 已更新为 `2b20d82eb7f74d28aad8a067bdf3a265`（v17） |
| v17 活动抽查 | 颐和园、天安门均在，未被替换 |
| v18 历史 | 保留可查，未删除 |

---

## [1.50.0] - 2026-10-19

### 修复：助手新增活动不显示时间区间；「交换两个景点位置」被误判成 replace 并破坏行程

**问题描述**

1. 通过 agent 新增的活动在时间线上没有「几点到几点」：只有开始时间，没有结束时间。
2. 发「请你帮我交换颐和园和国家博物馆的位置」，助手无法完成，反而把颐和园替换成了
   国家博物馆的重复副本（用户真实行程 v18 被破坏）。
3. 修复 swap 后冒烟又暴露第三处：交换后景点顺序变了，但时间没跟着位置走 —— 真实版本
   JSON 里 `scheduledStart`（camelCase + ISO）与 `scheduled_start`（snake + HH:mm）
   两份并存，改稿链路只改后者，前端读前者，于是看起来"没变"。

**原因分析**

1. `addByCommand` 只写 `scheduled_start`；`resequenceDayByTravel` 只在起点被顺延时补
   `end`。新活动落在空档里、起点没被顺延，就永远没有 `end`，而前端 `ActivityCard`
   的 `timeRange` 需要 start + end 齐才渲染。
2. 全链路没有 swap 动作，LLM 把「交换位置」归到最接近的 `replace`；replace 的语义是
   "用一个景点换掉另一个"，落地后自然出现重复景点。缺一道"原文说交换就不能按替换处理"
   的守卫。
3. planner 输出用 camelCase + ISO datetime，命令层统一读写 snake_case + `HH:mm`；
   前端 `activity.ts` 的 `FIELD_MAP` 只在 camel 缺失时才用 snake 补，因此写 snake 对
   渲染完全无效。另外 `parseClock` 用 `LocalTime.parse` 解析 ISO 串必然失败。

**修复方案**

1. `addByCommand` 落位后按最终 start + duration 补 `scheduled_end`，并同时写 camelCase
   （`scheduledStart/End`、`durationMin`）：真实数据用 camel、旧代码/诊断按 snake 读，
   只写一套会让新活动在另一半链路里"没有时间"。
2. 解析侧新增 swap 动作与 `ACTION_NOISE`/同名守卫；`IntentParserService` 增加
   `swapMisreadAsReplace`：LLM 返回 replace 且原文含「互换/交换/对调/调换」时弃用 LLM
   结果走规则。落地侧 `swapByCommand` 只交换顺序与天次，景点一个不多一个不少。
3. `AlternativeService` 引入 `readStart/readEnd/putStart/putEnd/putLeg` 双口径读写：
   camelCase 优先、按活动已有字段与格式回写；`parseClock` 截取 `T` 后时分秒支持 ISO；
   跨天交换时 ISO 日期跟着天走；`applyLeg` 只更新已有口径，不制造双份字段。
   `DayFitRules`/`DayLoadRules` 同步改为 camelCase 优先 + ISO 感知。

**验证方式与结果**

| 验证项 | 结果 |
|--------|------|
| `SwapPlacementTest`（含「不产生 snake/camel 双份」用例） | **5/5 通过** |
| `AddFitPlacementTest`（含 end 断言） | **4/4 通过** |
| trip-service 全量 | **278/278 通过** |
| plan-service 全量 | **330/330 通过** |
| 后端全仓 `mvn -o test` | **全部通过** |
| 运行态冒烟：交换西湖/灵隐寺 | v6 顺序与时间一致（09:00 / 11:31 / 13:31），仅 camelCase 一套字段 |
| 运行态冒烟：新增杭州动物园（camel 双写后复测） | v9 第 2 天 18:30–20:00，camel/snake 两套 start/end 齐全，`durationMin=90` |

**涉及文件**：`trip-service/.../service/AlternativeService.java`、
`plan-service/.../agent/edit/EditIntentRules.java`、
`plan-service/.../agent/edit/IntentParserService.java`、
`common-module/.../util/DayFitRules.java`、`common-module/.../util/DayLoadRules.java`。

---

## [1.49.0] - 2026-10-19

### 修复：版本对比提问被 LLM 误判绕开技能；路线部分估算文案过笼统

**问题描述**

1. 新增「行程助手版本对比」后，运行态发「对比最近两个版本」不一定走本地技能：
   意图解析（LLM）把它判成 `diagnose`，先答了「哪天最空」，技能根本没轮到。
2. 两地交通查询「从西湖到灵隐寺怎么走」：部分方式（如骑行）回退估算时，回复开头
   统一写「地图服务暂时不可用，以下是估算」，把「只有一种方式估算」说成全部不可用。

**原因分析**

1. 分流顺序是「先 LLM 解析意图，action=null 才试技能」。版本对比、交通耗时这类问题
   本来就带问句特征，容易被 LLM 归到 diagnose/chat；一旦解析出非空 action，技能被跳过。
2. `routeReply` 只在「全部方式都估算」时走兜底文案，部分估算与全部估算共用了同一句
   header；此前没有「部分失败」的中间态。

**修复方案**

1. `TripChatService.send` 改为本地技能优先：落库用户消息后先 `tryAnswer`，命中直接落
   `applied=false` 的 insight 轮；未命中再走 `parseEditIntent`（并删除 action=null 分支里
   的重复技能调用）。补 `insightWinsOverMisclassifiedIntent` 用例：LLM 判 diagnose 时
   仍由技能回答、不得调用 parseEditIntent/applyEditIntent。
2. `routeReply` 计算 `allModesEstimated`；全部估算沿用旧文案，部分估算改为
   「部分方式地图服务不可用，已标注估算」。补 `pointToPointPartiallyEstimated` 用例。

**验证方式与结果**

| 验证项 | 结果 |
|--------|------|
| 定向测试（AssistantInsightServiceTest / TripChatChatTest） | **通过**（技能 9/9） |
| 后端全仓 `mvn -o test`（7 模块，停服运行） | **1217/1217 通过** |
| `node scripts/verify-assistant-insights.mjs`（含分流顺序断言） | **14/14 通过** |
| 运行态冒烟 | 「对比最近两个版本」→ `kind=version_compare`（技能命中）；路线回复出现「部分方式地图服务不可用，已标注估算」 |

**涉及文件**：`trip-service/.../service/TripChatService.java`、
`trip-service/.../service/AssistantInsightService.java`、
`trip-service/src/test/.../TripChatChatTest.java`、
`trip-service/src/test/.../AssistantInsightServiceTest.java`、
`scripts/verify-assistant-insights.mjs`。

---

## [1.48.1] - 2026-10-19

### 修复：助手新增的景点在行程里显示到当天末尾（时间顺序错乱）

**问题描述**

通过行程助手加景点后，新活动虽然被放进了当天的时间空档（服务端活动列表位置正确），
但行程详情页的时间线把它显示在当天最后，出现「18:00 后面跟着 10:30」这类错乱。

**原因分析**

前端按 `seq` 渲染（`TripDetailPage.activities` 与 `sortDayItems` 均以 seq 为主键）。
`addByCommand` 给新活动写的是 `maxSeq(activities) + 1` —— 只在「接末尾」时正确；
v1.48.0 支持插入当天中间后，新活动仍带着全表最大 seq，展示排序自然落到当天最后。
服务端列表顺序与前端 seq 自此分叉：列表对、seq 错。

**修复方案**

- 新增 `resequenceSeq`：插入并按真实路程顺延后，按当前列表顺序把 seq 全局重排为 1..N。
- 新活动 seq 先置 0，统一由重排赋值；删除不再使用的 `maxSeq`。
- 不改前端：修复后列表顺序与 seq 一致，与拖拽落库口径（`reorderActivities` 全局 1..N）统一。

**验证方式与结果**

| 验证项 | 结果 |
|--------|------|
| 回归用例（TC-01 断言 seq 跟随落位） | 修复前 **红**：`[1,3,2]` → 修复后 **绿**：`[1,2,3]` |
| 定向测试（8 个相关测试类） | **49/49 通过** |
| `node scripts/verify-day-fit.mjs`（新增 seq 重排契约） | **20/20 通过** |
| 后端全仓 `mvn -o test`（7 模块，停服运行） | **1206/1206 通过** |
| 重新打包 + 启动 | BUILD SUCCESS；6 服务 health 全 UP |

说明：全仓测试需在停服状态运行 —— gateway 的两条用例会把请求真实转发到 downstream，
服务在线时测试用的假 token 会被 trip-service 返回 403（既有测试的环境依赖，与本修复无关）。

**涉及文件**：`trip-service/.../service/AlternativeService.java`、
`trip-service/src/test/.../AddFitPlacementTest.java`、`scripts/verify-day-fit.mjs`。

---

## [1.48.0] - 2026-10-19

### 修复：点选推荐的回复重复告知落点；verify-chat-edit 契约未跟随 1.47.0 写法

**问题描述**

1. v1.48.0 落地摘要开始自带「放在第 N 天 HH:mm」。对话点选后的 `replyAfterPick` 仍按旧文案
   追加「，加在了第 N 天（这天安排最松）」，回复会变成「…放在第 2 天 14:30，加在了第 2 天…」。
2. `scripts/verify-chat-edit.mjs` 的 TaskScope 断言只认 `onUnmounted(() => scope.dispose())`
   单行写法；1.47.0 为移除 Esc 监听把清理包进了块体，脚本因此误报「卸载时没有释放作用域」。

**原因分析**

1. 摘要格式变更后，回复拼装逻辑仍是「无条件追加落点」。
2. 契约脚本与实现同步演进时漏更新；清理意图（卸载即 dispose）未变。

**修复方案**

- `replyAfterPick`：先判断 `base.contains(dayMark)` —— 已带落点只补「（这天安排最松）。」，
  否则保留原「，加在了第 N 天（这天安排最松）。」文案。
- `verify-chat-edit.mjs`：断言放宽为 `onUnmounted(() => {? scope.dispose()`，同时仍要求
  注册与清理成对出现（不放宽意图，只兼容块体写法）。

**验证方式**

- `TripChatChatTest` TC-07 断言点选回复含「第 1 天」，10 用例全绿；`TripChatFitDecisionTest`
  8 用例全绿；定向 49/49、全仓 1206/1206。
- `verify-chat-edit.mjs` 13/13 通过；`verify-chat.mjs` 14/14、`verify-chat-scroll.mjs` 11/11
  无回归。

---

## [1.47.0] - 2026-10-18

### 修复：行程助手抽屉打开后停在历史顶部，看不到最新消息

**问题描述**

行程详情页点开「行程助手」悬浮按钮后，消息列表停在最早的历史记录（顶部），
要看最新对话必须手动滚到底 —— 与用户期望「每次都可以直接跳转到上次的聊天位置」相反。

**原因分析**

`ChatDrawer.vue` 的 `loadHistory()` 在 `onSuccess` 回调里直接调用 `scrollToBottom()`。
此刻 `loadingHistory` 仍为 `true`，模板走 `v-if/v-else` 链只渲染「加载中」占位符，
真正的消息列表**尚未挂载** → 滚动作用在占位元素上（高度 40px），滚动位置停在占位底部。
随后 `loadingHistory = false`，完整列表（15 条 × 60px = 900px）渲染出来，
滚动位置仍停在 40px → 视口留在顶部且再无人滚动，缺陷成立。

**修复方案**

- 滚动后移到 `loadingHistory.value = false` **之后**执行 —— Vue 调度器在微任务末尾
  flush 更新，此时列表 DOM 已挂载；以 `scope.isActive()` 防护组件卸载/关闭后的越界滚动。
- `onSuccess` 只写 `messages`，不再碰滚动（契约断言显式禁止其出现在 onSuccess 片段）。
- 滚动行为收口到 `scrollToBottom(smooth)`：顺带同步收掉「回到底部」按钮，
  恢复/重开场景共用同一条路径。

**验证方式**

- 新增 `scripts/verify-chat-scroll.mjs`（1:1 复刻 Vue 调度器 queueJob/flushJobs/nextTick）：
  - 修复前时序**精确复现**：scrollTop=40 / scrollHeight=900（停在占位高度）；
  - 修复后：scrollTop=900 / scrollHeight=900（到底）；
  - 重开场景（读历史时上滚 → 关闭 → 再打开）仍回到底部。
- 契约断言 11 项全绿：滚动晚于 `loadingHistory = false`、onSuccess 不越位、
  阈值常量与离底公式同源（48px）、焦点/Esc/回到底部/key/占位条件/i18n。
- **反向验证**：还原 HEAD 版 ChatDrawer.vue → **4/11（7 项红）**，核心契约如实报
  「滚动调用在 loadingHistory 落回之前 —— 缺陷复发」；恢复修复版 → **11/11 全绿**。
- 构建与部署：`npm run build` 通过 → robocopy 同步 static → 后端重打包 BUILD SUCCESS →
  重启后 6 服务 health 全 UP，gateway 已托管新产物（`index-BRxDoWPz.js`）。

---

## [1.41.1] - 2026-10-16

### 修复：改稿对话表建表脚本排序规则与全库不一致，导致迁移中断

**问题描述**

`init-sql/05_migration_20261016.sql`（v1.41.0 随功能 2 一起引入）在本机存量库上执行到第 70 行
报错中断：

```
ERROR 1267 (HY000) at line 70: Illegal mix of collations
(utf8mb4_unicode_ci,IMPLICIT) and (utf8mb4_0900_ai_ci,IMPLICIT) for operation '='
```

第 70 行是「清孤儿行」的 `DELETE ... WHERE trip_id NOT IN (SELECT id FROM trips)`。
这一句失败后，后面的 `fk_chat_trip` 外键也没加上。

**原因分析**

`init-sql/01_schema.sql` 里**每一张表**都显式声明
`ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci`，而我在 05 里写的是
`COLLATE=utf8mb4_unicode_ci`。两侧排序规则不同，跨表 `=` 比较就无法决定用哪套规则，MySQL 直接抛错。

这里还有一层更隐蔽的陷阱：**把 COLLATE 整段省略同样会出事**。省略后新表继承的是
**数据库默认**排序规则，而库默认随部署环境而变 —— 本机 `trip_planner` 库是 `unicode_ci`，
docker 里按 01_schema.sql 建出来的是 `0900_ai_ci`。也就是说这个缺陷的表现形态取决于环境，
在 CI 的临时库上可能恰好不复现。

**修复方案**

1. 建表语句改回显式声明 `COLLATE=utf8mb4_0900_ai_ci`，并写清「为什么不能省略」。
2. 补自愈：对「已按错误规则建过的存量表」，`CREATE TABLE IF NOT EXISTS` 不会再改它，
   所以加一个按 `information_schema.TABLES` 比对后才执行的 `CONVERT TO`，
   一致时是纯查询、零开销，已中招的库不用手工干预。
3. 加守卫：`scripts/verify-init-sql.sh` 增加**静态契约**（`CREATE TABLE` 次数必须等于
   `COLLATE=utf8mb4_0900_ai_ci` 次数，省略与写错值都能拦）与**运行时断言**
   （回放后列出任何排序规则漂移的表，兜住 SQL 文本看不出来的存量漂移）。

**验证方式**

- 本机存量库重新执行迁移：表被自愈为 `utf8mb4_0900_ai_ci`，`idx_chat_trip_created`
  复合索引与 `fk_chat_trip`（→ `trips.id`，ON DELETE CASCADE）均已就位。
- `scripts/verify-init-sql.sh`：全新环境回放 + 幂等复跑 + 全库排序规则一致 +
  存量漂移收敛，全部通过。
- **反向验证**：把 05 退化成「省略 COLLATE」和「写成 `utf8mb4_unicode_ci`」两种形态，
  静态契约**均如实报错并 exit 1**；还原后重新全绿。
- 全仓 `mvnw -o -B clean test` 全绿（含解析 init-sql 的 `SchemaEntityConsistencyTest`）。

---

## [1.40.2] - 2026-10-16

### 功能 1 修复：澄清弹窗勾过的景点在生成行程时丢失

**问题描述**

用户在澄清弹窗里勾选了景点，确认后生成的行程里却没有这些景点（"要求景点丢失"）。勾选这一步做了，但结果是模板行程，等于白选。

**原因分析**

用户勾选**只被当成自由文本的软提示**。前端把勾选合成为「想去：故宫博物院、颐和园」拼进 `rawInput` 就结束了，没有任何结构化约束传到规划链路。两条链路因此都拿不到它：

1. **LLM 路径**：`TripService.createTrip` 只把 LLM 自己从自由文本里解析出的 `places` 发给 plan-service，而这段合成文本极易被 LLM 漏抽。
2. **内联回退路径**（本机 LLM 不稳时实际走这条）：`InlinePlanningService` 压根不接收用户选择，只从一张写死的「每城 10 个景点」静态表里取，且每天限 3–5 个。用户勾的「故宫博物院 / 八达岭长城 / 恭王府」要么不在表里、要么与表里的「故宫」字面不同，于是被整批丢弃 —— 输出永远是一份千篇一律的模板行程。

**修复方案**

把用户勾选升级为**硬约束（must）**，两条链路都必须排进行程：

- 前端 `TripForm` 在合成文本之外，额外构造 `places`（`priority: must`，带 `lat/lng`/`preferredDurationMin`）随请求下发；跳过澄清的路径不附带 must。
- `TripService.createTrip` 新增 `mergeMustPlaces()`：用户 must 并入下发给 plan-service 的 `places`（同名则升级为 must，不覆盖 LLM 已解析项）；内联回退改为 `planTrip(trip, request.getPlaces())` 原样透传。
- `InlinePlanningService` 重写排程：必去优先排且**保证全部排进**；按节奏算的「每天 N 个」装不下时把容量撑到装得下；排完必去才用静态表补位；只认 `priority=must`，未勾选的候选不会被强行塞进。
- 必去与静态表近义重名（「故宫博物院」vs「故宫」）只排一次；顺带把 `TripService` 里手抄的第四份后缀剥离表收敛为共享 `common-module/NameNormalizer`。

**验证方式**

- 新增 `InlinePlanningMustPlacesTest`（8 项）与 `TripServiceMustPlacesPropagationTest`（2 项，用 ArgumentCaptor 抓真实下发载荷），全绿。
- B 级反向验证（`InlinePlanningService` 签名已变，A 级还原会导致新测试编译失败，不可行）：
  - 退化「无视用户勾选」→ 8 项中 6 项变红（另 2 项不依赖该行为）；
  - 退化 `mergeMustPlaces` → LLM 路径守卫变红；
  - 退化内联透传为 `List.of()` → 内联路径守卫变红。
  - 退化过程中发现 TC-02 是 no-op（无 must 时静态表「故宫」本就只出现一次，退化后仍绿），已补前置断言修复该空测。
- 前端 `verify-clarify-selection.mjs` 29/29；`npm run build` 通过；全仓 `mvn -o clean test` 全绿。

## [1.40.1] - 2026-10-16

### 功能 1 修复：城市写在描述里、没填城市框时模糊输入不弹窗

**问题描述**

输入"我想去北京 想看历史文化"这类把城市写进描述、却没填独立「目的城市」框的需求时，点「开始规划」没有澄清弹窗。用户明确认为"理应有弹窗"。

**原因分析**

澄清弹窗的触发条件是后端 `/api/agent/clarify` 返回 `candidates.length > 0`。而候选的产生依赖 `city`：要么来自表单的城市框（用户没填），要么来自 LLM 返回（LLM 一旦失败/超时，如本机 Zhipu 反复 429）。`city` **从不从描述文本里提取**——所以 LLM 一失败，`city` 始终为空，连降级用的高德 POI 搜索都因拿不到城市而空手，`clarity` 直接 `success=false` → 前端不弹窗，功能形同虚设。

**修复方案**

- 新增 `ClarifySupport.extractCity`：离线城市识别（覆盖主流旅游城市，长名优先），当城市框为空时从 `rawInput` 兜底解析，并回写提示词与响应。
- 城市就位后，即便 LLM 不可用，高德 `searchCityDiverse` 也能给出该城市真实景点候选 → 弹窗正常。
- 再补 `ClarifySupport.builtinLandmarks` 作为最后兜底（主要城市代表性地标库），高德也抖动时仍能给出候选，并如实标注 `fallback`。
- 描述里压根没有可识别城市、且高德无果时，诚实返回 `success=false`、无候选，不再假装能澄清。

**验证方式**

`ClarifySupportTest` TC-33~37、`PoiClarifyServiceTest` TC-10/11/12 覆盖"城市框留空 + LLM 不可用"的两条兜底链路与"无城市无高德"的诚实失败；plan-service clarify 两套测试 46 项全绿；全仓 `mvn -o clean test` BUILD SUCCESS。

## [1.39.1] - 2026-10-16

### ISSUE-059：依赖版本线混装，6 个服务 jar 启动即崩（P0）

**问题描述**

用一键启动脚本拉起整个项目时，6 个服务全部"启动即崩"，端口一个都不监听。日志里的异常分两类：

```
# 甲：6 个服务都中
BeanDefinitionStoreException: Invalid bean definition with name 'userPreferenceRepository'
  defined in URL [jar:nested:/D:/agent-trip-planner/auth-service/target/auth-service-1.0.0-SNAPSHOT.jar/!BOOT-INF/classes!/...]:
  Invalid value type for attribute 'factoryBeanObjectType': java.lang.String

# 乙：只有 planning-worker
Caused by: java.lang.NoClassDefFoundError: org/apache/hc/client5/http/ssl/TlsSocketStrategy
  at org.springframework.boot.http.client.HttpComponentsHttpClientBuilder.<init>
  at ...ClientHttpRequestFactoryBuilder.detect
```

而同一份代码 `mvn -B clean test` 是 BUILD SUCCESS、`mvn -o package` 也能打包成功 ——
**只有把包装好后真正运行才炸**。

**原因分析**

1. **甲：构件名选错了线**。`mybatis-plus-boot-starter`（不带 `spring-boot3` 前缀）是 Spring Boot 2
   线的产物，它自己声明的传递依赖就是 `mybatis-spring:2.1.2`。Spring Framework 6.2 起
   `AbstractAutowireCapableBeanFactory#getTypeForFactoryBean` 只接受 `Class`/`ResolvableType`，
   而 mybatis-spring 3.0.4 之前的 `ClassPathMapperScanner` 往里塞的是接口名字符串 →
   `AnnotationDependsOnDatabaseInitializationDetector` 一问类型就炸，崩在上下文刷新阶段。
2. **乙：越过 BOM 写死版本**。`planning-worker/pom.xml` 把 httpclient5 写死成 5.3.1，
   而 Boot 3.5 的 `HttpClientAutoConfiguration` 会按 classpath 探测 HttpClient5，
   其构造器直接引用 5.4 才引入的 `org.apache.hc.client5.http.ssl.TlsSocketStrategy`。
3. **为什么测试没发现**：两条路径都只在打包后的可执行 jar 里才走到（`jar:nested:` 资源扫描、
   按 classpath 探测自动配置），各服务单测不加载完整的 Web + MyBatis + HTTP 客户端上下文。
   这正是"全仓绿 + 起不来"能长期并存的原因。
4. **与 ISSUE-039 的关系**：那次 Boot 3.1.5 → 3.5.16 只对齐了 Spring 官方几条线，
   漏掉了两类"贴着 Spring 走"的构件：BOM 之外的第三方 starter（MyBatis）、
   BOM 之内却被显式写死版本的构件（httpclient5）。它的守卫只扫 Spring 官方 groupId，两类都是盲区。

**修复方案**

- `mybatis-plus.version` 3.5.5 → **3.5.10.1**，构件改为 `mybatis-plus-spring-boot3-starter`
  （传递 `mybatis-spring:3.0.4`），父 POM + 6 个模块共 7 处
- `planning-worker` 删掉 httpclient5 的 `<version>5.3.1</version>`，交回 BOM 管辖（5.5.2）
- 3 处 `insert(any())` / `updateById(any())` 补实参类型 —— 3.5.9+ 给 `BaseMapper` 新增了集合重载，
  原本合法的调用变成"引用不明确"，`testCompile` 直接失败
- 新增守卫 `MyBatisStarterAlignmentTest`（4 项），其中一条把**运行期真实生效的 mybatis-spring 版本**
  与 **Spring Framework 大版本**绑成因果（6.2 → ≥ 3.0.4）：以后 Framework 再升线会自己红

**验证方式**

- 依赖树收敛：`mybatis-spring` 2.1.2 → **3.0.4**；`httpclient5` 5.3.1 → **5.5.2**
- 一键启动脚本实跑：**6 个服务全 UP，耗时 86 秒**；`http://localhost:8086/` 返回 200 与 index.html
- 全仓 `mvn -B clean test`：BUILD SUCCESS

**顺带修正两条过严的守卫断言**

重写启动脚本后 `StartScriptSecretLeakTest` / `StartScriptFalseReadyTest` 报红，逐条核对后：
前者的"必须有提前 exit 且逐个还原"放宽为"逐个还原**或** finally 统一还原"（后者更强：
新增退出路径时不必每处补一行），并修正块注释 `#< ... >#` 被当成代码行的误报；
`MyBatisStarterAlignmentTest` 的"模块不得写版本"精确为"不得写**字面**版本，
允许 `${...}` 属性引用"（common-module 以 optional 方式依赖，需要显式写属性引用）。
其余断言（健康判定只认 `/actuator/health`、分层启动、密钥不上命令行、白名单覆盖、日志归档）
全部保留 —— 它们是事实，脚本改回与守卫一致的命名与结构来满足。

详见 `issues/closed/ISSUE-059.md`。

## [1.38.58] - 2026-10-15

### ISSUE-058：ActuatorSecurityTest 的 health 用例依赖真实下游，撞穿 WebTestClient 默认 5s 超时（P2）

**问题描述**

`gateway/src/test/java/com/tripplanner/gateway/config/ActuatorSecurityTest.java:139`
（`healthEndpoint_adminShouldSeeDetails`）用 `WebTestClient` 阻塞调用 `/actuator/health`，
没有设置显式超时，吃的是默认的 5 秒。而该端点在测试上下文里会去探测真实依赖：

```
全仓 mvn -B clean test 连续两次：822 项中 821 通过、1 error
ActuatorSecurityTest.healthEndpoint_adminShouldSeeDetails:139 ? IllegalState
  Timeout on blocking read for 5000000000 NANOSECONDS
    at reactor.core.publisher.BlockingSingleSubscriber.blockingGet(...)
    at ...DefaultWebTestClient$DefaultRequestBodyUriSpec.exchange(...)
```

**原因分析**

1. **health 端点是"会出 JVM"的**：本上下文里它会把 Redis、磁盘、SSL、服务发现全探一遍
   （实测注册表：`redis` / `diskSpace` / `ssl` / `ping` / `refreshScope` /
   `discoveryComposite` / `reactiveDiscoveryClients`）。本机装有 Redis 时一切正常，
   一旦 Docker 没起或换到 CI，探测就要等连接失败才返回，5 秒很容易被撞穿。
2. **同一个类里还有第二条外溢路径**：`/api/trips` 会真的转发到未启动的下游，而主配置
   写的是 `connect-timeout: 10000` + `response-timeout: 300s`。本机实测一次 TCP 连接尝试
   约 0.5 秒到 2.2 秒（`localhost` 还要先试 `::1`），全仓负载高时这一项本身就实测到过 4008ms。
3. **5 秒是隐式默认值**：`@AutoConfigureWebTestClient` 只负责注入客户端，并不放宽超时；
   用例里没有任何一行提示"这个请求可能在等外部依赖"。于是失败现象是
   `Timeout on blocking read`，指向 reactor，与真正的原因（探 Redis / 连下游）隔了三层。
4. **代价不只是"红一次"**：它让全仓回归结果失去可信度 —— 每次都要人工分辨这个红是不是
   自己改出来的，长期下来会让人对回归结果麻木。这正是必须修而不是"多跑几次"的理由。

**修复方案**

1. 测试上下文切断两条外溢路径（写在 `@SpringBootTest(properties = ...)` 里，就地可见）：
   - `management.health.defaults.enabled=false` 关掉全部默认健康指示器；
   - 服务发现的两个合成指示器不吃 `management.health.*` 开关（实测关不掉），改从发现能力
     本身关：`spring.cloud.discovery.enabled=false`；
   - `spring.cloud.gateway.httpclient.connect-timeout=500` +
     `response-timeout=1s`，让业务转发快速失败。
2. **补一个确定性替身组件**，而不是"把组件全删了"：关掉真实指示器后，用一个瞬间返回的
   `HealthIndicator`（`healthIsolationProbe`）顶上。`show-details=when_authorized` 的区分度
   因此仍然真实存在 —— 匿名响应里没有 `components`、没有组件名，ADMIN 响应里两者都有。
   TC-08/TC-09 的断言也据此从"不含 `redis`"改成"不含/含有替身组件名"，比原来更贴近要点。
3. **显式放宽响应超时**：`@AutoConfigureWebTestClient(timeout = ...)` 这个名字看着就该干
   这件事，但在 Boot 3.5.16 里**没有人消费它** —— `SpringBootWebTestClientBuilderCustomizer`
   有 `setTimeout(Duration)`，而 `WebTestClientAutoConfiguration` 造它时并不调用
   （反编译求证：`webTestClient(...)` 只把 customizer 列表依次 `customize`）。可用的是
   自己提供 `WebTestClientBuilderCustomizer` bean，把 `responseTimeout` 设为 30 秒。
4. 新增守卫 `ActuatorHealthIsolationTest`（4 项），反射读取上面那些声明并套到真实上下文：
   - TC-01 health 注册表里不得出现任何外部指示器（`redis`/`diskSpace`/`ssl`/`ping`/
     `refreshScope`/`discoveryComposite`/`reactiveDiscoveryClients`）；
   - TC-02 两条逃逸路径都必须有开关（缺一条就是漏一条）；
   - TC-03 替身组件与显式超时都还在，且超时必须宽于 5 秒默认值；
   - TC-04 health 请求 < 2s 且匿名响应不含组件明细。

**验证方式**

- 正向守卫 14 项全绿：`ActuatorHealthIsolationTest` 4 项 + `ActuatorSecurityTest` 10 项；
  gateway 全模块 107 项全绿。`ActuatorSecurityTest` 单类耗时 **11.96s → 6.08s**。
- 反向验证 A（`git checkout HEAD -- ActuatorSecurityTest.java`）→ **红 3 项**：
  `healthRegistryHasNoExternalIndicator`（外部指示器回来了）/`bothEscapePathsAreDeclared`
  （没有任何开关）/`permissionSemanticsSurviveIsolation`（没有内嵌配置类）。
  守卫全程用反射读取，因此还原后**仍能编译**、能列出红的清单（对比 ISSUE-057：直接引用
  新增成员会变成"编译失败"，什么也列不出来）。
- 反向验证 B（语义退化）：

  | 退化 | 红 | 取证 |
  |---|---|---|
  | 留着服务发现的两个合成指示器 | 1 | `healthRegistryHasNoExternalIndicator` |
  | 恢复默认 health 指示器（Redis/磁盘/SSL 全探） | 2 | `bothEscapePathsAreDeclared` / `healthRegistryHasNoExternalIndicator` |
  | 显式超时从 30s 缩到 3s | 1 | `permissionSemanticsSurviveIsolation` |
  | 删掉替身 health 组件 | 1 | `permissionSemanticsSurviveIsolation` |

- 恢复后 14/14 全绿；全仓 `mvn -B clean test` **BUILD SUCCESS**。

**两个值得记的点**

1. `management.health.discovery-composite.enabled=false` /
   `management.health.reactive-discovery-clients.enabled=false` **不起作用**（实测两个指示器
   仍在注册表里）—— 这类合成指示器由 Spring Cloud 的发现能力条件控制，得关
   `spring.cloud.discovery.enabled`。判断"某个关掉指示器的属性到底管不管用"，只能把注册表
   打出来看，不能照着属性名想当然。
2. 反向验证 A 之所以能保留，是因为守卫**全部走反射**：一旦守卫直接引用
   `ActuatorSecurityTest.RESPONSE_TIMEOUT` 之类的成员，"还原 HEAD"就会退化成编译失败。
   这是"新增 API 为主"的文件做 A 级验证的正确姿势。

---


### ISSUE-057：plan-service 事件/任务消费「catch 吞异常 + 无重试上限 + 无死信」（P1）

**问题描述**

与 ISSUE-029 完全同类的缺陷，只是换了个服务。ISSUE-029 按 issue 原文范围只修了
planning-worker 与 notification-service，掌管 `planning_tasks` 状态机的 plan-service
仍是原样：

```
PlanEventConsumer.java:62-66
  } catch (Exception e) {
      log.error("处理规划事件失败: {}", e.getMessage(), e);
      // 不 ack，让 Kafka 重试        ← 没有上限，也没有死信
  }
PlanEventConsumer.java:44   switch (eventType)  // null → NPE，被上面的 catch 吞掉
PlanEventConsumer.java:73   job.get("taskId")   // job 为 null → NPE
```

而 `KafkaConsumerConfig` 里两个容器工厂都是自己 `new` 出来的，**没有配任何错误处理器**。

**原因分析**

1. **"让 Kafka 重试"是一句空话**：容器默认的重投没有次数上限，一条毒丸消息会把整个
   分区堵死（该分区后续所有任务一起卡住）；而异常被吞掉后 offset 悬空，重平衡后又被
   捞一次，然后不了了之。两种下场都没有死信，消息等于消失。
2. **定义了 bean 不等于装上容器**：本服务的 `kafkaListenerContainerFactory` 与 Boot
   自动配置的工厂同名，自动配置会退让；而 Boot 只会把 `CommonErrorHandler` bean 装配到
   **它自己造的**工厂上。自定义工厂必须手动 `setCommonErrorHandler` —— 这正是"配了一整套
   死信却仍然无声无息"的典型成因。
3. **结构性坏消息被当成抖动**：反序列化失败（value 为 null）、`eventType` 缺失这类错误
   重投一万次还是同一句报错，却要走完三次退避才进死信，白白占用分区。
4. **只消费不生产，就没有死信可投**：本服务此前没有任何生产者配置。

**修复方案**

1. `KafkaConsumerConfig` 新增 `producerFactory` / `kafkaTemplate` /
   `deadLetterPublishingRecoverer` / `kafkaCommonErrorHandler`，退避与死信命名复用
   common-module 的 `KafkaRetryBackOff` / `KafkaDlqTopics`（不再各写一份）；
   逐条消息的退避判定抽成公开的 `retryBackOffFunction()` 以便单测。
2. 两个容器工厂（主 + geo）都显式 `setCommonErrorHandler(kafkaCommonErrorHandler)`。
3. 消费端 `catch` 改为「记录后原样抛出」；事件体为 null/空、`eventType` 缺失、`taskId`
   缺失 → 抛 `NonRetryableMessageException`，一步进死信。
4. `handlePlanningJob` 先判空再取字段。
5. `bootstrapServers` 改为优先读 `spring.kafka.bootstrap-servers`（yml 里实际配的那份）。

**验证方式**

- 正向守卫 20 项全绿：配置侧 11 项 + 消费端 9 项（含 5 项回归）。
- 反向验证 A（消费端退回 HEAD 旧实现）→ **红 6 项**：
  `nullEvent` / `emptyEvent` / `nullEventType` / `missingTaskId` /
  `retryableFailure_isRethrown` / `nullJob`。
- 反向验证 B（配置类语义退化）：

  | 退化 | 红 | 取证 |
  |---|---|---|
  | 两个工厂不装配错误处理器 | 2 | `mainFactoryCarriesErrorHandler` / `geoFactoryCarriesErrorHandler` |
  | 忽略不可重试标记，一律退避 | 2 | `nonRetryableGoesStraightToDlq` / `handlerUsesOurBackOffFunction` |
  | 死信主题名不套 `.DLT` | 3 | `dlqDestinationKeepsTopicAndPartition` / `jobTopicAlsoHasDlq` / `publishesToDeadLetterTopic` |
  | 重试次数不设上限（改 99） | 4 | `retryBackOffIsBounded` / `retryBackOffIsExponential` / `retryableUsesBoundedBackOff` / `handlerUsesOurBackOffFunction` |

- 恢复后 25/25 全绿；全仓 `mvn -B clean test` **BUILD SUCCESS**。

**一个值得记的坑**：spring-kafka 3.x 移除了 `SimpleKafkaListenerEndpoint`，
`DefaultErrorHandler` 也没有 `getBackOffFunction()` 这类 getter。想断言"错误处理器真的
装到了容器上"，可行的办法是用 `mock(KafkaListenerEndpoint.class)`（给 `getTopics()` 与
`getConcurrency()` 打桩）交给工厂 `createListenerContainer(...)` 造一个真实容器，再断言
`container.getCommonErrorHandler()` —— 而"退避函数是不是真挂上了"只能取
`FailedRecordProcessor#userBackOffFunction` 字段后**重新判一遍同样的消息**，
比对象身份比较更有说服力。

---

## [1.38.56] - 2026-10-15

### ISSUE-056：Client IP 完全取自客户端可控头，导致审计日志投毒与限流可绕过（P2）

**问题描述**

`RateLimiterConfig`、`JwtAuthenticationFilter`、`RequestLoggingFilter` 三处各手抄一份
`getClientIp()`，都是"先取 `X-Forwarded-For` 的**第一跳**、再取 `X-Real-IP`、最后才回落
TCP 对端"。而 `JwtAuthenticationFilter` 还会把取到的值**原样写回** `X-Forwarded-For`
传给下游：

```
RateLimiterConfig.java:171-173      xff.split(",")[0].trim()
JwtAuthenticationFilter.java:100    builder.header("X-Forwarded-For", getClientIp(request))
RequestLoggingFilter.java:103-105   写进 INFO 日志的 remoteAddr
```

于是 `curl -H 'X-Forwarded-For: 1.2.3.4'` 就能污染审计日志、并让 IP 维度限流形同虚设
（换一个头就是一个新令牌桶）。

**原因分析**

1. **取第一跳是最错的选择**：每一跳代理都把上一跳**追加到 XFF 的右端**，最左那一跳
   恰恰是客户端可以任意填写、且无人复核的位置。正确做法是从右往左找第一个不在可信
   代理列表里的条目。
2. **缺少"谁有资格指定来源 IP"的判断**：XFF 只有在 TCP 对端是可信代理时才具备意义。
   客户端直连网关时它纯属噪声，却享受了最高优先级。
3. **网关把未净化的值向下游传播**，让污染沿着调用链扩散；若不传播而只是删掉，下游会
   回落到 `remoteAddr`（= 网关地址），同样不可接受 —— 所以必须是"删掉 + 写入认定值"。
4. 更隐蔽的是**非法字面量从未被校验**：XFF 会进 INFO 日志（日志注入）与 Redis key
   （限流 / 登录失败计数的分桶），任何字符串都能长驱直入。

**修复方案**

1. 新增 `gateway/util/ClientIpResolver`：可信代理 CIDR 白名单 + 从右往左取第一个不可信跳
   + `maxTrustDepth` 限制回溯深度 + 多同名头视为可疑 + 严格 IP 字面量校验（手写解析器，
   不做 DNS）。默认只信任回环，部署在前置反向代理后需显式配 `TRUSTED_PROXIES`。
2. `JwtAuthenticationFilter`：把 `X-Forwarded-For` / `X-Real-IP` 加入"客户端可伪造"
   清单（先删），再写入网关认定结果，并新增 `X-Client-IP`；三个头同值，下游无论习惯
   取左还是取右都拿到同一个答案。
3. `RequestLoggingFilter` / `RateLimiterConfig`：改用注入的 resolver（缺省构造退化为
   "只认 TCP 对端"，脱离 Spring 直接 new 也安全）。
4. `auth-service`：`X-Client-IP` 优先；XFF 取最后一跳。
5. `application.yml` 新增 `gateway.client-ip.*` 三个开关（含注释说明不配的后果）。

**验证方式**

- gateway `ClientIpResolverTest` **15 项** + `ClientIpPropagationTest` **13 项**，
  auth-service `ClientIpResolverTest` **8 项**（含 3 条新用例）全绿。
  行为侧：伪造 XFF 时下游头 / 日志 / 限流 key 三处都取真实 TCP 对端；前置代理可信时
  取代理追加的那一跳；注入载荷与主机名一律被拒；两个不同伪造头的请求落到同一个令牌桶。
- **反向验证 A**：三处使用点 + auth 解析器退回旧实现 → 网关**红 12 项**、auth **红 3 项**
  （取证：`expected "ip:203.0.113.7:/api/trips/1" but was "ip:1.2.3.4:/api/trips/1"`、
  `X-Forwarded-For 实际 ["1.2.3.4"]`、`spoofedLeadingHopIsIgnored expected 203.0.113.9
  but was 1.2.3.4`）。
- **反向验证 B**（新增文件语义退化）：取最左一跳 → 红 4；信任所有对端（`0.0.0.0/0`）
  → 红 8（取证 `expected "203.0.113.7" but was "1.2.3.4"`）；去掉字面量校验 → 红 2。
  恢复后 28/28 全绿。
- **守卫自身的漏洞**：首版"去掉字面量校验"的退化居然全绿 —— 因为 XFF 只有一跳时
  fallback 分支仍有校验兜底。补了两条"载荷写在最右一跳"的用例才真正守住（这也说明
  反向验证不能只做一次，退化全绿时要怀疑是守卫漏了场景，而不是代码没退化）。

**遗留**

- IP 维度限流的 key 仍**只有 IP**：共享出口 NAT 下的正常用户会共用一个桶，而认证用户
  理论上应叠加 userId 维度。本次只修"IP 怎么来的"，未改限流 key 语义。
- 部署在前置反向代理后必须配 `TRUSTED_PROXIES`，否则所有来源 IP 会记成代理自己的地址
  （视野变小但不会记成客户端指定的值）。

---

## [1.38.55] - 2026-10-14

### ISSUE-055：maven-wrapper.jar 未入库，无系统 Maven 的全新克隆环境构建失败（P2）

**问题描述**

- `.gitignore:16` 直接忽略 `.mvn/wrapper/maven-wrapper.jar`，第 134 行的 `*.jar` 也会
  命中它 —— 该文件在磁盘上存在（`git ls-files .mvn` 只有 `.properties`），但**不在
  仓库里**；
- `start-all.ps1` 的 `Get-MvnExe` 在找不到系统 `mvn` 时回退使用该 jar，仓库里没有它
  就只剩一句 `Could not find or load main class`；
- 仓库还缺 `mvnw` / `mvnw.cmd`，除了 `start-all.ps1` 之外没有别的免装 Maven 入口。

于是：**只装了 JDK 的干净机器上 `clone` 后构建直接失败**，README 的快速开始流程
不可复现。

**原因分析**

1. `*.jar` 这条规则本意是"别提交构建产物"，可 wrapper 的引导 jar 是**构建入口**，
   不是产物 —— 规则粒度太粗，把入口一起排除了；
2. 更隐蔽的是**失败方式**：jar 缺失时 `java -cp <不存在.jar>` 只报 class not found，
   用户无法据此判断"该装 Maven"还是"clone 不完整"。**静默且指向错误的失败**比
   直接失败更难修。

**修复方案**

1. `.gitignore` 末尾新增「构建引导」段：`!.mvn/wrapper/maven-wrapper.jar`。
   例外必须写在 `*.jar` 之后才生效（gitignore 后规则覆盖先规则），已在注释里写明；
   同时删掉第 16 行那条专项忽略规则，避免"一处忽略、一处豁免"的自相矛盾。
2. 新增 `mvnw`（sh）与 `mvnw.cmd`，均指向仓库内 jar 并 `exec` / `exit /b %ERRORLEVEL%`
   透传退出码；两个脚本**全 ASCII**，并各自在 jar 缺失时打印 `[mvnw] missing ...`。
3. `mvnw.cmd` 里用 `for %%i in ("%~dp0.")` 去掉路径末尾反斜杠 —— 带尾反斜杠的路径
   放进引号会转义掉结束引号，导致下一个参数被吞、java 只打印用法。
4. `start-all.ps1` 的 `Build-Backend`：wrapper 分支前先 `Test-Path` 引导 jar，缺失时
   给出三条可执行的下一步（装 Maven 3.8+ / `$env:MVN_CMD` / `git checkout`）。
5. README 环境要求与测试命令同步。
6. `.gitattributes` 补 `mvnw text eol=lf` / `mvnw.cmd text eol=crlf`（`mvnw` 无扩展名，
   不受既有 `*.sh` 规则保护，本机 `core.autocrlf=true` 会把它检成 CRLF，Linux 上
   shebang 变 `#!/bin/sh^M` 直接 bad interpreter）；并 `git update-index --chmod=+x mvnw`
   让索引里带上可执行位。

**验证方式**

- 新增 `scripts/verify-build-bootstrap.mjs` **20/20 全绿**：
  - 行为：`git check-ignore --no-index` 退出 1（未被忽略）、`git ls-files .mvn` 含该
    jar、jar 魔数为 PK 且含 `MavenWrapperMain.class`、`mvnw.cmd -v` 与 `bash mvnw -v`
    真跑出 Apache Maven 3.9.6、**把 jar 藏起来后两个脚本都明确报 missing 而不是
    class not found**、"模拟干净克隆（只带 `.mvn` + `pom.xml` + `mvnw`）也能起 Maven"；
  - 契约：例外必须在 `*.jar` 之后、无残留直接忽略规则、两个脚本的 jar 路径/主类/
    退出码/ASCII/`exec "$@"`、`start-all.ps1` 的 `Test-Path` 必须早于 `MavenWrapperMain`
    调用、提示含 Maven 3.8+ 与 MVN_CMD、wrapper 分发仍优先复用 `~/.m2/wrapper/dists`、
    `distributionUrl` 为 https 且锁 3.9.6、`.gitattributes` 把 `mvnw` 钉成 LF、
    `mvnw` 在索引里是 100755、README 提到 mvnw。
- 反向验证 A：`.gitignore` / `start-all.ps1` / `README.md` 还原 HEAD → **红 6 项**
  （取证：`check-ignore 退出码 0`、`第 16 行仍在直接忽略`、`Build-Backend 里没有
  Test-Path 检查引导 jar`）。
- 反向验证 B：六种语义退化各红 —— 去掉 jar 存在性检查**红 1**（退化为
  `找不到或无法加载主类`）、退出码吞成 0 **红 1**、例外搬到 `*.jar` 之前**红 2**、
  `mvnw` 去掉 `exec` **红 1**、去掉 `.gitattributes` 的 eol 规则**红 1**
  （`没有 mvnw text eol=lf`）、`chmod=-x` **红 1**（`索引模式是 100644，应为 100755`）。
  恢复后 20/20 全绿。
- `start-all.ps1` 经 PowerShell `Parser::ParseFile` 语法检查通过；全仓
  `mvn -B clean test` 通过。

**遗漏 / 后续**

- `mvnw` 首次运行仍需要联网下载 Maven 3.9.6 分发（缓存在 `~/.m2/wrapper/dists`）。
  完全离线的环境需预置该目录，或由运维把分发打进镜像。
- 未验证 Linux/macOS 上 `./mvnw` 的真实执行（本机为 Windows，sh 版仅在 Git Bash 下
  跑通）；`cygpath` 分支在纯 Linux 不生效，路径保持原样。

---

## [1.38.54] - 2026-10-14

### ISSUE-054：软删除配置与实现不一致，索引脚本不可重入且存在重复索引（P2）

**问题描述**

四个各自独立、但都不报错的问题：

1. `auth-service` / `trip-service` 的 `application.yml` 配了
   `logic-delete-field: deleted` / `logic-delete-value: 1`，而全库 9 张表**没有任何
   `deleted` 列**（软删除实际靠 `users.status='deleted'`、`trips.status='archived'`）；
2. `02_indexes.sql` 的 `CREATE INDEX` 未加 `IF NOT EXISTS`，重复执行报 ERROR 1061；
3. `email` 的 UNIQUE 与 `idx_email`、`share_token` 的 UNIQUE 与 `idx_share_token`
   两两重复建索引；
4. `trips.current_version_id` / `activities.poi_id` / `audit_logs.user_id` 无外键。

**原因分析**

- **死配置最危险**：MyBatis-Plus 的全局 `logic-delete-field` **只对"实体真有该字段"的
  表生效**。全项目没有一个实体声明 `deleted`，也没有 `@TableLogic` —— 这段配置从头到尾
  没起过作用，但每个读配置的人都会以为 `deleteById()` 是逻辑删除。它是
  "看起来在保护数据、实际什么也没做"的典型。
- **UNIQUE 自带索引**：MySQL 的 UNIQUE 约束本身就会建一棵 B+Tree，再建一个同列同序的
  普通索引是纯浪费：每次写入多维护一棵树，且优化器在两个等价索引之间随机挑，
  执行计划不稳定。
- **外键缺失是静默的**：没有约束时，版本被删后 `trips.current_version_id` 会指向一个
  不存在的版本 —— 详情页取不到活动却也不报错，只有看到空页面才发现。
- 第 2 点（02 不可重入）在 ISSUE-012 时已修：现在整份脚本走
  `tp_create_index_if_absent` + `information_schema.STATISTICS` 守卫。本次复查确认
  没有裸 `CREATE INDEX`，并把它写进守卫防回退。

**修复方案**

1. 删掉两处 `logic-delete-*` 配置，原地注释说明"软删除由 status 列实现"及
   "将来改回 MP 逻辑删除必须先给所有表补 deleted 列"；
2. `01_schema.sql` 移除 `idx_email` / `idx_share_token`；`04_migration` 新增
   `tp_drop_index_if_exists` 把存量库也收敛掉；
3. `04_migration` 新增 `tp_add_fk_if_absent`，补
   `fk_trips_current_version` 与 `fk_audit_user`，**都是 ON DELETE SET NULL**
   （`trip_versions` 走 `fk_version_trip ON DELETE CASCADE`，删行程会级联删掉所有版本，
   RESTRICT 会让"删除行程"直接失败）；加约束前先清孤儿行；
4. `activities.poi_id` **有意不建外键**，理由写进 `01_schema.sql`：pois 是缓存表，
   POI 行可能未缓存或被清理，而 activities 已冗余 poi_name / poi_address /
   poi_location，加外键会让一条未缓存 POI 的活动在落库时报 ERROR 1452。

**验证方式**

新增 `common-module` 的
`SchemaIndexAndDeletePolicyTest`（9 项，全绿）：软删除配置与 `deleted` 列同真同假、
UNIQUE 与普通 INDEX 不得重复（含列级 UNIQUE）、02 不得有裸 `CREATE INDEX`、
两个外键必须存在且带 `ON DELETE SET NULL`、加外键前必须有孤儿清理、
裸 `ADD CONSTRAINT` / `DROP INDEX` 一律禁止、poi_id 豁免必须写明理由。

**实跑验证**（本机 MySQL）：

- `scripts/verify-init-sql.sh` 通过：全新环境回放 + 幂等复跑 + 存量漂移收敛，
  收敛结果 `11/2/7/3/30.244752,120.153576`；
- 临时库上 `information_schema.KEY_COLUMN_USAGE` 显示两个新外键已生效；
  `users` 只剩 `email`（UNIQUE）/`idx_status`/`PRIMARY`，`trips` 只剩
  `share_token`（UNIQUE）等，两个重复索引确实消失；
- 行为验证：插入一条 `current_version_id='no-such-version'` 的行程 →
  **ERROR 1452**（修复前静默接受）；删掉被引用的版本后 `trips.current_version_id`
  自动变 NULL（不再留孤儿指针）。

**反向验证**

- **A（四个文件还原 HEAD）**：`01_schema.sql` + `04_migration_20260926.sql` +
  两个 `application.yml` → **红 6 项**，取证：
  `这些文件配了 logic-delete-field，但只有 0/11 张表有 deleted 列`、
  `与 UNIQUE 约束重复的索引：[trips.idx_share_token 与 UNIQUE (share_token;) 重复,
  users.idx_email 与 UNIQUE (email;) 重复]`、
  `04_migration 应补上 trips.current_version_id → trip_versions(id) 的外键`、
  `未找到对 trips.current_version_id 的孤儿清理`、`poi_id 不建外键必须写明理由`。
- **B（语义退化，三种分别跑）**：
  - `ON DELETE SET NULL` → `RESTRICT`：红 1 项（正是 RESTRICT 会让删行程失败那一条）；
  - 删掉孤儿清理整段：红 1 项（ERROR 1452 那条）；
  - `users` 加回 `idx_email`：红 2 项（重复索引检测 + 点名索引不得复活）。

恢复后 9/9 全绿；全仓 `mvn -B clean test` 通过。

**遗留**

- `activities.poi_id` 仍无外键（有意豁免，理由已写入 DDL 注释）。
- 索引可重入那条（02 脚本）本次复查是"已修"，未做新改动，只补了防回退的守卫。

---

## [1.38.53] - 2026-10-14

### ISSUE-053：测试数据使用伪 BCrypt 哈希，演示账号实际无法登录（P2）

**问题描述**

`init-sql/03_test_data.sql` 注释写着"密码均为: Test@123 (BCrypt 加密)"，但三个
演示账号共用**同一条手写占位串**：

```
$2a$10$N.zmdr9k7uOCQb376NoUnuTJ8iYqiSJFqOQJ8qQ8qQ8qQ8qQ8qQ8q
```

BCrypt 标准格式是 `$2a$10$` + 53 字符 base64（总长 60），这条"看起来像"但
base64 主体长度不对、且三份完全相同 —— 是复制粘贴出来的占位串。
`BCryptPasswordEncoder.matches("Test@123", hash)` 恒为 false（严重些直接抛非法
salt），于是 `admin@tripplanner.com` / `test@tripplanner.com` / `demo@tripplanner.com`
**三个演示账号都登不进去**，e2e 与联调全部受阻。

**原因分析**

1. **哈希是手写的，不是算出来的**。BCrypt 的 53 字符主体是 16 字节 salt +
   bcrypt 摘要的 base64 编码，只能由实现产出；手写必然长度/字符集不对。
   三个账号用同一条，说明作者连"每个哈希要独立加盐"这件事都没意识到。
2. **脚本挂在 `docker-entrypoint-initdb.d` 下自动执行**，弱口令演示账号会被灌进
   每一个新建的库 —— 等于一个随建库分发的后门账号。
3. **口令明文写在注释里**，会随库 dump、建库日志一起扩散。

**修复方案**

1. 用 `BCryptPasswordEncoder(10)`（与 `SecurityConfig` 同一强度）真实生成三条哈希，
   各自独立加盐；口令仍是 `Test@123`（满足 8-72 且含大小写+数字+特殊字符）。
2. 文件移到 `init-sql/manual/03_test_data.sql` —— MySQL 镜像只执行
   `docker-entrypoint-initdb.d/*` 这一层，子目录被忽略，演示数据从此必须显式手工执行。
3. 口令明文从 SQL 删除，只写在 `init-sql/README.md`（含账号表与手工加载命令）；
   另附 `scripts/demo-password-hash.java` 供改口令时重新生成哈希。
4. `scripts/verify-init-sql.sh` 的漂移库基线改从 `manual/` 取演示数据，
   `README.md` 的加载命令同步更新 —— 否则脚本会在基线初始化那一步失败。

**验证方式**

新增 `auth-service` 的 `DemoAccountPasswordTest`（10 项，全绿）：

- 真的 `matches()`：三个哈希逐个用 `BCryptPasswordEncoder(10).matches("Test@123", h)`
  验证 —— 手写/截断/复制都会红；
- 格式与加盐：正则 `^\$2[aby]\$\d{2}\$[./A-Za-z0-9]{53}$`（总长 60）、三个哈希
  互不相同、salt 前 29 字符互不相同；
- 位置：`init-sql/*.sql` 这一层不得出现演示数据脚本；
- 明文与残留：SQL 里不含口令明文、不含"密码均为"式注释；init-sql 全目录不含
  ISSUE-053 那条伪哈希；
- 文档同步：`init-sql/README.md`、`verify-init-sql.sh`、仓库 `README.md` 三处的
  路径/说明与实际一致。

反向验证：

- **A（旧文件还原回自动初始化层）**：`git checkout HEAD -- init-sql/03_test_data.sql`
  → **红 3 项**（"仍在自动初始化层"、"自动初始化层出现演示数据脚本"、
  "全目录残留伪哈希"）。
- **B（新文件语义退化）**：三账号共用同一哈希 + 第三个截断到 56 字符 +
  明文口令写回注释 → **红 3 项**，取证：
  `不是合法的 BCrypt 哈希…（实际长度 56）`、
  `用文档里的演示口令登录 demo@tripplanner.com 会失败：matches() 返回 false`、
  `演示数据 SQL 里出现了口令明文`。
  单独只退化成"三账号共用同一条真哈希" → 红 1 项：
  `三个演示账号的哈希完全相同 —— 说明是复制粘贴的占位串，未独立加盐`。

恢复后 10/10 全绿；`bash -n scripts/verify-init-sql.sh` 语法通过；全仓
`mvn -B clean test` 通过。

---

## [1.38.52] - 2026-10-14

### ISSUE-052：PlanningPage 已完成态承诺『3 秒后自动跳转』但该分支没有定时器（P2）

**问题描述**

对已完成的行程重新进入 `/trips/{id}/planning`，页面显示"将在 3 秒后自动跳转..."，
但**永远不跳转** —— 用户会误以为页面卡住。

**原因分析**

`PlanningPage.vue` 里有三条会进完成态的路径，各自手抄一遍状态赋值：

| 路径 | 是否排跳转定时器 |
|---|---|
| `handleProgressMessage` 收到 `COMPLETED` | 排了（3000ms） |
| 行程本就 `planned` / `completed`（本 issue 主犯） | **没有，只设状态就 return** |
| 从 `getTripTasks` 恢复出的已完成任务 | **没有，只设状态就 return** |

模板里那句 `{{ t('planningPage.autoRedirect', { seconds: 3 }) }}` 却是**无条件渲染**的 ——
文案与行为分处两地，各自演进，于是承诺落空。

更深一层是"两条信息不同源"：文案里的 `3` 是写死的常量，定时器里的 `3000` 是另一个
写死的常量，谁也没法保证它们一致；而"到底有没有排定时器"这个事实，模板根本无从得知。

**修复方案**

1. 新增 `frontend-new/src/utils/autoRedirect.ts`（纯逻辑，不 import vue，守卫脚本可
   把它单独打包后在 Node 里真实执行）：`createAutoRedirect(host, onTick, options)`
   把「倒计时 → 跳转」收成一个对象，组件只有 `arm()` / `cancel()` 两个动作；
   **剩余秒数由它回传**，模板照着渲染 —— 于是"显示几秒"与"真的会跳"在结构上不可能
   再对不上。定时器挂在 `taskScope` 上（沿用 ISSUE-050），卸载即作废。
2. `PlanningPage` 新增**进完成态的唯一入口 `markCompleted(versionId?)`**：置完成态、
   把阶段推到 `SAVE_RESULT`、`stopMonitoring()`、`autoRedirect.arm()`。三条完成路径
   （行程已完成 / 已完成任务 / 进度消息）全部改走它，"漏排定时器"这件事在结构上就
   不再可能发生。失败分支顺带补上 `stopMonitoring()` 与错误文案。
3. 模板改为 `v-if="autoRedirectIn !== null"` 条件渲染，秒数取自倒计时对象（真实递减
   3 → 2 → 1）；跳转那一刻先收掉文案再跳。

**验证方式**

- 新增 `scripts/verify-auto-redirect.mjs`（19 项：8 行为 + 11 契约）：esbuild 打包真实
  模块后在 Node 里**真排定时器、真等到跳转时刻过去**，断言回传序列 `3,2,1,null` 与
  跳转次数；并覆盖"取消后不跳""取消后仍可重新 arm""已释放时既不 arm 也不跳转"
  "每轮只挂一个定时器"等。
- 反向验证 A：`git checkout HEAD -- PlanningPage.vue` → **红 8 项**（取证：`进完成态
  只有一个入口 markCompleted`、`「行程已完成」分支仍在手抄完成态赋值`、`倒计时文案
  仍是条件渲染缺失`、`卸载时没有取消倒计时`）。
- 反向验证 B：`autoRedirect.ts` 语义退化（归零不跳转、cancel 不真取消、tick 不看存活、
  归零判定写错）→ **红 7 项**；单独去掉 `isActive` 判定 → "组件已释放时既不 arm 也不
  navigate"变红。
- `npm run build`（`vue-tsc --noEmit` + vite）通过并 robocopy 同步 gateway static；
  全仓 `mvn -B clean test` 通过。

## [1.38.51] - 2026-10-14

### ISSUE-051：通知未读数只在挂载时取一次，且列表非空后永不再刷新（P2）

**问题描述**

登录后长时间停留在页面上，新通知不会点亮红点；通知面板**打开过一次之后，列表永远
定格在第一次的内容** —— 通知功能几乎失效。

**原因分析**

`NotificationBell.vue` 有三处「一次性」：

1. `onMounted` 里只拉一次 `getUnreadCount()`，既没有轮询、没有 store 订阅，也没有
   路由变化监听 —— 之后停留多久都不会再取。
2. `togglePanel` 的刷新条件是 `notifications.value.length === 0`：列表一旦非空就
   **永不刷新**。这条判定之所以写成这样，是因为组件里**没有任何时间戳**可以判断
   "距上次拉取过了多久"，只能拿"列表是不是空的"当代理指标。
3. `markAsRead` 只改本地 `read` 字段并把 `unreadCount` 减 1，在下次拉取前从不与
   服务端对账；别处（其他端/其他页）已读的通知会让本地计数持续偏大。

此外组件自己维护了一份 `notifications` ref，与 `notificationStore` 完全无关，
通知页与铃铛各看各的。

**修复方案**

1. 新增 `frontend-new/src/utils/notificationRefresh.ts`（纯逻辑，不 import
   vue / pinia，守卫脚本可把它单独打包后在 Node 里真实执行）：
   - `createUnreadPoller(host, intervalMs)`：宿主能力全部注入（`schedule` / `cancel` /
     `isActive` / `isHidden` / `fetch`），组件传 `taskScope`，于是卸载即作废。
     每轮结束后重新排下一轮；页面不可见时跳过当次请求但**不停止**；单次失败吞掉后
     继续排；`stop()` 后连已排好的那一轮都不再执行；`pollNow()` 立即取一次并
     重新起算下一轮（手动刷完不会紧接着又刷）。
   - `shouldRefresh(lastAt, now, intervalMs)`：`lastAt` 为 null / undefined / NaN
     （从没拉过）一律返回 true，避免"没有时间戳"退化成"永不刷新"。
   - `decrementUnread()`：夹在 `[0, +∞)`；`isDocumentHidden()`：拿不到 document 或
     对象畸形时判定为可见（失败时倾向于继续轮询）。
2. `NotificationBell.vue`：未读数与列表改为读 `notificationStore`（与通知页共享）；
   挂载 + 30s 轮询 + 路由变化（`watch route.fullPath`）+ 标签页重新可见
   （`visibilitychange`）+ 每次打开面板，五个时机都会取一次；卸载时 `poller.stop()` →
   `scope.dispose()` → `removeEventListener`，顺序固定。
3. `stores/notification.ts`：新增 `lastListFetchAt`（仅在成功拉取后写入，失败不冒充
   新鲜）与 `refreshList()`（每次开面板都刷，2s 内节流）；`markAsRead` /
   `markAllAsRead` 本地乐观更新后调用 `fetchUnreadCount()` 回服务端对账；未读数取值
   兜底为 0。

**验证方式**

- 新增 `scripts/verify-notification-refresh.mjs`（25 项：13 行为 + 12 契约）：
  esbuild 打包真实模块后在 Node 里**真排定时器、真等到触发时刻过去**再断言取数次数
  （"30 秒后还会再拉一次""stop 后不再拉""卸载后不再拉"都是运行时性质，扫源码证明不了）。
- 反向验证 A：`git checkout HEAD --` 还原 `NotificationBell.vue` 与
  `stores/notification.ts` → 11 项契约变红。
- 反向验证 B：把 `notificationRefresh.ts` 语义退化（shouldRefresh 退回"有时间戳就永不
  刷"、tick 不再重排、不再看可见性、失败即中断链条、减法不夹取）→ 6 项行为变红；
  单独退化 `tick` 的存活判定 → "组件已释放后既不取数也不再排程"变红。
- `npm run build` 通过，产物已同步至 `gateway/src/main/resources/static`；
  全仓 `mvn -B clean test` 通过。

## [1.38.50] - 2026-10-14

### ISSUE-050：ExplorePage 与 SwapPanel 的防抖定时器未在卸载时清除（P2）

**问题描述**

两处防抖搜索的定时器在组件卸载后仍会触发，造成卸载后的无效网络请求、状态写入，
以及 `SwapPanel` 失败分支在已关闭面板上弹出的全局 toast。

**原因分析**

`ExplorePage` 有 `debounceTimer` 但**完全没有 `onUnmounted`**；`SwapPanel` 的
`onUnmounted` 清了 keydown 监听与 body overflow，唯独漏了 `clearTimeout(searchTimer)`。

更深一层的根因是「手写 `setTimeout` + 模块级 `let`」这种写法本身：它要求调用方在
四个地方同时写对 —— 排新任务前清旧的、`onUnmounted` 里清、`await` 后判活再写状态、
`catch` 里同样判活。漏一处就是 bug，而第 2、3 条在开发环境下几乎看不出来：请求确实
发出去了、状态确实写了，只是没人再看那个组件。

`SwapPanel` 还有一层隐蔽之处：`doSearch` 开头有 `if (!props.open) return` 守卫，但
当面板随父级 `v-if` 一起卸载时，props 停在运行时的最后一帧，`open` 仍然是 `true` ——
这道守卫在那个分支上形同虚设。

**修复方案**

1. 新增 `frontend-new/src/utils/taskScope.ts`（刻意不 import `vue`，因此能被 esbuild
   单独打包后在 Node 里真实执行）：
   - `schedule(task, delay, { replace })` —— 默认防抖（后一次清掉前一次），传
     `{ replace: false }` 可让多个定时器并存；已释放则不排程，触发时若已释放则丢弃。
   - `run(task, { onSuccess, onError })` —— 已释放则**连请求都不发**；请求途中被释放时
     结果仍返回给 `await` 处，但 `onSuccess` / `onError` 都不会被调用（那正是「卸载后
     写状态 / 弹 toast」的入口）；未提供 `onError` 且仍存活时异常照原样上抛，不静默吞掉。
   - `dispose()` 幂等，一次性清空所有挂起定时器。
2. 六个文件接入作用域：`ExplorePage`、`SwapPanel`、`NotificationPanel`、
   `PlanningProgress`、`ShareDialog`、`TripDetailPage`。
3. `SwapPanel.doSearch` 加「面板已关闭 + 作用域已释放」双重守卫；硬编码的
   `Failed to load alternative attractions` 改为 i18n。

**同源清扫**

扫描全仓定时器时发现同一写法另有四处，一并修掉：
`NotificationPanel` 的 `setTimeout(..., 0)` 挂 mousedown 监听与 `onUnmounted` 存在竞态
（监听器可能在摘除之后才被加上，永久残留在 document 上）；`PlanningProgress` 的撒花
收尾、`ShareDialog` 的「已复制」复位、`TripDetailPage` 的时间线高亮摘除，三处定时器
均无回收（`TripDetailPage` 因需支持连点多个活动，用 `{ replace: false }`）。

**验证方式**

新增 `scripts/verify-task-disposal.mjs` **25 项**：15 项行为测试用 esbuild 打包真实
`taskScope.ts` 后**真正排定时器、真正 `dispose()`、真正等它本该触发的时刻过去**，再断言
回调一次都没被调用（「卸载后回调不会执行」是运行时性质，只扫源码文本证明不了）；
10 项契约测试扫全仓源码，含白名单机制（7 个保留裸定时器的文件均写明回收理由）。

- **反向验证 A**：6 个组件 + 2 个 i18n 文件还原 HEAD → **25 项红 10 项**，取证：
  `仍有裸 setTimeout 的文件：NotificationPanel, PlanningProgress, ShareDialog, SwapPanel,
  ExplorePage, TripDetailPage`、`作用域使用者实际 0`、`仍在维护手写 debounceTimer`、
  `缺少作用域存活守卫`、`仍有硬编码英文错误文案`。
- **反向验证 B**：`taskScope` 语义退化（去掉三处 `disposed` 判定 + `dispose` 不再清
  定时器）→ **红 6 项**，取证：`已释放的作用域仍发起了请求`、`卸载后 onSuccess
  被调用了 1 次`、`卸载后 onError 被调用了 1 次`、`定时器仍会触发`。

恢复后 25/25 全绿；`npm run build`（`vue-tsc --noEmit` + vite）通过并 robocopy 同步
gateway static。

## [1.38.49] - 2026-10-14

### ISSUE-049：深色模式用组件本地 ref，与 store 不同步且不持久化（P2）

**现象**：在「个人资料 → 偏好设置」里选深色 → 刷新 → 页面确实是深色，但导航栏的主题图标
显示「当前浅色」；点一下图标，**页面反而切回浅色**，与图标语义正好相反。

**定位**：`frontend-new/src/components/layout/AppNavbar.vue` / `src/stores/app.ts`

```ts
// AppNavbar.vue:18  与 store 完全无关的另一份状态
const darkMode = ref(false)
// AppNavbar.vue:31-34  只翻转 <html> 上的 class，不改 store 也不写 localStorage
function toggleDarkMode() {
  darkMode.value = !darkMode.value
  document.documentElement.classList.toggle('dark')
}
// stores/app.ts:28-37  这一份会写 tf_theme，但导航栏从来不读它
```

同一个「当前是否深色」的事实存在**三份**状态：`AppNavbar` 的本地 ref、
`appStore.darkMode`、`document.documentElement` 的 class 列表。刷新后
`initTheme()` 按存储值把页面设成深色、图标却从本地 ref 的 `false` 起算，
于是图标显示浅色；此时点击一次，`classList.toggle` 把深色页面翻成浅色 ——
**图标说的是"我要切到深色"，实际做的是切到浅色**。

顺带发现三个同源问题：

1. `darkMode` 初值是 `ref(false)`，正确值要等 `onMounted` 里的 `initTheme()` 才补上，
   深色用户每次刷新都能看到一帧浅色闪白。
2. `initTheme()` 会**重新解析**存储值。它的本意是"启动即同步"，但也就意味着若某处
   在会话内改过主题再调它，旧存储值会把新状态覆盖回去 —— 不是幂等的操作。
3. `ProfilePage.savePreferences` 用「先比较当前值、不同才 `toggle()`」的写法，正确性
   依赖比较口径与翻转方向严格互补，一旦写反就把主题翻到相反方向。

**修复**：

- 新增 `src/utils/themeManager.ts`（**不依赖 vue / pinia**，一是可被 esbuild 单独打包
  执行，二是主题状态要在 Pinia store 建立之前就能读到）。收口三件事：读持久化偏好、
  跟随系统 `prefers-color-scheme`、把状态落到 `<html>` 的 class。两处关键取舍：
  - `classList.toggle(name, force)` 用**两参**形式 —— 不带 `force` 的 `toggle` 依赖
    「当前是否已带该类」来翻转，历史 bug 正是导航栏自己翻转过一次之后方向就反了；
    两参形式是幂等的，传什么状态就是什么状态。
  - `localStorage` 访问即抛（隐私模式）、`matchMedia` 缺失 / 抛异常 / 返回畸形结果时，
    一律静默降级到浅色 —— 主题是锦上添花，不该拖垮整个应用启动。
  - 存储键沿用 `tf_theme`，老用户升级后偏好不丢；脏值（`'DARK'`、`'blue'`、空串）
    一律视为「没存过」，退化为跟随系统。
- `AppNavbar`：删掉本地 ref，图标绑定 `appStore.darkMode`，点击走 `appStore.toggleTheme()`。
- `stores/app.ts`：`darkMode` 初值改为 `ref(resolveInitialTheme())`（消除首帧闪白）；
  `initTheme()` 改为幂等（只落 DOM，不重解析存储）；新增幂等的 `setTheme(isDark)`，
  `toggleTheme()` 建立在它之上，避免两条路径走偏。
- `ProfilePage`：`appStore.setTheme(prefsForm.theme === 'dark')`，按表单值直设。

**验证**：新增 `scripts/verify-theme-sync.mjs` **19 项**（10 项 esbuild 打包真实
`themeManager.ts` 在会抛异常的假 `localStorage` / 缺失的 `matchMedia` 上执行 +
9 项扫全仓源码）。

- **反向验证 A**：三个文件还原到 HEAD，19 项中 **7 项契约红** —— 取证：
  `AppNavbar 仍在维护本地 darkMode ref`、`仍有绕过收口的直接 DOM 操作：AppNavbar.vue, stores/app.ts`、
  `darkMode 初值仍是硬编码 false（首帧会闪一下浅色）`、`initTheme 仍在重解析存储值`、
  `缺少幂等的 setTheme`、`仍在用「比较当前值再决定要不要 toggle」的脆弱写法`。
- **反向验证 B**：把 `themeManager.ts` 语义退化（去掉两处 try/catch、`toggle` 退回单参、
  脏值不退化），**4 项行为红** —— 取证：`"DARK" 被当成了合法偏好`、
  `safeWindow(...).matchMedia is not a function`、`SecurityError: get is denied` 抛给调用方、
  `toggle 调用应为两参形式，实际 ["toggle","dark",null]`。
- 恢复后 **19/19 全绿**；`npm run build`（`vue-tsc --noEmit` + vite）通过。

## [1.38.48] - 2026-10-14

### ISSUE-048：TripForm 无日期范围与标题校验，可提交结束早于开始的空标题行程（P2）

**现象**：新建行程时填「开始 2026-10-10、结束 2026-10-01、标题留空」，表单照常提交；
请求被后端接受，行程列表里的卡片天数显示为负数（或比实际少一天）。

**定位**：`frontend-new/src/components/trip/TripForm.vue`

```ts
// 修复前：只判断非空，从不比较先后
const canSubmit = computed(
  () => !props.loading && !!form.rawInput.trim() && !!form.timeStart && !!form.timeEnd
)
title: form.title.trim()   // 允许空串
```

两条破坏面：

1. **倒挂区间能入库**。`CreateTripRequest` 上的注解只有 `@NotNull`，服务端不校验
   `timeEnd > timeStart`，于是脏数据一路落库。`TripCard.dayCount` 用
   `Math.ceil((end-start)/86400000) + 1` 渲染，倒挂区间算出 ≤0 的天数。
2. **同一行程两套天数口径**。ISSUE-044 已把服务端统一到日历日口径
   （`TripDateUtils.calculateDays`，起止各算一天），前端卡片却仍在按**小时数**向上取整：
   5/1 22:00 → 5/2 10:00 服务端是 2 天，卡片显示 1 天。

另外 `TripForm` 的 placeholder 写着「留空则按规划城市自动命名」，但代码只是把空串发后端
(`title: form.title.trim()`）。后端 `TripService.createTrip` 确实有 `autoTitle` 兜底，
那个兜底却在请求发出之后才发生 —— 用户看到「创建成功」的 toast，回到列表才发现标题变成了
后端拼的名字，中间没有任何解释。

**修复**：

- 新增 `frontend-new/src/utils/tripValidation.ts`（**不引用 vue / vue-i18n / pinia**，
  便于 esbuild 单独打包后在 Node 里跑真实断言）：
  - `validateTripDateRange()` 返回 `{ ok, code, startMs, endMs, days, exceedsPlanningLimit }`，
    覆盖缺失 / 格式非法 / 结束未晚于开始三类原因码；天数走**日历日**口径。
  - `parseDateTimeLocal()` 手工拆字段后用 `new Date(y, mo-1, d, h, mi)` **回读比对**
    确认没有发生溢出 —— `new Date('2026-02-31T10:00')` 会静默变成 3 月 3 日，
    `'2026-01-01T24:00'` 会静默滑到次日零点，两者都必须在前端就被判非法。
  - `calendarDays()` 用自然日 0 点相减再 `Math.round`（夏令时切换日只有 23/25 小时，
    直接除一天 ms 会得到 0.958 / 1.04）。
  - `buildTripTitle()` 四级兜底：用户输入 → 显式城市 → 描述首句（≤20 字、按标点截断、
    不留尾标点）→ i18n 兜底文案；一律截断到 `MAX_TITLE_LENGTH`。
- `TripForm.vue`：`dateCheck` 参与 `canSubmit`；拆成 `basicReady`（描述+日期合法，草稿底线）
  与 `canSubmit`（再加 `!tooLongForPlanning`，用于「开始规划」）—— **保存草稿不受 60 天
  规划上限限制**，因为草稿不会立刻触发规划，而后端 `planningDays()` 的截断只影响规划路径。
  结束时间输入框加 `:min`，提交与存草稿前各自再做一次校验并 `toast.error`，行内显示天数
  或错误原因；标题框加 `maxlength`，标题为空时在下方提示将自动命名的结果。
- `TripCard.vue`：`dayCount` 改用 `Math.max(1, calendarDays(...))`，非法区间兜底到 1。
- 常量对账：`MAX_PLANNING_DAYS` 对齐后端 `TripDateUtils`（60），`MAX_TITLE_LENGTH` 对齐
  `CreateTripRequest.title` 的 `@Size(max=200)` —— 这两处由守卫脚本长期盯着。
- 新增中英文 `tripForm.validation.*` / `defaultTitle` / `autoTitleHint` 文案。

**为什么「超 60 天」不算校验失败**：后端真就接受这种行程，`planningDays()` 也只做截断。
一律禁掉会误伤「先存个 90 天草稿、之后再分段规划」的合法用法，所以做成「草稿可存、
规划拦下 + 说明理由」。

**验证**：新增 `scripts/verify-trip-form-validation.mjs` **25 项**（14 项 esbuild 打包
真实 `tripValidation.ts` 在 Node 中执行 + 11 项源码/常量对账）。

- **反向验证 A**：`TripForm.vue` / `TripCard.vue` 还原到 HEAD，25 项中 **8 项契约变红**
  （取证：`TripForm 未引入校验工具`、`timeEnd 输入框没有 min 约束`、`没有 toast 兜底提示`、
  `仍在把可能为空的标题原样发后端`、`TripCard 未复用统一口径`）。
- **反向验证 B**：把 `tripValidation.ts` 语义退化（去掉顺序检查、天数改回 `Math.ceil` 时长
  口径、日期改用 `new Date`、上限恒 false、标题退回朴素 trim），**9 项行为变红** ——
  取证：正常区间算出 `4` 天（应 3）、同日区间 `2` 天（应 1）、倒挂区间通过校验、
  `2026-02-31T10:00` 被误判合法（`1772503200000` = 真实日期是 3 月 3 日）、
  `buildTripTitle` 返回空串。
- 恢复后 **25/25 全绿**；`npm run build`（`vue-tsc --noEmit` + vite）通过。

## [1.38.47] - 2026-10-14

### 修复 P2 安全缺陷 ISSUE-047：令牌明文存 localStorage，401 兜底用整页硬跳转

- **问题描述**：
  1. `stores/auth.ts:19-20` 把 access 与 refresh token 一起写进 `localStorage`，
     `api/index.ts:15`、`api/auth.ts:17/26/58`、`router/index.ts:61` 四处直接读取；
  2. `api/index.ts:135/155` 在令牌不可恢复时执行 `window.location.href = '/login'`；
  3. 并发 401 没有任何去重，6 个请求失败就是 6 次重复跳转。
- **影响**：`localStorage` 对所有同源脚本、所有标签页开放且长期留存 —— 一次 XSS
  （或恶意浏览器扩展）就能取走两张票，refresh token 的存在把危害放大到"可长期续期"。
  硬跳转则整页刷新，正在填的表单、路由栈、滚动位置全部丢失；路径硬编码根，
  非根 base 部署（`/app/`）直接 404。
- **修复方案**：
  1. 新增 `src/utils/tokenStorage.ts` 统一收口：access → `sessionStorage`，
     refresh → **仅内存**；提供 `getAccessToken/setAccessToken/getRefreshToken/
     setRefreshToken/saveTokens/saveRefreshedTokens/clearAuthTokens`，
     并对 Storage 抛异常（Safari 隐私模式、配额超限）做内存降级；探活结果缓存，
     避免每次都写探测键。
  2. 新增 `migrateLegacyTokens()`，`main.ts` 启动时调用：旧 key 搬到新介质后
     `removeItem` 擦除，且不会用旧值覆盖已存在的新令牌。
  3. 新增 `src/utils/authRedirect.ts`（不依赖 axios / vue-router / i18n，便于直接打包验证）：
     `setUnauthorizedHandler` / `notifyUnauthorized` / `resetUnauthorizedGuard`，
     同一轮失效只触发一次；`router/index.ts` 在模块加载时注册处理器并在 `afterEach`
     解锁，`stores/auth.ts` 拿到新令牌后也解锁。
  4. `AuthPage` 新增 `redirectTarget()`：只放行站内相对路径（`//evil.com`、
     绝对 URL、`/login`、`/register` 一律落到 `/dashboard`），登录/注册成功后回跳。
  5. 路由守卫访问受保护路由时同步带上 `redirect`，口径与 401 处理一致。
- **验证方式**：新增 `scripts/verify-token-storage.mjs` **20 项** —— 行为测试 10 项用
  esbuild 打包**真实** `tokenStorage.ts` / `authRedirect.ts` 后在 Node 里配假
  Storage 执行（access 落 sessionStorage 且 localStorage 干净、refresh 在两个 Storage
  中都读不到、`saveRefreshedTokens` 同样分层、`clearAuthTokens` 三介质全空、
  `migrateLegacyTokens` 擦除旧键且不覆盖新令牌、Storage 抛异常时不崩、
  5 次并发 401 只触发 1 次跳转且 `reset` 后可再次触发、handler 未注册不抛异常）；
  契约测试 10 项扫 86 个 `.ts/.vue` 文件（全源码不再从 localStorage 读写令牌、
  拦截器里没有 `window.location`、`api/auth.ts` 与 `stores/auth.ts` 已收口、
  路由层带 redirect、`main.ts` 执行迁移等）。**反向验证**：6 个源文件还原到 HEAD 后
  **10 项契约全红**（取证：`src/api/auth.ts, src/api/index.ts, src/router/index.ts,
  src/stores/auth.ts` 仍在 localStorage 读写令牌、`仍有 window.location 赋值/取址`、
  `守卫重定向未带 redirect`），行为测试 10 项仍绿（它们是新增模块的自身契约）。
  `npm run build`（vue-tsc --noEmit + vite）通过并 robocopy 同步到 gateway static。

---

## [1.38.46] - 2026-10-14

### 修复 P2 数据正确性缺陷 ISSUE-046：落库活动时长可为负，被剔除的活动仍以 0 时长写入

- **问题描述**：
  1. `ResultPersistService.toActivityMap` 里 `map.put("durationMin", latestMin - earliestMin)`
     没有下限保护，`scheduledEnd` 直接用 `latestMin`；
  2. `IncrementalReplanner.mergeSolutions` 把被移除的活动标记成 `earliestMin = -1 /
     latestMin = -1`，`doPersist` 仍把它们一起发往 trip-service（只把 status 打成
     `removed`）；
  3. `buildStats` 用 `mapToLong(a -> latestMin - earliestMin)` 累加，负值直接进统计；
  4. `PlanningJobConsumer.parseTimeToMinutes` 缺 `endTime` 时返回 0，调用方无法与
     真实的 "00:00" 区分。
- **影响**：LLM 少给一个 `endTime`（这是常见的脏输出），该活动的时长就变成
  `0 - start + 1440`——09:00 开始的活动被算成 900 分钟；倒挂的活动落库成负数，
  前端渲染出倒序卡片，`stats.totalDurationMin` 被一条坏数据拉成负值。被剔除的活动
  虽然标了 `removed`，仍占着数据库行与前端列表。
- **修复方案**：
  1. 新增 `ResultPersistService.resolveDurationMin(act)`：时间窗合法取差值；被剔除
     （任一为 -1）返回 0；倒挂/零长依次回退 `minDurationMin` → `preferredDurationMin`
     → `DEFAULT_DURATION_MIN`（60）。`toActivityMap` 的 `scheduledEnd` 改由
     `earliestMin + durationMin` 推出。
  2. 新增 `isPersistable(act)`，`doPersist` 落库前与 `buildStats` 统计前用同一口径过滤，
     被剔除的活动不再出现在请求载荷里，丢弃数量记 WARN。
  3. `buildStats` 四个时长累加统一走 `resolveDurationMin`，`bufferDurationMin` 不会为负。
  4. `parseTimeToMinutes` 返回类型改 `Integer`（保留方法名），缺失/非法返回 `null`，
     新增 `hour ∈ [0,23]`、`minute ∈ [0,59]` 范围校验；`convertLlmActivities` 中
     `endTime` 缺失时按 `durationMin` 补齐，`durationMin <= 0` 兜底成 60，
     `travelTimeMin` 取 `Math.max(0, ...)`。
- **验证方式**：新增 `PlanningJobConsumerTimeParseGuardTest`（6 项，缺 endTime / 负时长 /
  跨午夜 / 跨天 / 解析返回值）与 `ResultPersistServiceDurationGuardTest`（16 项，时长与
  可落库判定、`toActivityMap` / `buildStats`、以及起一个 JDK `HttpServer` 假 trip-service
  直接检查**发出去的 JSON 载荷**里每个活动 `durationMin > 0`、结束晚于开始、被剔除的
  活动不在 `activities` 中）。反向验证：把实现语义还原到修复前，22 项中 14 项变红
  —— 载荷里活动数 3 vs 1、`stats.totalDurationMin` 为 `-740`（应为 120）、缺 `endTime`
  的活动 `endMin` 为 1440（应为 630）。

---

## [1.38.45] - 2026-10-14

### 修复 P2 健壮性/安全缺陷 ISSUE-045：高德路线/地理编码解析在异常响应下 NPE，且 GeocodeCacheRepository 存在 ${} 注入点

- **问题描述**：
  1. `RouteService.parseAmapRouteResponse` 在 `response == null || status != 1` 分支里
     仍调用 `response.get("info")` —— 空响应必然 NPE；`status == 1` 时 `route` / `paths`
     未判空就直接 `route.get("paths")` 与 `paths.get(0)`。公交解析同一个模子。
  2. `GeocodeService` 对 null 的 `location` 做 `split(",")`、坐标不足两位时取 `coords[1]`，
     百度的 `result` / `location` 未判空且把值强转成 `Number`。
  3. `GeocodeCacheRepository.findByHashes` 用 `WHERE query_hash IN (${hashes})`
     —— `${}` 是 MyBatis 文本替换，同文件 `findByHash` 用的是预编译 `#{}`。
- **影响**：错误信息变成 NPE / 越界文案。最要命的是这些异常都被外层 `catch (Exception)`
  兜住降级，日志里只剩"高德骑行规划失败: null" —— 真正的原因（限流、key 失效、
  响应结构变化）被彻底盖掉，线上排查时拿不到任何有效信息。`${hashes}` 当前无调用点，
  但一旦接上批量地理编码就是真实注入点：哈希由用户输入的地点名算出。
- **修复方案**：
  1. 空响应 / `status != 1` 分支拆开：空响应给"高德返回为空响应"，错误分支用
     `getOrDefault("info", "UNKNOWN_ERROR")`；`route` / `paths` / 首条路径逐层判空，
     失败响应统一走新增的 `routeFailure(mode, message)`。
  2. 地理编码四个解析方法统一加判空与格式校验，新增 `splitLngLat()`（缺失或不足两位
     返回 null）与 `toDoubleOrNull()`（解析不了返回 null）两个安全取值辅助。
  3. `findByHashes` 改为 `<foreach>` + `#{}`，入参从 `String` 收紧为 `List<String>`；
     空列表退化成 `1 = 0`，避免生成语法非法的 `IN ()`。
  4. 六个解析方法从 `private` 改为**包级可见**：这些分支只在外部 API 返回脏数据时才走到，
     靠 mock WebClient 走公开入口很难稳定覆盖，直接调用才能形成可靠守卫。
- **附带修掉的缺陷（写守卫时暴露，issue 原文未提）**：`GeocodeResponse.of(...)` 有
  11 参（带 location）与 10 参（不带 location）两个重载，百度地理编码与两个逆地理编码
  的调用少传了一个参数，匹配上 10 参重载：
  - 逆地理编码：多传的空 `""` 被当成 province，导致**省/市/区整体错位一位**
    （province 永远为空串、city 收到省、district 收到市、区被塞进 poiType 后丢失）；
  - 百度地理编码：WKT 被当成 province，省市同样错位，且 `lat`/`lng` 是反着传的
    —— **经纬度颠倒**。反向验证实测 `expected: <39.909> but was: <116.397>`。
- **验证方式**：
  - `AmapResponseParseRobustnessTest`（34 项）：直接调用解析方法，覆盖空响应、
    `status != 1` 有/无 info、字段缺失、坐标格式非法、正常解析保序
    （高德 `location` 是 `lng,lat`）、以及"省市区不得错位 / 经纬度不得颠倒"的回归断言。
  - `GeocodeCacheRepositorySqlTest`（9 项）：不是扫源码文本，而是让 MyBatis 真正解析
    `@Select` 注解、用带注入载荷的参数生成 `BoundSql`，断言载荷出现在**绑定参数**
    里（`__frch_hash_*`）而不是 SQL 文本里，并核对占位符数量与空列表退化。
  - **反向验证**：三个源文件还原到 HEAD 后 **43 项变红 36 项**：
    - SQL 9 项中 8 项红，实测到 `SELECT * FROM geocode_cache WHERE query_hash IN
      ([x') OR 1=1 -- , normal-hash])` —— 载荷被原样拼进 SQL，注入点坐实；
    - 解析 34 项中 28 项红（12 处 NPE、数组越界、`NumberFormatException`、
      `ClassCastException`，外加经纬度颠倒与省市区错位）。

---

## [1.38.44] - 2026-10-14

### 修复 P2 功能正确性缺陷 ISSUE-044：内联回退规划天数少算一天，且存在一行恒等的死分支

- **问题描述**：`InlinePlanningService.planTrip` 用
  `Math.max(1, Duration.between(start, end).toDays())` 计算天数 —— 这是**时长折算**，
  而正确口径是 `TripService.calculateDays` 用的日历日
  （`DAYS.between(start.toLocalDate(), end.toLocalDate()) + 1`，起止各算一天）。
  5/1 10:00 → 5/3 18:00：正确 3 天，此处算出 2 天；5/1 22:00 → 5/2 10:00：正确 2 天，
  此处算出 0 天。紧随其后的 `totalDays = hours >= 4 ? 1 : 1` 两个分支恒等，
  不但没有修正问题，还把它伪装成"考虑过不足一天的情况"。
- **影响**：LLM / 网络不可用走内联回退时，行程**整整少一天甚至少两天** ——
  最后一天的所有活动（景点、餐食、交通）直接不生成。回退本就是异常路径，
  用户看到的是"断网后行程莫名少了一天"，很难与天数算法联系起来。
- **根因**：同一份天数口径在三个地方各自实现（trip-service 内联规划、
  trip-service 详情统计、plan-service 本地回退），其中两处用时长折算。
  口径分散在跨服务、跨入口的位置，改一处不会想起另一处。
- **修复方案**：
  1. 新增 `com.tripplanner.common.util.TripDateUtils`，统一提供日历日口径的
     `calculateDays(LocalDateTime, LocalDateTime)` / `calculateDays(LocalDate, LocalDate)`，
     以及规划路径专用的 `planningDays()`（日历日口径 + 截断到 `MAX_PLANNING_DAYS=60`）；
  2. `TripService.calculateDays` 与 `InlinePlanningService.planTrip` 均改为调用它，
     删除恒等分支与不再需要的 `Duration` 导入；
  3. plan-service 的 `generateLocalItinerary`（原 `ceil(Duration.toHours() / 24)`）
     与 `calcTotalDays` 一并收敛到 `TripDateUtils`，消除同文件内口径不一致。
- **附带修掉的隐患**：规划路径的天数没有上限，而起止时间由用户提交、服务端只校验
  非空（`CreateTripRequest` 仅 `@NotNull`）。反向验证时旧代码对"100 年后"的跨度
  实测产出 `totalDays = 36524`，即循环生成约 3.6 万天的活动。
  现由 `planningDays()` 截断到 60 天；统计口径仍返回真实天数，不受截断影响。
- **验证方式**：
  - 新增 `TripDateUtilsTest`（14 项，common-module）：跨天、跨日不足 24 小时、
    同一天、跨月、跨年、闰年 2 月、结束早于开始、起止为 null、日期版一致性、
    极端跨度不溢出（用 `LocalDate.MIN` → `LocalDate.MAX` 断言截断到
    `Integer.MAX_VALUE`）、规划截断、常量自洽。
  - 新增 `InlinePlanningDaysTest`（9 项，trip-service）：**真实调用**
    `planTrip(Trip)`，断言 `stats.totalDays` 与"活动里 `day` 字段是否从 1
    连续覆盖到期望天数" —— 少算一天时最后一天的活动会整个消失，
    这是用户能直接看见的后果，比只断言统计数字更能防止回归。
  - **反向验证**：`InlinePlanningService.java` 还原到 HEAD 后 **9 项变红 6 项**
    （3 天算成 2 天、2 天算成 1 天、跨月跨年各少一天、无城市提示少两天、
    大跨度未截断 36524），恢复后 23/23 全绿。

---

## [1.38.43] - 2026-10-14

### 修复 P2 性能缺陷 ISSUE-043：行程列表 N+1 查询，每条行程额外查一次版本

- **问题描述**：`TripService.toResponse` 对每条行程调用 `enrichListMeta`，后者执行
  `versionRepository.findById(trip.getCurrentVersionId())` 并整行取出（含
  `activities` / `routes` / `conflicts` / `solver_meta` 大 JSON 列）后全量反序列化。
  `listTrips` 与 `listPublicTrips` 都走这条路径 —— size=20 即 1 + 20 次查询与
  20 次大 JSON 解析，而 `/api/trips/public` 是 permitAll 接口，可被匿名请求放大。

- **原因分析**：
  1. **"逐条查"是 ORM 场景里最容易写出来的默认形态**。`toResponse` 只认单个
     `Trip`，调用方在循环里 map 它，N+1 就这么产生了 —— 单一职责在"入参是单个对象"
     这个粒度上反而掩盖了批量需求。
  2. **取了整行但只用三列**。MyBatis-Plus 的 `findById` 无差别 `select *`，
     而列表卡片只需要 `stats.city` 与 activities 的数量和前 6 个地标名。
  3. **摘要信息没有可复用的来源**，只能靠解析大 JSON 现算。

- **修复方案**：
  1. 新增 `loadCurrentVersions(List<Trip>)`：收集去重后的 `current_version_id`，
     一次 `where id in (...)` 批量取回，按 id 建 Map 后传给 `toResponse(trip, version)`；
     批量失败返回空 Map 让调用方回退逐条查询（fail-open，列表不能因一次批量失败整体报错）。
  2. 批量查询显式 `select(id, stats, activities)`，只取用得上的三列。
  3. 活动数优先取 `stats.totalActivities`；该字段缺失时才回退解析 activities 长度。
     单个 activities 超过 512KB 直接跳过解析（列表卡片不值得为一条超长行程变慢）。
  4. **关键实现选择**：用 `QueryWrapper` + 列名常量，**不用** `LambdaQueryWrapper` + 方法引用。
     后者要靠 MyBatis-Plus 的 lambda 缓存（`TableInfo`）解析 `SFunction`，
     而该缓存只在 Spring 上下文里由 `MybatisPlusAutoConfiguration` 初始化 ——
     一旦拿不到就抛 `can not find lambda cache for this entity`，被 fail-open 的 catch
     兜住后**静默退回逐条查询**，这条 N+1 修复就成了"看环境心情"的行为，且没人看得见。
     这是本次实现中唯一一个"能让修复失效于无形"的点，必须通过列名常量 + 对账用例固定住。

- **验证**：新增 `trip-service` 守卫 `TripServiceListQueryCountTest`（12 项），
  用 Mockito 直接数 repository 调用次数 —— 断言"20 条行程 = 1 次 `selectList`、
  0 次 `findById`"、共享版本去重（3 条行程共享 1 个版本时 in 参数为 1 个）、
  批量失败回退、详情只查 1 次、超大行程跳过解析、列名与实体 `@TableField` 对账等。
  **反向验证**：`TripService.java` 还原到 HEAD 后 **9/12 变红**（含 20 条行程仍逐条
  `findById`、公开列表同样 N+1、活动数退回 0、超大行程仍被解析），
  3 项仍绿（批量失败回退、空列表、列名对账 —— 这三条在旧代码下本就成立）。恢复后 12/12 全绿。

- **过程中抓到的两处真实缺陷**（写守卫时暴露，issue 原文未提）：
  1. `Map.of().get(null)` 抛 NPE —— 草稿行程（`current_version_id` 为 null）
     进列表会让整个接口 **500**。改为调用处显式判空。
  2. 空白的 `current_version_id`（`"  "`）也会被拿去 `findById` 查一次库；
     判空口径与批量加载对齐为"null 或空白"。

---

## [1.38.42] - 2026-10-13

### 修复 P1 前端-性能缺陷 ISSUE-042：TripMap 大行程下串行 POI 补全 + N-1 次路径规划，界面卡死并打爆后端

- **问题描述**：`TripMap.vue` 在大行程（5 天 30+ 活动、部分坐标缺失）下有三处叠加的性能缺陷：
  1. `fillMissingCoordsByPlace` 用 `for (const activity of missing) { await new Promise(...) }`
     **逐个串行**调用高德 `PlaceSearch` —— 30 个缺坐标活动就是 30 × RTT，且回调式 SDK
     在鉴权失败 / 网络异常时**永不触发回调**，整个 Promise 永久 pending，界面一直转圈。
  2. `loadRealRoutes` 对每两个相邻活动发一次路径规划，并用 `Promise.all(pairs.map(...))`
     一次性全部发出（30 活动 = **29 个并发请求**），直接打爆 `/api/plan/map/route`；
     而后端 `RouteService.throttleAmap()` 是实例级 `synchronized` 串行节流
     （每请求至少 200ms），29 个请求会把 plan-service 的 WebFlux 工作线程占满。
  3. `watch(() => props.activities, ..., { deep: true })` —— 任意一个字段（评分四舍五入、
     临时字段、父组件重新赋值的对象引用）变化都会整套重跑 `resolveGeo()` +
     `loadRealRoutes()` + `fillMissingCoordsByPlace()`，拖拽 / 保存 / 轮询叠加时
     几百毫秒内连开十几轮。

- **原因分析**：
  1. **把"能跑通"当成了"能规模化"**：串行 `for + await` 在 3 个活动的 demo 行程上
     完全没问题，缺陷只在活动数量增长后显形 —— 典型的"没有并发预算"的代码。
  2. **`Promise.all` 是最常见的"看起来并发很棒"的陷阱**：它没有任何并发上限，
     请求数随输入线性增长，而后端 QPS 是固定的；前端越"快"，后端越先崩。
  3. **缓存缺位**：同一趟行程来回切换视图、甚至同一 POI 名在行程里出现多次，
     都会重复请求；坐标浮点抖动（30.5728001 vs 30.5728）还会让本该命中的缓存 miss。
  4. **`deep: true` 是最省事的写法，也是最贵的**：它把"引用变了"等同于"内容变了"，
     而父组件每次 `fetchTrip` 都会给出新数组、新对象。

- **修复方案**：
  1. 新增纯函数模块 `frontend-new/src/utils/mapPerf.ts`：`mapWithConcurrency`（有限并发、
     保序、失败隔离）、`BoundedCache`（FIFO 有界，默认 500 条）、`routeSegmentKey`
     （坐标量化到 1 米 + 出行方式归一）、`poiCacheKey`、`activitySignature`、
     `createDebouncedRunner`，全部不依赖 Vue，可被守卫脚本直接构建执行。
  2. POI 补全：先按查询名聚合成 `jobs` 并回填 `poiCoordCache` 命中项，
     再 `mapWithConcurrency(pending, POI_CONCURRENCY=3, ...)`；新增 `searchPoiCoord`
     带 8s 超时兜底，杜绝"回调永不触发 → 流水线挂死"。
  3. 路径规划：每段算 `routeSegmentKey` → 命中 `routeLineCache` 直接复用 →
     未命中的按 segKey 去重后 `mapWithConcurrency(pending, ROUTE_CONCURRENCY=3, ...)`，
     同段结果回填到所有相同 segKey 的下标。
  4. watcher 改为比对 `activitySignature` 并短路，命中后经 `createDebouncedRunner(300ms)`
     合并；`onUnmounted` 调 `geoRunner.cancel()`。
  5. 新增守卫脚本 `scripts/verify-tripmap-throttle.mjs`（27 项）做回归。

- **验证**：`node scripts/verify-tripmap-throttle.mjs` **27/27 通过**；
  **反向验证**：`TripMap.vue` 还原到 HEAD 后 **10 项契约测试全部变红**
  （`未使用 mapWithConcurrency`、`仍在用 Promise.all(pairs.map(...))`、
  `未找到基于 activitySignature 的 watcher` 等），行为测试 17 项仍绿（新模块不受影响），
  恢复后 27/27 全绿。30 活动模拟：POI 补全 12 个缺坐标活动去重后只发 4 次请求、
  路径规划首轮 29 次（峰值并发 ≤ 3）、二轮 **0 次**。
  前端 `npm run build`（vue-tsc + vite）通过并同步到 `gateway/src/main/resources/static`；
  全仓 `mvn -B clean test`：**BUILD SUCCESS，744 全绿**（本次未改后端，基线不变）。

---

## [1.38.41] - 2026-10-13

### 修复 P1 部署-可靠性缺陷 ISSUE-041：健康检查存在假就绪，数据库仅查端口监听就启动全部服务

- **问题描述**：三条互相独立的假信号，共同点是"脚本说没问题，实际全是问题"：
  1. `Test-HttpUp` 依次试 `/actuator/health` 与 `/`，拿到 2xx/3xx 即判 UP。gateway 的
     `spaFallbackFilter` 对任意非 `/api|/ws|/actuator` 路径恒返回 200 + index.html，
     于是 health 返回 503 时回退到 `/` 拿到 200 —— 熔断开路、下游全挂时 gateway 照样
     被判 UP。停掉 trip-service 后 `start-all.ps1 -Action status` 仍显示 gateway 正常。
  2. 基础设施只做 `Test-Port 3306`。MySQL crash-recovery 期间端口已 Listen 但拒绝
     连接，脚本照样把 6 个服务丢出去（每个仅隔 700ms），得到 6 份"连不上数据库"的日志。
  3. 启动前 `Remove-Item` 清空 `*.log` / `*.err.log` / `*-spring.log` —— "上次为什么崩"
     恰好就写在里面，每次重启都把唯一的证据抹掉。

- **原因分析**：
  1. **把"能拿到 200"当成"服务健康"**。Actuator 的语义是 503 表示 DOWN，
     写了回退路径等于给自己开了一条绕过语义的捷径；而 SPA fallback 恰好让这条捷径
     在 gateway 上 100% 命中。
  2. **"端口在 Listen"是可用性最弱的代理指标**。它只证明有进程在 accept，
     不证明账号能登、库存在、表齐全。crash-recovery 是这类代理指标最典型的反例。
  3. **启动顺序被当成"尽力而为"**。6 个服务有明确依赖（其它服务都要拿 auth 的公钥
     验签、gateway 要转发给前面全部服务），却用固定 700ms 间隔代替真实依赖等待。

- **修复方案**：
  1. `Test-HttpUp` 拆成 `Get-Health`（返回 `Up` + `Status`）与布尔包装：只请求
     `/actuator/health`、状态码必须 200、响应体必须解析出 `"status":"UP"`。
  2. 新增 `Invoke-MySqlRows` / `Wait-MySqlReady` / `Test-MySqlSchema`；`Ensure-Infra`
     返回布尔值，未就绪即中止启动（`-SkipInfra` 可强制）。
  3. 新增 `$StartTiers` 分层启动 + 每层 `Wait-Health -Names` 真实等待。
  4. 新增 `Archive-Log` / `Prune-Archives` 取代 `Remove-Item`。

- **踩坑（值得记住）**：PowerShell 的 `return @(...)` 是把数组元素**逐个**写进输出流，
  单元素数组落到调用方手里就成了标量字符串 —— `$rows[0]` 取到的是首字符 `t` 而不是
  `trip_planner`，于是"数据库明明存在却报不存在"。修法是 `return ,$rows`（一元逗号
  把数组整体当一个对象写出）。这个坑在 `SELECT 1` 上不显形（`'1'[0]` 还是 `1`），
  只在长字符串结果上暴露。

- **验证**：新增 `StartScriptFalseReadyTest`（11 项：静态 9 项 + Windows 实跑 2 项）。
  实跑用 JDK 自带 `HttpServer` 在 8086 起一个"health 503 + `/` 200 index.html"的假
  gateway，跑 `-Action status` 断言它不再被判 UP；再用 health 200 做正对照，证明检查
  不是"一律判死"。**反向验证：脚本还原 HEAD 后 10/11 变红**，运行层探针直接抓到
  `gateway 8086 ... UP`（health 明明 503）。真实环境演练：MySQL 可连接 / 库存在 /
  缺 3 张表已告警 / Redis 有 PONG。全仓 `mvn -B clean test`：**744 全绿**（733 + 11）。

- **遗留**：
  1. 本机 `trip_planner` 库缺 `audit_logs` / `pois` / `system_configs` 三张表
     （`01_schema.sql` 里都有），需执行 `init-sql\01_schema.sql` + `02_indexes.sql` 补齐。
  2. 未做"真起 6 个服务 + 分层等待"的端到端演练 —— 需要 Kafka 就绪，
     本机 Docker daemon 未运行。
  3. Docker daemon 未运行时 `docker ps` 会往 stderr 刷 `NativeCommandError`，
     已被 try/catch 兜住不影响流程，但输出较吵，可另开 issue 收口。

---

## [1.38.40] - 2026-10-13

### 修复 P1 安全-配置缺陷 ISSUE-040：start-all.ps1 把 API 密钥放在 JVM 命令行参数，本地任意用户可读明文

- **问题描述**：脚本从 `.env` 白名单读出 `AMAP_API_KEY` / `ZHIPU_API_KEY` 后，用
  `-Damap.api-key=` / `-DLLM_API_KEY=` / `-DZHIPU_API_KEY=` 传给 `java.exe`。
  `-D` 参数会进入**完整命令行**，任何本地用户都能用任务管理器、
  `Get-CimInstance Win32_Process`、`wmic` 读到明文，进而盗用产生资费/配额损失。
  `$allowedEnvKeys` 白名单"只取指定 key"的设计本身是对的，但被"取值后走命令行传递"
  这一步完整抵消。

- **原因分析**：
  1. **把 `-D` 当成"传配置"的通用手段**是根因。`-D` 是 JVM 系统属性，必然出现在
     进程命令行里；而命令行在 Windows 上对本地用户基本是公开可读的。
  2. **白名单与传递方式被拆成了两件事**。白名单负责"少读"，传递方式负责"怎么给"，
     后者错了前者就白做 —— 这是本缺陷最值得记住的一点。
  3. **`.env` 里明明有 `LLM_API_KEY`，脚本却没用它**：它不在白名单里，脚本只能拿
     `ZHIPU_API_KEY` 去冒充并塞进 `-D`。也就是说，"绕过白名单改用 `-D`"这个动作
     本身就是缺陷的形态，不是某个临时的权宜之计。

- **修复方案**（采纳建议 1 + 3，**未采纳建议 2**）：
  1. 三处 `-D` 全部删除；密钥改由 `Set-InjectedEnv` 写进 **Process 作用域**，
     `Start-Process` 创建子进程时由 CreateProcess 复制一份环境快照。
     不采纳 `SPRING_APPLICATION_JSON`：它是把整段 JSON 塞进**一个环境变量**，
     要求脚本自己拼 JSON（转义出错就是启动失败），而可读性与直接用同名环境变量等价、
     排查更难 —— 让 Spring 的 relaxed binding 去映射同名环境变量更省事也更不易错。
  2. 新增 `$llmOnlyKeys`，智谱 Key **只在 plan-service 的启动窗口内**注入，
     `Start-Process` 一返回立刻撤（子进程快照已拿走，后续改动不影响它）。
  3. 新增 `Set-InjectedEnv` / `Restore-InjectedEnv`：注入前记录原值，退出时还原
     （原本不存在传 `$null` 即删除）。既不留明文，也不误删用户自设的同名变量。
  4. 主流程改为**单一出口**（各分支只写 `$exitCode`，末尾 `Restore-InjectedEnv; exit`），
     构建失败等 4 条提前退出路径也补上还原。
  5. 白名单补齐 `AMAP_API_SECRET` / `BAIDU_API_KEY` / `BAIDU_API_SECRET` /
     `LLM_API_KEY`，并做 `ZHIPU_API_KEY` ↔ `LLM_API_KEY` 双向补齐。

- **附带发现（issue 原文未提）**：
  1. **白名单漏了 4 个密钥** —— `plan-service` 的 `llm.api-key: ${LLM_API_KEY:}`
     一直在读一个从没被注入的变量；`amap.api-secret` / `baidu.*` 同理。
     故障形态是"`.env` 里配了却静默失效"，比报错更难查。
  2. **原脚本注入 `ZHIPU_API_KEY` 后从不清理**。在交互式 PowerShell 会话里跑完脚本，
     密钥会一直挂在那个会话上，session 内后续启动的任何进程都能读到 ——
     这是同一缺陷的另一半，反向验证时实跑探针直接抓到 `RESIDUE:ZHIPU_API_KEY`。
  3. 本机 `AMAP_API_KEY` **已被历史 `run.bat` 的 `setx` 持久化到 User 作用域**
     （实测有值）。不在本次脚本改动范围内，建议手工清掉：
     `[Environment]::SetEnvironmentVariable('AMAP_API_KEY', $null, 'User')`。

- **验证方式**：
  1. 静态复核：`grep -E '\-D[A-Za-z0-9_.\-]*(KEY|SECRET|PASSWORD|TOKEN|api-key)' start-all.ps1`
     结果为空；`-Dfile.encoding` / `-Dsun.jnu.encoding` / `-Dlogging.file.name` 仍在。
  2. 机制实跑：父进程设 `TF_GUARD_SECRET`，`Start-Process` 起 `cmd /c set` 能读到该值，
     证明子进程确实继承进程级环境变量（写守卫时也按同样方式验证）。
  3. 脚本实跑：`-Action status` 走通、无解析/运行时错误、退出后 9 个密钥零残留。
  4. 新增 `StartScriptSecretLeakTest` 10 项；反向验证（脚本还原 HEAD）**6/10 变红**，
     恢复后 10/10 全绿。
  5. 全仓 `mvn -B clean test`：**BUILD SUCCESS，733 全绿**（723 + 10）。

- **遗留**：未做"真起 6 个服务后读 java.exe 命令行"的端到端复核 —— 本机 `target/`
  已被 `mvn clean` 清空，`-Action start` 会触发全量打包且需 MySQL/Redis 就绪。
  建议下次起服务时顺手 `Get-CimInstance Win32_Process -Filter "Name='java.exe'"`
  `| Select CommandLine` 复核一次。

---

## [1.38.39] - 2026-10-13

### 修复 P1 依赖-安全缺陷 ISSUE-039：Spring Boot BOM 与显式覆盖版本混装两个大版本线，且 3.1.x 已 EOL

- **问题描述**：父 POM 一边 import `spring-boot-dependencies:3.1.5`（对应 Spring Framework
  6.0.13），一边用 4 个属性把单个构件"提拔"到另一条线：`spring-boot-starter-data-redis` /
  `spring-boot-starter-test` → `3.2.5`（要求 Framework 6.1.x）、`spring-kafka` → `3.1.2`
  （3.1.5 管理的是 3.0.x）、Spring Security → `6.2.4`（要求 6.1+）。于是同一个应用里
  同时存在两个 Boot 大版本线的构件。此外 Boot 3.1.x 开源支持已结束，后续 CVE 无处可修。

- **原因分析**：
  1. **"用属性覆盖 BOM 版本"看着 harmless，实则必然漂移**。这 4 个属性旁边的注释写着
     "避免 Spring Cloud BOM 覆盖"，但它真正做的是把单个构件钉死在某个版本上；
     Boot 升级时这些属性不会被同步，于是每次升级都在制造新的混装。
  2. **混装的伤害是运行期、随机、且难归因的**。编译期只看 API 签名，两个版本线的
     `spring-core` / `spring-security-core` 在 classpath 上只能留一个（Maven 近者优先），
     于是某些路径按 6.0 编译、却跑在 6.1 上（或反之），表现为偶发
     `NoSuchMethodError` / `NoClassDefFoundError`，且只在特定代码路径上触发。
  3. **"不写插件版本"不是继承 BOM**：7 个模块的 `spring-boot-maven-plugin` 都没写
     `<version>`，Maven 对无版本插件按元数据 **LATEST** 解析 —— 本地仓库已下载
     4.0.7 / 4.1.0 / 4.1.1，远端 `<latest>` 为 4.2.0-M2。日常 `mvn test` 不执行
     `repackage`，所以一直没暴露。
  4. **有些构件两条 BOM 都不管**：`com.nimbusds:nimbus-jose-jwt` 既不在 Boot BOM 也不在
     Spring Security BOM 里（删掉 pin 后 Maven 直接报 `dependencies.dependency.version is
     missing`，实测确认），只能保留 pin —— 而 pin 一旦保留就必须与 Spring Security
     实际依赖的版本对齐，否则是同一类运行期时炸弹。

- **修复方案**：
  1. Boot `3.1.5` → `3.5.16`，Cloud `2022.0.5` → `2025.0.3`。**停在 2025.0.x**：查远端
     metadata 确认 2025.1.x 已把 `spring-cloud-starter-gateway` 改名为
     `spring-cloud-starter-gateway-server-webflux`（5.x），不把构件改名与版本线升级捆绑做。
  2. 4 个覆盖属性 + `dependencyManagement` 里对应 4 个条目**整块删除**，全部交给 BOM。
  3. 清掉 `lettuce-core 6.3.0.RELEASE` 与无人引用的 `<kafka.version>3.6.1<...>`。
  4. `pluginManagement` 里显式声明 `spring-boot-maven-plugin` 版本为 `${spring-boot.version}`。
  5. `nimbus-jose-jwt` pin 改为 `9.37.4`（Spring Security 6.5.11 的 `spring-security-oauth2-jose`
     实际依赖版本；原 9.37.3 与旧的 6.2.4 所依赖的 9.24.4 亦不一致）。
  6. springdoc 6 处硬编码 `2.3.0` → 父 POM `${springdoc.version}` = `2.8.17`。
  7. 新增 `security-scan` profile 接入 OWASP dependency-check（`failBuildOnCVSS=7`，默认不激活）。
  8. 代码侧：`Utf8EncodingFilter` 改用 `HttpMethod.POST.equals(original.getMethod())`
     （Spring Framework 6.2 移除了 `HttpRequest#getMethodValue()`，javap 确认）。

- **验证方式**：
  1. 新增 `DependencyVersionAlignmentTest`（common-module，9 项）：静态层解析父/模块 POM
     （禁止 `<spring-*.version>` 覆盖、dependencyManagement 不得 pin Spring 构件、Boot ≥ 3.5.0、
     Boot↔Cloud train 成对、模块不得 pin Spring 构件、插件必须对齐 `${spring-boot.version}`、
     springdoc 必须集中引用、Nimbus pin 等于 Security 实际依赖版本）+ 运行层读取 classpath
     上真实生效的 `SpringBootVersion` / `SpringVersion` / `SpringSecurityCoreVersion` 确认同属一线。
  2. **反向验证**：父 POM 与 7 个模块 POM 还原到 HEAD 后 **8/9 变红**（唯一没红的是
     "模块不得 pin Spring 构件"，它守的是另一种失效模式，HEAD 版本本来就不 pin）；
     恢复修复后 9/9 全绿。
  3. `mvn dependency:tree` 实测全仓 Spring 构件只有一条线（3.5.16 / 6.2.19 / 6.5.11 / 3.3.16）。
  4. 全仓 `mvn -B test`：**BUILD SUCCESS，723 全绿**（原 714 + 新增 9）。

## [1.38.38] - 2026-10-13

### 修复 P1 安全-部署缺陷 ISSUE-038：docker-compose 中间件对外裸奔、root 运行、挂载 docker.sock

- **问题描述**：`docker-compose.yml` 里所有中间件的 `ports` 都省略了 IP，Compose 默认
  绑定 `0.0.0.0`（所有网卡）。其中 **redis 还没有 `--requirepass`**，
  于是开发机一旦接入局域网/公网，就是"Redis 可无口令任意读写（写 RDB 即可提权）、
  MySQL 3307 / Kafka 9092 可直连"。此外 `jaeger` 显式 `user: root`，`vector` 挂载了
  `/var/run/docker.sock` 与 `/var/lib/docker/containers`，MySQL 健康检查把 root 口令
  明文写进了容器命令行。

- **原因分析**：
  1. **`ports` 语法的默认行为是危险的**：`"6379:6379"` 与 `"0.0.0.0:6379:6379"` 等价，
     但前者看起来"人畜无害"。开发环境长期只有一台机器，问题因此从不暴露。
  2. **"口令放命令行"是隐形泄露面**：`mysqladmin ping -p${MYSQL_ROOT_PASSWORD}`
     会被记进容器的 `Config.Cmd`，`docker inspect` 一查就有，宿主机 `ps` 也能看到。
     正确做法要么走环境变量，要么用"能连上即算活着"的探测。
  3. **`:ro` 对 docker.sock 是假安慰**：套接字上的"只读"限定的是文件权限，
     而容器实际是通过它对 Docker **API** 发任意请求 —— 起一个 `--privileged`
     新容器把宿主 `/` 挂进去即可拿到 root。这不是"读写文件"的问题。
  4. **删 `user: root` 不等于自动变安全**：必须先确认镜像自身的默认用户。
     查 `jaegertracing/all-in-one` v1.50.0 的 Dockerfile 后确认其声明了 `USER 10001`，
     所以直接删掉这行即落到非 root；若镜像默认 root，则必须显式指定一个非 root 用户。

- **修复方案**：
  1. 全部 `ports` 写成 `"127.0.0.1:HOST:CONTAINER"`。
  2. redis 加 `--requirepass`，口令来自 `REDIS_PASSWORD`，并写成 `$$REDIS_PASSWORD`
     由容器内 shell 展开，避免 Compose 就地替换把明文烧进镜像配置。
  3. jaeger 删掉 `user: root`。
  4. vector 加 `profiles: ["observability"]` 默认不启动 + `no-new-privileges`。
  5. MySQL 健康检查改为 `mysqladmin ping -h 127.0.0.1`（不带口令）。
  6. 统一 6 个服务的 Redis 配置前缀，并补齐 `.env` / `.env.example` / `start-all.ps1`
     的 `REDIS_PASSWORD` 注入链路。

- **验证方式**：
  1. `docker compose --env-file .env config` **解析通过（exit 0）**，输出中所有
     published 端口均带 `host_ip: 127.0.0.1`。
  2. 新增静态守卫 `DockerComposeSecurityTest` **9/9 通过**；反向验证（把
     `docker-compose.yml`、6 个 `application.yml`、3 个 `TokenBlacklistRedisConfig`、
     `start-all.ps1` 还原到 HEAD）**9/9 全红**，恢复后 9/9 全绿。
  3. 全仓 `mvn -o test` BUILD SUCCESS。

- **遗留**：
  1. 端口改绑回环后，**从容器/其它机器访问**这些中间件需要走反向代理或 SSH 隧道；
     若 CI 依赖直连，需要相应调整。
  2. jaeger 若此前已用 root 建过 `jaeger_data` 卷，卷内文件属主是 root，
     切到 `USER 10001` 后会无写权限 —— 需先重建卷（`docker compose down -v`）。
  3. 未做真实容器启动验证（本机 Docker 守护进程未运行），建议上线前
     `docker compose up -d` 手验一次 redis 需要口令、jaeger 非 root。

---

## [1.38.37] - 2026-10-13

### 修复 P1 数据-一致性缺陷 ISSUE-037：init-sql 与实体双向漂移（缺 2 张表 / 缺 3 个 version 列 / 几何列三方口径不一致）

- **问题描述**：`init-sql/*.sql` 是全新环境的唯一建库来源，但它与 Java 实体早已各走各的：
  1. `Notification` / `GeocodeCache` 两个实体存在且线上库有表，**四个 SQL 脚本里连一句 DDL 都没有**
     （线上是手工建的）。按脚本全新建库后通知列表 / 未读数 / 标记已读 / WebSocket 写历史
     一律 `ERROR 1146`；地理编码缓存同理，退化为每次规划都打高德、QPS 打满限流。
  2. `users` / `trips` / `trip_versions` 三张表都没有 `version` 列，而 `User` / `Trip` /
     `TripVersion` 三个实体都声明了 `@TableField("version")`。MyBatis-Plus 生成的
     SELECT/UPDATE 必带该列 → 全新建库后注册 / 登录 / 行程查询全部
     `Unknown column 'version'`。线上虽有该列，类型却是 int / bigint / int 三种。
  3. `activities.poi_location`、`user_preferences.home|work_location` 实体是 `String`，
     DDL 却是 `POINT SRID 4326`。字符串写 GEOMETRY 列被 MySQL 拒绝，读回来是
     实体解析不了的二进制 —— **两侧都不成立**。

- **原因分析**：
  1. **没有"脚本 → 真实执行"的回路**。init-sql 只在全新 volume 时被执行，而开发环境
     一直复用既有库，脚本错了也发现不了；等有人重建环境时已经是 ERROR 1060 / 1146 连发。
     同类缺陷此前在 ISSUE-012 / ISSUE-013 已经踩过两轮，只是守卫只覆盖了
     `planning_tasks` 一张表，其余表依旧裸奔。
  2. **"先有实体、后有表"的反向依赖被忽略了**。缺表 / 缺列**不导致编译失败**，
     MyBatis-Plus 又是运行期拼 SQL，类型检查完全查不出来 —— 只能靠"脚本与实体对账"发现。
  3. **注释会骗人**：实体上写着 `// WKT POINT`，但真正的使用者是
     `ResultPersistService#toActivityMap`（写 `lat + "," + lng`）与
     `PlanningOrchestrator#parseLocation`（按逗号切成 `[lat, lng]`）——
     约定格式其实是 **`lat,lng` 逗号串**。若照注释把迁移写成转 WKT，
     `parseLocation` 切不出逗号会返回 null，**坐标在规划侧静默丢失，迁移却照样"成功"**。
     这类"照着注释修反而更糟"的坑，比原始缺陷更难发现。

- **修复方案**：
  1. `01_schema.sql` 补 `notifications` / `geocode_cache` 两张表的完整 DDL。列定义与线上
     现存表对齐，索引按 `NotificationRepository`（`WHERE user_id=? AND read=?`、
     `ORDER BY created_at DESC`）与 `GeocodeCacheRepository`（`WHERE query_hash=? AND source=?`）
     的真实查询补齐。
  2. `01_schema.sql` 给 `users` / `trips` / `trip_versions` 补 `version BIGINT NOT NULL DEFAULT 0`。
  3. 三个几何列统一改为 `VARCHAR(100)`，按实体口径存 `lat,lng`；
     `pois.location` 保持 `POINT`（该表无 `@TableName` 实体映射，且有 SPATIAL INDEX）。
  4. `04_migration_20260926.sql` 新增两个幂等过程，让**存量漂移库**也能收敛：
     - `tp_ensure_column`：列不存在则 ADD，存在但类型不符则 MODIFY，符合则空操作。
     - `tp_convert_point_to_latlng`：**不能直接 MODIFY** —— MySQL 会拿 GEOMETRY 既有二进制
       当字符串校验，只要表里已有坐标就 `ERROR 1366`，迁移中断且库停在半吊子状态。
       正确顺序：建临时列 → `CONCAT(ROUND(ST_X()), ',', ROUND(ST_Y()))` 转 `lat,lng`
       → 删旧列 → 改名。`ROUND(...,6)` 用于消掉 `ST_Y` 的浮点尾差
       （`120.15357599999999`）。
  5. `03_test_data.sql`：activities 的坐标从 `ST_PointFromText('POINT(...)')`
     改成 `'lat,lng'` 字符串；pois 那段本来就是空间列，保持不动。
  6. 纠正 `Activity` / `UserPreference` 上误导性的 `// WKT POINT` 注释。

- **验证方式**：
  1. **新增静态守卫** `common-module/src/test/java/com/tripplanner/common/schema/SchemaEntityConsistencyTest`
     （5 项）：解析 `init-sql/*.sql` 里 CREATE TABLE 的字段区 + `tp_add_column_if_absent` /
     `tp_ensure_column` / `tp_convert_point_to_latlng` 三个补列过程的最终形态，
     与全库所有 `@TableName` 实体的 `@TableField` / `@TableId` **逐个对账**，
     缺表 / 缺列 / 类型不一致立刻变红。这是本类缺陷的通用回归网 ——
     以后任何"实体加了字段、建表脚本忘了加"都会被抓住。
  2. **`scripts/verify-init-sql.sh` 增加第 3 段**：在一次性库上用修复前的 01/02/03 建库，
     再人为制造「缺表 / 缺 version 列 / poi_location 是 POINT 且已有坐标数据」的
     线上漂移态，只跑 04 migration，断言收敛结果为
     `11 张表 / 2 张新表 / 7 个 bigint version / 3 个 varchar 几何列 /
     样例坐标 30.244752,120.153576`。最后一项专门防"迁移成功但坐标语义丢失"。
  3. **反向验证**：把 `init-sql/` 还原到 HEAD（含缺失的表与列、POINT 口径），
     5 项守卫全部变红，且每条失败原因都指向对应的真实缺失；恢复后 5/5 全绿。
  4. 全仓 `mvn -o test` **BUILD SUCCESS，705 全绿**
     （common 99 / auth 94 / trip 153 / plan 124 / worker 77 / notification 83 / gateway 75）。

- **遗留**：
  1. **既有守卫 `InitSqlPlanningTasksColumnsTest.schemaShouldNotPutSpatialIndexOnNullableColumn`
     被本修复撞红**。该测试的 DisplayName 讲的是"可空列不得建 SPATIAL INDEX"，
     但里面夹了一条 `contains("`poi_location` POINT")` 的类型断言，与本 issue 的收敛结论直接冲突。
     已保留原不变量（不得有 SPATIAL INDEX），把类型断言改为 `VARCHAR(100)` 并补一条
     `doesNotContain("`poi_location` POINT")`，守卫强度不降反升。
  2. `activities.poi_location` 的**坐标顺序缺少统一约定**：测试数据写的是 `(lat lng)`，
     而 `ResultPersistService` 写的是 `lat + "," + lng`，两者恰好一致；但历史上
     `pois` 表里的写法与 WKT 标准 `(lng lat)` 相反，容易再踩。建议另开 issue
     统一收敛到「lat,lng」并在实体上加校验。
  3. `notifications` / `geocode_cache` 两张表的索引是按当前 repository 的查询推断补齐的，
     未做真实数据量下的执行计划验证。

## [1.38.36] - 2026-10-12

### 修复 P1 前端-功能缺陷 ISSUE-036：通知『查看全部』跳到不存在的路由，且全站无 404 兜底

- **问题描述**：`NotificationPanel.handleViewAll` 直接 `router.push('/notifications')`，
  但路由表只有 landing / explore / dashboard / trip-create / trip-detail / planning /
  profile / login / register / share，**既没有 `/notifications`，也没有任何 catch-all**。
  点击后 URL 变成 `/notifications`、`<router-view>` 匹配不到记录 → 渲染空白，
  用户没有任何返回入口，只能手动改地址栏；任意非法 URL 一律白屏。
- **原因分析**：
  1. **裸字符串跳转 + 无兜底 = 静默失败**：`router.push('/notifications')` 在运行时
     不会报错（vue-router 匹配不到就渲染空 router-view），类型检查也完全查不出来。
     这类"点了没反应"的缺陷只能靠"路由表与所有跳转点逐个对账"来发现。
  2. **命令式跳转与声明式路由表脱节**：组件里写死路径字符串，路由表里写路由名，
     两边没有编译期关联。改成 `push({ name })` 后，路由改名至少还能在运行时炸出来。
  3. **顺带发现（原文未提）**：`AppSidebar` 的 `navLinks` 里 `/trips/new` 会被
     `/trips/:id` 吃掉（id 字面量就是 `"new"`），于是打开的是「id 为 new 的行程详情」
     → 后端 404；`/trips` 则压根没有记录。**四个侧边栏入口有两个是坏的**，
     与 issue 描述的是同一类缺陷（跳转到不存在的路由）。
- **修复方案**：
  1. 新增 `views/NotificationPage.vue`（复用此前零引用的孤儿组件
     `components/notification/NotificationList.vue`），路由表加
     `{ path: 'notifications', name: 'notifications', meta: { requiresAuth: true } }`；
  2. 新增 `views/NotFoundPage.vue`，并把它挂在 `DefaultLayout` 子路由的**最后一项**：
     `{ path: ':pathMatch(.*)*', name: 'not-found' }`。放最后是关键 —— catch-all
     优先级最低，放错位置会吃掉后面的路由；挂 DefaultLayout 下则保证导航栏仍在；
  3. `NotificationPanel` 改为 `router.push({ name: 'notifications' })`；
  4. `AppSidebar` 的四个入口改为按路由名跳（`trip-create` / `dashboard` / `profile`），
     `:key` 从 `link.to` 改成 `link.label`（两项都指向 dashboard，原 key 重复）；
  5. i18n 中英双语补 `notFound.*`（code / title / desc / backHome / backDashboard）。
- **验证**：新增 `scripts/verify-route-404.mjs`（14 项，退出码即结论，`VERBOSE=1` 看细节）。
  前端无测试框架，故分两层：
  - **行为测试 7 项**：用 esbuild 把 `src/router/index.ts` 打包（`.vue` 用桩件替换，
    只为拿到真实路由表），补一套最小 DOM 桩让 `createWebHistory()` 能构造 ——
    然后**用真实的 vue-router 匹配器**去 resolve：`/notifications` 必须命中且带
    `requiresAuth`；`/definitely-not-a-route`、`/trips`、`/notificationssss`
    必须落到 `not-found`；`/`、`/login`、`/trips/abc`、`/s/token` 等 10 条既有路由
    必须保持原样（catch-all 没抢走它们）；**并把源码里扫到的 18 个
    `router.push('/xxx')` 字面量逐个 resolve**，断言没有一个会匹配不到组件 ——
    这条正是本类缺陷的通用回归守卫，以后再新增坏跳转会立刻变红；
    再校验 3 个 `push({ name })` 的名字都真实存在。
  - **契约测试 7 项**：断言 `push({ name })`、catch-all 存在且位置在
    `notifications`/`profile` 之后、侧边栏不再出现 `/trips/new` 与 `/trips`、
    `:key="link.label"`、两个新视图存在、i18n 双语键齐全。
  **反向验证**：5 个源文件 `git show HEAD:` 还原 + 删掉两个新视图后
  **2/14 通过**（12 项变红），恢复修复版本后 **14/14**。
  `npm run build`（vue-tsc + vite）通过，产物已 robocopy 到
  `gateway/src/main/resources/static`；全仓 `mvn -o test` BUILD SUCCESS。
- **遗留**：
  1. `NotificationList` 只拉第一页（`page: 0, size: 50`）且**没有分页控件**，
     通知超过 50 条时看不到更早的。后端 `GET /api/notifications` 已返回
     `totalPages` / `totalElements`，补一个"加载更多"即可（另开 issue）。
  2. `404` 页面区分不了"地址写错"和"资源不存在"（例如 `/trips/不存在的id`
     会命中 `trip-detail`，由页面自己报错）。若要统一，需要页面层把
     "资源不存在"转成 404 视图。
  3. 未做真实浏览器回归（无前端测试框架、本机未起服务），建议上线前手工验证：
     通知 → 查看全部能打开通知中心；随便敲一个 `/xxx` 能看到 404 页且导航栏还在。

---

## [1.38.35] - 2026-10-12

### 修复 P1 前端-功能缺陷 ISSUE-035：行程拖拽排序不落库、移错对象、纯时间行程活动翻倍

- **问题描述**：`TripDetailPage.handleDrop` 只改内存里的 `currentVersion.activities`
  就弹"活动顺序已调整"，全库唯一能写回顺序的 `tripApi.saveActivities` 没有任何调用点；
  `DayTimeline` 的 `dragstart` 从不调用 `dataTransfer.setData`，drop 端
  `getData('text/plain')` 恒为空串、被 `as unknown as number` 硬转成 0，
  于是**无论拖第几个，移动的永远是当天第 1 个活动**（真实下标就躺在 `dragFromIndex`
  里却没人用）；重建列表时用 `new Date(a.scheduledStart)` 反推天号，
  `"09:00"` 这类纯时间字符串解析成 Invalid Date → `NaN !== dayNumber` 恒真 →
  其它天活动被整个保留、再拼上重排后的当天活动 → **活动翻倍**。
- **原因分析**：
  1. **假成功**：`handleDrop` 是同步函数，改完内存直接 `toast.info('活动顺序已调整')`。
     用户看到成功提示，刷新后顺序复原 —— 比报错更糟，因为它给了明确的错误反馈（假阳性）。
     类型检查完全查不出这类"没调接口"的缺陷。
  2. **两个 bug 互相掩盖**：`setData` 缺失（第 2 条）会让 `fromIndex` 恒为 0，
     于是"拖第 4 个却动了第 1 个"的表现非常扎眼；但即便补上 `setData`，
     只要第 3 条的 NaN 天号还在，列表就已经翻倍了 —— 修一条不修另一条，
     现象只会从"移错"变成"翻倍"，不会消失。
  3. **同一个概念两套算法**：`days` 分组用 `activity.day`，`handleDrop` 重建却用时间反推。
     两套口径不一致本身就是 bug 温床，`normalizeActivity` 又保证 `day` 恒为有限正数，
     时间反推那条路根本没必要存在。
  4. **另有一条 issue 未点出的"第四宗罪"**：`days` 里天内排序无条件按
     `scheduledStart` 比较。拖拽改的是 `seq`，列表立刻又被按时间排回去 ——
     就算前面三条全修好，松手瞬间顺序也会复原，用户看到"拖了没反应"。
- **修复方案**：
  1. 新增 `frontend-new/src/utils/reorder.ts`，导出三个纯函数：
     `dayNumberOf()`（唯一天号口径，绝不返回 NaN）、`sortDayItems()`（seq 主键 / 时间兜底）、
     `reorderActivities()`（重排 + 全局重编 seq，非法参数返回 `null`、不修改入参）；
  2. `TripDetailPage` 的 `days` 分组与 `handleDrop` 双双改用这套函数，
     口径漂移在源码层面被杜绝；
  3. `handleDrop` 改为 `async`：重排 → 乐观更新内存 → `await tripApi.saveActivities`
     → 成功则 `fetchTrip` + `loadVersions`，失败则恢复快照并 `toast.error`；
  4. `DayTimeline.dragstart` 写入 `dataTransfer`，`drop` 端不再硬转空串
     （非法值下发 -1，由父组件的 `dragFromIndex == null` 守卫兜住）；
  5. 补齐 i18n `tripDetail.reorderFailed`（中/英）。
- **验证**：新增 `scripts/verify-drag-reorder.mjs`（21 项，退出码即结论，`VERBOSE=1` 看细节）。
  前端无测试框架（`package.json` 无 vitest/jest），故分两层：
  - **行为测试 10 项**：用 esbuild 把 `utils/reorder.ts`（连带 `utils/activity.ts`）打成
    可执行 JS 后**真实执行源码**，断言"拖第 4 个到第 2 位得到 A,D,B,C"、
    "活动总数守恒且无重复"、"纯时间判为第 1 天而非 NaN"、"seq 全局连续唯一"、
    "只动目标天"、"越界/原地返回 null"、"不修改入参"、排序主键与兜底；
  - **契约测试 11 项**：断言 `setData` 存在、`as unknown as number` 消失、
    源下标取 `dragFromIndex`、调用了 `saveActivities`、失败回滚、成功后回拉、
    `new Date(a.scheduledStart)` 消失、`days` 用 `dayNumberOf`、`sortDayItems`、
    `api/trip.ts` 暴露 `saveActivities`、i18n 双语键齐全。
  **反向验证**：4 个源文件 `git show HEAD:` 还原、并移走新增的 `reorder.ts` 后
  **1/21 通过**（20 项变红），恢复修复版本后 **21/21**。
  `npm run build`（vue-tsc + vite）通过，产物已 robocopy 到
  `gateway/src/main/resources/static`。
- **遗留**：
  1. 后端 `TripService.saveActivities` **每次调用都新建一个版本**（versionNum+1）
     并切换 `currentVersionId`。用户连续拖 5 次就会产生 5 个版本，
     版本下拉会迅速膨胀。若希望"微调顺序不产生新版本"，需后端改为覆盖当前版本
     （另开 issue，本轮不动后端语义）。
  2. 拖拽只改顺序、**不重算时间**：移动后各活动仍带着原来的 `scheduledStart`。
     若希望"拖动后时间也顺延"，需要额外的重排时间算法（涉及营业时间窗约束），
     当前未做。
  3. 未做真实浏览器拖放端到端验证（无前端测试框架、本机未起 trip-service），
     建议上线前手工回归：拖第 4 个到第 2 位 → 顺序正确、数量不变 → 刷新后保持。

---

## [1.38.34] - 2026-10-12

### 修复 P1 前端-功能缺陷 ISSUE-034：SharePage 密码分享永远无法解锁（密码根本没传给后端）

- **问题描述**：`fetchSharedTrip(pwd?: string)` 的签名收了 `pwd`，函数体里却完全没用；
  提交密码时同样调 `tripApi.getSharedTrip(token)` 裸请求；api 层接口本身也不支持传密码。
  结果密码保护功能 100% 不可用，用户无论输入什么都进不去，且前端把"授权失败"
  误报成"密码错误"。
- **原因分析**：
  1. 参数"收了不用"是最典型的假实现 —— 签名看起来支持、调用方也传了，
     但数据到函数体就断了。且这类缺陷**类型检查完全查不出来**（`pwd` 未使用只是 lint 警告）；
  2. 状态码映射是拍脑袋写的：把 403 当"需要密码"，而后端
     `TripShareService.validateShareAccess`（ISSUE-019）实际用 **401** 表示
     "需要密码或密码不正确"、**404** 表示"链接无效/已过期"。于是密码链接被判成
     "行程不存在"，提交密码后又把 401/404/网络故障一律报成"密码错误"；
  3. **更隐蔽的一条**：响应拦截器见到 401 就走令牌刷新，匿名访客
     （localStorage 里没有 refresh token）会被 `window.location.href = '/login'`
     直接弹到登录页 —— 就算前面都修对了，用户也只看到跳登录。
- **修复方案**：
  1. `apiGet` 支持 `config.headers`；`getSharedTrip(token, password?)` 用
     `X-Share-Password` 头传密码（不进 URL / 浏览器历史 / 网关日志）。
     密码含非 Latin-1 字符时退回 query 参数 —— Tomcat 按 ISO-8859-1 解析请求头，
     中文密码会变乱码，此时功能正确性优先于"不进 URL"；
  2. `SharePage` 两处调用都把密码传下去；状态码按后端语义分流（401 → 密码，
     404/403 → 链接失效，其余 → 加载失败）；提交密码后非 401 直接切到链接失效视图，
     不再把链接失效误报成密码错误；
  3. 拦截器新增 `SHARE_URL_RE`，分享链接的 401 不触发令牌刷新与强制跳转；
  4. 网关 `CorsPolicyConfig.ALLOWED_HEADERS` 补 `X-Share-Password`
     （跨域部署时自定义头会触发预检，不在允许列表里会被浏览器静默拦下）。
- **验证方式**：新增 `scripts/verify-share-password.mjs`（14 项，退出码即结论）。
  前端没有测试框架（package.json 无 vitest/jest），因此分两层：
  - **行为测试（4 项）**：把 `src/api/trip.ts` 里 `LATIN1_SAFE_RE` 与
    `sharePasswordTransport` 的**真实源码文本**抽出来执行（不是另写一份实现），
    断言 ASCII/西欧密码走请求头、中文密码退回 query、空密码不产生任何字段；
  - **契约测试（10 项）**：对 `SharePage.vue` / `api/trip.ts` / `api/index.ts` /
    `CorsPolicyConfig.java` 断言密码有没有被传下去、401 有没有映射成"需要密码"、
    分享 401 有没有排除在令牌刷新之外。
  - 网关侧新增 `CorsPolicyConfigTest#sharePasswordHeaderIsAllowed` 1 例。
  另外 `npm run build`（vue-tsc 类型检查 + vite 构建）通过，产物已 robocopy 到
  `gateway/src/main/resources/static`。
  **已反向验证**：4 个源文件还原到 HEAD 后 **0/14 通过**（退出码 1），
  恢复修复版本后 14/14。
  后端分享语义（401 密码 / 404 失效）由既有的 `TripShareServiceAccessPolicyTest`
  覆盖（TC-02 404、TC-06/TC-07 401），本轮未改动后端校验逻辑。
- **遗留**：
  1. 未做真实浏览器端到端验证（无前端测试框架、本机未起 trip-service）。
     建议上线前手工回归：设密码 → 无痕窗口打开 `/s/{token}` → 正确密码应直接进入，
     错误密码应提示"密码错误"且**停留在密码页**（不跳登录），过期链接应显示"链接无效"。
  2. 非 Latin-1 密码走 query 参数会进 URL；若后续要统一走头，需后端把
     `X-Share-Password` 按 UTF-8 解码（或前端做百分号编码 + 后端解码）。
  3. `SharePage` 未处理"分享链接要求登录用户才能访问"的情形（后端目前没有该模式）。

---

## [1.38.33] - 2026-10-12

### 修复 P1 功能-正确性缺陷 ISSUE-033：HeuristicSolver 2-opt 操作的是副本，优化结果全部丢失且时间被污染

- **问题描述**：`tryTwoOpt` 里 `seq = solution.getScheduled()` 拿到的是防御性拷贝
  （`new ArrayList<>(scheduled)`），反转的只是副本，全程未调用 `solution.setScheduled(...)`
  （对比 `tryRelocate:230` 有调用）。紧接着的 `recomputeSchedule` 又直接
  `act.setEarliestMin(start)` 修改共享对象 —— 于是**按反转顺序算出的时刻被贴回原顺序的活动**，
  行程时间自相矛盾。此外模拟退火没有 wall-clock 上限，与 `SolverConfig.maxTimeSeconds=30` 脱节。
- **原因分析**：三个独立的错误叠在同一个方法里。
  1. `getScheduled()` 返回拷贝这件事本身没错（防御性），错在**改完不写回**；
  2. 浅拷贝 + 原地 `set` 的组合最危险：拷贝挡住了"顺序"的写回，却挡不住"字段"的写回，
     于是顺序和时间**朝两个不同方向**变化 —— 这种 bug 不抛异常、结果看起来也"排满了"，
     只有比对时间点顺序才会发现前后倒流；
  3. 时间窗字段被复用：`earliestMin/latestMin` 排定后分别变成"开始"和"结束"，
     原实现拿这些被写窄的值当窗口重算，任何换序都会判为不可行 ——
     这是 2-opt 即使写回也推不动的**第二层原因**（只修第 1 条仍然无效）；
  4. "改进"判定用的是目标函数，而它只累加优先级权重、与顺序无关，
     于是 `tryTwoOpt` 返回真值恒为 `true`，局部搜索反复 `continue` 空转 1000 次。
- **修复方案**：
  1. `tryTwoOpt` 改为遍历所有区段、挑总在途时间下降最多的那个，确认严格更优才写回；
  2. `recomputeSchedule` 改为**纯函数**：返回新对象列表（`toBuilder()`），
     入参一个字段都不动；不可行（超出时间窗）返回 `null` 而不是硬写；
  3. 新增 `Solution.baseWindow(act)`，在构造时把 `problem.getActivities()` 的
     原始时间窗快照下来，重算一律以原始窗口为准，保证结果与当前排定顺序无关；
  4. `tryRelocate` 同步改为"总在途时间严格下降才接受"，`tryInsertAt` 也改用原始窗口
     （原来用被写窄的 `latestMin`，活动只能原地不动，relocate 永远找不到改进）；
  5. 局部搜索与模拟退火共用同一个 wall-clock 截止时间（取自 `maxTimeSeconds`，
     缺失或非法值回退 30s），stats 新增 `timeBudgetExceeded`。
- **验证方式**：新增 `HeuristicSolverTwoOptTest` 4 例（全模块首次覆盖求解器）。
  构造一个几何上存在交叉的小规模问题（贪心得到 0→1→2→3→4，总在途 305 分钟；
  反转 [1..2] 后是 125 分钟，是 2-opt 必须抓到的改进）：
  - `twoOptImprovementIsPersisted`：输出总在途 < 305 —— 修复前恒等于 305；
  - `scheduledTimesAreConsistentWithOutputOrder`：输出序列里每个活动的
    `latestMin == earliestMin + 时长`，且开始时刻按输出顺序**严格递增**
    —— 修复前 transit 活动仍是未排定的原始窗口（`expected: 30 but was: 1440`），
    且时间点在行程中前后倒流；
  - `trialMustNotMutateOriginalActivities`：求解后 `problem.getActivities()` 里
    所有活动的原始时间窗保持不变（transit 是按引用加入 `scheduled` 的，
    一旦 `recomputeSchedule` 恢复成原地 `set` 就会立刻变红）；
  - `simulatedAnnealingRespectsTimeBudget`：`maxTimeSeconds=1`、80 个活动，
    断言 `stats.timeBudgetExceeded == true` 且实际耗时 < 4s
    —— 修复前同一份输入耗时 **6892 ms**。
  **已反向验证**：主代码还原到 HEAD 后 `Tests run: 4, Failures: 3`（耗时、时间自洽、
  总在途三条全红），恢复修复后 4/4 通过。
  planning-worker 77/77 通过。
- **遗留**：
  1. 模拟退火的接受准则仍用"优先级权重之和"作目标函数，与顺序无关 ——
     换序邻域的 `delta` 恒为 0，`Math.exp(0/T) == 1` 导致**任何邻域解都会被接受**，
     退火退化成随机游走，只有 `tryInsertUnscheduled`（增加已排活动数）能真正抬高目标值。
     本轮按 issue 范围只补了时间预算，未改目标函数；若要让退火真正有意义，
     目标函数应改为"优先级权重 − 在途时间成本"。
  2. 2-opt 允许反转包含 transit / buffer 活动的区段，语义上可以把交通段挪到行程开头。
     属既有行为，本轮未改动。

---

## [1.38.32] - 2026-10-12

### 修复 P1 稳定性-性能缺陷 ISSUE-032：GeocodeClient 无界缓存 + 外部调用无超时，worker 存在 OOM 与线程挂起风险

- **问题描述**：`geocodeCache` / `matrixCache` 都是无 TTL、无淘汰、无容量上限的
  `ConcurrentHashMap`，只增不减。`matrixCache` 的 key 拼的是全部活动 id，而活动 id 在
  `PlanningOrchestrator:177` 默认是 `pickStr(m, "id", UUID.randomUUID())` ——
  每个任务都产生一个永不复用的新 key，于是这个缓存无限膨胀且命中率恒为 0
  （既不复用、又不释放）。同时 `GeocodeClient` 三处 `.block()` 前都没有 `.timeout()`
  （对比 `InputParsingClient` 有 60s/120s、`TripServiceClient` 有 15s）。
- **原因分析**：
  1. 缓存只写了"存"，没写"什么时候丢" —— 无界 Map 在长驻进程里等价于内存泄漏；
  2. key 选了**随任务变化**的字段（随机 UUID）而不是**决定结果**的字段（坐标）。
     缓存 key 必须等于"请求的等价类"，选错字段会让缓存退化成只写不读的垃圾堆；
  3. `block()` 把响应式链路的"无限等待"直接搬到线程上 —— 没有 timeout 就等于
     把 worker 的存亡交给下游的响应时间。
- **修复方案**：
  1. 两个缓存换 Caffeine。`matrixCache` 用 `maximumWeight` + weigher（权重 = size²），
     按格子数限容；默认 25 万格 ≈ 5MB 上界。均设 `expireAfterWrite`；
  2. 矩阵 key 改为（mode + city + 坐标序列，坐标取 6 位小数）的 SHA-256 ——
     决定矩阵的只有这些，跨任务稳定；
  3. `GeocodeClient` 三处 + `ResultPersistService` 三处补 `.timeout()`，
     超时后走既有降级分支（地理编码用本地估算、矩阵用直线距离、路线详情跳过）；
  4. `ResultPersistService` 的超时秒数字段**带默认值**（`= 30L`）——
     否则脱离 Spring 直接 new 出来时是 0，一调用就立刻超时。
- **验证方式**：新增 7 例。用 `WebClient.builder().exchangeFunction(...)` 打桩，
  不需要网络也不必 mock 一长串流式 API；返回 `Mono.never()` 即真实复现"下游不响应"。
  - `matrixCacheHitsWhenOnlyActivityIdsDiffer`：同坐标、仅 id 不同的两个任务，
    下游只被调用 1 次（修复前必然是 2）；
  - `matrixCacheIsBounded` / `geocodeCacheIsBounded`：30 / 40 次写入后条目数回到上限内；
  - 三处超时用例：调用在独立线程里跑并设截止时间，超时即断言失败
    ——直接在本线程调用的话，一旦超时约束被改坏，测试会**永久挂住**而不是失败，
    那种"红不起来"的守卫等于没有。
  **已反向验证**：把 key 改回按 id、把 `.timeout()` 摘掉，两个用例立刻变红。
  planning-worker 73/73 通过。
- **遗留**：issue 第 4 条"JVM 堆监控告警"属部署侧事项（actuator/health 已具备，
  堆使用率告警需在监控侧配置），代码侧未改动。

---

## [1.38.31] - 2026-10-12

### 修复 P1 安全-越权缺陷 ISSUE-031：通知 markAsRead 存在 IDOR，任意用户可将他人通知置为已读

- **问题描述**：`NotificationRepository.updateReadByIds` 的 UPDATE 语句为
  `UPDATE notifications SET \`read\` = #{read} WHERE id IN (...)` —— 只按 id 更新，
  没有 `user_id` 条件；`NotificationService.markAsRead(userId, ids)` 拿着 userId 却只用它
  判断"有没有登录"，从不传给 SQL。于是 `PUT /api/notifications/read` 请求体里放谁的
  通知 id 就改谁的。另 `/api/ws-test/broadcast` 允许任意登录用户向 `/topic/system`
  广播系统公告（伪造公告），`/kickout` 可踢掉任意用户会话。
- **原因分析**：两处都是"身份校验停在登录态、没有下沉到数据行"：
  1. 属主条件只存在于读路径（`findByUserId` / `findUnreadByUserId` / `deleteOldNotifications`
     都有 `user_id = #{userId}`），唯独写路径漏了 —— 读得到自己的、改得了所有人的；
  2. `/api/ws-test/**` 在 `SecurityConfig` 里落到 `anyRequest().authenticated()`，
     调试端点就此获得与业务端点同等的放行条件。
- **修复方案**：
  1. `updateReadByIds` 增加 `AND user_id = #{userId}`，并把 userId 参数放在**首位** ——
     新增调用点漏传会直接编译不过，而不是悄悄跑到一条没有属主条件的 SQL 上；
  2. `markAsRead` / `markAllAsRead` 透传 userId 并返回实际更新条数；命中不足时记 warn
     日志（不返回 403/404，避免把接口变成 id 存在性探测器）；
  3. `SecurityConfig` 对 `/api/ws-test/**` 加 `hasRole("ADMIN")`，控制器方法入口再判一次
     权限 —— URL 规则会被路由配置、路径重写、新增端点绕过，权限判断不该只活在一处；
  4. `WebSocketTestController` 加 `@ConditionalOnProperty(ws.test.enabled)` 默认不注册；
  5. 顺带修 NPE：参数类型 `UserDetails` 与网关实际身份 `JwtAuthenticationToken` 不匹配，
     Spring 注入 null 后 `getUsername()` 直接 NPE。
- **验证方式**：新增 18 例。`NotificationRepositorySqlContractTest` 对所有 `@Update`
  语句断言必须含 `user_id = #{userId}`（本机无可用内存数据库，直接守住缺陷所在的 SQL 文本），
  已反向验证 —— 把条件从 SQL 里删掉该用例立刻变红；`NotificationServiceMarkAsReadTest`
  锁定 userId 必被透传、他人 id 命中 0 行；`WebSocketTestControllerSecurityTest` 覆盖
  普通用户 403 / 无角色 403 / 未认证 401 / 管理员放行 / 默认不注册。
  通知模块 83/83 通过。
- **遗留**：`SecurityConfig` 中 `/api/ws-test/**` 的 URL 级规则未做自动化断言
  （控制器内的第二道闸已覆盖）；`getNotifications` 的分页 total 取的是未读数而非总数，
  属既有缺陷，不在本 issue 范围。

---

## [1.38.30] - 2026-10-12

### 修复 P1 功能-阻塞缺陷 ISSUE-030：WebSocket 推送链路整体不可用（会话从不注册 + 进度消息无 userId）

- **问题描述**：`WebSocketSessionManager.registerSession` 全仓 grep 无调用点，`userSessions`
  恒空 → `isUserOnline()` 恒 false → 实时推送分支永不执行；`ProgressEventListener` 取
  `progress.getData().get("userId")`，而 `ProgressPublisher` 发布体只有
  taskId/tripId/percent/stage/message/timestamp，既无 `data` 也无 `userId`，100% 走进
  null 分支丢弃。WebSocket 实时推送等于未上线。
- **原因分析**：这条链路上断着**四处**，任意一处就足以让推送归零：
  1. `ProgressEventListener` 实现了 `MessageListener`，却从未被挂到任何
     `RedisMessageListenerContainer` 上 —— `onMessage` 一次都没调用过，类是死代码；
  2. 发布体里没有 `userId`，即使监听器被唤醒也必然走进 null 分支；
  3. `registerSession` 没有调用方，在线表永远是空的；
  4. `enableSimpleBroker` 把 `/user` 也注册成了 broker 目标前缀 —— broker 抢先认领
     `/user/**`，于是订阅落在 `/user/queue/progress`、推送发往
     `/queue/progress-user{sessionId}`，消息进了空订阅。
  第 4 条最阴：它不抛异常、不写日志，broker 只是"没有订阅者"，连接正常、用户在线，
  客户端就是一条消息都收不到。它是靠端到端冒烟才暴露出来的 —— 服务端日志一路显示
  "Processing MESSAGE ... /queue/progress-user{sessionId}"，看上去完全正常。
- **修复方案**：
  - `WebSocketSessionLifecycleListener`：在 `SessionConnectEvent` /
    `SessionDisconnectEvent` 上登记 / 注销会话。用 CONNECT 而不是 CONNECTED，
    因为 CONNECTED 触发时订阅可能已建立，登记晚于订阅会漏掉早到的消息；
    而 CONNECT 失败时后续的 DISCONNECT 会配对注销，不会留幽灵会话。
  - common-module 新增 `PlanningTaskKeys`：统一 `userId` 字段名、`taskId→userId`
    映射键与进度频道名。三个服务共用，避免"这边写 userId、那边读 user_id"。
  - `ProgressPublisher` 的所有发布方法补 `userId`；两个消费端从任务消息里取出并透传。
    `userId` 的源头是 trip-service：`TripEventPublisher` 下发任务时写入，
    `TripVersionService` 发布重规划任务时带上归属用户。
  - `TaskUserResolver`：兜底反查并**记住**见过的映射。映射必须由推送侧写 ——
    planning-worker 用 Redis db 3、notification-service 用 db 4，
    发布方写的映射消费方根本看不到。
  - `WebSocketConfig`：握手 handler 以已验签的 userId 作为 Principal（`/user/**`
    按 Principal 名字路由，名为空即静默丢弃）；并把 `/user` 从
    `enableSimpleBroker` 中移除。
  - `ProgressEventListener`：归属取「顶层 userId → 老的 `data.userId` → 按 taskId
    反查」，三者都取不到才丢弃，且必须留 WARN —— 推不出去必须是看得见的事件。
- **验证方式**：
  - 端到端冒烟（真实 Redis + 真实 STOMP 客户端，走生产端点 `/ws/notify` 的 SockJS 传输）：
    客户端连上 → 会话登记进在线表 → 往真实频道发进度 → 客户端收到含 taskId 与 userId
    的推送；断开后在线数归零。反例：消息里没有 `userId` 时客户端一条都收不到。
  - 全仓库回归 BUILD SUCCESS：common 94 / auth 94 / trip 153 / plan 124 /
    worker 66 / notification 65 / gateway 74。
- **遗留**：`PlanningEventConsumer` 里"事件缺 userId 就进死信"的分支仍成立，但现在
  事件已带 userId，该分支只在真正漏传时触发。

## [1.38.29] - 2026-10-11

### 修复 P1 可靠性缺陷 ISSUE-029：Kafka 无死信队列、无重试上限，非网络异常被静默 ack 丢弃

- **问题描述**：容器工厂从未 `setCommonErrorHandler`，也没有任何 DLQ 配置。消费端的
  `isRetryable` 只对含 timeout / connection / unavailable 的异常抛给容器 ——
  无限重投，一条毒丸消息能把整个分区永久堵死；其余异常一律 `ack.acknowledge()`，
  消息彻底消失，既无告警也无留痕。notification-service 的 `PlanningEventConsumer`
  更直接：`catch` 里只有一行 `log.error`，注释写着"不 ack，让 Kafka 重试"，
  同样没有上限也没有死信。
- **原因分析**：三方都缺同一个东西 —— 失败消息的"终点站"。没有 DLQ 时，消费端只能在
  "无限重投"和"丢弃"之间二选一，而判定该选哪个的依据（异常消息里的关键字）本身就是错的：
  永久性错误被无限重投，"Read timed out"这种真·抖动反而被判成不可重试丢掉。
- **修复方案**：
  1. common-module 新增 `KafkaDlqTopics`（`.DLT` 后缀命名）、`KafkaRetryBackOff`
     （指数退避 + 次数上限）、`MessageRetryClassifier` + `NonRetryableMessageException`
     （显式标记优先、默认重试），三个服务共用一套口径；
  2. planning-worker `KafkaConsumerConfig` 增加 `deadLetterPublishingRecoverer` 与
     `kafkaCommonErrorHandler`，容器工厂 `setCommonErrorHandler`，重试次数与间隔走
     `kafka.retry.*`；notification-service 新增 `KafkaConsumerConfig`，只声明唯一的
     `CommonErrorHandler` bean（Boot 的 `KafkaAnnotationDrivenConfiguration` 会自动
     装到容器工厂上，yml 里的 ack 模式与并发度继续生效），并补上死信投递用生产者；
  3. 三个消费端的失败分支改为原样抛出：可重试的退避重投，不可重试的一步进死信。
     `job == null`（`ErrorHandlingDeserializer` 反序列化后 value 为 null）显式抛
     `NonRetryableMessageException`，不再 NPE 后被无限重投；
  4. `PlanningEventConsumer` 补 null 事件体 / 空 `eventType` / 缺 `userId` 防御，
     并把 `Map.of("stats", event.get("solverStats"))` 改成 `getOrDefault`
     （`Map.of` 不接受 null 值，缺字段会把一个本可正常推送的完成事件变成 NPE）。
- **验证**：
  - 真实 broker 冒烟（进程内 EmbeddedKafka，跑完即删）：不可重试的消息**投递 1 次**
    即出现在 `smoke.jobs.DLT`；可重试的消息**共 4 次投递**（1 + 3 次重试）后进入 DLQ，
    不再是无限重投。顺带确认 MANUAL_IMMEDIATE ack 模式下 `commitRecovered` 会提交
    offset（spring-kafka 仅在 AckMode 为 MANUAL_IMMEDIATE 时才提交）。
  - 单测：退避恰好 3 次后 STOP（`KafkaRetryBackOffTest`）、死信投递器真的往
    `planning.jobs.DLT` / `planning.events.DLT` 发且保留原始 key/value、
    三个消费端失败时均 `verify(ack, never()).acknowledge()`。
  - 新增 34 例；common 89/89、auth 94/94、gateway 74/74、notification 36/36、
    trip 149/149、plan 124/124、worker 60/60，BUILD SUCCESS。
- **遗留**：
  - plan-service 的 `PlanEventConsumer` 是同一类缺陷（catch 吞异常 + 无上限 + 无死信，
    且 `job.get("taskId")` 对 null 消息直接 NPE），已另立 **ISSUE-057**；
  - `DefaultErrorHandler` 每次重试会打一条 `Seek to current after exception` 的 ERROR
    （框架用它传递"正在重试"，可通过 `setLogLevel` 降噪），后续如需降噪再处理；
  - 上游 `ProgressPublisher` 发布的事件不含 `userId`（ISSUE-030），在 ISSUE-030 修复前
    `planning.events.DLT` 会因此积累事件 —— 这正是建 DLQ 的目的：把"事件全被静默丢弃"
    从无人知晓变成看得见的堆积。

## [1.38.28] - 2026-10-10

### 修复 P1 安全-会话缺陷 ISSUE-028：改密码不撤销其它会话，会话固化

- **问题描述**：`AuthController.updatePassword` 原本调 `revokeRefreshToken("", null)`，
  空串永远匹配不到任何 token，是挂了很久的 no-op。ISSUE-026 已把它换成
  `revokeAllRefreshTokens(userId)` 并吊销当前 access token，但**只管得住"已知"的那张**：
  攻击者在别的设备上早已签发好的 access token，服务端从未记录过它的 jti，无从吊销，
  它能一路用到自然过期 —— 改密码作为补救手段等于失效（会话固化）。
- **原因分析**：jti 黑名单的前提是"知道要吊销谁"。登出时令牌就在请求里，改密时却不是。
  要让整批已签发令牌失效，必须有用户维度的状态，而不是令牌维度的名单。
- **修复方案**：引入用户级「令牌代次」——
  1. common-module `TokenBlacklistKeys` 增加 `auth:user:token-ver:{userId}` 键、
     `tver` 声明名、`versionOf(Jwt)`、`isStale(tokenVersion, currentVersion)`；
  2. auth-service `UserTokenVersionService`（`current` / `bump` / `isStale`），
     `JwtTokenService.generateAccessToken` 写入当前代次、`validateToken` 校验代次；
  3. `updatePassword` 在撤销 refresh + 吊销当前 token 之后自增代次；
  4. gateway 解码器、notification WS 握手各补一次代次查询。
- **验证**：修复前取证（2 例）：改密后另一台设备的 access token 仍 `validateToken == true`，
  且令牌里没有任何代次声明。真实冒烟（启动 auth-service，本机 MySQL + Redis）：
  A / B 两台设备登录 → 改密 → `/api/auth/me` **A 401（jti 名单）、B 401（代次落后）**；
  新密码重新登录 200、旧密码 401。新增 20 例，auth 94/94、common 79/79、
  gateway 74/74、notification 27/27，全仓库 BUILD SUCCESS。
- **遗留**：代次键不设 TTL（长期状态，过期会让旧令牌复活）；「退出所有设备」入口
  尚未在控制器层暴露，目前只有改密路径触发。

## [1.38.27] - 2026-10-10

### 修复 P1 安全-配置缺陷 ISSUE-027：CORS 反射任意 Origin 且允许携带凭证

- **问题描述**：`StaticResourceConfig.corsWebFilter` 手写响应头，把请求里的 `Origin`
  原样回写为 `Access-Control-Allow-Origin`，同时 `Allow-Credentials: true`、
  `Allow-Headers: *`；没有 Origin 时回写字符串 `null`（沙箱页 `Origin: null` 同样能过）。
  `SecurityConfig` 另有 `.pathMatchers(HttpMethod.OPTIONS, "/**").permitAll()`，
  任何受保护端点的预检都返回 200。合起来等同对全网关闭同源策略。
- **原因分析**：CORS 的本质是"服务端声明它愿意把响应交给谁"，而反射 Origin 等于
  把这个问题交回给调用方 —— 谁问都答"就是你"。再叠加 `Allow-Credentials: true`，
  浏览器会把带凭证的响应正文交给发起方脚本。手写过滤器还漏掉了同源判定的细节
  （scheme/host 校验、预检短路、`Vary` 头），这些 Spring 官方实现里都已有。
- **修复方案**：
  1. 删除手写 `corsWebFilter`，新增 `CorsPolicyConfig` 提供 `CorsConfigurationSource`，
     由 `ServerHttpSecurity.cors(...)` 挂在安全链最前面（预检在此短路，不再依赖放行 OPTIONS）；
  2. 白名单 `gateway.cors.allowed-origins` 默认空 = 不允许任何跨域来源；配 `*` 直接启动失败；
  3. `Allow-Headers` 收敛为前端实际会发的 6 个头，内部身份头一律不在白名单；
  4. 移除 `OPTIONS /** → permitAll`。
- **验证**：修复前取证（代码还原 HEAD，4 例全过）—— evil.com 预检 200 且
  `ACAO: http://evil.com` + `Allow-Credentials: true` + `Allow-Headers: *`；
  匿名路径 GET 也反射；无 Origin 时 `ACAO: null`；`/actuator/metrics`（需 ROLE_ADMIN）
  的预检同样 200 + 反射。真实冒烟（启动网关 jar，配置
  `GATEWAY_CORS_ALLOWED_ORIGINS=http://localhost:3000`）：evil.com 预检 **403** 且无任何
  CORS 头；白名单预检 **200** 且 `ACAO: http://localhost:3000`、`Allow-Headers:
  authorization, content-type`；`/actuator/metrics` 预检 **403**；不带 Origin 的请求无 ACAO；
  evil.com 的普通请求 **403**。新增 19 例，gateway 70/70，全仓库 BUILD SUCCESS。
- **遗留**：白名单目前是精确值列表，`*.example.com` 这类通配未支持（有意不做：
  通配 + 凭证容易配错）；如需多域名请逐条列出。

## [1.38.26] - 2026-10-10

### 修复 P1 安全-会话缺陷 ISSUE-026：登出后 access token 仍有效 + refresh token 不轮换

- **问题描述**：`AuthController.logout` 只 revoke refresh token，`jti` 声明虽在签发时写入
  但全仓库无人校验；access token TTL 15 分钟内，登出之后截获者仍可全权限访问。
  `/api/auth/refresh` 原样回传同一个 refresh token（不轮换、不消费、无重放检测），
  泄露后 30 天内可无限续期，且合法用户与攻击者共用同一张 token 时系统毫无察觉。
- **根因**：无状态 JWT 一经签发即对所有接收端成立，"提前失效"从来没有被设计过；
  refresh token 被当成"长期凭证"而非"一次性凭证"使用；反查 token 归属靠
  `KEYS refresh_token:*:device` 全表扫描，既慢也说明模型里没有 token → 用户的索引。
- **修复方案**：
  1. 吊销名单：logout / 改密按 jti 写入 Redis（TTL = 剩余有效期 + 120s skew）；
     三处接收端（auth 过滤器、gateway 解码器装饰、notification WS 握手）查询同一份名单；
  2. refresh 轮换：每次刷新作废旧 token、签发新 token，旧 token 留墓碑，
     二次使用判定重放 → 吊销该用户全部设备会话；
  3. 反向索引 `auth:refresh:idx:{token}` 取代 KEYS 扫描，撤销全部设备改为遍历设备集合；
  4. 改密路径 `revokeRefreshToken("", null)` 的空实现换成 `revokeAllRefreshTokens(userId)`。
- **验证**：
  - 修复前取证（主代码还原到 HEAD，8 例取证用例全通过）：logout 只调用
    `revokeRefreshToken`，`verifyNoMoreInteractions` 证明 access token 零处理；
    refresh 返回体 `refreshToken` 与请求值完全相同；同一张 refresh token 连续
    `validateAndGetUserId` 5 次次次成功；`rotate` 方法不存在；反查走 `KEYS refresh_token:*:device`。
  - 真实冒烟（8081 端口替代、本机 MySQL + Redis）：登出前 `/api/auth/me` = **200**，
    登出后 = **401 UNAUTHORIZED**；refresh 返回的新 refresh token 与旧的不同，
    用旧 token 再刷新 = **401 REFRESH_TOKEN_REPLAY**（并已吊销全部会话）。
  - 新增 41 例；common 77/77、auth 79/79、notification 21/21、gateway 51/51，
    连带 trip 149/149、plan 124/124、worker 45/45，全仓库 BUILD SUCCESS。

## [1.38.25] - 2026-10-10

### 修复 P1 安全-认证缺陷 ISSUE-025：JWT 未校验 iss / aud，issuer 配置形同虚设

- **问题描述**：`NimbusReactiveJwtDecoder.withPublicKey(publicKey).build()`（网关）与
  `NimbusJwtDecoder...build()` + `JwtValidators.createDefault()`（auth / notification）
  的默认校验器只装了 `JwtTimestampValidator`（exp / nbf），**不校验 issuer 与 audience**。
  签发时确实写了 `iss`，但接收端从不校验。
- **原因分析**：默认装配的副作用。`build()` 出来的解码器"看起来"已经在做强校验，
  团队也确实配了 `jwt.issuer`，于是没人意识到这一项从来没有被消费；同理签发端也从没写过 `aud`
  —— 一旦单方面打开 audience 校验，自家签的令牌会被自家服务全部拒绝，两边必须一起改。
- **修复方案**：见 `docs/CHANGELOG.md` 1.38.25 条目，要点是校验器收口 + 签发端补 aud + 三处同时挂载。
- **验证方式**：
  - **修复前**：四处主代码还原到 HEAD 后跑同一批用例 —— uat 环境签发的令牌在 gateway、
    auth-service、notification-service 三处**全部照收**（`Expected JwtValidationException to be
    thrown, but nothing was thrown`），且签发端令牌 `aud` 为 `null`
  - **修复后**：新增 19 例；common-module 71/71、auth-service 45/45、gateway 19/19、
    notification-service 45/45；连带 trip-service 149/149、plan-service 124/124、
    planning-worker 45/45，全仓库 BUILD SUCCESS

## [1.38.24] - 2026-10-10

### 修复 P1 安全-认证缺陷 ISSUE-024：登录失败无限流、无失败计数、无账号锁定，可无门槛密码爆破

- **问题描述**：`auth-service` `UserService.authenticate` 只做「查邮箱 + BCrypt 比对」，
  无任何失败计数 / 退避 / 锁定。全仓库检索 `lock|attempt|fail.count|brute` 未命中任何鉴权侧实现。
  叠加 ISSUE-005（网关限流当时未挂载）风险放大 —— 攻击者可对任意邮箱无限次提交密码而不产生阻断信号。
- **原因分析**：缺失防御深度。既有设计把「认证强度」全部寄托在 BCrypt 慢哈希上，但没有配套的反爆破措施；
  网关本应是第一道闸，但 ISSUE-005 修复前 `/api/auth/**` 并没有真正挂上限流器。
- **修复方案**：
  1. 新增 `LoginAttemptService` —— Redis 两级计数（邮箱+IP 5 次/15min；跨 IP 仅邮箱 20 次/30min），
     达阈值即 `SET key EX 15min` 锁定；`getExpire` 的 `null` / `-1` / `-2` 三种返回统一收敛为「未锁定」；
     Redis 异常 fail-open，只记 ERROR 日志
  2. `UserService.authenticate` 前置 `assertNotLocked`，**早于**查库与 BCrypt 比对；
     密码错误与邮箱不存在同样计数（防用户枚举）；成功登录清零
  3. `AuthController` 用 `ClientIpResolver` 取真实 IP（XFF → X-Real-IP → RemoteAddr）
  4. 新增 `AuthException.tooManyAttempts(retryAfterSeconds)` → HTTP **429**，
     响应 details 带 `retryAfterSeconds`
  5. `application.yml` 新增 `auth.login.*` 五个可配阈值（字段带默认初值，脱离容器单测也有安全值）
- **验证方式**：
  - **修复前**：把 `UserService` / `AuthController` 还原到 HEAD，用反射构造 + 反射调用两参
    `authenticate` 的兼容用例跑同一份断言 —— 连续 20 次错误密码仍返回
    `INVALID_CREDENTIALS`（`expected: <ACCOUNT_LOCKED> but was: <INVALID_CREDENTIALS>`），
    且 `recordFailure` / `assertNotLocked` 均为 **Wanted but not invoked**（`Tests run: 3, Failures: 3`）
  - **修复后**：新增 22 例，auth-service **41/41** 通过，全仓库 `test-compile` BUILD SUCCESS
  - **真实 HTTP 冒烟**（8081 + 本机 MySQL/Redis，注册临时账号后连续提交错误密码）：
    第 1~5 次 → `401 INVALID_CREDENTIALS`；第 6 次 → `429 TOO_MANY_ATTEMPTS`
    `"details":{"retryAfterSeconds":900}`。冒烟账号已从 `trip_planner.users` 清除

## [1.38.23] - 2026-10-10

### 修复 P1 性能-稳定性缺陷 ISSUE-023：@Transactional 内做两次同步 LLM 远程调用

- **问题描述**：`TripService` 类级 `@Transactional`，`createTrip` 在 `tripRepository.insert`
  时就拿到数据库连接，随后串行等待两次 Feign 调用（parseInput + planItinerary），
  readTimeout 300s —— 最坏持有连接 10 分钟。网关 10s 会先熔断，但服务端事务照跑，
  高并发下连接池被长事务占满，其他请求排队超时。附带问题：catch 分支往当前工作目录写
  `agent-fallback-debug.txt`，只读文件系统必然失败（且被 `catch(Exception ignored)` 吞掉）
- **原因分析**：事务边界按"类"而非"需要原子性的写操作"划分，把不可控延迟的远程调用包了进去
- **修复方案**：① 去掉类级 `@Transactional`，只在纯本地写操作的方法上标注，含远程调用的方法
  一律不占事务；② 新增 `markFailed` 让终态写入失败不再外抛（原先靠回滚兜底会把 trip 行抹掉）；
  ③ 本地调试文件改结构化日志；④ Feign 读超时 300s → 60s 并配置化
- **验证方式**：新增 11 例。用真实 Spring 事务代理 + `TransactionSynchronizationManager`
  检测：修复前 `createTrip` / `triggerPlanning` 的 `parseInput` 调用处、**以及列表接口
  enrichAuthorNames 的 auth Feign 调用处**都显示"事务活跃"，`FeignTimeoutGuardTest`
  实测 readTimeout=300000ms；修复前跑一次单测就在 `trip-service/` 目录留下
  **8311 字节的 `agent-fallback-debug.txt`**。修复后 trip-service 149/149 全通过，
  HTTP 冒烟（8082 + 本机 MySQL）健康检查 UP、公开列表正常

## [1.38.22] - 2026-10-10

### 修复 P1 安全-可用性缺陷 ISSUE-022：分页 size 无上限且 offset 可整数溢出

- **问题描述**：三处列表各自算 `Math.max(1, size)` 与 `(page-1)*size`。size 只有下界没有上界，
  `size=100000` 会把整表拉进内存（每条还走 N+1 的作者名富化）；`(page-1)*size` 是 int 运算，
  `size=2147483647&page=3` 溢出成 `-2`，拼出 `LIMIT -2` 的非法 SQL 导致 500。
  `/api/trips/public` 是 permitAll —— 免登录即可触发，等同于一个公开的 OOM 按钮
- **原因分析**：缺统一的分页参数收口，每个列表接口各写一遍且都漏了上界与溢出防护
- **修复方案**：抽 `PageGuard` 工具类，size 钳 `[1,100]`、page 钳 `[1,…]`、offset 用 long 算并
  对 100 万上界校验，超限返回 400（含 details）；三处列表统一接入
- **验证方式**：新增 16 例。修复前 Mockito 抓到传给 SQL 的真实参数是
  `findPublicTrips(-2, 2147483647)` / `findByTripId(trip, -2, 2147483647)`。
  HTTP 冒烟（8082，免登录路径）：`page=3&size=2147483647` → 200 且响应 `"size":100`；
  `page=2000000&size=100` → 400 `VALIDATION_ERROR`；`size=100000`、`page=-5&size=0` 均安全收敛。
  trip-service 138/138，全仓库 `test-compile` 通过

## [1.38.21] - 2026-10-10

### 修复 P1 功能-正确性缺陷 ISSUE-021：listTrips 的 status 过滤在分页之后做内存过滤

- **问题描述**：`listTrips` 先执行带 `LIMIT offset,size` 的查询，拿到一页之后才用 stream
  按 status 过滤，并把 `total` 改写成"本页过滤后条数"。于是本页可能只剩一两条、
  `total` 与 `totalPages` 都算错，落在后续页的目标状态行程永远取不到
- **原因分析**：过滤条件没有下沉到 SQL —— 源码注释自己都写了"数据量大时建议 SQL 过滤"；
  且 keywor / status 两个维度各自有一套查询方法，组合后又退化成内存过滤
- **修复方案**：四个旧查询方法合并为带 keyword/status 参数的动态 SQL 两条
  （`searchTrips` + `countTrips`，谓词完全一致从而 items 与 total 同源）；
  service 侧删除内存过滤与 total 改写，status 的 null/空白/all 由 `normalizeStatusFilter` 归一
- **验证方式**：新增 11 例。MySQL 临时库 `tp_iss021` 造 100 行（20 completed + 80 draft）实测：
  旧写法第 1 页过滤后只剩 4 行、total 写成 4（16 条不可达）；新写法 count=20、第 1 页 20 行、
  第 2 页 0 行。trip-service 122/122，全仓库 `test-compile` 通过（旧四个方法无残留调用）

## [1.38.20] - 2026-10-10

### 修复 P1 功能-正确性缺陷 ISSUE-020：规划彻底失败时行程仍被标记为 completed（空行程）

- **问题描述**：三条互不相同的"失败被当成成功"叠加，最终用户看到"规划完成"的空行程。
  1. `AgentController#planItinerary` 恒用 `ApiResponse.success(result)` 包装，
     把内层 `result.success` 覆盖掉，外层永远 true；
  2. `TripService` 只看外层 envelope，因此 `!itineraryResult.isSuccess()` 永不成立，
     零活动的结果照样 `updateVersionResult(..., "completed")` 并 `setStatus("completed")`；
  3. `InputParsingClient` 把 `ApiResponse` 信封当业务体读，`activities` 根本不在外层，
     LLM 结果从未被消费（顺带发现并修复）
- **原因分析**：信封分层（外层 transport code vs 内层业务成败）没有约定谁表达失败；
  下游按"外层 true 即成功"的老习惯写校验，而外层从来不为 false
- **修复方案**：
  1. plan-service 按内层成败生成 envelope（200 + `success=false` + `error.code`，
     不改动 HTTP 契约以免影响 Feign / WebClient 的错误处理路径）；
  2. trip-service 三级校验 + 内联回退空结果判 failed；
  3. worker 剥信封后再读业务字段
- **验证方式**：15 例新单测。修复前实跑复现：Controller 4 例「期望 false 实际 true」、
  TripService 3 例「期望 failed 实际 completed」、解包 4 例（含 `activities` 恒缺失 NPE）；
  修复后 trip-service 111/111、plan-service 124/124、planning-worker 45/45 全通过，
  并启 plan-service（8083）做 HTTP 冒烟确认成功路径的 activity 完整返回、未被误判为失败

## [1.38.19] - 2026-10-09

### 修复 P1 功能-正确性缺陷 ISSUE-019：分享链接的过期时间与访问密码从未生效

- **问题描述**：`TripService#getByShareToken` 只校验 `trip 存在 && isPublic`，
  不校验 `expiresAt`、不校验 `password`、也不校验 `status == deleted`；唯一的过期实现
  `TripShareService#validateShareAccess` **全仓无调用点**；`getExpiresAt` 在 `preferences`
  为 null 时必 NPE，异常被 `catch (Exception ignored)` 静默吞掉，永远返回 null。
- **影响**：`createShare` 写入的过期时间与密码在访问路径上完全不校验 ——
  `POST /api/trips/{id}/share body {"expireDays":1,"password":"123"}` 生成的链接到期后
  `GET /api/trips/shared/{token}` 仍返回完整行程，密码保护形同虚设。
- **修复方案**：
  - 访问入口改为 `getByShareToken(token, password)` 并委托 `validateShareAccess`：
    未公开/已软删除/已归档 → 404，过期 → 404，密码缺失或错误 → 401（校验通过才累加浏览量）
  - 抽出 `shareConfigOf` 统一取配置并打 WARN，替掉吞 NPE 的旧写法
  - 密码改用恒定时间比较（`MessageDigest.isEqual`）
  - `createShare` 的 `expiresAt` 显式落 ISO 字符串，`expireDays <= 0` 直接拒绝；
    过期时间解析失败按已过期（fail-closed）处理
  - Controller 支持 `?password=` 与 `X-Share-Password` 两种传法
- **静态证据**：修复前 `git grep validateShareAccess <HEAD>` 只命中该方法自己的声明一行，
  确认实现存在但无人调用。
- **验证**：新增 `TripShareServiceAccessPolicyTest` 13 例 +
  `TripServiceShareTokenDelegationTest` 5 例；trip-service 107/107、common 61/61，
  8 模块 compile BUILD SUCCESS。
- **注意**：分享密码目前仍**明文**存于 `preferences`（已在代码中以 TODO 标注），
  下一步建议改 BCrypt 存储；端到端 HTTP 的 401/404 未实测，仅由单测 + 全局异常处理链路静态确认。

---

## [1.38.18] - 2026-10-09

### 修复 P1 功能-阻塞缺陷 ISSUE-018：ActivityRepository.insertBatch / deleteByVersionId 无 SQL 绑定

- **问题描述**：两个方法既没有 `@Insert`/`@Delete` 注解，项目里也没有任何 mapper XML
  （`trip-service/src/main/resources` 下只有 `application.yml`），而 MyBatis-Plus 的
  `BaseMapper` 不含 `insertBatch`。MyBatis 是懒解析的 —— 启动期不报错，
  只在真正调用时抛 `BindingException: Invalid bound statement`。
- **影响**：`forkFromVersion → copyActivities → insertBatch` 是分支行程的唯一写入路径，
  调用 `POST /api/trips/{id}/versions/{n}/fork` 必现 500，分支功能整体不可用。
- **修复方案**：`insertBatch` 显式写成一条多值 `INSERT`（`<script><foreach>`），列清单按
  `Activity` 实体与 `activities` 表逐列对齐，`created_at` 交给列的默认值；
  `deleteByVersionId` 补 `@Delete`。顺带把 `activities.slogan` 补进 01_schema 与 04 幂等迁移
  （实体有该字段而建表脚本没有，缺列时任何批量写入都会 Unknown column），
  并新增 `MapperSqlBindingGuardTest` 作为该类缺陷的永久回归闸门。
- **验证**：用修复前的 `ActivityRepository.java`（git HEAD 版本）跑同一组用例 → 3 例
  2 失败 1 报错（`hasStatement` 为 false）；修复后 3/3 通过。全新库按 init-sql 建库后
  真实执行 3 行批量插入 + 按版本删除 → inserted=3、created_at 自动填充、删除后 0 行。
  新增 `ActivityRepositorySqlBindingTest` 3 例 + `TripVersionServiceForkActivitiesTest` 3 例；
  trip-service 89/89、common 61/61，8 模块 compile BUILD SUCCESS。
- **注意**：04 迁移已在存量库 `trip_planner` 上实际执行（`slogan` 已存在故跳过，幂等验证通过）；
  `MapperSqlBindingGuardTest` 只覆盖 trip-service 的 repository 包，其余模块未纳入扫描。
  `poi_location` 三方类型不一致（schema POINT / 实体 String / 线上 varchar）留给 ISSUE-037。

---

## [1.38.17] - 2026-10-09

### 修复 P0 前端-资源泄漏缺陷 ISSUE-017：PlanningPage 卸载后产生永不停止的 2 秒轮询

- **问题描述**：`ws.onclose` 里状态未完成就 `startPolling()` 新建 `setInterval`；
  `stopMonitoring()` 只 `ws.close()` + `wsRef = null`，未摘回调。`close()` 是异步的，
  onclose 在 `onUnmounted` 之后才到达，此时新建的 interval 再也没有人清理。
- **影响**：SPA 全程每 2 秒打一次 `getTaskProgress` / `fetchTrip`，后端被持续打；
  卸载后的回调持续写 `tripStore`，可能覆盖用户在别的页面刚拉取的数据；
  反复进出规划页会叠加多条 interval。
- **修复方案**：`close()` 前先 `onopen/onmessage/onerror/onclose = null`；新增 `isUnmounted`
  标志位（在 `onUnmounted` 第一行置 true），所有异步入口（轮询回调、WS 回调、
  `handleProgressMessage`）先判断再执行；`startMonitoring` 尾部与 `onUnmounted` 各加一次兜底清理。
- **验证**：`npm run build`（vue-tsc + vite）通过；新增 `scripts/verify-planning-ws-unbind.mjs`
  1:1 复刻控制流（含 close() 异步时序），修复前 5 个周期仍打后端 4 次 → 修复后 0 次；
  `robocopy` 同步到 gateway static，exit 3。
- **注意**：frontend-new 无测试框架（无 vitest/@vue/test-utils），上述为模拟验证而非真实组件测试；
  浏览器内 Network 面板复现需人工确认。其它"WebSocket + setInterval"页面存在同类风险。

## [1.38.16] - 2026-10-09

### 修复 P0 数据-一致性缺陷 ISSUE-016：Kafka 重复消费无幂等，同一任务产生多份行程版本

- **问题描述**：消费者 `AckMode.MANUAL_IMMEDIATE`，落库后、ack 前崩溃或重平衡会重投同一条
  消息；全链路没有 taskId 去重，落库是纯 INSERT（`version_num = max+1`），
  活动 ID 又是每次 `UUID.randomUUID()`。
- **影响**：同一 trip 出现多个内容相同、ID 全异的版本，重复版本持续累积；随机 ID 也让
  "两次结果是否同一份"无从判断，版本 diff 与增量重规划的对位关系失效。
- **修复方案**：三层防御 —— ① worker 侧新增 `PlanningIdempotencyService`（Redis
  `SET NX` 租约 + `DONE:{versionId}` 完成标记，命中即跳过并 ack；失败释放自己的租约；
  Redis 不可用 fail-open）；② 活动 ID 改为内容寻址 `SHA-256(tripId|day|startMin|name)`；
  ③ `ResultPersistService` 把 taskId 写进 `solverMeta`，trip-service `createVersion`
  按 `JSON_EXTRACT(solver_meta,'$.taskId')` 查已有版本并原样返回（数据库级兜底，无新增列）。
- **验证**：新增 `PlanningIdempotencyServiceTest` 9 例、`PlanningJobConsumerIdempotencyTest`
  5 例、`InternalControllerIdempotencyTest` 4 例；planning-worker 40/40、common-module 61/61、
  trip-service 82/82，全模块 compile BUILD SUCCESS；真实 MySQL 上验证"按 taskId 命中已有版本"
  与 `solver_meta` 为 NULL 时查询不报错（验证数据已清理）。
- **注意**：① IN_FLIGHT 分支目前是"跳过 + ack"，原持有者真挂了要等 15 分钟租约到期或
  看门狗兜底，不会立即重跑；② `InternalController.updateTaskStatus` 仍是空实现（只打日志），
  任务状态回写实际没落库，建议单开 issue。

## [1.38.15] - 2026-10-09

### 修复 P0 功能-正确性缺陷 ISSUE-015：多天行程时间全部塌缩到第 1 天

- **问题描述**：`parseTimeToMinutes` 只做 "HH:mm" → 当天分钟数，没有任何 day 偏移；
  `ResultPersistService.toIsoTime` 又直接 `tripStart.plusMinutes(minutesFromStart)`。
  `convertLlmActivities` 的 `tripStart` 形参完全未使用。
- **影响**：三日游里第 3 天 10:00 的活动被算成第 1 天 10:00 —— 所有活动压在同一天互相重叠，
  第 2、3 天为空，`buildStats` 的总时长统计也失真。
- **修复方案**：统一按「相对行程起点的分钟数 + 跨天偏移」换算
  （`(day-1)*1440 + HH:mm - tripStartAbsMin`），跨午夜顺延一天；day 缺失/非法回退第 1 天；
  行程起点偏移同步传给 `ItinerarySanitizer`，保证 21:00 约束与补餐次仍按"当天时刻"判定；
  降级路径新增 `sanitizeByDay` 按分钟反推天。
- **验证**：`PlanningJobConsumerMultiDayTest` 4 例 + `ItinerarySanitizerTest` 新增 2 例；
  planning-worker 26/26、common-module 61/61 通过，全模块 compile BUILD SUCCESS。
  本机无 LLM、planning_tasks 为空，端到端不可测，证据为走真实 `convertLlmActivities` 的单测。
- **注意**：`PlanningOrchestrator.minutesFromStart` 里 "HH:mm" 与 ISO 两种输入的基准本来就不一致
  （前者相对 day1 00:00、后者相对行程起点）。本次只统一了 LLM 主链路，未动重规划链路 ——
  后续若要改 replan，必须先统一这两处基准。

## [1.38.14] - 2026-10-09

### 修复 P0 功能-正确性缺陷 ISSUE-014：LLM 规划结果零校验直接落库（空行程 / 超 21:00 / 无餐次 全部标记成功）

- **问题描述**：`PlanningJobConsumer` 不检查 `itineraryResult.get("success")`，而
  `InputParsingClient.planItinerary` 超时/异常时返回 `{success:false, activities:[]}`，
  消费侧照旧 `persistResult` + 发布 `COMPLETED 100%`；全程没有 21:00 闭园约束；
  `HeuristicSolver` 的餐次奖励只匹配 `name.contains("lunch")` 等英文子串，而生成的餐次名是"午餐"。
- **影响**：用户看到"规划完成"却是空白行程；行程排到 23:00、景点重复、餐次缺失；餐次在求解中被系统性惩罚。
- **修复方案**：
  1. 落库前验 success + 结果非空，并新增 `ItinerarySanitizer` 做四项修补
     （同天同名去重 / 21:00 截断或剔除 / 每天午晚餐保底 / 按时间重排 seq）；
  2. LLM 不可用或结果被筛空时降级到启发式求解，仍为空才抛 `LlmPlanningException`（可重试）；
  3. `HeuristicSolver` 的餐次匹配补中文与"店名按时间窗兜底"；
  4. `stats.method` 反映真实求解路径（`llm-direct` / `heuristic-fallback`）。
- **验证**：新增 `ItinerarySanitizerTest` 11 例（去重/跨天同名保留/21:00 压缩与剔除/多天补餐/
  已有中文餐次不重复补/seq 重排/餐次种类识别）+ `PlanningJobConsumerLlmFailureTest` 3 例
  （success=false 走降级落库；两边都空则不落库、发 FAILED、可重试不 ack；21:00 筛空后同样降级）；
  planning-worker 20/20、common-module 61/61 通过，全模块 compile BUILD SUCCESS。
  本机无 LLM，端到端不可测，证据为走完整 `handlePlanningJob` 流程的 mock 级单测。
- **注意**：餐次保底目前只保证午/晚两餐，早餐未强制（行程常从 09:00 之后开始，插一个 07:00 的早餐反而突兀）。

## [1.38.13] - 2026-10-09

### 修复 P0 数据-阻塞缺陷 ISSUE-013：planning_tasks 缺 updated_at / retry_count / version 三列

- **问题描述**：`PlanTask` 实体声明了 `retry_count`、`updated_at`（`FieldFill.INSERT_UPDATE`）、
  `@Version version`，`01_schema.sql` 的 `planning_tasks` 只有 started_at / completed_at / created_at；
  本机真实库 `trip_planner` 同样缺这三列。
- **影响**：`MetaObjectHandler.insertFill/updateFill` 会写 `updated_at`，`updateById` 直接
  `Unknown column` —— 任务进度推不动、重试与死信逻辑失效，规划流程卡在 pending。
  `04_migration` 声称修复 drift 却没补这三列，迁移不完整。
- **修复方案**：
  1. `01_schema.sql` 与 `04_migration` 第 1 节的建表语句补齐三列（`retry_count` / `updated_at` / `version`）；
  2. 04 新增第 3 节：用 `tp_add_column_if_absent` 给**存量库**幂等补列
     （`CREATE TABLE IF NOT EXISTS` 对已存在的表不补列，必须单独 ALTER）；
  3. `PlanTaskService.createTask` 显式 `setVersion(0L)` —— `version` 不在自动填充列表里，不设就是 NULL；
  4. `incrementRetryAndReset` 对 `retry_count == null` 的存量行兜底，不再 NPE；
  5. 看门狗超时口径从 `created_at` 改为 `COALESCE(updated_at, created_at)`。
- **验证**：
  - 修复前：按旧列清单建表后跑同一条 INSERT → `ERROR 1054 (42S22): Unknown column 'retry_count' in 'field list'`；
  - 修复后：`mysql -D trip_planner < 04_migration_20260926.sql` 执行成功，三列补齐（均为 NOT NULL）；
    模拟 MP 的 insert + updateById 全链路跑通（`progress=42 / version=1 / updated_at` 正常刷新），验证数据已清理；
  - `mvn -o -pl plan-service -am test` 12/12 通过（新增 `InitSqlPlanningTasksColumnsTest` 3 例 +
    `PlanTaskSchemaFieldsTest` 4 例）；全模块 compile BUILD SUCCESS。
- **注意**：`@Version` 目前是惰性的 —— 全仓库未注册 `OptimisticLockerInnerInterceptor`，
  乐观锁不会真的生效。本次只补列不启用拦截器（启用后并发进度上报会互相覆盖失败，属另一议题）。

## [1.38.12] - 2026-10-09

### 修复 P0 部署-阻塞缺陷 ISSUE-012：init-sql 04 迁移与 01_schema 直接冲突，全新环境数据库初始化必然失败

- **问题描述**：`docker-compose.yml:19` 把整个 `init-sql/` 挂到 `/docker-entrypoint-initdb.d`，按 01→02→03→04 顺序执行。
  而 `04_migration_20260926.sql:37-43` 的 6 个 `ALTER TABLE user_preferences ADD COLUMN ...` 在 `01_schema.sql:176-181`
  里已全部定义，且没有任何 IF NOT EXISTS 守卫。
- **影响**：任何全新环境（新机器、CI、重建 volume）到第 4 个脚本就 ERROR 1060 中断，库建不起来、全部服务启动失败。
  线上库是手工 DDL 建出来的，这一串脚本**从未被真正跑过**。
- **根因**：04 是给"存量漂移库"打的补丁，被直接放进 init 目录后与 01 的定义语义重叠；MySQL 又没有
  `ADD COLUMN IF NOT EXISTS` 语法，裸 ALTER 无法安全重复执行。
- **修复方案**：
  1. 04 全部改走 `tp_add_column_if_absent(table, column, ddl)` 存储过程（查 `information_schema.COLUMNS`
     + 预处理语句，用完即 DROP）。全新库跳过、漂移库补列，且可重复执行；顺带补上缺失的 `USE`。
  2. `01_schema.sql` 补 `version` 列 —— 实体 `UserPreference` 有该字段，建表脚本里却没有。
  3. 02_indexes.sql 同样幂等化（`CREATE INDEX` → 查 `information_schema.STATISTICS` 后 CALL）。
  4. 新增 `scripts/verify-init-sql.sh` + `.github/workflows/init-sql-check.yml`，把"全新环境能否初始化"变成 CI 门禁。
- **额外发现并一并修复**：回放时暴露出第二个全新环境硬阻断 —— `activities.poi_location` 可为 NULL 却建了
  `SPATIAL INDEX`，MySQL 8.0 要求空间索引列 NOT NULL，01 脚本执行到 line 85 直接 `ERROR 1252`。
  全仓库 grep 确认无 `ST_Distance` / `MBRContains` / `ST_Within` 等任何空间查询，故去掉该索引（不改列的可空语义）。
- **验证**：
  - 修复前：`mysql < 04.sql`（旧版）→ `ERROR 1060 (42S21) at line 37: Duplicate column name 'intensity'`；
    `mysql < 01_schema.sql`（旧版）→ `ERROR 1252 (42000) at line 85: All parts of a SPATIAL index must be NOT NULL`。
  - 修复后：`./scripts/verify-init-sql.sh` → 9 张表建齐、`user_preferences` 含 `version`；
    连续两轮回放（全新 + 复跑幂等）全通过 ✅；临时库自动 DROP，真实 `trip_planner` 库未被触碰。
  - 存量库兼容：本机 `trip_planner.user_preferences` 已有 `version` 列，无需对线上做 DDL。

## [1.38.11] - 2026-10-09

### 修复 P0 功能-阻塞缺陷 ISSUE-011：规划完成/失败事件只打日志从不发 Kafka，任务永久卡在 RUNNING

- **问题描述**：`PlanningJobConsumer` / `ReplanJobConsumer` 里各有一份私有 `publishCompletedEvent` / `publishFailedEvent`，构造完 event Map 后只执行 `log.info`，注释写着"发送到 planning.events（通过 KafkaTemplate，这里简化）" —— 从未调用 `kafkaTemplate`。真正会发 Kafka 的 `ProgressPublisher.publishCompletedEvent` 全仓库无人调用；`ResultPersistService.updateTaskStatus` 同样是死代码。
- **影响**：`planning.events` 恒为空 → notification-service 收不到完成通知、任务状态机停在 running、前端进度条不动，且无任何超时补偿。这是任务卡死的根因。
- **修复方案**：
  1. 删除两个 consumer 的私有空实现，改为委托 `ProgressPublisher`：规划用 `PLANNING_*`，**重规划显式用 `REPLAN_*`** —— notification-service（`PlanningEventConsumer`）与 plan-service 都按事件类型 switch，混用会让重规划的通知与状态落库对不上。
  2. `ProgressPublisher` 新增带 `eventType` 的重载与 4 个事件常量；`stats` / `error` 为 null 时兜底为空值（`Map.of` 不接受 null）；`kafkaTemplate.send` 抛异常时只记录、不中断主流程（结果已落库，不该因事件发送失败回滚）。
  3. `PlanEventConsumer` 的事件分支补 `REPLAN_COMPLETED` / `REPLAN_FAILED`（原本只认 `PLANNING_*`，重规划事件会落进 default 分支）。
  4. 新增 `PlanningTaskTimeoutWatchdog`（plan-service，`@EnableScheduling`）：每 5 分钟扫描 `status IN ('pending','running')` 且 `created_at < now - 15 分钟` 的任务标记 failed。阈值与频率均可配置。
- **为什么没有做 issue 建议的"同时调用 updateTaskStatus 落库终态"**：`updateTaskStatus` 是 HTTP 调 trip-service 的 `/api/internal/planning-tasks/{taskId}/status`，而该接口是空实现（只 `log.info` 后 return 200）；而 plan-service 的 `PlanEventConsumer` 已经在消费事件后调 `markCompleted` / `markFailed` 落库。事件一通，终态即通，再引入 HTTP 双写只会多一个不一致源。
- **关于 `planning_tasks` 没有 `updated_at`**：超时判定只能用 `created_at`（见 ISSUE-013）。pending 任务连 `started_at` 都不会写，因此把 pending 一并纳入扫描。
- **验证**：
  - `ProgressPublisherEventTest` **6/6**：断言完成/失败事件真的 `send` 到 `planning.events`（修复前的实现连 `kafkaTemplate` 都没引用）、重规划保留 `REPLAN_*` 类型、null 参数不抛异常、Kafka 抛异常不中断主流程。
  - `PlanEventConsumerReplanTest` **5/5**：`REPLAN_COMPLETED` → `markCompleted`、`REPLAN_FAILED` → `markFailed`、`PLANNING_*` 行为不变、任务不存在与未知事件类型都只 ack。
  - `PlanningTaskTimeoutWatchdogTest` **5/5**：卡死任务逐个标记、无卡死任务不更新、查询异常不抛出、单个失败不中断整批、查询条件只覆盖非终态。
  - **端到端说明**：本机没有 Kafka 与 LLM 依赖，`planning_tasks` 表为空（规划链路从未真正跑通），因此无法给出真实链路的 before/after 对照。证据为单元测试 + 代码路径审计（`grep kafkaTemplate` 仅剩 `ProgressPublisher` 一处投递点，两个 consumer 的私有实现已全部委托给它）。

## [1.38.10] - 2026-10-09

### 修复 P0 安全-越权缺陷 ISSUE-010：/api/internal/** 全放行且 InternalController 无任何鉴权

- **问题描述**：`trip-service` 的 `SecurityConfig` 把 `/api/internal/**` 整体 `permitAll()`，而 `InternalController` 的 `getTrip` / `getVersionDetail` / `createVersion` 均无 `@AuthenticationPrincipal`、无 token 校验，直接按 tripId 读写，包括修改 `current_version_id` 与 `status`。同时网关把 `/api/internal/**` 与 `/api/trips/**` 放在同一条路由上对外暴露。
- **根因**：内部接口被默认视为"只有服务间能访问"，于是既没走 `anyRequest().authenticated()`，控制器里也没补任何校验；而网关的路由表里它又和普通业务接口并列，公网可达 —— 两处都假设对方做了防护。
- **影响**：任何能直达 trip-service:8082 的来源（容器内网、端口泄露、或从公网经网关带合法 JWT）都能覆盖他人行程的当前版本与状态。修复前实测：无令牌 POST 即成功插入新版本，行程内容被替换为"攻击者插入的景点"，`current_version_id` 与 `status` 一并被改写。
- **修复方案**：
  1. 新增 `InternalServiceAuthFilter`（common-module）：只作用于 `/api/internal/**`；令牌缺失/不匹配/服务端未配置 → 401 且不进入后续链路（fail-closed）；通过 → 授予 `ROLE_INTERNAL`。与 `GatewayHeaderAuthFilter` 分工：后者管"是否信任 X-User-\* 身份头"，本过滤器管"是否有权调内部接口"——内部服务调用不带用户身份头，不能复用。
  2. `SecurityConfig`：`/api/internal/**` 改为 `hasRole("INTERNAL")`。
  3. planning-worker 的 4 处内部调用补 `X-Internal-Token` 头（取值 `gateway.internal-token`）。
  4. 网关 `RouteConfig` 新增 `internal-deny` 路由（必须排在 trip-service 之前，路由按定义顺序匹配），对 `/api/internal/**` 直接 404。
- **未采纳的 issue 建议**：建议第 3 点"createVersion 校验 taskId"暂未实现 —— `planning_tasks` 表归属 plan-service（见 ISSUE-013），trip-service 侧没有可校验的任务来源，强行实现需要跨服务查询或新增任务表，超出本 issue 范围。令牌鉴权已把攻击面收敛到"持有内部令牌的来源"。
- **验证**：
  - 新增 `InternalServiceAuthFilterTest` **6/6**、`InternalRouteDenyTest` **3/3** 通过。
  - 真实 trip-service before/after 对照（`logs/issue010/`）：

    | 探针 | 修复前 | 修复后 |
    |---|---|---|
    | 无令牌 `GET /api/internal/trips/{id}` | **200 泄露 rawInput/时间/状态** | **401** |
    | 无令牌 `GET versions/latest` | **200** | **401** |
    | 无令牌 `GET versions/{versionId}` | **200 泄露 activities/routes/stats** | **401** |
    | 无令牌 `POST versions` | **200 建版成功并改写行程** | **401** |
    | 错误令牌 `GET trips/{id}` | **200** | **401** |
    | 正确令牌（worker 正常路径） | 200 | **200** |
    | 普通业务接口 `GET /api/trips/{id}` | 200 | **200** |

## [1.38.9] - 2026-10-09

### 修复 P0 安全-越权缺陷 ISSUE-009：版本历史 / 版本详情接口无属主校验，可读取他人行程全部版本内容

- **问题描述**：`TripVersionService#getVersionHistory` 与 `#getVersionByNum` 入参只有 tripId，没有 userId；`TripVersionRepository` 的 SQL 也只带 trip_id 不带 user_id。而 `GET /api/trips/{id}`（`TripService.getTrip`）明明做了"本人或公开"校验，版本接口完全绕过它 —— 只要知道 tripId，就能拿到 activities / routes / stats 全量 JSON，读取他人行程的完整版本历史。
- **根因**：**每个 Service 各写一遍属主校验**，没有统一口径。`TripService` 写了、`AlternativeService` 没写（ISSUE-007）、`forkFromVersion` 没写（ISSUE-008）、版本查询没写（本 issue）—— 漏写一处就是一个越权口子。
- **修复方案**：
  1. 新增 `AccessGuards`（common-module）：`requireReadable`（本人或已公开，匿名拒绝）与 `requireOwnership`（必须本人）。所有资源读写入口调用同一份实现，异常文案带资源类型便于定位。
  2. `getVersionHistory(userId, tripId, page, size)` / `getVersionByNum(userId, tripId, versionNum)` 增加 userId 入参，先查 trip 再走 `AccessGuards.requireReadable`。
  3. `TripVersionController` 三处调用同步传 `auth.getUserId()`。
  4. `AlternativeService#loadOwnedTrip` 改为委托 `AccessGuards`（行为不变，消除重复实现）。
- **关于"修复前 HTTP 入口已是 403"**：与 ISSUE-008 同理，本 issue 在 ISSUE-006（切面）之后验证，`@RequirePermission("trip:read", resourceId="#id")` 已把非属主请求挡在 Service 之前。本次修的是 Service 层结构性缺口，证据由单元测试给出。
- **验证**：
  - 新增 `AccessGuardsTest` **8/8**、`TripVersionServiceVisibilityTest` **7/7** 通过。
  - 真实 trip-service 回归（`logs/issue009/`）：

    | 探针 | 结果 |
    |---|---|
    | B 读 A 私有行程版本历史 / 版本详情 | **403 / 403** |
    | B 读 A 公开行程版本历史 / 版本详情 | 200 / 200 |
    | A 读自己的版本历史 / 版本详情 / 行程详情 | 200 / 200 / 200 |
    | A 回滚（验证签名改动未破坏链路） | **201** |
    | 匿名读版本历史 | **403** |

## [1.38.8] - 2026-10-09

### 修复 P0 安全-越权缺陷 ISSUE-008：forkFromVersion 缺属主校验，任意用户可复制他人私有行程

- **问题描述**：`TripVersionService#forkFromVersion` 只校验 trip 与 version 是否存在，没有比对 `originalTrip.getUserId()` 与入参 userId。同文件的 `createVersionFromFeedback`（:69）与 `rollbackToVersion`（:118）都做了属主校验，唯独这个漏了。新行程会完整拷贝 rawInput / parsedInput / activities / routes / stats 并落到调用者名下。
- **根因**：fork 是后加的功能分支，实现时复制了"取 trip → 取 version → 建新行程"的主流程，却漏抄了同文件另外两个方法都有的属主校验行；而当时控制器层也没有任何切面兜底。
- **附带缺口**：`sourceVersion` 没有校验是否属于该 trip。controller 路径 `POST /{id}/versions/{versionNum}/fork` 通过 `getVersionByNum(tripId, num)` 取版本，天然属于该 trip，所以 HTTP 入口暂时安全；但任何直接调 Service 的路径（内部调用、未来新增入口）都能用"自己的 tripId + 他人版本 id"套取内容，属主校验会被绕过。
- **修复方案**：
  1. `forkFromVersion` 开头补属主校验：`userId` 为空、或既非属主又非公开 → `BizException.forbidden`。
  2. 补版本归属校验：`!tripId.equals(sourceVersion.getTripId())` → `notFound`。
  3. `TripVersionController#forkVersion` 的 `@RequirePermission` 由 `trip:write` 改为 `trip:read`。
- **关于"修复前 HTTP 入口已经是 403"**：本 issue 在 ISSUE-006（切面）之后验证，控制器层切面已按 `trip:write` 把非属主请求全部挡下，因此真实链路里看不到"200 泄露"。本次修的是 **Service 层的结构性缺口**（切面只覆盖标了注解的入口），证据由单元测试给出；同时顺带修好了切面造成的**功能误伤** —— 公开行程本应可被克隆，却被 `trip:write` 一并拒掉。
- **验证**：
  - 新增 `TripVersionServiceForkOwnershipTest` **6/6 通过**（属主放行 / 他人私有拒绝 / 公开放行 / 跨行程版本拒绝 / 匿名拒绝 / 行程不存在 404）。
  - 真实 trip-service before/after 对照（`logs/issue008/`）：

    | 探针 | 修复前 | 修复后 |
    |---|---|---|
    | B fork A 的私有行程 | 403（切面拦） | **403** |
    | B fork A 的**公开**行程 | **403（功能被误伤）** | **201 恢复** |
    | A fork 自己的私有行程 | 201 | **201** |
    | 匿名 fork | 403 | **403** |

## [1.38.7] - 2026-10-09

### 修复 P0 安全-越权缺陷 ISSUE-007：换景点 / 备选景点接口零属主校验，任意用户可读取并改写他人行程

- **问题描述**：`AlternativeController` 的两个接口既没有 `@AuthenticationPrincipal` 也没有 userId 参数，`AlternativeService` 全文没有任何属主判断，只查 `trip` 是否存在。对比 `TripService.updateTrip` / `deleteTrip` / `saveActivities` 都有属主校验，唯独这两个漏了。
- **根因**：这两个接口是后加的"增强功能"，走了独立的 `AlternativeService`（1046 行），没有复用 `TripService` 里已有的校验口径；而控制器层在 ISSUE-006 之前也没有任何切面兜底，于是形成了完全开放的读写口子。
- **影响**：用户 A 只要拿到 B 的 tripId，即可 ① 读取 B 行程的全部活动明细（`/{id}/alternatives`）；② 改写 B 的活动、插入新版本并把 `trip.current_version_id` 指向自己造的版本（`/{id}/replace`）。修复前实测：B 对 A 的私有行程连续调用 replace，版本号一路涨到 v7，行程内容被彻底改写。
- **修复方案**：
  1. `AlternativeService` 新增 `loadOwnedTrip(tripId, userId, requireOwnership)`：查不到行程 → 404；userId 为空 → 403；写操作要求严格属主，读操作允许「本人或已公开」。
  2. 控制器补 `@AuthenticationPrincipal JwtAuthenticationToken auth` 并传 `auth.getUserId()`；加 `@RequirePermission(value="trip:read"/"trip:write", resourceId="#tripId")`，由 ISSUE-006 的切面在入口先拦一层，Service 层属主校验作为第二道防线。
  3. 新版本号取 `max(当前版本, 库中最新版本) + 1`，抽出 `nextVersionNum(...)` 便于单测。
- **验证**：
  - `mvn -o -pl trip-service -am test` 新增 `AlternativeServiceOwnershipTest` **9/9 通过**。
  - 真实 trip-service before/after 对照（`logs/issue007/`）：

    | 探针 | 修复前 | 修复后 |
    |---|---|---|
    | B 读 A 私有行程备选项 | **200 泄露活动明细** | **403** |
    | B 改 A 私有行程换景点 | **200 改写成功（v2…v7）** | **403** |
    | B 读 A 公开行程备选项 | 200 | 200 |
    | B 改 A 公开行程 | 404（无版本） | **403** |
    | A 读/改自己的私有行程 | 200 / 200 | **200 / 200** |
    | 匿名读 / 匿名改 | **200 / 200** | **403 / 403** |

## [1.38.6] - 2026-10-09

### 修复 P0 安全-授权缺陷 ISSUE-006：@RequirePermission 没有任何切面消费，资源权限评估恒放行，RBAC 名存实亡

- **问题描述**：全仓库 `grep "@Aspect"` 零命中 —— trip-service / plan-service / common-module 都没有任何切面消费 `@RequirePermission`，注解只是"看起来有鉴权"的装饰，`resourceId` 里的 SpEL（`#id`）从未被解析。`PermissionEvaluationService` 里 `checkResourcePermission` 直接 `return true`、`isAdmin` 恒 `return false`，而 `USER_PERMISSIONS` 已包含 `trip:delete` / `trip:share`，且命中角色集后立即 `return true`、资源分支根本走不到 —— 任何登录用户对任何行程都被判定拥有删除与分享权限，ADMIN 角色则永不生效。`TripService` 注入的 `permissionService` 是从未调用的死字段。
- **根因**：
  1. **注解无消费者**：只定义了注解与 `SpelUtils`，却没有把两者接起来的 AOP 切面；方法级安全只靠 `@EnableMethodSecurity` 而没有任何 `@PreAuthorize`，等于空转。
  2. **评估逻辑短路**：`hasPermission()` 在 `permissions.contains(permission)` 为真时直接返回 true，资源级校验被结构性地跳过；即使走到，`checkResourcePermission` 也是占位的 `return true`。
  3. **管理员身份无来源**：`isAdmin()` 是 TODO 桩，恒 false。
  4. **通用模块取不到业务数据**：资源属主在 `trips` 表，而评估服务在 common-module，缺少一层可插拔的取数 SPI —— 这也是当年只能写成 `return true` 的原因。
- **修复方案**：
  1. 新增 `RequirePermissionAspect`（`@Aspect` + `@Component`），同时支持方法级 `@annotation` 与类级 `@within`；用 `AopUtils.getMostSpecificMethod` 取目标类真实方法后按参数名解析 `resourceId` SpEL。
  2. 新增 `ResourceAccessProvider` / `ResourceAccess` SPI，trip-service 提供 `TripAccessProvider`（读 `trips.user_id` 与 `is_public`）。
  3. `PermissionEvaluationService` 重写为「角色权限 → 管理员放行 → 资源级校验」三段式，全程 fail-closed；`isAdmin` 改读认证对象的 `ROLE_ADMIN`。
  4. 移除 `TripService` 的死字段 `permissionService`。
- **验证**：
  - `mvn -o -pl common-module,trip-service -am test`：**47 + 56 全通过**（新增 31 例）。
  - 真实 trip-service before/after 对照（同一库、两组真实用户身份，日志见 `logs/issue006/`）：

    | 探针（B 用户 → A 的私有行程 ISS006A1） | 修复前 | 修复后 |
    |---|---|---|
    | `GET /api/trips/{id}/versions` | **200 泄露全部版本** | 403 |
    | `GET /api/trips/{id}/versions/1` | **200 泄露版本详情** | 403 |
    | 匿名（仅内部令牌、无属主身份）读版本历史 | **200 泄露** | 403 |
    | `GET` / `export` / `share` / `DELETE` `/{id}` | 403（Service 手写 userId 比对兜住） | 403 |
    | B 读 A 的**公开**行程 | 200 | 200（口径保持） |
    | B 改 A 的公开行程 | 403 | 403 |
    | 属主 A 的 5 条正常路径 | 200 / 200 / 200 / 200 / 404 | 完全一致，无误伤 |

- **值得记一笔**：对照结果印证了 issue 的判断 —— 详情/导出/分享/删除之所以"看起来安全"，只是因为 Service 里**手写的** `userId` 比对恰好覆盖了；而版本历史/版本详情压根没有这层手写校验，旧代码下任意用户甚至匿名都能读到他人全部版本内容（即 ISSUE-009 描述的现象）。本次切面在**控制器层**统一兜住了这一类"漏写"，ISSUE-007/008/009 仍需在 Service 层补防御，二者不重复。

## [1.38.5] - 2026-10-09

### 修复 P0 安全-可用性缺陷 ISSUE-005：限流体系从未挂载，且挂载后因 Redis 版本差异仍会静默失效

- **问题描述**：`RateLimiterConfig` 里三档限流器（default/auth/api）与三个 KeyResolver 定义完整，但 `RouteConfig` 的 5 条路由一条都没挂 `requestRateLimiter`（`application.yml` 的 `default-filters` 只对 YAML 路由生效，Java DSL 路由必须逐条挂）。于是 `application.yml` 精心配置的 auth 10/s 从未产生过一个 429：对 `/api/auth/login` 连打 1000 次也不会被拦 —— 叠加 ISSUE-024（登录无失败计数）构成无节制的密码爆破面；`/api/agent/**` 不限流意味着 AI 规划接口可被无限调用造成成本放大。
- **根因**：
  1. **过滤器未挂载**：`RouteConfig` 每条路由只有 `.filters(f -> f.addRequestHeader(...))`，没有任何限流过滤器；限流器 bean 无人消费，等同于死代码。
  2. **（挂载后暴露的第二层根因）SCG 自带 `RedisRateLimiter` 在 Redis 3.x 上必然失效且静默放行**：
     - 内置脚本 `META-INF/scripts/request_rate_limiter.lua` 首行 `redis.replicate_commands()` —— 该函数 Redis 3.2 才有，3.0.x 直接报 `attempt to call field 'replicate_commands' (a nil value)`；
     - `RedisRateLimiter.isAllowed()` 固定把 `now` 传成**空串**，脚本只能回退 `redis.call('TIME')`，而 Redis 3.0 禁止脚本调用非确定性命令 —— `Write commands not allowed after non deterministic commands`；
     - 关键在于**失败方式**：SCG 对脚本异常是内部 `onErrorResume` 成 `allowed=true, remaining=-1`，异常不冒泡、不打印 WARN。表现就是「路由已挂、配置齐全、`X-RateLimit-*` 头也在，但永远不拒绝」，压测 429=0 且日志安静 —— 本次排查中最难定位的一环（只能靠 `X-RateLimit-Remaining=-1` 这个哨兵值反推）。
- **修复方案**：
  1. **逐条挂载**：`RouteConfig` 5 条路由按敏感度分档 —— auth-service → auth 档 + `authKeyResolver`（直指密码爆破面）；trip / plan（含 `/api/agent/**`）→ api 档 + `userKeyResolver`（登录用户走 user 维度，未登录回退 IP，抑制 AI 接口成本放大）；notification 与 `/ws/**` → 默认档 + `ipKeyResolver`。拒绝码统一 429。
  2. **自实现限流器**：新增 `RedisTokenBucketRateLimiter` + `scripts/token_bucket.lua`（去掉 `replicate_commands()`，时间戳由应用侧作为入参传入，脚本内不再调用 TIME），彻底摆脱 Redis 版本耦合。
  3. **让失败可见**：限流器内部**不吞异常**，交给 `ResilientRateLimiter` 统一 fail-open + 降频 WARN（30s 一条，含限流器名与 routeId）。限流是"尽力而为"的防护，Redis 挂掉应放行而不是把全站打成 5xx；但"放行"必须伴随告警，不能像原来那样无声无息。
- **涉及文件**：修改 `gateway/.../config/RateLimiterConfig.java`、`gateway/.../config/RouteConfig.java`、`gateway/.../config/ResilientRateLimiter.java`；新增 `gateway/.../config/RedisTokenBucketRateLimiter.java`、`gateway/src/main/resources/scripts/token_bucket.lua`；新增测试 `RedisTokenBucketRateLimiterTest`（7 例）、`RateLimiterMountTest`（7 例）、`RateLimiterConfigTest`（10 例）。
- **验证方式与结果（2026-10-09）**：

| 验证项 | 结果 |
|--------|------|
| `mvn -o -pl gateway -am test` | BUILD SUCCESS：gateway **39/39**（`ActuatorSecurityTest` 10 + `RateLimiterConfigTest` 10 + `RateLimiterMountTest` 7 + `RedisTokenBucketRateLimiterTest` 7 + `JwtAuthenticationFilterTest` 5）、common-module **21/21** ✅ |
| 修复前复现（HEAD `564f090` 源码打包的对照实例，端口 8096；日志 `logs/issue005/before.log`） | 并发 20 × 260 次：`POST /api/auth/login` **429=0**、`GET /api/trips/1` **429=0**、`GET /api/notifications/unread` **429=0** ❌ 无限流 |
| 修复后同脚本对照（端口 8096，日志 `logs/issue005/after.log`） | `auth`（10/s，桶 20）**429=240** / 放行 20；`api`（50/s，桶 100）**429=219**；`default`（100/s，桶 200）**429=168** —— 与令牌桶容量吻合 ✅ 限流生效 |
| 降级告警 | 修复后日志中「限流器不可用」告警 **0** 条（说明脚本在 Redis 3.0.504 上正常执行）✅ |
| 根因复核（Redis 直连探针） | `redis_version:3.0.504`；上游脚本 `EVAL` → `attempt to call field 'replicate_commands'`；去掉该行后 `now` 有值时 `[1,19]` 正常、`now` 为空串时 `Write commands not allowed after non deterministic commands` —— 两处根因均实测复现 ✅ |
| 回归 | 全模块 `mvn -o -DskipTests compile` BUILD SUCCESS；改动仅限 gateway，未触碰其它服务 ✅ |

- **说明 / 环境注意**：
  - 本机 Redis 为 **3.0.504**（Windows 版），`docker-compose.yml` 用的是 `redis:7-alpine`。上游脚本在 7.x 上本可正常工作，但自实现版本对 3.0 / 7.x 都成立，消除了"环境不一致导致防护静默失效"这一类隐患。
  - 本机验证需显式 `-Dspring.redis.host=127.0.0.1`：Java 解析 `localhost` 会优先走 IPv6 `::1`，而该 Redis 只监听 IPv4，否则表现为 `Unable to connect to localhost/<unresolved>:6379`（与本次改动无关的环境问题）。
  - 时间源取应用侧时钟而非 Redis 时钟（省一次 TIME 往返）；多节点部署若存在明显时钟偏移，令牌补充速率会有偏差 —— 令牌桶为近似计数语义，可接受；若将来要求严格对齐，可改为先取 Redis `TIME` 再执行脚本。
- **关联记录**：`issues/closed/ISSUE-005.md`

## [1.38.4] - 2026-10-09

### 修复 P0 配置漏洞 ISSUE-004：网关 Actuator 完全开放，可枚举内部拓扑并动态注入恶意路由

- **问题描述**：`SecurityConfig` 对 `/actuator/**` 整体 `permitAll()`，而 `application.yml` 暴露了 `gateway` / `circuitbreakers` / `ratelimiters` 端点、`health.show-details: always`。任何人无需认证即可 `GET /actuator/gateway/routes` 拿到全部内部微服务拓扑与下游 URI，并能 `POST /actuator/gateway/routes/{id}` 注入一条把流量转发到攻击者服务器的路由，持续窃取经网关的 `Authorization` 头与个人数据。
- **根因**：
  1. `SecurityConfig.java:47` `.pathMatchers("/actuator/**").permitAll()` —— 监控端点整体免认证；
  2. `management.endpoints.web.exposure.include` 含 `gateway`，且 `endpoint.gateway.enabled: true`，Spring Cloud Gateway 由此开放路由读写（`POST /actuator/gateway/routes/{id}`）与 `/actuator/gateway/refresh`；
  3. `health.show-details: always` —— 匿名可见 MySQL / Redis / Kafka 等组件明细；
  4. **隐含坑（修复时才发现）**：Spring Security 默认的 `JwtGrantedAuthoritiesConverter` 只认 `scope` / `scp` 声明且前缀为 `SCOPE_`，本项目角色写在 `roles` 声明里。即使把规则改成 `hasRole("ADMIN")`，不配置转换器的话**所有人的 ADMIN 判断都会返回 false**（要么全拒、要么写 `permitAll` 兜底），权限判断形同虚设。
- **修复方案**：
  1. **收敛为白名单 + 最小放行**：`/actuator/health`（含 `/actuator/health/**`）保持匿名 —— `start-all.ps1` 的 `Test-HttpUp` 与探活依赖它；其余 `/actuator/**` 一律 `.hasRole("ADMIN")`。
  2. **补全角色映射**：新增 `jwtAuthenticationConverter()` bean —— `JwtGrantedAuthoritiesConverter` 设 `authoritiesClaimName=roles` / `authorityPrefix=ROLE_` 后经 `JwtAuthenticationConverter` → `ReactiveJwtAuthenticationConverterAdapter` 装配，使 `hasRole("ADMIN")` 真正生效（与下游 `UserPrincipal` 的 `ROLE_*` 口径一致）。
  3. **端点侧同步收紧**：`exposure.include` 去掉 `gateway` / `circuitbreakers` / `ratelimiters`；三者再显式 `enabled: false`，防止被环境变量重新 include 后复活。
  4. **health 明细**：`show-details` 由 `always` 改为 `when_authorized`，匿名只返回 `{"status":"UP"}`。
- **涉及文件**：修改 `gateway/src/main/java/com/tripplanner/gateway/config/SecurityConfig.java`、`gateway/src/main/resources/application.yml`；新增测试 `gateway/src/test/java/com/tripplanner/gateway/config/ActuatorSecurityTest.java`（10 例）。
- **验证方式与结果（2026-10-09）**：

| 验证项 | 结果 |
|--------|------|
| `mvn -o -pl gateway -am test` | BUILD SUCCESS：gateway **15/15**（新增 `ActuatorSecurityTest` **10** + 既有 `JwtAuthenticationFilterTest` **5**）、common-module **21/21** ✅ |
| 修复前复现（HEAD `85ada89` 源码打包的对照实例，端口 8096；日志 `logs/issue004/before.log`） | 匿名 / USER / ADMIN 访问 `/actuator/gateway/routes` 全部 **200**，响应含 `route_id`、`Predicates` 与各路由过滤器（**连 `X-Internal-Token` 明文值都一并回显**）；`POST /actuator/gateway/routes/evil` 匿名 **201**（路由注入成功）；`POST /actuator/gateway/refresh` 匿名 200；`GET /actuator/health` 匿名返回 `components`（含 diskSpace、discoveryComposite 等明细） ❌ 漏洞成立 |
| 修复后同脚本对照（端口 8096，日志 `logs/issue004/after.log`） | `gateway/routes` 匿名 **401** / USER **403** / ADMIN **404**（端点已禁用）；路由注入 POST **401**、refresh **401**、`/actuator/info` 匿名 **401**；`/actuator/metrics` USER **403**、ADMIN **200**（证明 `roles → ROLE_*` 映射生效）；`/actuator/health` 匿名 **200** 且仅 `{"status":"UP"}`，无 `components` ✅ |
| 业务链路回归（同实例冒烟） | `GET /`（SPA 静态资源）匿名 **200**；`GET /api/trips` 匿名 **401**、带 USER 令牌 **200**；`GET /ws/notify` 匿名 **401** —— 与修复前行为一致 ✅ |
| 回归 | `mvn -o -pl gateway -am package` BUILD SUCCESS；改动仅限 gateway 2 个文件 + 1 个新测试，未触碰其它服务 ✅ |

- **说明**：
  - `metrics` / `prometheus` 保留暴露但需 ADMIN 认证（仓库内无 Prometheus 抓取方，不产生回归；如需匿名抓取，应改用独立 `management.server.port` 并对内网限制来源，而不是把 `/actuator/**` 整体放开）。
  - 验证实例需 `-Djwt.public-key=<PEM>` 启动：`*.pem` 已被 `.gitignore` 排除，从 HEAD 拉起的工作树不含密钥文件，这不是本次改动引入的问题（生产由 `JWT_PUBLIC_KEY` 注入）。
- **关联记录**：`issues/closed/ISSUE-004.md`

## [1.38.3] - 2026-10-08

### 修复 P0 越权漏洞 ISSUE-003：WebSocket 握手不验签 + Origin 通配 + 订阅零鉴权，可订阅他人推送频道

- **问题描述**：notification-service 的 STOMP 端点 `/ws/notify` 三条防线同时缺失 —— ① 握手阶段 base64 解 payload 取 `sub` 即认定身份（自述「不验证签名，仅作演示」），任何人可自造 JWT 冒充任意用户；② `setAllowedOriginPatterns("*")`，恶意页面可发起跨站 WebSocket；③ `configureClientInboundChannel` 里 `registration.interceptors()` 是无参取值器调用，等于没有注册任何入站拦截器，`preSend` 从未被调用，订阅零鉴权。三者叠加：攻击者用伪造令牌建连后可直接订阅 `/user/{他人sessionId}/queue/progress`，接收受害者行程与规划进度的私有推送。
- **根因**：
  1. `JwtHandshakeInterceptor.validateAndExtractUserId()` 手写 `token.split("\\.")` 后 `Base64.getUrlDecoder()` 解 `parts[1]`，**签名段被丢弃**；`application.yml` 已配置 `jwt.public-key`，但服务**从未加载公钥，也不存在任何 `JwtDecoder` bean**（`grep -rn "JwtDecoder" notification-service` 修复前为 0 命中）；
  2. `WebSocketConfig.registerStompEndpoints()` 硬编码 `.setAllowedOriginPatterns("*")`（`application.yml` 的 `websocket.allowed-origins` 配置项从未被读取）；
  3. `configureClientInboundChannel()` 的 `registration.interceptors();` 是**取值器而非注册方法**，返回已有拦截器数组后丢弃，`JwtHandshakeInterceptor` 实现的 `ChannelInterceptor` 分支完全是死代码；
  4. `preSend()` 对 SUBSCRIBE 只 `log.debug` 目的地，**不做任何授权判断**；
  5. 握手成功后未向会话绑定任何可与 STOMP 帧关联的身份，即使后续补鉴权也无凭据可用。
- **修复方案**：
  1. **握手强验签**：新增 `notification-service/.../config/JwtConfig.java`，按 `jwt.public-key`（默认 `classpath:keys/public_key.pem`）读取 RSA 公钥，构造与 auth-service ISSUE-002 同口径的强校验 `JwtDecoder`（`NimbusJwtDecoder.withPublicKey` + `JwtValidators.createDefault()` 保留 60s clock skew + 自定义 validator **强制 exp**）；`pom.xml` 引入 `spring-security-oauth2-jose` 与 `nimbus-jose-jwt`。`beforeHandshake` 改为 `jwtDecoder.decode()`，异常与缺 `sub` 一律 401 fail-closed，日志只打 `e.getMessage()`、不含令牌内容；验签通过后**仅把 userId（不存令牌本体）写入 WebSocket 会话属性**，避免会话属性泄露凭据。
  2. **Origin 白名单**：`setAllowedOriginPatterns` 改为读取 `websocket.allowed-origins`；新增 `parseAllowedOrigins()` —— trim、去尾部斜杠、去重，**显式拒绝并 `log.error` 告警 `*` 通配条目**（保留此项是为了防止后续有人把它改回 `*` 却不自知），留空则退化为 Spring 的「仅同源」行为。`application.yml` 默认值登记前端 dev（3000 / 5173）与网关静态资源（8086）共 6 个来源（含 `127.0.0.1` 等价写法），支持 `WEBSOCKET_ALLOWED_ORIGINS` 环境变量覆盖。
  3. **入站拦截器真正注册**：`configureClientInboundChannel` 改为 `registration.interceptors(jwtHandshakeInterceptor)`，CONNECT / SUBSCRIBE / SEND 三段鉴权生效：
     - CONNECT：会话必须有握手阶段写入的**已验签**身份，否则拒绝（且不再接受 STOMP CONNECT 帧内令牌，防止连接建立后切换身份）；
     - SUBSCRIBE：放行 `/user/queue/**`、`/user/topic/**`（Spring 按会话路由，天然私有）、与本会话 sessionId 一致的 `/user/{sessionId}/**`、公共广播白名单 `/topic/system`；**拒绝**跨会话 `/user/{他人sessionId}/**`、裸 `/queue/**`、任意业务 `/topic/**`（如 `/topic/tasks/{他人taskId}`）；
     - SEND：本服务无任何 `@MessageMapping` 入口，fail-closed 直接拒绝。
  4. **关键实现修正（踩坑记录）**：初版在 `preSend` 里调用 `accessor.setUser(new StompPrincipal(userId))`，运行时抛 `IllegalStateException: Already immutable`。原因经反汇编 `spring-websocket-6.0.13` 的 `StompSubProtocolHandler` 确认：项目未注册 Spring Security 的 `ImmutableMessageChannelInterceptor`，消息在进入入站拦截器链之前已被 `setImmutable()`。改为**只读**身份（优先握手写入的会话属性，回退 Principal），不再改写消息头。
- **涉及文件**：修改 `notification-service/src/main/java/com/tripplanner/notification/config/JwtHandshakeInterceptor.java`、`WebSocketConfig.java`、`notification-service/src/main/resources/application.yml`、`notification-service/pom.xml`；新增 `notification-service/src/main/java/com/tripplanner/notification/config/JwtConfig.java`、测试 `notification-service/src/test/java/com/tripplanner/notification/config/JwtHandshakeInterceptorTest.java`（17 例）。
- **验证方式与结果（2026-10-08）**：

| 验证项 | 结果 |
|--------|------|
| `mvn -o -pl notification-service -am test` | BUILD SUCCESS：notification-service **17/17**、common-module **21/21** ✅ |
| 单元测试覆盖（`JwtHandshakeInterceptorTest`） | 握手验签 8 例（TC-01~08：合法 Query/Header 放行；alg=none 伪造、篡改 payload、攻击者自签、过期、缺 exp、畸形输入全部拒绝）+ 订阅鉴权 9 例（TC-09~17：本人队列/公共广播放行；未认证、他人会话私有队列、裸 `/queue/**`、任意 topic、CONNECT 无身份、SEND 全部拒绝；目的地白名单逐条校验；immutable 消息形态下鉴权不抛异常）✅ |
| 修复前复现（HEAD `3b1f39f` 源码打包的对照实例，端口 8097；证据日志 `logs/issue003/before-wsauth.log`） | 握手 **3/6**：alg=none 伪造令牌 → **101**、篡改 payload 保留真签名 → **101**、恶意 Origin → **101**；STOMP **3/7**：他人会话私有队列 / `/topic/tasks/{他人taskId}` / 裸 `/queue/progress` / SEND **均无 ERROR（全部放行）** ❌ 漏洞成立 |
| 修复后同脚本对照（端口 8095） | 握手 **6/6**：伪造令牌 401、篡改 payload 401、无令牌 401、恶意 Origin **403**、白名单 Origin 101 ✅；STOMP **7/7**：越权订阅与 SEND 全部返回 ERROR FRAME ✅ |
| 服务端日志佐证 | `IllegalStateException: Already immutable` **0 条**（初版有，修复后归零）；拒绝动作均落 WARN 日志（`订阅被拒绝: userId=… sessionId=… destination=…`、`STOMP SEND 被拒绝`），日志不打令牌内容 ✅ |
| 回归 | `mvn -o compile -DskipTests` **8/8 模块 BUILD SUCCESS**（parent / common / auth / trip / plan / worker / notification / gateway）✅ |
| 改动面 | 仅 notification-service 3 个主类（1 新增）+ `application.yml` + `pom.xml` + 1 个新测试；未触碰 gateway / auth / trip / plan / worker 任何文件 ✅ |

- **说明**：验证实例 `/actuator/health` 返回 503，因本机未起 MySQL / Redis（`health.show-details=always` 下 DB / Redis 指示器 DOWN），与本次改动无关；WebSocket 握手与订阅链路不依赖这两个组件，独立验证通过。
- **关联记录**：`issues/closed/ISSUE-003.md`

## [1.38.2] - 2026-10-08

### 修复 P0 认证绕过漏洞 ISSUE-002：auth-service 自身 JWT 校验完全不验签，任意伪造令牌可接管任意账号

- **问题描述**：auth-service 对外全部受保护端点（`/api/auth/me` 读写、`/api/auth/me/password`、`/api/auth/logout`、`/api/auth/preferences` 等）只依赖本服务 `JwtAuthenticationFilter` 建立登录态，而这条链路**从未做过 RSA 验签** —— 绕过网关直连 `auth-service:8081` 即可用自造令牌冒充任意用户（含伪造 `roles=ADMIN` 提权）。
- **根因**：
  1. `JwtTokenService.parseClaims()` 手写 `split("\\.")` 后只 base64 解 `parts[1]`，**签名段 `parts[2]` 被完全丢弃**，全文件无任何验签调用；
  2. `JwtConfig` 中已定义 `JwtDecoder`（`NimbusJwtDecoder.withPublicKey`）却**从未被注入**，是死 bean；
  3. `decodeToken()` 在 `exp` 缺失时用 `now.plus(accessTokenExpiryMinutes)` 兜底 → 无 exp 也算有效；
  4. `decodeToken()` 硬编码 `.header("alg","RS256")`，掩盖 `alg=none` 等算法降级攻击；
  5. `getAuthentication()` 同样走未验签 claims 取 `sub/roles`，`roles` 经 `UserPrincipal.getAuthorities()` 直转 `ROLE_ADMIN` → 权限提升放大点。
- **修复方案**：
  1. `JwtConfig.jwtDecoder` 死 bean 改为**强校验 decoder**：`JwtValidators.createDefault()`（保留 Nimbus 默认 60s clock skew）+ 自定义 validator **强制要求 exp 声明**（缺失即 `OAuth2TokenValidatorResult.failure`，消息「缺少 exp 声明」）；**不启用** iss/aud 校验（属 ISSUE-025 范畴，本轮不做）；
  2. `JwtTokenService` 注入 `JwtDecoder`：删除 `parseClaims()` 整个方法与不再使用的 `jsonUtils` 字段（连同 import），`decodeToken()` 改为单行 `jwtDecoder.decode(token)`（同步删除 exp 兜底、硬编码 alg、手写 base64），`getAuthentication()` 改为验签通过后按 `jwt.getSubject()/getClaim()` 构造，`validateToken()` catch 全部异常一律 `false`（fail-closed），日志仅 `log.debug("...", e.getMessage())`，不含令牌 / 密钥内容；
  3. `JwtAuthenticationFilter` / `SecurityConfig` / `UserPrincipal` **零改动**（调用点 `validateToken` + `getAuthentication` 本已正确，异常时 `clearContext()`）。
- **涉及文件**：`auth-service/src/main/java/com/tripplanner/auth/config/JwtConfig.java`、`auth-service/src/main/java/com/tripplanner/auth/service/JwtTokenService.java`；新增测试 `auth-service/src/test/java/com/tripplanner/auth/service/JwtTokenServiceTest.java`（9 例：TC-01~TC-08 + 异常输入补充用例）。
- **验证方式与结果（2026-10-08）**：

| 验证项 | 结果 |
|--------|------|
| 修复前复现（临时 `JwtTokenServiceReproTest`，`mvn -o -pl auth-service -am test`） | **Tests run: 3, Failures: 3**：篡改 payload 判有效、alg=none 判有效、伪造 `roles=ADMIN` 获得 `ROLE_ADMIN`（日志 `issue002-prefix.log`，复现测试取证后已删除，正式用例收编于 `JwtTokenServiceTest`） |
| 修复后单测 `mvn -o -pl auth-service -am test` | BUILD SUCCESS：auth-service **19/19**（`JwtTokenServiceTest` **9** + 既有 `AvatarStorageServiceTest` **10**）+ common-module **21/21** |
| §5.2 服务端复现路径（本机起 auth-service:8081 新包） | 篡改 payload / `alg=none` / 真密钥过期签名直连 `/api/auth/me` → 全部 **401**，攻击已无法重现 |
| §9.1/§9.2 登录态主链路 | register / login / refresh / logout / `GET|PUT /api/auth/me` / `PUT /me/password` 全 **200**；改密后用新密码登录 OK；**真实令牌 /me 200、过期令牌 401** |
| §9.3 经网关链路（本机起 gateway:8086 新包） | login 200、真实令牌 `/api/auth/me` 200（网关与 auth 公钥同源，强验签不误杀合法令牌）、伪造/过期令牌 401 |
| §9.4 跨服务调用点 | `GET /api/users/names?ids=<uuid>` → 200 返回作者名映射，公开行程卡片作者名展示不受影响 |
| §9.5 过滤器断点 | `/actuator/health` 200、`/v3/api-docs` 200、`/swagger-ui/index.html` 200、头像公开读取 404（非 500） |
| §5.4 静态自证 | `grep Base64.getUrlDecoder auth-service/src/main/java` **0 命中**；`jwtDecoder` 已真实注入（`JwtTokenService.java:38/92/101`）；全仓 `new JwtTokenService(` 仅测试构造一处 |
| 改动面 | `git status` 仅 auth-service 2 个主文件 + 1 个新测试；未改动 gateway / common-module / 其它任何服务；无编译警告、无硬编码密钥、无令牌入日志 |

- **关联记录**：`issues/closed/ISSUE-002.md`

## [1.38.1] - 2026-10-08

### 修复 P0 越权漏洞 ISSUE-001：网关不清洗客户端身份头 + JWT 不验签，匿名请求可冒充任意用户（含 ROLE_ADMIN）

- **问题描述**：
  1. 网关 `JwtAuthenticationFilter` 从不剥离客户端自带的 `X-User-Id` / `X-User-Roles` / `X-User-Email` / `X-User-Name`，permitAll 路径上伪造头原样透传下游；
  2. 该过滤器用 base64 直接解 payload 取 `sub` / `roles`（注释写「网关已验签」，但 permitAll 路径上 Spring Security 根本不触发 `jwtDecoder`），无任何 RSA 验签；
  3. 下游 `GatewayHeaderAuthFilter` 见到 `X-User-Id` 即写入 SecurityContext，且「绕过网关直连下游」同样生效（无来源校验）。
- **复现（修复前）**：`curl -i http://localhost:8086/api/agent/stream -H 'X-User-Id: <任意UUID>' -H 'X-User-Roles: ADMIN'`（无需 Authorization 头）→ 下游以该伪造身份处理请求。
- **修复方案（三道防线）**：
  1. **入口清洗**：`JwtAuthenticationFilter` 先剥离 5 个客户端可伪造头（4×`X-User-*` + `X-Internal-Token`）再按验签结果注入；`application.yml` 的 `default-filters` 同步配置 5 条 `RemoveRequestHeader`。经对 gateway 4.0.9 字节码核对，`default-filters` 仅被 `RouteDefinitionRouteLocator` 消费，**对 Java DSL 路由不生效**，故过滤器内剥离才是权威防线，`default-filters` 仅作为未来 YAML 路由的防御层；
  2. **真实验签**：注入 `SecurityConfig` 已有的 `ReactiveJwtDecoder`，`decode(token).flatMap(...).onErrorResume(...)` 异步处理，无 `.block()`；验签失败/过期只记 debug 日志、不注入任何身份头、不拦截请求（由 Security 决定 401），删除手写 `token.split("\\.")` + base64 解析与误导性注释；
  3. **来源可信**：`RouteConfig` 5 条路由统一注入 `X-Internal-Token`（值取 `${GATEWAY_INTERNAL_TOKEN}`，禁止硬编码）；下游 `GatewayHeaderAuthFilter` 用 `MessageDigest.isEqual` 定长比对，**未配置 / 缺失 / 不匹配一律忽略身份头（fail-closed）**。选 fail-closed 而非启动失败：密钥缺失只应造成「401 功能不可用」并由启动告警暴露，而启动失败会在 IDE、控制台等未注入该环境变量的运行方式下阻断全部服务，且无法统一保证注入成功。
  - 顺序要点：`getOrder()` 保持 `HIGHEST_PRECEDENCE+10`（早于路由过滤器 index ≥ 0 与 `RouteToRequestUrlFilter(10000)`）。因 `AddRequestHeader` 网关过滤器是 `HttpHeaders.add` 追加语义，客户端 `X-Internal-Token` 必须在路由过滤器之前剥离，否则下游 `getFirst` 会读到伪造值。
- **涉及文件**：`gateway/src/main/java/.../filter/JwtAuthenticationFilter.java`、`gateway/src/main/resources/application.yml`、`gateway/src/main/java/.../config/RouteConfig.java`、`common-module/src/main/java/.../security/GatewayHeaderAuthFilter.java`、`trip-service` / `plan-service` / `notification-service` 的 `config/SecurityConfig.java` 与 `application.yml`（各 1 处）、`start-all.ps1`、`.env.example`；新增测试 `gateway/.../JwtAuthenticationFilterTest.java`（5 例）、`common-module/.../GatewayHeaderAuthFilterTest.java`（6 例）。
- **附带修复**：伪造 `X-User-Id` 不再污染 `RequestLoggingFilter` 审计日志（该过滤器 order = `HIGHEST_PRECEDENCE+20`，位于注入之后，现只记录验签值或空）。
- **验证方式与结果（2026-10-08，按任务单要求未启动服务，仅静态修改 + 编译/单测）**：

| 验证项 | 结果 |
|--------|------|
| `mvn -o -pl gateway,common-module -am test` | BUILD SUCCESS：gateway **5/5** + common-module **21/21** = **26/26** |
| `mvn -o -DskipTests compile`（全 8 模块） | BUILD SUCCESS |
| 伪造身份头（无令牌 / 无效签名 / 非 Bearer） | 三种场景 `X-User-*` 与 `X-Internal-Token` 均被剥离，无身份头注入 |
| 正常登录链路 | 有效签名 JWT → `X-User-Id` = sub、`X-User-Roles` = `USER,ADMIN`、email/name 注入、Authorization 透传 |
| 下游 fail-closed | 缺失 / 不匹配 / 未配置内部令牌 → 不设置认证；匹配 → 设置认证与 `ROLE_*` 角色 |
| 复现 curl 静态复核 | 伪造头在网关入口剥离，直连下游又缺内部令牌 → 无法重现 |

- **关联记录**：`issues/closed/ISSUE-001.md`

## [1.38.0] - 2026-10-06

### 修复（规划页「AI 智能规划」在暗色模式下不跟随主题：卡片/背景/提示块仍为浅色）

- **现象**：切换暗色主题后进入「新建行程（AI 智能规划）」页，表单输入框（`TripForm` 自带 `dark:`）已变深，但**页面背景仍是浅色渐变、表单卡片与「规划小技巧」面板仍是白底**，同屏深浅混杂，白卡片上的浅色文案在暗色下刺眼
- **根因**：`TripCreatePage.vue` 全文件 **0 处 `dark:` 变体** —— `bg-gradient-to-br from-slate-50 to-blue-50`、`bg-white rounded-2xl shadow-sm`、`text-gray-*` 全部写死浅色；页面壳层与内部表单组件（`TripForm` 已适配）的暗色适配进度不一致
- **修复**：按 `DashboardPage` 既有约定补齐，**浅色模式 class 完全不变**（纯增量 `dark:` 变体）
  1. 页面根背景：追加 `dark:from-surface-900 dark:to-surface-800`
  2. 两处卡片（表单卡片 + 技巧面板）：`bg-white` → `bg-white dark:bg-surface-800`
  3. 返回按钮：`dark:text-surface-400 dark:hover:text-surface-200`
  4. 技巧标题/序号/正文：`dark:text-surface-200`、序号圆点 `dark:from-blue-900/60 dark:to-purple-900/60` + `dark:text-blue-300`、正文 `dark:text-surface-400`
  5. 提示块：`dark:from-blue-950/60 dark:to-purple-950/60` + 文案 `dark:text-surface-400`
  6. 移动端折叠面板（`<lg` 视口）：卡片 `dark:bg-surface-800`、`summary` `dark:text-surface-200`、箭头 `dark:text-surface-500`
- 涉及文件：`frontend-new/src/views/TripCreatePage.vue`（同轮清理见 `docs/CHANGELOG.md` 1.38.0 条目）
- **已知边界（本次不改，属全站暗色一致性遗留项）**：`AppNavbar.vue`（`bg-white/80 backdrop-blur-xl` 无 `dark:`）、`ProfilePage.vue`、`SharePage.vue` 同样 0 处 `dark:` 变体，暗色下仍为浅色
- **验证方式与结果（2026-10-06）**

| 项 | 结果 |
|---|---|
| `npm run build`（`vue-tsc --noEmit && vite build`） | exit 0 ✅ |
| `robocopy frontend-new\dist gateway\src\main\resources\static /MIR` | exit 3 ✅ |
| stop → `mvn -o package -DskipTests` → start → health | BUILD SUCCESS / **6/6 UP**（8081-8086）✅ |
| E2E `verify138.js`（puppeteer-core + Chrome headless，新注册账号，浅/深两轮） | **PASS（exit 0）**：浅色卡片 `rgb(255,255,255)`、深色卡片 `rgb(52,69,99)`（`surface-800`），5 个输入框 `border-radius=12px`，两轮 DOM 均无「AI 智能解析」 ✅ |
| 截图对比 | 浅色与改前一致；深色页面背景/两卡片/提示块/移动端折叠面板全部转为深色，文案对比度正常 ✅ |
| 修复前对照 | 改前深色截图：白卡片 + 浅色渐变底 + 深色输入框（不一致）✅ |

---

## [1.37.0] - 2026-10-06

### 修复（首页行程分页：删除末页唯一一条后整页误显示「还没有行程」，未回到上一页）

- **现象**：首页行程 10 条（每页 9 条）→ 翻到第 2 页（仅 1 条）→ 删除该条 → 首页显示空态「还没有行程 / 开始规划你的第一段旅程吧」，既不回第 1 页也不重新拉取；分页控件随之消失（total=9 → 仅 1 页）。用户口径：**应回到第一页而不是显示没有行程**
- **复现方式**：`puppeteer-core` + 本机 Chrome headless（临时脚本 `pagefix.js`）：新注册账号 → API 建 10 条 draft 行程 → 首页翻到第 2 页删除唯一卡片 → 断言；修复前 **FAIL**
- **根因（部署 bundle + Vue 运行时实测确认）**：
  1. `tripStore.deleteTrip` 先在本地 `trips = filter(...)` + `total--`，该状态变更进入 Vue 调度 flush；`TripCard.confirmDelete` 中 `await deleteTrip()` 之后的语句恢复执行前 flush 已跑完 → **卡片组件在 emit 之前就被卸载**
  2. 接着 `emit('deleted')` 进入 Vue 运行时 `emit()`，其首行 `if (instance.isUnmounted) return` → **事件被静默丢弃**，`DashboardPage.onTripDeleted` 从未执行 → 既不回退页码也不 `fetchTrips()`
  3. 结果 `trips=[]`（本地已清空）而 `total=9`，模板 `v-else` 空态分支命中 → 「还没有行程」；`totalPages=1` → 分页隐藏。实测 XHR/fetch 全量记录：**DELETE 之后 0 次列表请求**（`GET /api/trips?page=1`、`GET /api/trips/public` 均未发出）
  4. 附带问题：`ExplorePage` 的 `<TripCard>` **未绑 `@deleted`**，删除后卡片残留到下次刷新
- **修复**：
  1. `stores/trip.ts`：新增并导出 `deleteSeq`（删除成功 +1）——以 **store 作为可靠刷新信号**，不依赖子组件事件（事件在组件卸载后会被丢弃）
  2. `DashboardPage.vue`：`watch(() => tripStore.deleteSeq, refreshAfterDelete)`；`refreshAfterDelete` 按 `deleteSeq` 去重（`@deleted="onTripDeleted"` 保留作兜底，两条路径不会重复请求）→ `clampPage()` 将页码收敛到 `max(1, ceil(total/pageSize))` → `fetchTrips()` + `fetchPublicPreview()`
  3. `fetchTrips` 增加**空页回退循环**（guard ≤ 10）：本页取回 0 条但 `total > 0` 且 `page > 1` 时页码 -1 重取——覆盖 total 未收敛、越界页等任何残留场景
  4. `handlePageChange` 对页码做 `[1, totalPages]` clamp，翻页按钮不再越界
  5. 模板三段空态：加载骨架 → `trips.length > 0` 网格 → **`totalCount > 0` 时显示「这一页没有行程」+「回到第一页」按钮**（新增 i18n key `dashboard.emptyPageTitle` / `emptyPageDesc` / `backToFirstPage`，zh-CN + en-US）→ 仅 `totalCount === 0` 才显示「还没有行程」，新用户空态行为不变
  6. `ExplorePage.vue`：补 `@deleted="onTripDeleted"`（本地剔除 + `total--` + 页码回退 + `load()`），消除删除后卡片残留
- 涉及文件：`frontend-new/src/stores/trip.ts`、`frontend-new/src/views/DashboardPage.vue`、`frontend-new/src/views/ExplorePage.vue`、`frontend-new/src/i18n/zh-CN.json`、`frontend-new/src/i18n/en-US.json`
- **验证方式与结果（2026-10-06）**

| 项 | 结果 |
|---|---|
| `npm run build`（`vue-tsc --noEmit && vite build`） | exit 0 ✅ |
| `robocopy frontend-new\dist gateway\src\main\resources\static /MIR` | exit 3 ✅ |
| stop → `mvn -o package -DskipTests` | exit 0 / BUILD SUCCESS ✅ |
| `.\start-all.ps1 -Action start` → health | **6/6 UP**（8081-8086）✅ |
| E2E `pagefix_final.js`（puppeteer-core + 本机 Chrome headless；新注册测试账号，避免污染 admin 存量数据） | **4/4 PASS**：A 10 条 / 第 2 页删 1 条 → 回第 1 页 9 条、无空态、`共 9 条行程`；B 19 条 / 第 3 页删 1 条 → 回第 2 页（`activePage=2`）9 条；C 新账号 0 条 → 仍显示「还没有行程」；全程无 console error ✅ |
| 修复前对照 | 同链路 `pagefix.js` 修复前 **FAIL**（`empty=true`、DELETE 后 0 次列表请求）✅ |
| 测试数据 | 验证账号的行程已全部 `DELETE` 清理（含 1 次中断遗留的 10 条）✅ |

---

## [1.35.0] - 2026-10-04

### 修复（餐段距离/时间失真：终末补餐写入的旅行切分估算值不再被真实路网校正）

- **现象**：用户反馈「现在有一些距离时间仍不准确，**特别是餐食部分的距离时间**」。DB 实测两类失真：
  1. **伪造里程**：`meal travel=15min/1km`、`travelDistanceKm = travelMin*0.067`（宁夏 trip 日志：沙坡头 → 餐厅直线 **144.7km**，却显示 `15min/20km`；宁夏天另有 `15min/1km`）
  2. **串城坐标**：海南 trip `04d5d712`（city=海南/海口）景点全在海口(20.0,110.3)，餐点却解析到**三亚**(18.22,109.52)——`地理编码成功: 海南鸡饭店 -> (109.51989,18.223123)`，展示 `11min/2.8km` 实为 **214km**
- **根因**：
  1. 管道末位 `ensureDailyMealsStep`(2222) / `checkMealWindowsStep`(2224) 位于 `correctStep`(2211) **之后**，补餐/出窗重放写入的 `meal.travelTimeMin = p.travelMin()`、`travelDistanceKm = travelMin*0.067`、`prevAct.splitTravel = min(prevTravel,15)` 之后**没有任何步骤再用真实路网校正**
  2. `coordBefore` / `annotateMealRestaurants` 调用发生在 `correctStep` **之前**，此时活动尚无 lat/lng → 参考点恒 `null` → 挑餐厅退化为「全市候选」，就近推荐失效；`GeocodeService.CITY_CENTERS`(37 城)**缺 海口/银川/海南/宁夏** → 跨城毒坐标守卫 `center==null → return true` 整体失能
  3. `RestaurantSearchService.queryPois` 只用 `/v3/place/text`（无 `location`/`radius`）→ 返回全市前 8 条；`city=省份` 时 `citylimit` 弱化 → 跨市结果
  4. `pickRestaurant` 旧公式 `score = dist + (tagMatch ? 0 : 50000)`（**50km 惩罚**）与 `searchNearby` 旧排序 `d - rating*1000`（**评分 1000 分量级压过距离**）——口味/评分完全压过距离
- **修复**：
  1. **管线末位新增 `correctMealLegsStep`**（挂在 `checkMealWindowsStep` 之后，其后不允许再有改写 travel 的步骤）：逐天取有坐标的锚点，仅修正**至少一端是餐、且两锚点相邻**的腿（`travelTimeMin` 语义是「到下一个活动的路程」→ 承载体必须是起点 `from`）；`mealLegNeedsRoute`（现有里程 vs `straight*1.35`，阈值 `max(1.0, roadEst*0.4)`）筛选 → `findBestRoute` 并行算路（RouteService 带 Redis 7 天缓存）→ 写 `travelTimeMin`/`travelDistanceKm`/`transportToNext`
  2. **距离是地理事实，时间是排程约束**：有时间**增加**才跑 `fixTimeOverlaps`；若采纳后 `mealWindowViolations` 数量增加 → 回退 `travelTimeMin`（**保留真实距离**）+ 重跑 `fixTimeOverlaps`；仅缩短/等值时直接落值，不触碰时间轴
  3. **串城餐点重定位 `repairMealCoord`**：餐点距同日**前后两锚点都 > `MEAL_COORD_TRUST_KM`(60km)** → 以邻近锚点为圆心 `lookupExact(bare, city, ref)` → 失败再 `searchNearby("美食", city, ref)` 重定位；仍失败 → 加入 identity `untrustedMeals` 集合、**跳过其相关腿**（毒坐标不入库存）
  4. **`coordBefore` 本地坐标回退**：活动缺 lat/lng 时回退 `estimateCoord`（`enrichMealNames` 已预热 geoNameCache，不发 API）→ 补餐参考点不再恒 null；`annotateMealRestaurants` 改按 day+time 排序遍历、**跨天重置参考点**
- 涉及文件：`plan-service`（`TripPlanningAgent.java`、`RestaurantSearchService.java`、`MapApiConfig.java`、`application.yml`、新增 `test/.../MealTravelCorrectionTest.java`、`test/.../RestaurantNearbyScoreTest.java`、`MealWindowEnforceTest.java` 反射签名同步）
- **验证方式与结果（2026-10-04）**

| 项 | 结果 |
|---|---|
| 全量 `mvn -o test` | **147/0**（基线 137 + MealTravelCorrectionTest 7 + RestaurantNearbyScoreTest 3）✅ |
| 部署 | stop → `mvn -o -q -DskipTests package` → start → **6/6 UP（8081-8086）** ✅ |
| 黄金重规划宁夏 trip `6f183b3a` | `餐段路程补正完成: 修正 4 段，坐标重定位 0 个，不可信 0 个`、`CHECK_MEALS: 违规 0 -> 0`；落库里程与直线估算一致（怀远夜市→午餐 `2min/0.1km`、银川步行街→晚餐 `3min/0.2km` 原为伪造 `15min/1km`）✅ |
| 新建「E2E海南跨城-1.35.0」（city=海南，原三亚毒坐标对抗） | **18/18 PASS 0 FAIL**：6 个餐点距最近活动 **max 1.0km**（原 214km）、餐厅距上一景点 0.05~0.98km、进餐段里程全部落在 `直线×1.35±60%` 内、餐窗全合规；日志 `餐段路程补正完成: 修正 4 段（仅距离/时间缩短）` ✅ |
| `node check-meals.js`（新口径门禁） | **violations=0 PASS** ✅ |

---

## [1.34.1] - 2026-10-04

### 修复（timeStart 与日程脱节致出窗午餐无法回收 / 午餐退化右缘收紧 14:00）

- **现象**：宁夏截图问题单（trip `6f183b3a`，16:57 创建）：day1 午餐 **15:45-17:15** 出窗，plan-service 日志 `CHECK_MEALS: 1 处时间窗违规未修复: day1 午餐 15:45 出窗`、`每日正餐保底: day1 午餐出窗且强制入窗失败，保留原位 15:45`；`check-meals.js` FAIL。同时用户提出口径要求：**午餐 14:00 前、晚餐 20:00 前**（原退化右缘午 15:00 不满足）
- **根因**：① 用户未指定出发时刻 → 前端默认 `timeStart` 时分=创建时刻（16:57），而 LLM 把 day1 排为 08:00 起——两者脱节；② `firstDayFloor` 取 16:57 > 窗口右缘 13:30 → `DailyMealPlanner` 走退化分支，**唯一候选 max(target, floor)=16:57 恒晚于 cap 15:00** → `plan`/`planForced` 必然判空 → 出窗午餐「保留原位」永不回收；判定侧 `mealWindowViolations` 同 floor 同口径，检出却修不了（守卫对脱节行程整体失能）
- **修复**：
  1. **floor 与日程对齐**：新增 `TripPlanningAgent.alignFirstFloor`——`ensureDailyMeals` / `mealWindowViolations` 构建 byDay 后取 `min(firstFloor, day1 实际最早活动开始)`，timeStart 与日程脱节时以日程事实为准；落库侧 `MealWindowGuard.findViolations` 同口径（`alignFirstFloor`）
  2. **午间退化右缘 15:00 → 14:00**：`DailyMealPlanner.latestStart`、`mealWindowViolations` cap、`MealWindowGuard` cap 三处同步（常规右缘 13:30/19:30 不变；晚退化 20:00 保持），任何情况午餐起点 ≤14:00，满足用户口径
  3. 门禁同步：`check-meals.js` FAIL 口径午餐区间 `[11:00, 15:00]` → `[11:00, 14:00]`
- 涉及文件：`plan-service`（`TripPlanningAgent.java`、`DailyMealPlanner.java`、`MealWindowEnforceTest.java`、`DailyMealPlannerTest.java`）、`trip-service`（`MealWindowGuard.java`、新增 `test/.../MealWindowGuardTest.java`）、`check-meals.js`
- **验证方式与结果（2026-10-04）**

| 项 | 结果 |
|---|---|
| 全量 `mvn -o test` | **137/0**（基线 133 + 新增 MealWindowGuardTest 3 + 宁夏脱节回归 case 1；`-pl` 单跑会因 common-module 旧 jar 假红，全量 reactor 为准）✅ |
| 部署 | stop → `mvn -o -q -DskipTests package` → start → **6/6 UP（8081-8086）** ✅ |
| 新建「去宁夏」×2（AI agent 管线实跑） | `CHECK_MEALS: 违规 0 -> 0` ×2；落库餐窗全合规（午餐 11:30、晚餐 17:30-19:29）✅ |
| **黄金验证**：重规划原宁夏 trip `6f183b3a`（timeStart 16:57 + 原 15:45 出窗餐完整复现，owner 换 admin 触发，1.31.0 先例） | `每日正餐保底: day1 午餐出窗(15:45)，重放到 12:35`（零打扰落位，邮政博物馆 14:45 不动）；`CHECK_MEALS: 违规 0 -> 0`；4 天餐次 `RESULT: all meals in window` EXIT=0 ✅ |
| `node check-meals.js 20`（新口径门禁） | **violations=0 PASS** ✅ |

---

## [1.32.0] - 2026-10-04

### 修复（导航栏/侧边栏硬编码用户信息、头像 URL 无法清空、侧边栏 /settings 死链）

- **现象**：① 导航栏头像恒为「User」首字母、移动端侧边栏恒显示 `User` / `user@example.com`，与登录账号完全无关；② 资料页把头像链接清空后保存，服务端旧头像依旧（新选「默认头像」不生效）；③ 侧边栏「设置」项跳转 `/settings`，router 无此路由 → 白屏
- **根因**：① `AppNavbar.vue:129` / `AppSidebar.vue:97-100` 硬编码 `name="User"` 等字面量，未接 `authStore`；② `ProfilePage.saveProfile` 用 `avatarUrl: trim() || undefined` 兜底，空串被吞成 `undefined` 不入请求，而后端 `UserService.updateProfile:137` 是 `null 才跳过`——空值永远到不了服务端；③ 侧边栏 navLinks 写死 `/settings`
- **修复**：① 三处全部接入 `authStore.userName` / `user.email` / `user.avatarUrl`（随 1.32.0 渲染层一并生效）；② 保存改恒传 `avatarUrl: trim()`（空串覆盖清除，`null` 语义保留给「字段不参与更新」）；③ `/settings` → `/profile` 并复用 `nav.profile` 文案
- 涉及文件：`frontend-new/src/components/layout/{AppNavbar,AppSidebar}.vue`、`src/views/ProfilePage.vue`
- **验证方式与结果（2026-10-04）**

| 项 | 结果 |
|---|---|
| `npm run build` | EXIT=0 ✅ |
| 部署 | stop → package → start，**6/6 UP** ✅ |
| `avcheck.js` E2E | **13/0**：保存后导航栏=fox、`GET /api/auth/me` 持久化、刷新存活；默认清空后 `avatarUrl=''` 且导航栏回退首字母（原 ② 号问题路径全链路通过）✅ |
| 侧边栏死链 | 菜单项已指向 `/profile`（代码级修复，随包部署）✅ |

---

## [1.31.0] - 2026-10-04

### 修复（出窗午餐无人校验保留原位 / 跨零点回绕致 21:00 判超漏检 / 休息节点交通展示错位）

- **现象**
  1. 复现行程 `47cb48d9`（截图问题单）：day1 午餐 15:11 落在作息窗口（午 11:00-13:30）之外；`check-meals.js` 扫描近 30 天历史存量 **104 处**同类违规（午餐 >14:00、晚餐 >20:30 等）
  2. 隐患：强制入窗级联可能把活动结束推过 24:00，`LocalTime.plusMinutes` 跨零点回绕（24:15→00:15）——`fixTimeOverlaps` 用 `isAfter(21:00)` 判超**漏检**（回绕后恒为凌晨）、`pullDayLeft` 会把后续活动**前拉到凌晨** 造成时间轴污染
  3. 休息节点展示：休息卡显示自身携带的真实路程（「0 分钟 · 0km」类无意义信息），休息后地点的 pill 显示的是 rest 内部路程而非「休息前→休息后」直达段
- **根因**
  1. `DailyMealPlanner.plan()` 以 21:00 收口为硬约束，LLM 排满日必然判空；`ensureDailyMeals` 判空分支「宁缺餐不删景」直接保留原位——出窗餐从 1.29.0 出窗回收机制的「窗口内无槽原样放回」兜底中漏过，此后无任何步骤再校验（管线末位无检查节点）
  2. 回绕：既有 `fixTimeOverlaps`/`pullDayLeft` 写于无强制级联的年代，隐含「结束 ≤ 24:00」假设；1.31.0 强制入窗放开 21:00 收口后该假设不再成立
  3. 展示：rest 携带真实路程是 `transitDurationMin` 统计的既定依赖（REST-5 不变式），但 ActivityCard/TransitConnector/ShareView 按「相邻卡片直读」渲染，未按 rest 链聚合
- **修复**
  1. **强制入窗**：`DailyMealPlanner.planForced()`（窗口右缘仍硬约束，级联放开 21:00）→ `ensureDailyMeals` plan 判空后重试，`forcedDay` 当日收口调 `fixTimeOverlaps` 裁尾（截断至 21:00，放不下才移除；正餐被挤优先剔其前游览）；仍失败才 WARN 保留原位/跳过
  2. **管线末位检查**：新增 `checkMealWindowsStep`（存在性+窗口，windowCap 同口径含首日退化 15:00/20:00），违规修复→复验→仍违规 fail-loud WARN + `CHECK_MEALS: 违规 X -> Y` 汇总；trip-service 落库侧 `MealWindowGuard` 告警双保险（仅 WARN 不拦截）
  3. **回绕防护**：`fixTimeOverlaps` 判超改分钟运算（`start+dur > 1260`，回绕必然 >21:00 一并命中）；`pullDayLeft` 改分钟运算（prevEndMin 可 >1439）并封顶 23:59，杜绝前拉凌晨
  4. **展示修正**（B，后端数据零改动）：`legToNext` 聚合 rest 链直达段；休息卡恒不显示交通信息；提示+pill 都放休息前（可导航），休息后 pill 隐藏；分享页同口径
- **涉及文件**：`plan-service`（`DailyMealPlanner.java`、`TripPlanningAgent.java`）、`trip-service`（新增 `MealWindowGuard.java`、`TripService.java`、`InternalController.java`）、`frontend-new`（`activity.ts`、`ActivityCard.vue`、`DayTimeline.vue`、`ShareView.vue`）、新增 `check-meals.js`
- **验证方式与结果（2026-10-04）**

| 项 | 结果 |
|---|---|
| `mvn -o test` 全量 | **120/0**（新增 MealWindowEnforceTest：出窗+缺餐一次修复后 0 违规、干净输入 no-op、违规清单口径、过满日强制补双餐裁尾 ≤21:00）✅ |
| `node verify-meals.js` | **60/0** ✅ |
| 复现 `47cb48d9`（owner 换 admin 触发→立即恢复） | **fail=0**（原 15:11 问题行程重生成后 4 天餐次全入窗、收口 ≤21:00、无回绕）✅ |
| `node check-meals.js`（新门禁） | 近 120 分钟新版本 **violations=0**；历史存量 104 条 INFO（证明扫描器可检出）✅ |
| plan-service 日志 | `CHECK_MEALS 0->0` ×9、强制入窗 WARN ×4 ✅ |
| `node verify-rest.js` | **23/0**（rest 后端不变式未回归）✅ |
| rest 视觉核对（puppeteer-core+Edge 截图） | **11/0** + 截图人工确认详情页/分享页均符合「提示+pill 在休息前、休息卡无交通信息」✅ |
| 前端构建部署链 | `npm run build` → robocopy → `mvn -o -q -DskipTests package` → restart，6/6 UP ✅ |

---

## [1.30.0] - 2026-10-03

### 修复（景区型目的地 city 参数静默失效致全国污染 / 毒坐标级联删游览 / VERIFY_CITY 外城正餐整条剔除）

- **现象**（E2E 实锤，1.29.0 收尾遗留）
  - 长白山 2 日 relaxed：餐饮检索返回北京西单店（「悦融琥珀·京鲁菜(西单店)」）、商场/购物返回太原/长沙等全国结果；`geocode 长白山风景区` 返回新疆哈密毒坐标 (92.5,41.9)；北坡→天池 301km/320min、天池→晚餐 4207km 毒路线；最终 **day2 恒 2 游览且缺午餐**（`verify-meals` 19:50 部署前批 caseB d2 FAIL：no lunch + idle 145min）
  - 长春 `47cb48d9` day3/4 残留 10-01 20:01 旧版本数据（上轮遗留，待根因修复后重生成）
- **根因**（高德直调实测，脚本证据 `amap-test.txt`/`amap-test2.txt`）
  1. `rest?city=长白山&citylimit=true` → `count=1000` **全国结果**——高德不识别「长白山」为行政区，citylimit **静默失效**，POI/餐饮/交通检索全部失去城市过滤
  2. `geocode?address=长白山风景区` → 新疆毒坐标；`GeocodeService.CITY_CENTERS` 无长白山 → `center==null` → `resultCityMatches` 直接 `return true` 放行 → **跨城裁决完全关闭**
  3. 毒坐标 → 路网异常 → `fixTimeOverlaps` 21:00 级联每轮删掉 day2 最后一个游览（长白山/黄山/燕莎）→ 游览数恒 2
  4. `TripService.verifyCityOwnership` 对**跨城餐直接剔除** → 西单店午餐消失
  5. **节奏侧共因**：`TripPace.RELAXED` 景点数区间为 **2~3**（minVisits=2）——21:00 级联删到 2 个游览后 `visitCount < minVisits` 恒为 false，`belowPaceFloor` 判「已达标」**保底填充永不触发**，每日 2 游览被固化
- **修复**：
  1. **城市别名层**（新增 `AmapCityAlias`）：`长白山 → 安图县`（行政区实测覆盖北坡/聚龙温泉/长白山风景区，二道白河镇 geocode 亦归安图县）+ `radiusKm` 区域半径（长白山 120km，其余回退调用方默认值）
  2. `GeocodeService`：`CITY_CENTERS` 补长白山锚点 {42.05, 128.05}——恢复 150km 跨城裁决与「未知区域名回落中心坐标」兜底；`callAmapGeocode` / `callAmapPlace` 的 city 参数统一走别名
  3. `PoiSearchService`：`queryLoose` / `searchOne` city 走别名；`filterByDistance` 阈值改 `AmapCityAlias.radiusKm(city, MAX_DISTANCE_KM)`；新增 `NATIONAL_GUARD_KM=150` + `withinRadius()`——**全国路候选守卫**：先 `resolveCityCenter` 再按城市半径过滤交通候选（citylimit 失效时兜底）
  4. `RestaurantSearchService.queryPois`、`RouteService.callAmapTransit` city 走别名（共 5 处调用点）
  5. `TripService.verifyCityOwnership` 重写：跨城 **visit 仍剔除**；跨城 **meal 降级不删**（新 `degradeForeignMeal`：名称截到首个 `·` 前成通用餐次，清除 lat/lng/address/rating/cost 等异地细节）；「剔除过多」判定仅按剔除的 visit 计（`rejected*2 > checked`）；仅降级时记日志 `VERIFY_CITY 降级外城餐厅为通用餐次`
  6. **节奏下限**：`TripPace.RELAXED` 景点数 2~3 → **3~4**（minVisits 2→3，使保底填充在 2 游览时可触发）；前端 i18n `relaxedVisits` 文案同步 zh「约 3~4 个景点」/ en 对应项，`npm run build` + robocopy 后随包部署
- 涉及文件：
  - `plan-service`：`service/AmapCityAlias.java`（新增）、`service/GeocodeService.java`、`service/PoiSearchService.java`、`service/RestaurantSearchService.java`、`service/RouteService.java`、`constant/TripPace.java`、`src/test/.../service/AmapCityAliasTest.java`（新增 5 例）
  - `trip-service`：`service/TripService.java`、`src/test/.../service/TripServiceVerifyCityTest.java`（新增 4 例）
  - `frontend-new/src/i18n/zh-CN.json`、`frontend-new/src/i18n/en-US.json`

### 已知问题（非本轮回归，未在本轮修复）

- **caseC（北京 3 日 compact）day2 visits=2 < compact 下限 4**：`assert-d3d4` 报 FAIL。版本史实测 **10-01 22:23 起多轮复现**（d2:v2 与 d2:v4 并存的 LLM 方差）——八达岭 5h + 颐和园 3h 占满日程且日内最大空窗 74min < `fillDayGaps` 触发阈值 120min → 保底填充不触发。建议后续：景点数未达 `minVisits` 时把空窗阈值降档（如 ≥60min）再插入。

### 验证方式与结果（2026-10-03）

| 项 | 结果 |
|---|---|
| `mvn -o -q compile -pl plan-service,trip-service -am` | exit=0 ✓ |
| `mvn -o -q test`（全量） | **112 tests / 0 failures / 0 errors**（103 基线 + 新增 9；定向 `-pl` 单跑曾因本地仓库 common-module 旧包误报，reactor 全量复跑全绿）✓ |
| `node verify-meals.js`（杭州3d / 长白山2d / 北京3d / 成都2d） | **pass=60 fail=0**（19:50 部署前批 caseB d2 无午餐 FAIL → 20:49-20:54 部署后批 4 用例 10 天全过）✓ |
| caseB 长白山修复前后对比 | 19:50 `d1:v3 d2:v2 无午餐` → 20:52 `d1:v3 d2:v3 午餐·东北菜 / 晚餐·长白山美食`，餐次与景点全部本地 ✓ |
| 长春 `47cb48d9` 重生成 | owner 临时切 admin（`11111111…`）触发 `POST /plan` → **立即恢复原属主 `c18e1c05…`**；新版本 `e8015e5b` 2026-10-03 21:00:19，`assert-trips` acts=24 **OK / FAIL=0**（替换掉 10-01 20:01 旧数据）✓ |
| `assert-d3d4`（4h 窗口） | FAIL=3 = 部署前旧批 2 条（caseB 无午餐/caseC 旧数据，部署后新批已不再出现）+ caseC 已知问题 1 条；**部署后新批 A/B/D 全 OK**、仅 caseC（见已知问题）✓ |
| 部署回归 | stop → `mvn -o -q -DskipTests package` → start → 6/6 UP（8081-8086）✓ |
| 前端（RELAXED 文案） | `npm run build` → `robocopy frontend-new\dist gateway\...static /MIR` → `mvn -o package -DskipTests` → restart 已于本轮完成，`relaxedVisits` 新文案随网关静态包下发 ✓ |

---

## [1.29.0] - 2026-10-01

### 修复（正餐落出作息窗口 / 21:00 收口删餐 / 落库餐次误判 / 跨城数据污染）

- **作息窗口违规（E2E 实锤 5 处，全部清零）**
  - **现象**：`verify-meals` 首轮 5 FAIL——caseA d1 午餐 14:45、caseC d1 午餐 14:20 / 晚餐 19:33、caseC d2 午餐 13:58 / 晚餐 19:52（窗口：午 11:00-13:30、晚 17:00-19:30）
  - **根因**：LLM 原生餐先被人性化校准钳回窗口，其后填充活动插入 / 真实路网修正又经 `fixTimeOverlaps` 把餐顺延出窗口；`ensureDailyMeals` 只补「缺失」不回收「出窗」，补餐自身还允许落位到 15:00/20:00——没有任何步骤把餐收回窗口（日志 0 条「保底」触发实锤）
  - **修复（B11 三件套）**：
    1. **出窗餐回收**：`ensureDailyMeals` 逐天把落出窗口的午/晚餐摘下重放（复用原对象保留名称/坐标/餐厅），窗口内确实无槽时原样放回——宁出窗不可丢餐；同餐次重复出窗餐才丢弃
    2. **窗口右缘收紧**：`DailyMealPlanner` 实际落位上限由「午 15:00 / 晚 20:00」收紧为窗口右缘 13:30 / 19:30；仅当首日出发时刻本身晚于右缘时退化回旧口径（保住「晚出发也能补餐」）
    3. **旅行切分**：插入空隙起点 = 上一活动结束 + `min(原路程, 15 分钟)`——景区→市区 58 分钟长路程不再整段压在餐前把餐顶出窗口；落位侧同步把上一活动路程收缩为「到正餐」步行段、剩余段由餐到下一段承担，维持 REST-4 相邻不变式（餐起点 ≥ 上一活动结束 + 上一活动到餐的路程）
    4. 出窗重放/级联右推会改变时间轴——任意落位发生即按天重建输出并重排，避免原列表相对顺序过期
  - **21:00 收口删餐（B8）**：`fixTimeOverlaps` 对被挤过 21:00 的用餐原先是整条剔除（丢餐另一根因链）；改为「用餐绝不优先删除」——先截断该餐至 21:00 前（≥15 分钟），不够则回溯截短其前方可截的用餐，仍不行才兜底剔除（防死循环）
  - **管道终末兜底（B7）**：`postPipeline` 末尾（rest 插入 / 收口修复之后）再挂一次 `ensureDailyMealsStep`，新增 `pushFromIndex` 自行级联右推（其后无 fixTimeOverlaps 可依赖）
- **落库餐次误判（B9）**
  - **现象**：无餐次字的晚餐被 slot 去重删空；「撞名但当日晚餐仍空缺」的正餐被同名全程去重误删
  - **根因**：`TripService.mealSlotOf` 用 `substring(11,13)` 取小时——只对 ISO `yyyy-MM-ddTHH:mm:ss` 成立，对 `HH:mm` 恒越界 → 晚餐被判成午餐，slot 冲突删空；`dedupeActivitiesForPersist` 撞名判定不看餐次槽位
  - **修复**：时间解析改 `indexOf(':')` + `substring(max(0, ci-2), ci)` 兼容 `HH:mm` 与 ISO；去重先锁「同日同餐次唯一」，撞名但当日在窗餐次仍空缺时保留正餐并记日志（`入库去重: 撞名但当日x餐空缺，保留正餐`）
- **跨城数据污染（B10）**
  - **现象**：高德把「长白山」编码回北京坐标，产生 695km / 382min 毒路线；换版排除检索缺「西单/日坛」等地名漏过滤；长白山地名在城市归属表缺登记被当跨城剔除
  - **修复**：
    - `GeocodeService`：抽出静态 `CITY_CENTERS`（补长春/大连），`resultCityMatches` 三级裁决 = 名称匹配 → 已知中心 150km 距离裁决 → 未知区域名（如长白山）放行；应用于 Redis 缓存 / DB 缓存 / 主响应（3.5 丢弃置 null 走 POI 兜底）/ POI 兜底（3.6）全路径，不跨城才写缓存
    - 路线守卫：`correctStep` 写回循环 `routeLooksPoisoned`（>300km 或 >240min）→ `reestimateRouteFromCoords`（直线 ×1.35 重估，仍超限返 null 保留原值）；`fillZeroTravelTimes` 直线 >300km 置 -1 走无坐标经验值
    - `CityOwnershipUtils`：CITIES 补「长白山」；登记长白山天池/长白瀑布/聚龙火山温泉/绿渊潭/地下森林/美人松公园/二道白河/长白山国际度假区（**不**登记裸「天池」，避免抢注新疆天池）；北京组补 西单/西单大悦城/西单商场/日坛/日坛公园
- 涉及文件：`plan-service/.../agent/DailyMealPlanner.java`、`agent/TripPlanningAgent.java`、`service/GeocodeService.java`、`service/PoiSearchService.java`（A 组联动）、`trip-service/.../service/TripService.java`、`common-module/.../util/CityOwnershipUtils.java`、`plan-service/src/test/.../agent/DailyMealPlannerTest.java`

### 验证方式与结果（2026-10-01）

| 项 | 结果 |
|---|---|
| `node verify-meals.js` | **60/0**——修复前 5 处窗口违规（14:45 / 14:20 / 19:33 / 13:58 / 19:52）全部清零；10/10 天午+晚齐全 ✓ |
| `node verify-rest.js` | 23/0——旅行切分后 REST-4 相邻不变式全过 ✓ |
| `DailyMealPlannerTest` | 20/20（新增窗口右缘、旅行切分 2 例；改造 1 例适配）✓ |
| plan-service / trip-service 全量单测 | 56/56、32/32 ✓ |
| 出窗回收日志（plan-service） | 27 条「出窗→重放」成功、2 条「无槽→保留原位」、0 条失败/丢餐 ✓ |
| `node check-time.js`（DB 最新版本抽查） | 本轮 5 个行程最终版本 0 FAIL ✓ |
| 部署回归 | stop → `mvn -o -DskipTests package` → start → 6/6 UP（8081-8086）✓ |

---

## [1.27.0] - 2026-10-01

### 修复（语言切换按钮点击后界面语言不变）

- **现象**：导航栏「中/EN」按钮点击后按钮文字会变，但整站文案始终中文；个人中心保存语言偏好刷新后也不生效
- **根因**（三处断链叠加）：
  1. `AppNavbar.toggleLanguage` 写入 `'zh'/'en'`，而 i18n 注册的 locale 码是 `'zh-CN'/'en-US'` —— 未注册码触发 `fallbackLocale: 'zh-CN'`，等于没切
  2. 直接给 `useI18n()` 的 `locale` 赋值不落 localStorage，刷新即丢；`appStore.setLocale`（个人中心入口）只写 store + localStorage，**不回写 vue-i18n**，保存后界面同样不变
  3. `document.documentElement.lang` 与 dayjs locale 从未随切换更新（dayjs 在 `main.ts` 写死 `zh-cn`，`NotificationItem` 内还有一处组件级重复设置）
- **修复**：
  - `i18n/index.ts` 新增 `applyLocale(lang)`：规范化语言码 → 同步 `i18n.global.locale` + `html lang` + `dayjs.locale` → 持久化 `tf_locale`；`normalizeLocale` 兼容历史 `'zh'/'en'`
  - `AppNavbar.toggleLanguage` 与 `appStore.setLocale` 统一经 `applyLocale` 单入口；按钮显示态判断改为 `locale === 'zh-CN'`
  - `main.ts` 启动时 `applyLocale(localStorage.getItem('tf_locale'))`，移除硬编码 `dayjs.locale('zh-cn')`；删除 `NotificationItem` 组件内 `dayjs.locale('zh-cn')`
  - 按钮切换逻辑本身与全站文案迁移为 `t()` 一并完成（见 CHANGELOG 1.27.0）
- 涉及文件：`frontend-new/src/i18n/index.ts`、`frontend-new/src/main.ts`、`frontend-new/src/stores/app.ts`、`frontend-new/src/components/layout/AppNavbar.vue`、`frontend-new/src/components/notification/NotificationItem.vue`

### 验证方式与结果（2026-10-01）

| 项 | 结果 |
|---|---|
| 切换链路代码走查 | 按钮/个人中心/启动三入口均汇入 `applyLocale`，语言码规范化后与注册码一致 ✓ |
| 语言包键覆盖静态扫描 | 549 个静态 `t()` 键 0 缺失，zh/en 531 键结构对等 ✓ |
| `npm run build` | vue-tsc + vite 构建通过 ✓ |
| 服务端产物字节级抽查 | 网关下发 JS 同时包含 zh/en 词条 ✓ |
| 部署 + 回归 | 6/6 UP；`node verify-rest.js` pass=23 fail=0 ✓ |

## [1.26.2] - 2026-09-30

### 修复（行程导出 JSON/PDF/ICS 三种格式均无法下载）

- **现象**：行程详情页「导出」面板三种格式全部失败
  - JSON/ICS：点击后无任何下载发生（浏览器控制台为 data: URL 顶层导航/弹窗被拦截）
  - PDF：返回 403 —— 前端拿到的 `downloadUrl` 是 `/api/trips/{id}/export/pdf?...`，而该下载端点后端根本不存在（只有 `GET /{id}/export` 元数据接口）
- **根因**：
  1. 元数据接口把**文件内容**编码成 `data:application/base64` 塞进 `downloadUrl`，前端用 `window.open` 打开——Chrome 禁止顶层 `data:` 导航，且 `await` 接口响应后用户手势已失效，触发弹窗拦截
  2. PDF 路径返回一个从未实现的下载端点地址
  3. 附带缺陷：`formatIcsDateTime` 在 `HH:mm:ss` 后**多拼一个 `00`**（生成非法 `DTSTART`，日历无法导入）；真实数据 `scheduled_start` 是 `"08:00"` 纯时间（无日期）会被整段跳过 → ICS 空文件；`getBytes()` 用平台默认编码；`exportTrip` 中 `Map.of()` 遇 `preferences`/`conflicts` 为 null 直接 NPE；PDF 从未真实渲染（返回 0 字节占位）
- **修复**：
  - 新增真实文件下载端点 `GET /api/trips/{id}/export/file?format=&version=&includeMap=&includeStats=&language=&timezone=`（`@RequirePermission("trip:read")`），返回原始字节流 + RFC5987 `Content-Disposition`；元数据接口 `downloadUrl` 全部改指该端点
  - 前端新增 `utils/download.ts`：带 token 的 axios 请求取二进制 → `URL.createObjectURL` + `<a download>` 触发保存（绕开弹窗拦截与 data: 限制），`data:` URL 走 fetch 兜底；`ExportPanel.vue` 的 `window.open` 替换为该下载
  - ICS 重写时间合成：完整 ISO 时间直接解析；`"HH:mm"` 纯时间用 `trip.timeStart` 日期 + `day-1` 偏移合成；DTEND 缺失/不晚于 DTSTART 时取 start+2h；字段名兼容 snake/camel 双键；转义先处理反斜杠
  - JSON/Template null 安全（LinkedHashMap + `mapOrEmpty`/`listOrEmpty`），全部 `getBytes(StandardCharsets.UTF_8)` 显式 UTF-8
  - PDF 真实渲染：iText7（pom 已有 `itext7-core:7.2.5`）+ 系统中文字体候选链（微软雅黑/黑体/宋体/等线，Linux/Noto 备选），标题/元信息/按天分组活动/地址/可选统计；无可用字体时抛业务错误而非输出乱码
- **设计要点**：PDF「包含地图」勾选暂未嵌入高德静态图（markers 语法未确认，按 fail-open 不做半成品），不影响导出本身；`exportTrip` 与 `renderFile` 共用 `resolve()` 保证权限/版本解析一致
- 涉及文件：
  - `trip-service/.../controller/TripExportController.java`（新增 `/export/file`）
  - `trip-service/.../service/TripExportService.java`（重写）
  - `trip-service/src/test/.../TripExportServiceTest.java`（新增 9 条单测）
  - `frontend-new/src/utils/download.ts`（新增）
  - `frontend-new/src/components/trip/ExportPanel.vue`

### 验证方式与结果（2026-09-30）

| 项 | 结果 |
|---|---|
| `mvn -o -q -pl trip-service -am test`（含新增 TripExportServiceTest） | 9/9 PASS ✓（全量 0 fail） |
| `npm run build`（vue-tsc + vite） | 构建通过 ✓ |
| API 端到端：登录后 `GET /export?format=json` → 带 Bearer 请求 `downloadUrl` | 200，UTF-8 中文保留、JSON 可解析、Content-Disposition 文件名正确 ✓ |
| API 端到端：PDF | 200，`%PDF` 头，174 KB 真实内容 ✓ |
| API 端到端：ICS | 200，21 个 VEVENT，`DTSTART` 全部为合法 `yyyyMMddTHHmmss`，day1/day3 日期合成正确（20261015/20261017），无旧版多拼 00 ✓ |
| `node verify-rest.js` 回归 | pass=28 fail=0 ✓ |
| 部署 | stop → build → robocopy → `mvn -o package -DskipTests` → 6/6 端口 UP ✓ |

## [1.26.0] - 2026-09-29

### 安全修复（公开仓库发布前脱敏）

- **问题**：仓库将以公开形式推送到 GitHub，但多处代码硬编码/回退了本地开发数据库密码，克隆即泄露
- **修复**（HEAD 起代码中该密码出现 0 处）：
  - 5 个服务 `application.yml`（auth/trip/plan/planning-worker/notification）：`password` 移除硬编码回退值，改为 `${MYSQL_PASSWORD:}`
  - `docker-compose.yml`：`MYSQL_ROOT_PASSWORD`/`MYSQL_PASSWORD` 默认值移除，改为 `${VAR:?...}` 强制从 `.env` 读取（compose 自动加载项目根 `.env`，模板 `.env.example` 已含占位值）
  - `start-all.ps1`：`.env` 读取白名单新增 `MYSQL_PASSWORD` 并注入子进程；缺失时启动阶段明确告警
  - 4 个 JS 脚本（`check-time.js`/`showtrip.js`/`e2e-pace.js`/`e2e-diversity.js`）硬编码 `-p…` → 统一经新增 `db-env.js` 从 `.env` 读取
  - 删除 4 个硬编码密码的 `start-*-simple.bat`（合并入 `start-all.ps1`，见 CHANGELOG 1.26.0）
- **设计要点**：按 AGENTS §10.1 环境变量注入规范，配置文件不留敏感回退值；`.env` 保持 gitignore 不入库
- **影响**：不经 `start-all.ps1` 裸启动（直接 `java -jar`/`mvn spring-boot:run`）时需自行提供 `MYSQL_PASSWORD` 环境变量，否则数据源连接失败
- **残留说明**：`docs/BUGFIX.md` 历史条目（1.23.0）与既有 8 个历史提交中仍保留该本地开发密码文本——按「只增不改历史条目」规则不做改写；该密码仅对应本机 localhost MySQL，真实密钥（LLM/高德/JWT/.env/私钥）经扫描在代码与全部历史中均为 0 处

### 验证方式与结果（2026-09-29）

| 项 | 结果 |
|---|---|
| 脱敏后全量单测 `mvn -o test` | 82/82 PASS ✓ |
| 脱敏后冷启动 | `start-all.ps1 -Action start` 6/6 UP，业务链路可用 ✓ |
| `node check-time.js`（新 db-env.js 读 .env 实连） | ALL_PASS ✓ |
| `node verify-rest.js` | pass=28 fail=0 ✓ |
| HEAD 代码密钥扫描 | 本地开发密码代码 0 处、API 密钥 0 处、密钥文件 0 处 ✓ |

## [1.24.0] - 2026-09-29

### 修复

- **晚餐·青岛老城海鲜馆 被入库去重误杀（repro-meal 青岛1日 dinner=N）**
  - **现象**：plan-service 输出 6 活动含正餐，trip-service 落库日志 `入库去重剔除: day=1, type=meal, name=晚餐·青岛老城海鲜馆`、`入库二次去重: 6 -> 5`，最终行程缺晚餐
  - **根因**：`dedupeActivitiesForPersist` 餐食分支对 `seenVisit` 用 `nameContains`（归一化后互含即重复，min≥3 即触发），餐厅名「青岛老城海鲜馆」天然包含景点名「青岛老城」→ 被判与景点重复剔除；文档口径为「餐食名与景点名**等价**视为重复」，包含判定过宽
  - **修复**：meal-vs-visit 双向跨类型判定改为归一化后**精确相等**（`key.equals(normalizeActivityName(prev))`），同名/等价去重、同餐次唯一、meal-vs-meal 与 visit-vs-visit 的包含判定均保持原口径
  - 文件：`trip-service/src/main/java/com/tripplanner/trip/service/TripService.java`

- **e2e-pace moderate day1 visits 2 < 3（21:00 裁剪后数量下限失守）**
  - **现象**：`活动频率预算 day1: 游览 510 分钟 / 3 个景点` 达标后，`时间顺延裁剪超出 21:00 的活动: 1 个` 把 day1 裁到 360 分钟 / 2 个景点，`refillStep` 未补，最终 band 断言 FAIL
  - **根因**：`belowPaceFloor`（refillStep 闸门）只比较 `visitMinutes < minHours*60`，时长已达下限即返回 false，不检查景点数；而 `fillDayGaps` 本身支持按 `visitCount < minVisits` 在 21:00 窗口内插入——闸门挡住了它
  - **修复**：`belowPaceFloor` 补入 `visitCount(dayActs) < pace.getMinVisits()`；补入活动受 fillDayGaps 原有约束（窗口 lead/trail、dur≤120、guard 轮次、候选耗尽即停），后续 `applyPaceBudget` 到数量下限即停裁不会反噬
  - 文件：`plan-service/src/main/java/com/tripplanner/plan/agent/TripPlanningAgent.java`

- **行程 LLM 偶发不合法 JSON 直落 inline 回退**
  - **现象**：`LLM生成详细行程失败，使用本地回退: Unexpected character (':')... was expecting comma`（缺逗号/引号的输出毛刺），回退路径不走 postPipeline，正餐保底/水合/补时均缺失
  - **修复**：抽出 `parseItineraryJson`（清理 markdown → 截取 `{...}` 两级解析），`planDetailedItinerary` 解析失败重调 LLM 一次（attempt=2），仍失败才回退；验证中实测触发并成功恢复
  - 文件：`TripPlanningAgent.java`

### 验证方式与结果（2026-09-29）

| 项 | 结果 |
|---|---|
| `repro-meal.js` 青岛1日 | lunch=Y dinner=Y ✓（青岛老城海鲜馆保留，无入库去重剔除日志）✓ |
| `repro-meal.js` 苏州3日 | d1/d2/d3 全部 lunch=Y dinner=Y ✓ |
| `e2e-pace.js` | PASS，moderate day1 恢复 3 景点 ✓ |
| plan-service / trip-service 单测 | 48/48、19/19 PASS ✓ |
| JSON 重试实战 | 日志 `JSON解析失败(第1次)` → `attempt=2` 成功（18.6s），未落回退 ✓ |

## [1.23.0] - 2026-09-29

### 修复

- **午餐晚餐丢失（缺餐/整日无餐）——根因链修复 + 每日正餐保底**
  - **现象**：青岛1日 d1 仅早餐缺午晚（`7d4fec4b...` 复现）、苏州3日 d3 全天无餐（`9fa58754...` 复现）；日志实锤 `活动去重: 8 -> 6, 剔除: [meal:青岛啤酒街海鲜大排档·午餐/·晚餐]`（跨天同名剔除）与 `20 -> 17, 剔除: [..., meal:午餐·松鹤楼, meal:晚餐·得月楼]`（ensureComplete 补餐被 step10 二次剔除）
  - **根因 1（收集缺陷）**：ensureComplete `usedRestaurants` 按名称取餐厅名，后缀式 `X·午餐` 只取到「午餐」→ `pickRestaurant` 漏防同餐厅 → 生成餐名与既有活动同名 → 持久层 `dedupeActivitiesForPersist` 同名全程去重剔除。修复：改用 `mealBareName`（兼容前缀/后缀/裸名）遍历**全部**活动收集（含景点名，防 meal-vs-visit 撞名）
  - **根因 2（餐次口径）**：`hasLunch/hasDinner` 此前用名称子串「午/晚」判断，裸餐厅名（如「楼外楼」18:00）误判缺餐造成补餐反复。修复：改 `mealSlotOf` 槽位口径（type=breakfast→b，名称餐次字 早/晚/午 优先，否则按开始时间推断），与 `normalizeDailyMeals`/保底步同口径
  - **根因 3（升级撞名）**：`enrichMealNames` 泛化升级时 `usedRestaurants` 未预置既有餐名，可能升级出同名餐厅。修复：预置全程 `mealBareName` 种子
  - **根因 4（兜底位置过早）**：原兜底在最后一次 dedupe 之前，补餐被二次剔除。修复：新增 `ensureDailyMealsStep` 置于 postPipeline 最后一次 dedupe 之后（`applyPaceBudget` 与 `annotateMealRestaurants` 之间），其后所有步骤均不删餐
  - **已知限制**：inline 回退路径（`InlinePlanningService`）不走 postPipeline、自带窄窗午餐/晚餐逻辑，本轮未覆盖；存量缺餐行程需重新规划一次才生效
  - 文件：`plan-service/.../agent/TripPlanningAgent.java`、`plan-service/.../agent/DailyMealPlanner.java`（新增）

### 验证方式与结果（2026-09-29）

| 项 | 结果 |
|---|---|
| `DailyMealPlannerTest` | 12/12 PASS ✓ |
| plan-service 全套单测 | 48/48 PASS ✓ |
| `repro-meal.js`（青岛1日 + 苏州3日 新建） | 全部天 lunch+dinner 齐全并成功落库 ✓ |
| `verify-rest.js` / `verify-d.js` / `verify-variant.js` | 28/28、22/22、16/16 PASS ✓ |
| `e2e-diversity.js` / `e2e-pace.js`(PACE=compact 复跑) | PASS / PASS ✓ |
| `e2e-pace.js` 首轮 compact day2 410min<450 | 既有 `applyPaceBudget` 按景点数上限（7>6）裁剪 60 分钟未校验时长下限所致，LLM 方差触发的 flake；机制上与本改动无关（该轮保底步未触发、budget 逻辑未改），复跑 PASS；**未在本轮修复**（已知问题） |

---

## [1.22.1] - 2026-09-29

### 修复

- **休息节点重排错位：同日第二次休息被排到下一活动之后（travel 归零不变式破坏）**
  - 现象：`verify-rest.js` REST-5 连续两轮报「休息前一活动(清河坊步行街)travel=0 :: travel=11」；插入取证日志却显示「day=3 after=杭州博物馆(13:29) travel 0.5km/7min→0, 休息接管=7」——插入邻接与落库邻接不一致
  - 原因：`RestSchedulePolicy.planDay` 计算 `start = item.endMin() + shift`，`shift` 为当日已接受休息累计时长（rest1=20min）。rest2 钟点含 +20 偏移（15:59）而清河坊仍持未偏移钟点（15:46）；`insertRestNodes` 输出后由 `fixTimeOverlaps` 按 startTime 字符串排序，shift(20) > 清河坊段 travel(7) → 清河坊排到 rest2 前，落库成「博物馆(travel=0) → 清河坊(travel=11) → rest2(接管7)」，REST-5 的「前一活动归零」断言必挂（仅同日 ≥2 次插入且 shift > travel 时触发）
  - 修复：`startMin` 改为**不含已接受偏移**（= 前一活动当前钟点；step20 收口后恒 ≤ 下一活动现有钟点，排序邻接稳定），标签仍按 `endMin+shift` 预估最终钟点取名（时段命名不受影响）；`Insertion` javadoc 同步；`RestSchedulePolicyTest` 双插入用例期望 840→820
  - 文件：`plan-service/src/main/java/com/tripplanner/plan/agent/RestSchedulePolicy.java`、`plan-service/src/test/java/com/tripplanner/plan/agent/RestSchedulePolicyTest.java`

- **rest 活动被强生成泛化 slogan（「探索精彩旅程」）**
  - 现象：API 查询 rest 活动 `slogan=探索精彩旅程`；休息节点设计上不写 notes/slogan，展示为无签名语更符合语义
  - 原因：`TripVersionService.toResponse` 对缺失或泛化 slogan 的活动一律 `generateSlogan`，rest 类型落到默认 visit 分支
  - 修复：`!"rest".equals(actType)` 前置豁免，rest 保持无 slogan（前端 `v-if="activity.slogan"` 已兼容空值）
  - 文件：`trip-service/src/main/java/com/tripplanner/trip/service/TripVersionService.java`

- **版本对比同名活动误报新增/移除**
  - 现象：含多个「中场休息」的版本对比，除首个外的同名活动被第三轮差异合并判为 added/removed
  - 原因：第一轮按 `normName(poiName)` 匹配用 `Map<String, Activity>`，同名仅首个入表
  - 修复：改 `Map<String, Activity[]>` 队列配对——`findIndex` 优先同天、无同天取队首、`splice` 取出即消
  - 文件：`frontend-new/src/components/version/VersionCompareView.vue`

- **地图线路 hover 光标不恢复**
  - 原因：`TripMap.addPolylines` `mouseout` 调 `map.setCursor('')`，空串非合法光标值
  - 修复：改 `setCursor('default')`
  - 文件：`frontend-new/src/components/map/TripMap.vue`

- **导航按钮内嵌 div 违反 HTML 语义**
  - 原因：1.22.0 将 pill 升级为 `<button>` 时图标容器仍为 `<div>`（button 仅允许 phrasing content），且开标签改 `<span>` 后闭合标签残留 `</div>`
  - 修复：容器统一 `<span>` 并修正闭合
  - 文件：`frontend-new/src/components/timeline/TransitConnector.vue`

- **E2E 测试资产口径**
  - `verify-variant.js` 景点名提取不排除 `rest` →「午后小憩」等结构性名称既在基准版又在新版且不在 rawInput，误报「排除生效：旧景点再现」；提取过滤补 `t !== 'rest'`（rest 非 POI，亦使 Jaccard/新增等换版断言更贴合景点语义）
  - `verify-rest.js` 此前仅存临时目录，已固化到项目根 `D:\agent-trip-planner\verify-rest.js`
  - 文件：`opencode/verify-variant.js`（临时 E2E 脚本）、`verify-rest.js`（项目根）

### 验证方式与结果（2026-09-29）

| 项 | 结果 |
|---|---|
| `mvn -o test -pl plan-service -Dtest=RestSchedulePolicyTest` | 9/9 PASS ✅ |
| `verify-rest.js` 连跑两轮（trip 22 活动/3 休息、20 活动/1 休息） | 28/28、18/18 PASS ✅ |
| `verify-variant.js`（rest 排除后复跑） | 16/16 PASS ✅ |
| `verify-d.js` 回归 | 22/22 PASS ✅ |
| `npm run build` → `robocopy /MIR` → `mvn -o -q package -DskipTests` → `start-all.ps1` | BUILD OK、PACKAGE OK，8081-8086 TCP 探测 6/6 UP ✅ |
| 导航按钮人工点击（ShareView/时间轴/地图） | **未人工验证** ⚠️ |

---

## [1.18.0] - 2026-09-28

### 修复

- **`isExcludedName` 双向 contains 误伤长名称景点**：
  - 现象：换版排除「西湖」时，`西湖文化广场`/`西湖银泰` 等因包含「西湖」被一并排除——排除清单命中范围超出语义预期；反之排除「南宋德寿宫遗址博物馆」时短词表不易命中全称
  - 原因：旧实现为双向 `String.contains`（排除词 in 候选名 或 候选名 in 排除词），2 字核心词（西湖/灵隐）作为子串可命中大量无关地点
  - 修复：`isExcludedName` 重写为「等值 + 有条件前缀」——① 全名等值；② `stripDecorations` 剥 `（）()【】[]` 括号装饰后 bare 名等值；③ 双向**前缀**匹配且**短名 ≥3 字**才生效（「西湖」不足 3 字不触发前缀，「楼外楼(湖滨店)」bare=楼外楼可命中）；逻辑随 `VariantExclusions` 静态工具类抽取并新增 14 用例单测覆盖边界
  - 文件：`plan-service/.../agent/VariantExclusions.java`（自 TripPlanningAgent 抽取）、`plan-service/src/test/.../VariantExclusionsTest.java`

- **换版排除未贯穿 `ensureCompleteItinerary` 候选源**：
  - 现象：1.17.0 已将 `removeExcludedFromPool` 接入 `fillPaceGaps`，但 `ensureCompleteItinerary` 的 `cityPool`（静态城市景点库）仍可能插入基准版本已用景点——排除存在漏网路径
  - 修复：`ensureCompleteItinerary` 增 `excludePois`/`rawInput` 参数（`ensureCompleteStep` 同步传参），`cityPool` 构建后同样过滤——**所有候选源（fillPaceGaps/refillPaceGaps/ensureComplete）统一贯穿**
  - 文件：`plan-service/.../agent/TripPlanningAgent.java`

- **E2E `verify-d.js` D-2 断言硬编码「楼外楼」与换版后数据失配**：
  - 现象：1.18.0 回归跑 D-2 四项全 FAIL（`meal=undefined`）——T3 当前版本已是换版产物（v6/v7 午餐=牛New寿喜烧），断言按名称 `includes('楼外楼')` 找餐次必落空
  - 修复：断言数据无关化——取「首个 `rating>0` 的餐次，兜底首个餐次」，rating 断言改为 `0<rating≤5` 区间（原硬编码 4.5）；地址/坐标断言随取到的餐次生效
  - 文件：`C:\Users\meng\AppData\Local\Temp\opencode\verify-d.js`（临时 E2E 脚本）

- **E2E 测试数据无清理机制，版本无限累积**：
  - 现象：每轮 E2E 都使测试行程版本 +1（回滚行程已累积至 12 个版本），历史断言依赖的版本号漂移、库表膨胀
  - 修复：后端无版本删除 API，改为 E2E 脚本开跑前直接清库——`verify-variant.js` 保留最近 6 个版本（current 永不删）；`verify-rollback.js` 保留 8 个且**永保 v1**（回滚断言依赖）；mysql.exe 经 `child_process.execFileSync` 调用，清理结果打印剩余版本数
  - 文件：`opencode/verify-variant.js`、`opencode/verify-rollback.js`（临时 E2E 脚本）

### 验证方式与结果（2026-09-28）

| 项 | 结果 |
|---|---|
| `VariantExclusionsTest` 14 用例（等值/装饰剥离/短名前缀边界/池过滤/元数据剥离） | **14/14 PASS** ✅ |
| `mvn -o -q test -pl plan-service,trip-service,common-module -am` | **全绿** ✅ |
| `verify-d.js`（D-2 数据无关化后复跑） | **22/22 PASS** ✅ |
| `verify-variant.js`（清理机制生效：清理后剩 6 版本；Jaccard 断言过） | **16/16 PASS** ✅ |
| `verify-rollback.js`（清理生效：剩 7 版本、v1 保护；fork 正常创建并删除） | **17/17 PASS** ✅ |
| `start-all.ps1 -Action tail -Service plan-service`（UTF-8 日志读取入口） | 语法 0 错、输出正常 ✅ |

---

## [1.17.0] - 2026-09-27

### 修复

- **换版规划排除不生效：基准版本旧景点在新版本再现**：
  - 现象：`verify-variant.js` 断言「rawInput 未提到的旧景点不再出现」连续失败——v4 与 v3 景点集合 4/4 完全相同（雷峰塔再现）；日志显示 `enforceVariantExclusions` 已执行但「替换景点 0 个」
  - 原因（三重）：① LLM 按自身知识补齐景点，绕过提示词软约束（`day1 缺口填充` 日志证实另有来源）；② `fillPaceGaps`/`refillPaceGaps` 用未过滤的 `buildCityPool(city)`（静态城市景点库，含雷峰塔），且在**清洗之后**执行，直接插回排除项；③ LLM 异常回退路径（catch 块）完全没有换版清洗
  - 修复（三层加固）：① **候选池层**：`augmentVariantPlaces` 候选上探至 `totalDays*maxVisits+8` 并留存 `variantRepairPool`；② **提示词层**：variantBlock 增加「系统会在输出后强制校验并替换」告知；③ **输出层**：`enforceVariantExclusions` 硬清洗——违规 visit 换候选池合规地点（清 lat/lng/address/rating/cost 残留，交后续真实路网重新地理编码）、违规餐段 `searchNearby` 换餐厅（失败退化为纯「午餐/晚餐」前缀）；另新增 `removeExcludedFromPool` 进 `fillPaceGaps` 候选池（rawInput 提到的主题地点保留），回退路径补调清洗
  - 文件：`plan-service/.../agent/TripPlanningAgent.java`

- **版本对比视图活动名称全部空白**：
  - 现象：`VersionCompareView` 中两列活动名均为空，diff 状态与统计全错
  - 原因：trip-service `TripVersionResponse` 直接返回存储 JSON 原样（**snake_case** `poi_name`），组件直接读 `activity.poiName` 恒为 undefined
  - 修复：组件内统一经 `normalizeActivities`（`utils/activity.ts`）转换为 camelCase 后再渲染，与时间轴等既有消费方一致
  - 文件：`frontend-new/src/components/version/VersionCompareView.vue`

- **`SloganService.isGeneric` 漏判「动词+景点名+后缀」泛化文案**：
  - 现象：`verify-d.js` D-3 失败——LLM 在新版本存入「游览西湖美景」，读路径判定为非泛化未替换，E2E 泛化检查不通过
  - 原因：`isGeneric` 剥离动词后剩「西湖美景」≠ 核心名「西湖」，等值判定不命中；随后 `s.contains(core)` 规则将其判为非泛化
  - 修复：动词剥离标记 `verbStripped`，剥离后以核心名开头（`游览西湖美景`/`逛河坊街夜市`）判泛化；**未带动词的点题句**（「张生记，一城风味落座」）不受影响（避免误伤词库外好文案）；读时自动替换为词库签名（西湖→「一半湖山一半城」）
  - 文件：`trip-service/.../service/SloganService.java`、`trip-service/src/test/.../SloganServiceTest.java`（新增 1 用例）

### 验证方式与结果（2026-09-27）

| 项 | 结果 |
|---|---|
| `verify-variant.js`（换版全链路 14 断言，历经 3 轮修复迭代 13/14→12/14→**14/14**） | **14/14 PASS** ✅ |
| 关键断言：景点集合≠基准（v5{西湖,灵隐寺,龙井村,河坊街}→v6{西湖,断桥,灵隐寺,雷峰塔,河坊街}，龙井村被排除替换、主题三景保留） | ✅ |
| `verify-d.js` D 类回归（复跑） | **22/22 PASS**（D-3 西湖→「一半湖山一半城」）✅ |
| `verify-rollback.js` 回归（复跑） | **17/17 PASS** ✅ |
| `mvn -o test -pl common-module,trip-service,plan-service -am` | **全绿**（Slogan 20 + CityOwnership 15）✅ |
| 非变体路径影响面 | `removeExcludedFromPool` 对空排除列表直接 no-op ✅ |

---

## [1.16.3] - 2026-09-27

### 修复

- **时间轴卡片悬浮按钮（定位/交换位置）与时长徽标重叠**：
  - 现象：`ActivityCard` 悬停时右上角浮现的「在地图中查看」「交换位置」两个按钮（`absolute top-3 right-3`，h-7×2+gap≈64px 宽）直接盖住右列顶部的时长徽标（如「1小时」只露出末字），并紧压下方「必去/推荐」优先级徽标
  - 原因：操作按钮与右列徽标（`durationText`、priority badge，`items-end` 顶对齐，占 top 16~70px）共用右上角同一区域，两者无布局隔离
  - 修复：按钮容器移至 `bottom-3 right-3`（右下角）——右列徽标仅占卡片顶部，右下恒为空白区，最矮卡片（≈150px+）下按钮顶部 ≈114px 仍高于徽标底边 ≈70px，无重叠可能；左侧文本列在 flex 行中不越过右列宽度，运输提示行也不受干扰
  - 文件：`frontend-new/src/components/timeline/ActivityCard.vue`（仅 class 调整）
  - 说明：`TripCard` 同款 `top-3 right-3` 覆盖的是封面图（状态徽标/菜单无文本冲突），不属本问题，未改动

### 验证方式与结果（2026-09-27）

| 项 | 结果 |
|---|---|
| `npm run build`（vue-tsc 类型检查 + vite） | **通过** ✅ |
| `robocopy dist → gateway static /MIR` + `mvn -o package -DskipTests` + 重启 | 8081-8086 全 UP ✅ |
| 线上产物 `TripDetailPage-DDdwwQVj.js`：`bottom-3 right-3` ×2、`top-3 right-3` 残留 ×0 | ✅ |

---

## [1.16.2] - 2026-09-27

### 修复

- **fork 分支新行程被标记 `draft`，规划页会误触发重新规划**：
  - 现象：`POST /api/trips/{id}/versions/{versionNum}/fork` 创建的新行程与新版本状态均为 `draft`；打开 `PlanningPage` 时第 51 行（仅认 `planned`/`completed`）不命中，逻辑落到第 96 行 `triggerNewPlan()`，对已带完整活动副本的分支行程**重新发起一次 AI 规划**，违背 fork 意图；Dashboard 亦显示为「草稿」
  - 原因：`TripVersionService.forkFromVersion` 硬编码 `setStatus("draft")`（行程、版本各一处），而同文件 `rollbackToVersion` 复制完整行程时设的是 `completed`——同一语义（副本即成品）两种状态，fork 属遗漏
  - 修复：`forkFromVersion` 行程与版本状态均改为 `completed`，与回滚路径对齐
  - 文件：`trip-service/src/main/java/com/tripplanner/trip/service/TripVersionService.java`

### 背景说明

- 本次修复由 1.16.1 修复 `getVersionByNum` 后**首次 E2E 走通** `rollback`/`fork` 两路径时发现（此前两接口被 404 挡死，逻辑从未实际执行过）

### 验证方式与结果（2026-09-27）

| 项 | 结果 |
|---|---|
| `verify-rollback.js`（版本详情 by num / 回滚到 v1 / fork→清理，共 17 断言） | **17/17 PASS** ✅ |
| 其中关键断言：回滚版 6 活动+slogan、currentVersionId 指向新版本、内部版本详情读回滚版、fork 新行程 `status=completed`、fork 版本 6 活动、404 兜底 | 全部通过 ✅ |
| `verify-d.js` D 类回归（重建后复跑） | **22/22 PASS** ✅ |
| `mvn -o test -pl common-module,trip-service` | **34/34 通过** ✅ |
| 数据清理：删除本轮重复回滚产物 v9（孤儿版本），测试行程保留 v1/v3/v6/v7/v8/v10 | ✅ |

---

## [1.16.1] - 2026-09-27

### 修复

- **按版本号获取版本详情永远 404（详情/回滚/分支三个接口全挂）**：
  - 现象：`GET /api/trips/{id}/versions/{versionNum}` 返回 `404 版本不存在: 1`，该 trip 明明存在 v1；`rollback`、`fork` 走同一查找逻辑，一并失效
  - 原因：`TripVersionController.findVersionIdByNum` 把版本号当主键查——`versionService.getVersion(tripId, versionNum + "")` 传入 `"1"` 当 versionId → `findById("1")` 命中不到 → 抛 notFound（代码注释自认「这里简化，实际需要按 versionNum 查询」）
  - 修复：`TripVersionService` 新增 `getVersionByNum(tripId, versionNum)`（走已有 `TripVersionRepository.findByTripIdAndVersionNum`，未命中抛 `notFound("版本", "v"+num)`）；控制器三处调用点（getVersion/rollback/fork）改为直调该方法，删除有缺陷的辅助方法，同时消除原来的二次查询
  - 文件：`trip-service/.../controller/TripVersionController.java`、`trip-service/.../service/TripVersionService.java`

### 同轮变更（测试补齐 + 数据清理）

- **补齐仓库缺失的单元测试**（此前 0 个测试）：
  - 新增 `SloganServiceTest`（19 用例）：词库精确/模糊/餐次前缀匹配、同 seed 稳定性、多签轮换、单签与无 seed 确定性、最长关键词特征模板（青岛老城区/小鱼山公园回归用例）、餐饮模板、类型兜底、`isGeneric` 九类判定
  - 新增 `CityOwnershipUtilsTest`（15 用例）：无城市词返回 null（禁默认北京回归）、路名误判（广州北京路）、景点反查、归属校验、跨城过滤 visitTotal 语义、overwhelmed 判定
  - `common-module/pom.xml` 补 `spring-boot-starter-test`（test scope）
- **清理测试产生的坏数据**：删除 trip `01bda8f8…` 的 3 个空活动版本（v2/v4/v5，历史轮次求解失败仍被标记 completed，会误导版本切换 UI）；全库 `JSON_LENGTH(activities)=0` 现为 0

### 验证方式与结果（2026-09-27）

| 项 | 结果 |
|---|---|
| `mvn -o test -pl common-module,trip-service` | **34/34 通过**（Slogan 19 + CityOwnership 15）✅ |
| `verify-d.js` D 类 API 全链路（摘要卡/评分人均地址/签名/交通/分享/版本详情） | **22/22 PASS** ✅ |
| 版本详情 `GET …/versions/1` | 由 404 → 200，v1 保留 6 活动且 slogan 全量生成 ✅ |
| 分享读路径 `GET /api/trips/shared/{token}` | 200，slogan 正常（读路径同走 `toResponse`）✅ |
| 卡死 `planning` 版本计数 | 0 ✅ |

---


（与 `docs/CHANGELOG.md` 同版本：以景点签名功能增强为主，同时修复其长期失效的缺陷。）

### 修复

- **景点词库签名从未生效，前端 slogan 全是 LLM 泛化 notes**：
  - 现象：行程详情里西湖显示「游览西湖」、灵隐寺显示「参观灵隐寺」、雷峰塔直接显示「雷峰塔」，词库中「淡妆浓抹总相宜」等约 185 条景点签名从未出现
  - 原因：`TripService` 创建行程时把 LLM 的 `notes` 拷贝为 `slogan`（TripService.java:163/:554），而 `TripVersionService.toResponse` 只在 slogan **为空**时才回填词库 —— 非空的泛化 notes 把词库永久挡住；且词库为单条静态映射，无个性化可言
  - 修复：`toResponse` 改为「缺失**或泛化**则按景点重新生成」，泛化判定 `SloganService.isGeneric` 区分「游览西湖/漫步/观海景」（换）与「骑行古城墙/张生记，一城风味落座」（保留）；多签轮换 seed 取 `tripId`
  - 文件：`trip-service/.../service/{SloganService,TripVersionService}.java`

- **特征模板关键词误判**：
  - 「青岛老城区」因含「岛」命中海岛组出「海风翻过青岛老城区」、「小鱼山公园」因含「山」命中山岳组出「山高人为峰」
  - 修复：改为**最长关键词优先**匹配（「老城」「公园」胜过「岛」「山」），海岛模板措辞改为「{name}，海风正好」避免「海风翻过海边」类病句
  - 文件：`trip-service/.../service/SloganService.java`

### 验证方式与结果（2026-09-26）

`node slogan-check.js`（打 gateway API）：4 个行程 21 条活动全部输出景点专属签名；同行程两次请求 100% 一致；跨行程同景点出不同签；原泛化文案（游览西湖/漫步/观海景/逛老街/了解啤酒文化）全部消除。详细表格见 CHANGELOG 同版本条目。

---


（与 `docs/CHANGELOG.md` 同版本：本轮以功能增强为主、同时修复实现过程中的缺陷，两文件条目对齐。）

### 修复

- **反馈重规划「求解全灭 / 版本空 activities / 卡 planning」系列缺陷**（核心根因链）：
  - `HeuristicSolver.tryInsertBest` 可行性判定双重减时长：`feasibleEnd = min(latestMin - preferred, nextStart - travel)`，精确贴合时间窗的活动被判不可行 → `scheduledCount=0` → 落库 0 活动。修复：`latestStart` 与 `endLimit` 分开判断
  - `loadBaseProblem`/`doPersist` 时间窗按 tripStart 时刻对齐会压缩可用窗口。修复：统一锚定 **day1 00:00**，`endMin = max(spanDays*1440, maxActivity.latestMin+60)`
  - 子问题矩阵按列表下标索引而基础版本 `seq` 为 1..n → `ArrayIndexOutOfBoundsException: Index 5 out of bounds for length 5`。修复：`buildSubProblem` 排序后重编 `seq=0..n-1` 并按重编列表重建矩阵；`mergeSolutions` 改按 **id** 匹配固定活动（对象身份因重编 seq 不再成立）
  - `MODIFY_DURATION` 延长时长未放宽最新结束时刻/下游时间窗 → 延长超窗活动被丢弃。修复：`applyDurationChange` 按 delta 顺延本活动 `latestMin`，下游受影响活动 earliest/latest 同步顺延
  - `parseFeedback` 此前在 baseProblem 未加载时调用致 NPE。修复：先 `loadBaseProblem` 再解析；矩阵为 null 时按城市调用 `geocodeClient.getDistanceMatrix` 兜底
  - 持久化坐标顺序颠倒（`lat=经度`）与 `poiAddress` 默认值写成字符串 `"poiAddress"`。修复：`{lat,lng}` 顺序纠正、`pickStr(..., "")` 空默认
  - 文件：`planning-worker/.../solver/{HeuristicSolver,IncrementalReplanner}.java`、`service/{PlanningOrchestrator,ResultPersistService}.java`、`consumer/ReplanJobConsumer.java`

- **跨城污染：无城市词时默认按北京处理**：
  - 原 `extractCity` 匹配失败返回「北京」，导致海边/青岛文本生成北京系景点。修复：删除默认兜底返回空串，城市来源显式标注 `citySource`，`RouteService` 城市为空回退 `drive`
  - 文件：`plan-service/.../util/CityOwnershipUtils.java`、`plan-service/.../service/RouteService.java`

- **餐厅评分链路缺失**（评分/人均/地址全空）：`TripService` 未透传 `rating`/`cost`、活动行未写 `poi_address`。修复见 CHANGELOG A 条与 `ResultPersistService.toActivityMap`
- **测试数据遗留**：历史轮次失败留下的 `status=planning` 卡死版本（v3/v6）SQL 置为 `failed`，当前 `planning` 计数 0

### 验证方式与结果（2026-09-26）

全量 E2E `verify.js`（3 个新行程 + 1 次重规划）+ `verify2.js` 复测：重规划 `changes=REMOVE:act3,MODIFY_DURATION:act1`，最终版本 5 活动（灵隐寺已删、西湖 180 分钟），`visitTotal=3`、无坐标 0、trip `completed`；服务日志无 NPE/AIOOBE。部署链同 CHANGELOG。

---


### 修复

- **登录/注册错误横幅把页面撑坏（图标巨大、文字竖排、表单像「缺失」）**：
  - 现象：提交失败后错误横幅内出现一个占满宽度的红色感叹号圆图，右侧「邮箱或密码错误」被挤成一列竖字，横幅高达数百像素，把下方按钮/其它字段顶出可视区
  - 原因：横幅图标 class 写了 `h-4.5 w-4.5`，**Tailwind 3.4 默认间距刻度里没有 4.5**，类不生成 → `<svg>` 无尺寸约束，配合 `shrink-0` 占满容器
  - 修复：改为 `h-4 w-4 mt-0.5 shrink-0`，文字容器加 `flex-1 min-w-0 break-words`、横幅加 `leading-snug`（两处：登录/注册）
  - 文件：`frontend-new/src/views/AuthPage.vue`

- **注册页密码规则提示触发 vue-i18n 编译错误（文案可能显示异常）**：
  - 现象：控制台反复出现 `Message compilation error: Invalid linked format` / `Unexpected empty linked key`
  - 原因：`auth.passwordHint` 文案里直接写了 `(@$!%*?&)`，`@` 是 vue-i18n **linked message 语法**，`$!%*?&）` 又被当成非法 token，整条消息编译失败
  - 修复：用 i18n 字面量写法 `{'@$!%*?&'}` 包裹特殊字符（中英文两份都改）
  - 文件：`frontend-new/src/i18n/zh-CN.json`、`frontend-new/src/i18n/en-US.json`

- **过期 token 导致「注册页打不开 / 无法注册」**：
  - 现象：`/register` 打开后被立刻重定向到 `/dashboard`，或反之无法回到登录/注册页
  - 原因：路由守卫只用 `localStorage` 里 **token 是否存在** 判断登录态，不校验过期时间；残留的过期 token 会让 `meta.guest` 页面一律跳走（日志里可见浏览器曾用失效 token 请求 `/api/auth/refresh` → `REFRESH_TOKEN_REVOKED`）
  - 修复：新增 `isTokenAlive()` 解析 JWT `exp`（容错 5 秒，非 JWT 视为有效），过期即清除 `tf_token`/`tf_refresh`；守卫按「有效 token」判断 `requiresAuth` / `guest`
  - 文件：`frontend-new/src/router/index.ts`

### 验证结果（2026-09-26）

| 验证项 | 结果 | 说明 |
|--------|------|------|
| Vue SSR 渲染 `/login` | PASS | 3 个 input（邮箱/密码/记住我）、提交按钮、邮箱 label 齐全 |
| Vue SSR 渲染 `/register` | PASS | **4 个 input**、用户名/邮箱/密码/确认密码 label 齐全、密码规则提示存在、1 个提交按钮；**无 `Message compilation error`**（修复前必现） |
| 构建产物 CSS | PASS | 含 `.h-4{}`、`.break-words`、`.bg-danger-50`，**不含 `h-4.5`** |
| `npm run typecheck` / `npm run build` | PASS | vue-tsc 0 错误；产物 `index-DPUia3nK.js` + `AuthPage-CjArL8EP.js` |
| `robocopy` + `start-all.ps1 -Action restart -Build` | PASS | exit=3 / 6 服务全部 UP |
| 网关首页 | 200 | 返回 `assets/index-DPUia3nK.js`（新包已进 jar） |
| 新包横幅类名 | PASS | 网关上的 `AuthPage-CjArL8EP.js` 含 `h-4 w-4 mt-0.5 shrink-0` |
| `POST /api/auth/register`（全新邮箱） | PASS | 200，返回 accessToken |
| 紧接着 `POST /api/auth/login`（新账号） | PASS | 200 |
| 弱密码注册 | PASS | 400 `details.password="密码必须包含大小写字母、数字和特殊字符"` |

## [1.14.4] - 2026-09-26

### 修复

- **无法注册账号（注册必返 500「服务器内部错误」）**：
  - 现象：`POST /api/auth/register` 只要通过参数校验就返回 `500 INTERNAL_ERROR`，新用户永远注册不上；登录 / 邮箱重复 / 密码不一致等失败场景返回正常
  - 原因：本机 `trip_planner` 库的 `user_preferences` 表是**旧版 DDL 建的**，只有 `transport_mode / budget_level / pace / created_at` 等老列，缺少 `intensity / dietary_tags / accessibility / home_location / work_location / preferred_transport_modes`（及实体的 `version`）。`UserService.register` 在事务内调用 `UserPreferenceService.initDefaultPreference`，MyBatis 插入带 `intensity` 报 `SQLSyntaxErrorException: Unknown column 'intensity' in 'field list'`，整事务回滚 → 500
  - 附带发现：同一漂移下 `planning_tasks` 表在本机库**从未创建**（plan-service 的 `GET /api/plan/tasks/{id}`、`GET /api/plan/trips/{id}/tasks` 会 1146 报错），`init-sql/01_schema.sql` 里有定义但线上库没有
  - 修复：
    1. 新增迁移脚本 `init-sql/04_migration_20260926.sql`（由 `01_schema.sql` 的 DDL 提取生成）：`CREATE TABLE IF NOT EXISTS planning_tasks`（3 个外键 + 4 个索引）+ 7 条 `ALTER TABLE user_preferences ADD COLUMN ...`
    2. 已对本机 `trip_planner` 执行该脚本（exit=0），列/表结构复核通过
    3. `pois / audit_logs / system_configs` 经全局检索**无任何 Java 代码引用**，本轮不建（避免引入未使用对象）
  - 文件：`init-sql/04_migration_20260926.sql`（新增）

- **登录/注册失败时提示丢失或显示异常**：
  - 现象：输错密码本应提示「邮箱或密码错误」，但页面可能整页刷新跳回 `/login`（Toast 被刷掉）；断网/超时显示英文 `Network Error` 或空白
  - 原因：
    1. `api/index.ts` 响应拦截器对**所有 401** 都走「刷新 Token → 失败则 `window.location.href='/login'`」，而登录/注册接口的 401 是业务失败（`INVALID_CREDENTIALS`、`EMAIL_ALREADY_EXISTS`、`PASSWORD_MISMATCH`）
    2. 错误只提取了 `error.message`，没提取字段级 `error.details`；网络错误、超时（`ECONNABORTED`）、无 body 的 4xx/5xx 没有兜底文案
    3. Token 刷新**成功**时，排队请求被 `processQueue(null)` 以 `null` reject，调用方拿到非 Error 对象
  - 修复（`frontend-new/src/api/index.ts`）：
    - 新增 `ApiError`（`message/code/status/details`）与 `toApiError()`，所有失败统一归一化：网络错误→「网络异常，请检查网络连接后重试」、超时→「请求超时，请重试」，400/401/403/404/409/429/5xx 均有中文兜底文案
    - 认证类请求（`/api/auth/(login|register|refresh|logout)`）的 401 **不再**触发 Token 刷新与强制跳转
    - `processQueue` 刷新成功改为 resolve 放行（排队请求按原逻辑重试），失败 reject 归一化后的 `ApiError`
  - 文件：`frontend-new/src/api/index.ts`

### 增强（同步登记于 `docs/CHANGELOG.md`，版本号一致）

- **登录/注册失败可见、可定位**（`frontend-new/src/views/AuthPage.vue`）：
  - 新增表单级错误横幅（提交按钮上方），显示后端 `message` 或网络/超时兜底文案，Toast 同步提示
  - 字段级校验错误：把 `error.details` 回填到对应输入框（邮箱格式、密码规则、两次密码不一致等直接标红在输入框下）
  - 注册密码前端校验对齐后端 `RegisterRequest` 规则（8-72 位、大小写+数字+特殊字符 `@$!%*?&`），输入框下方常显密码规则提示；登录不再用「至少6个字符」拦截（后端仅要求非空）
  - 输入即清除该字段错误与横幅，切 Tab 时重置
- **i18n 文案**：`zh-CN.json` / `en-US.json` 新增 `auth.passwordHint`、`auth.loginFailed`、`auth.registerFailed`

### 验证结果（2026-09-26）

| 验证项 | 结果 | 说明 |
|--------|------|------|
| 执行 `init-sql/04_migration_20260926.sql` | PASS | exit=0；`user_preferences` 现 17 列（新增 `intensity` 等 6 列 + `version`）、`planning_tasks` 含 3 外键 + 4 索引 |
| `POST /api/auth/register`（新邮箱，密码 `Test123456@`） | PASS | **200**，返回 accessToken/userId（修复前 500） |
| 重复邮箱注册 | PASS | 401 `EMAIL_ALREADY_EXISTS`「邮箱已被注册」 |
| 非法邮箱注册 / 登录 | PASS | 400 `VALIDATION_ERROR`，`details.email="邮箱格式不正确"` |
| 弱密码注册 | PASS | 400，`details.password="密码必须包含大小写字母、数字和特殊字符"` |
| 两次密码不一致 | PASS | 401 `PASSWORD_MISMATCH`「两次输入的密码不一致」 |
| 密码错误登录 / 不存在邮箱登录 | PASS | 401 `INVALID_CREDENTIALS`「邮箱或密码错误」（归一化为 ApiError，不再触发刷新跳转） |
| 正常登录 | PASS | 200，`admin@tripplanner.com` 拿到 token |
| `GET /api/plan/trips/{id}/tasks`（经 8086） | PASS | 200 空数组（建表前会 1146） |
| `npm run typecheck` / `npm run build` | PASS | vue-tsc 0 错误；产物 `assets/index-4MXxMLi4.js` |
| `robocopy dist → gateway/static /MIR` | PASS | exit=3；static `index.html` 指向 `index-4MXxMLi4.js` |
| `start-all.ps1 -Action restart -Build -NoBrowser` | PASS | 停 → 打包 → 起 → 6 服务全部 UP |
| 网关首页 | 200 | 返回 `assets/index-4MXxMLi4.js`（新前端已进 gateway jar） |
| 重启后 auth-service 日志 | PASS | `ERROR` / `Unknown column` 均为 0 条 |

## [1.14.3] - 2026-09-26

### 修复

- **没有可靠的一键启动方式（旧 `run.bat` / `restart-all.ps1` 启动即坏）**：
  - 现象：想启动整个项目只能逐个拼命令，或用旧脚本启动后 AI 规划不可用、中文日志乱码、关掉控制台服务跟着被杀
  - 原因：
    1. `run.bat` 只设了 `AMAP_API_KEY`，**没传 LLM Key**（plan-service 规划必挂）、没设 UTF-8 编码、服务工作目录在项目根而非各自模块、jar 缺失时不提示构建方式
    2. `restart-all.ps1` 用 `Start-Process cmd /c …` 起进程，父控制台一关（或 Ctrl+C）子进程全灭；日志写死为模块内 `stdout.log`，且无 `-Dlogging.file.name`，stdout 被块缓冲经常是空的
    3. `stop.bat` 是 `taskkill /IM java.exe /F`，会把机器上**所有** Java 程序一起杀掉
  - 修复：新增统一启动脚本
    - `start-all.ps1`：`-Action start|stop|restart|status`，`-Build`（构建后端）、`-BuildFrontend`（前端构建并同步 gateway static）、`-NoBrowser`、`-SkipInfra`、`-WaitSeconds`
      - 基础设施自检：Windows 服务 `MySQL80`/`Redis` 未运行则拉起，检查 :3306/:6379；Docker 缺 `zookeeper`/`kafka` 时 `docker compose up -d mysql redis zookeeper kafka` 并等 :9092
      - jar 缺失自动构建；构建顺序固定 **先前端 → robocopy 同步 static → 再打包后端**（新静态资源才会进 gateway jar），且**构建前会先停掉本项目服务**（否则 jar 被 JVM 占用报 `Unable to rename *.jar`）；Maven 查找顺序：`MVN_CMD` → PATH `mvn.cmd` → 递归搜 `~/.m2/wrapper/dists/**/mvn.cmd` → `.mvn/wrapper/maven-wrapper.jar`
      - 启动：只杀**本项目**的 Java 进程（命令行含项目根路径且带 `-jar`），逐服务 `Start-Process -WorkingDirectory <模块> -WindowStyle Hidden` 独立进程（脱离当前控制台，关窗口服务不掉）
      - 每个服务注入 `-Dfile.encoding=UTF-8 -Dsun.jnu.encoding=UTF-8 -Damap.api-key=…`，plan-service 额外注入 `-DLLM_API_KEY`/`-DZHIPU_API_KEY`，并注入 `-Dlogging.file.name=logs\<服务名>-spring.log`（**必须在 `-jar` 之前**，否则被当成程序参数）
      - 健康轮询（`/actuator/health`，回退 `/`，最多 150s）后输出状态表与 URL，日志集中在 `logs\`
    - `start.bat`：双击即可启动（参数透传给 ps1）
    - `run.bat` 改为转发到 `start-all.ps1`（保留原入口，不再走旧的坏逻辑）；`stop.bat` 改为 `-Action stop`，只停本项目进程
    - **联调中修掉的 4 个实现坑**（均在首次实跑时暴露）：
      1. `robocopy /NJW` 在本机是**无效参数**（报 `无效参数 #8: "/NJW"` 并以 exit=16 失败）→ 去掉 `/NJW`
      2. Maven 路径探测只递归了 2 层，而真实结构是 `dists/<dist>/<hash>/apache-maven-x.y.z/bin/mvn.cmd`（3 层）→ 改为 `-Recurse -Filter mvn.cmd`
      3. PowerShell 调 wrapper 时 `-Dmaven.multiModuleProjectDirectory=$Root` 未加引号被拆参，报 `ClassNotFoundException: /multiModuleProjectDirectory=…` → 整体加引号
      4. `.bat` 里写中文 + 无 BOM 的 UTF-8 会被 cmd 按 GBK 解析，把中文字节里的 `|`/`&` 当命令分隔符（执行时冒出 `xxx 不是内部或外部命令`）→ 三个 `.bat` 改为纯英文，中文只留在带 BOM 的 `start-all.ps1` 里
  - 文件：`start-all.ps1`（新增）、`start.bat`（新增）、`run.bat`、`stop.bat`

- **planning-worker 启动后永远是 DOWN（历史遗留问题的根因）**：
  - 现象：每次 `restart-all.ps1` 都报 `planning-worker: DOWN`，端口 8084 有监听但 `/actuator/health` 一直失败
  - 原因：`planning-worker/src/main/resources/application.yml` 数据源默认值写成 `localhost:3307` + 用户 `trip_planner`（指向 Docker MySQL 且账号与 `.env` 不匹配），日志报 `Access denied for user 'trip_planner'@'172.19.0.1'`；其余 5 个服务默认都是本机 MySQL80 `3306` + `root`
  - 修复：数据源默认值改为 `3306` + `root` / `12345678mxy`，与其余服务一致（仍可用 `MYSQL_*` 环境变量覆盖）
  - 文件：`planning-worker/src/main/resources/application.yml`

### 验证结果（2026-09-26）

| 验证项 | 结果 | 说明 |
|--------|------|------|
| `start-all.ps1 -Action start -NoBrowser` | PASS | 全流程 41 秒，6 个服务全部 UP，exit=0 |
| `start-all.ps1 -Action stop` | PASS | 精确停止 6 个本项目 Java 进程（PID 来自命令行匹配），`java` 进程归零，8081-8086 全部释放，不动其他 Java 程序 |
| `start-all.ps1 -Action restart -NoBrowser` | PASS | 停→自检→起→健康检查 50 秒完成，exit=0 |
| `start-all.ps1 -Action status` | PASS | 输出服务/端口/PID/状态表，全 UP 时 exit=0 |
| `start-all.ps1 -Action restart -Build -BuildFrontend -NoBrowser`（完整部署链） | PASS | 停服务 → `npm run build` → `robocopy /MIR` → `mvn -o package -DskipTests`（3.9.16）→ 基础设施自检 → 启动 → 健康检查，65 秒，exit=0；验证了“构建前先停服务”与“前端先于后端打包” |
| `run.bat -Action status`（bat 转发链） | PASS | cmd → ps1 → 中文状态表正常输出，exit=0（.bat 已改纯英文，GBK/UTF-8 解析冲突消除） |
| `/actuator/health` ×6 | PASS | 8081-8086 全部 `200 {"status":"UP"}`，**planning-worker 的 db 组件 UP**（修复前一直 DOWN） |
| 网关首页 | 200 | `assets/index-DaE5TCaw.js` |
| 登录 + 行程列表 | PASS | `POST /api/auth/login` 200 拿到 token；`GET /api/trips` total=145 |
| plan-service 进程参数 | PASS | 命令行含 `-DLLM_API_KEY`、`-Damap.api-key`、`-Dlogging.file.name`（均位于 `-jar` 之前） |
| 中文输出编码 | PASS | 脚本存为 UTF-8 with BOM，PowerShell 5.1 解析中文正常（无乱码） |
| 日志 | PASS | 集中在 `logs\<服务名>-spring.log` / `.log` / `.err.log` |

---

## [1.14.2] - 2026-09-25

### 修复

- **地图上的地标（景点/POI marker）不全、有缺失**：
  - 现象：行程地图上部分景点没有定位点，列表里有、地图上看不到
  - 原因（三重叠加）：
    1. **高德 Key 没注入**：plan-service 当前由 `run.bat` 以 `java -jar …--server.port=808N` 启动，命令行**没有** `-Damap.api-key`（只有 `restart-all.ps1` 传了），`amap.api-key` 为空 → 所有高德调用返回 `INVALID_USER_KEY` → 批量地理编码全挂 → 活动 `lat/lng` 为空，`TripMap.addMarkers` 对空坐标直接跳过
    2. **并发打爆 QPS**：`GeocodeService.batchGeocode` 用 `parallelStream` 并发请求，高德免费版地理编码 QPS=3，整批返回 `CUQPS_HAS_EXCEEDED_LIMIT`（实测 15 词连查仅第 1 批部分成功）
    3. **地址型接口命中率低**：`/geocode/geo` 面向结构化地址，纯景点名常返回 `ENGINE_RESPONSE_DATA_ERROR`
  - 修复：
    1. `run.bat` 注入 `set AMAP_API_KEY=…`（已同时 `setx` 持久化环境变量），保证任何启动方式都带 Key
    2. `GeocodeService`：新增全局限速 `throttleAmap()`（350ms 间隔 ≈ 3 QPS），`callAmapGeocode` / `callAmapRegeocode` 发请求前排队；`batchGeocode` 改为**串行**并保持顺序，遇限流错误退避 1.2s 重试一次（失败不进缓存，可安全重查）
    3. `GeocodeService` 新增 **POI 搜索兜底** `callAmapPlace()`（`/place/text` + `citylimit=true`），地址型 geocode 失败时按景点名取精确坐标，位于「内置坐标表兜底」之前
    4. `RouteService`：`batchRoute` 改串行 + 200ms 限速，避免路径规划接口并发超限导致路程数据拿不到
    5. 前端兜底：`TripMap.vue` 新增 `fillMissingCoordsByPlace()`，对仍无坐标的活动用浏览器端 `AMap.PlaceSearch`（script plugin 补加载 `AMap.PlaceSearch`）补坐标后刷新 marker/连线；`onMounted`、`activities` watch、`city` watch 三处触发，聚焦期间不抢视野
  - 文件：`run.bat`、`plan-service/src/main/java/com/tripplanner/plan/service/GeocodeService.java`、`…/service/RouteService.java`、`frontend-new/src/components/map/TripMap.vue`

- **两个地点之间显示「0分钟」**：
  - 现象：同一天相邻活动之间的交通时长为 0（老数据 236 对里 13 对，模式集中在「餐次 → 下一个活动」）
  - 原因：
    1. LLM prompt 的示例自己写了「午餐 → 王府井 `travelTimeMin: 0`」，模型照抄 0
    2. 活动坐标缺失 → `correctActivitiesWithRealData` 的真实路网修正拿不到起终点被跳过
    3. 前端只透传 `travel_duration_min`，后端为 0 就显示 0
  - 修复：
    1. `TripPlanningAgent` prompt 新增硬规则：**同天相邻 `travelTimeMin` 必须 > 0，仅当天最后一个活动可为 0**；示例改为 `walk / 12min / 0.9km`、`walk / 8min / 0.6km`
    2. `TripPlanningAgent` 新增 `fillZeroTravelTimes()`：坐标齐时按直线距离 ×1.35 绕行 + 交通方式时速（drive 25 / transit 18 / bike 15 / walk 4.5 km/h，clamp 3~240min）回写 `travelTimeMin` / `transportToNext` / `travelDistanceKm`，跨天与当天末段保持 0
    3. 前端估算兜底：`utils/activity.ts` 新增 `activityCoord()` / `haversineMeters()` / `estimateTravelMinutes()` / `effectiveTravelMinutes()`，`DayTimeline.vue` 计算 `travelToNext()` 传给 `ActivityCard`（新增 `travelMin` prop）与 `TransitConnector`，后端为 0 时按直线距离估算展示；`normalizeActivity` 同步补 `travelDistanceMeters`
  - 文件：`plan-service/src/main/java/com/tripplanner/plan/agent/TripPlanningAgent.java`、`frontend-new/src/utils/activity.ts`、`frontend-new/src/components/timeline/DayTimeline.vue`、`frontend-new/src/components/timeline/ActivityCard.vue`

### 验证结果（2026-09-25）

| 验证项 | 结果 | 说明 |
|--------|------|------|
| `POST /api/plan/batch-geocode`（哈尔滨/杭州/大理 × 5 词，15 次） | PASS | 15/15 返回真实坐标，无 `INVALID_USER_KEY`、无 `CUQPS_HAS_EXCEEDED_LIMIT`（修复前：整批失败或超限） |
| `POST /api/plan/map/route`（步行 1.1km） | PASS | `distance=1092m`、`duration=874s`、polyline 正常返回 |
| E2E 中文规划（trip `3438eccb5bc14732a863ce1d101fdc3f`，杭州两日） | PASS | `city=杭州`、landmarks 正确；**14/14 活动有坐标**；同天相邻 12 段中 **0 段为 0 分钟**（0 值仅出现在当天最后一项，符合设计） |
| E2E 英文对照（trip `26e455b9ed73489aa6d0b34e6cf18da5`） | PASS | 12/12 有坐标；同天 10 段仅 2 段为 0 且均为当天末项 |
| `npm run typecheck`（vue-tsc） | PASS | EXIT=0 |
| `npm run build` + `robocopy dist → gateway/static /MIR` | PASS | 产物 `index-DaE5TCaw.js`；chunk 内含 `AMap.PlaceSearch`、`citylimit`（地图补坐标兜底已随包） |
| `mvn -o package -DskipTests` + `restart-all.ps1` | PASS | MVN_EXIT=0；auth/trip/plan/notification/gateway UP（worker DOWN 为已知遗留） |
| 网关 `/` | 200 | 引用 `assets/index-DaE5TCaw.js`，与本次构建一致 |

---

## [1.14.1] - 2026-09-25

### 修复

- **退出登录无效（点「退出登录」仍停在登录后的页面）**：
  - 现象：导航栏头像下拉菜单与移动端侧边栏的「退出登录」点击后无效果，刷新页面依然是登录态
  - 原因：两处退出逻辑删除的是 `localStorage` 的 `accessToken` / `refreshToken`，而本应用真实 token 键是 **`tf_token` / `tf_refresh`**；同时没有清 Pinia `auth` store。结果 `router.push('/login')` 触发路由守卫 `to.meta.guest && token` → 立刻被重定向回 `/dashboard`，表现为“退不出去”
  - 修复：改为调用 `authStore.logout()`（内部调用 `POST /api/auth/logout`、清空 store、删除 `tf_token`/`tf_refresh`），再 `router.push('/login')`，并同步关闭下拉/侧边栏
  - 文件：`frontend-new/src/components/layout/AppNavbar.vue`（`handleLogout`）、`frontend-new/src/components/layout/AppSidebar.vue`（`handleLogout`）

- **个人中心 Tab 指示条（下划线）跑到页面左侧，出现版式偏移**：
  - 现象：`/profile` 页 Tab 行下方的蓝色渐变指示条脱离卡片，悬浮在页面左侧空白处（约 x≈100、y≈Tab 行高度），卡片内容整体观感错位
  - 原因：`UITabs.vue` 指示条是 `absolute`，但组件根节点 `<div class="border-b …">` **没有 `relative`**，其定位上下文逃逸到更外层祖先；而 `left` 是按 `<nav>`（真正 `position: relative` 的元素）算的相对偏移，两套坐标系不一致 → 指示条以 `left≈90px` 落在页面级包含块上；`top` 未设置走静态位置，正好贴在 Tab 行下边框高度
  - 修复：
    1. 根节点加 `relative`，并新增 `rootRef`，`left` 改为相对**组件根节点**计算（`elRect.left - rootRect.left`）
    2. 指示条补 `bottom-0`，稳定贴合 Tab 行下边框
    3. 监听 `window.resize` 并在 `onUnmounted` 移除，避免窗口缩放后指示条错位
  - 文件：`frontend-new/src/components/ui/UITabs.vue`

### 验证结果（2026-09-25）

| 验证项 | 结果 | 说明 |
|--------|------|------|
| `npm run typecheck`（vue-tsc） | PASS | EXIT=0 |
| `npm run build` | PASS | 16.00s，`index-mjsKU74v.js` |
| `robocopy dist → gateway/static /MIR` | PASS | exit=3 |
| `mvn -o package -DskipTests` | PASS | MVN_EXIT=0（重打包 gateway 静态资源） |
| `restart-all.ps1` | PASS | auth/trip/plan/notification/gateway UP（worker DOWN 为已知遗留） |
| 网关 `/` | 200 | 引用 `assets/index-mjsKU74v.js`，与本次构建产物一致 |
| 旧退出逻辑已消失 | PASS | 全量静态 chunk 中 `removeItem("accessToken")` 出现 **0** 次 |
| Tab 指示条新逻辑随包可见 | PASS | `ProfilePage-CYdi-xXo.js` 含 `bottom-0 h-0.5` 指示条类 |
| 后端退出接口 | PASS | `POST /api/auth/logout`（带有效 token）→ 200 `{"success":true}` |
| 封面图功能未回归 | PASS | chunk 中仍含 `/api/trips/covers` |

---

## [1.12.1] - 2026-09-25

### 修复

- **页面无法选择活动频率（创建页看不到频率选择器）**：
  - 问题：活动频率功能（1.12.0）后端与前端源码均已就绪，但用户在创建页“无法选择频率”，页面上根本没有该区块
  - 原因：`frontend-new/dist` 与 `gateway/src/main/resources/static` 仍是 09:56 的旧构建产物，而频率选择器是此后才写入源码；gateway 从 jar 内 `classpath:/static` 提供静态资源，源码改动不会自动生效
  - 修复：
    1. `cd frontend-new && npm run build`（`vue-tsc --noEmit` + vite）
    2. `robocopy frontend-new\dist gateway\src\main\resources\static /MIR`（镜像同步，剔除旧 hash 文件）
    3. `mvn -o package -DskipTests` 重打包 gateway
    4. `powershell -ExecutionPolicy Bypass -File restart-all.ps1` 重启服务
  - 文件：`frontend-new/dist/**`、`gateway/src/main/resources/static/**`
  - 验证：网关 `GET /` 返回 200 且引用 `assets/index-Cy0ib_yl.js`；index chunk 含 i18n 文案 `活动频率`、`8~10 小时/天`；`GET /assets/TripCreatePage-CYzmv36z.js` 含三档枚举与 `pace` 提交字段
  - 预防：见 `AGENTS.md §8.3`——功能改动完成后必须同步重建并部署前端产物，且当场登记版本号

---

## [1.12.0] - 2026-09-25

### 修复

- **紧凑档每日游览时长达不到下限（E2E 反复 FAIL，实测 335~439 分钟 / 目标 480 分钟）**：
  - 现象：`pace=compact` 行程每日游览时长仅 5.6~7.3h，且 `visits` 常低于 4
  - 原因（叠加 4 条）：
    1. 缺口填充按“空窗 − 固定缓冲”插入，未计入**真实路程**，插入后被 `fixTimeOverlaps` 顺延推过 21:00，整条活动被裁掉（日志 `时间顺延裁剪超出 21:00 的活动: N 个`）
    2. 顺延只会**向后推**，LLM 原本留下的空隙无法回收，导致尾部溢出
    3. 真实时间定稿后仍留有空隙，但**没有第二轮补时**
    4. 缺口填充放在 `dedupeVisitActivities` 之前时，补入的点会被同名/近似名去重吃掉（须置于去重之后）
  - 修复：
    - `fillDayGaps` 插入起点取 `max(缓冲, 上一活动 travelTimeMin + 5)`（trailing 窗 35 分钟），左右预留 30 分钟，宁可少补也不整条被裁
    - 新增**阶段二「缺口延展」**：窗口装不下新活动时延长其前面的游览活动，预留 `max(30, travelTimeMin + 5)`，不新增交通、不推后结束时间
    - 新增 **`pullDayLeft()`**：`fixTimeOverlaps` 处理溢出前先按真实路程整体前移当日活动（用餐不早于 7:30/11:30/17:30），把空隙挤出来
    - 新增 **`refillPaceGaps()` 二次补时**（真实路网 + 人性化 + 21:00 顺延之后执行），以 `belowPaceFloor()` 判停、最多 3 轮，且在 `refillPaceGaps` 内部先 `fillPaceGaps` 再 `applyPaceBudget` → 再路网校正 → 再顺延
    - `fillDayGaps` 明确放在 `dedupeVisitActivities` / `normalizeDailyMeals` 之后
  - 文件：`plan-service/.../agent/TripPlanningAgent.java`
  - 验证：`e2e-pace.js` 连续 3 轮全量 PASS（紧凑 7.6~8.3h、景点 4~6 个）

- **LLM 收尾占位「结束(57)」被计为游览活动，虚增每日时长与景点数**：
  - 问题：紧凑/适中档行程以 `19:33 结束(57)` 作为 visit 收尾，`visitMinutes`/`visitCount` 把它算进节奏指标，导致指标虚高且用户看到无意义活动
  - 原因：`NON_PLACE_PHRASES` 未覆盖裸「结束」/「行程结束」
  - 修复：列表扩充 `行程结束` / `结束行程` / `结束`，由既有 `replaceNonPlaceVisits()` 换成候选池真实地点或剔除
  - 文件：`TripPlanningAgent.java` `NON_PLACE_PHRASES`

- **宽松档某日游览时长超出上限（330 分钟 > 300 分钟）**：
  - 问题：`relaxed` 行程 day2 = 4 景点 / 5.5h，超过 5 小时上限，景点数也超出 2~3 的标称区间
  - 原因：`applyPaceBudget` 只裁“时长超限”，不裁“景点数超限”；且它在链路中段执行，后续补时轮次可能再次推高
  - 修复：`applyPaceBudget` 循环条件改为 `(visitMinutes > maxMinutes || visitCount > maxVisits) && visitCount > minVisits`（仍不裁午晚餐、优先裁非 `must`）；主/回退路径**最终收口**再跑一次 `applyPaceBudget`
  - 验证：日志 `活动频率预算 dayN: 游览 X 分钟 / Y 个景点, 上限 A 分钟 / B 个景点`；三档 E2E 景点数全部落在标称区间

- **缺口填充反复“补了又被裁”的隐性死循环风险**：
  - 问题：插入 → 路网校正 → 顺延 → 裁剪 → 再补，轮次之间可能互相抵消
  - 修复：补时轮次以 `before/after` 对比判停（无提升即返回原列表），最多 3 轮；`fillDayGaps` 内部 `guard=12`、候选耗尽即 `return`；插入前先判断 `visitCount >= maxVisits` 转入延展分支
  - 验证：`二次节奏补时: 每日游览 X -> Y 分钟` 日志仅出现 1~3 次/次规划，规划耗时仍为 52~96s

---

## [1.11.0] - 2026-09-25

### 修复

- **替换景点后时间不按真实路程顺延**：
  - 问题：`POST /api/trips/{id}/replace` 把「灵隐寺」换成「雷峰塔」后，雷峰塔起点仍为 13:30，而上一活动 13:00 结束、真实路程 35 分钟，应为 13:35
  - 原因：`AlternativeService.replaceActivity()` 只调用 `recomputeAdjacentTravel()` 更新路程字段，未把 `travelDuration` 加到后续活动的 `scheduled_start` 上
  - 修复：新增 `resequenceDayByTravel(activities, activityIndex)`，替换后按天重排，`start_i ≥ end_{i-1} + travel_{i-1}`，并回写 `scheduled_start` / `scheduled_end`（存在 `startTime` / `endTime` 时同步）
  - 文件：`trip-service/.../service/AlternativeService.java`
  - 验证：日志 `替换后顺延: 1 雷峰塔 -> 13:35`；`e2e-distance.js` 输出 `RECALC_OK`

- **行程时间未反映真实路程时间**：
  - 问题：下一起点仅按 LLM 给的 `startTime` 排列，`start_i` 可早于 `end_{i-1} + travel_{i-1}`（实测 5 分钟违例）
  - 原因：`fixTimeOverlaps()` 只做排序与 21:00 规则，未把上一活动的 `travelTimeMin` 计入最早可开始时间
  - 修复：按天分组排序后推进，`earliest = prevEnd + max(0, prevTravel)`，`prevTravel` 取上一活动 `travelTimeMin`，只后推不前拉
  - 文件：`plan-service/.../agent/TripPlanningAgent.java` `fixTimeOverlaps()`

- **回退路径时间规则失效**：
  - 问题：LLM 未生成全部天数时走回退路径，时间与去重规则表现不一致
  - 原因：回退路径中 `fixTimeOverlaps` 排在清洗/去重之前，后续改写会覆盖已修正的时间
  - 修复：回退路径顺序改为主路径一致，`fixTimeOverlaps` 固定为**最后一步**
  - 同步修正：`replaceNonPlaceVisits` 挂在 `sanitizeActivityNames` 之后

- **行程结束时间越过 21:00**：
  - 问题：大理 4 日行程 day1 结束于 22:17（晚餐被推到 21:17-22:17）
  - 原因：原逻辑只截断非用餐活动，用餐仅做 `latest = 21:00 - min(dur,60)` 尝试，当 `latest < prevEnd` 时直接放行，导致整条链被推向深夜
  - 修复：`fixTimeOverlaps` 改为**迭代裁剪**——某活动结束晚于 21:00 时：先截断该活动（剩余 ≥15 分钟）；若是**用餐**被挤出 21:00，则剔除它前面最近的**非用餐**活动腾出时间保住正餐；仍装不下才剔除该活动。每轮必有进展（截断使 `end == 21:00`，或列表变短），循环必然终止
  - 验证：日志 `时间顺延裁剪超出 21:00 的活动: 1 个`；4 日行程各天均 ≤21:00

- **占位文本活动混入正式行程**：
  - 问题：行程中出现「自由活动」「市区漫步」「返回酒店」「待定景点」等活动，既不可执行也无法地理编码
  - 原因：LLM 在地点不足时用描述性文本兜底，后处理未清洗
  - 修复：新增 `replaceNonPlaceVisits()`，命中 `NON_PLACE_PHRASES`（返回酒店/返程/去机场/休息/自由活动/市区漫步/待定景点/`(n-m)` 后缀）的 visit 活动替换为候选池中未用真实地点，无候选则剔除；并在提示词中明令禁止
  - 验证：近期行程 0 占位

- **餐厅坐标被高德泛匹配带偏（18km 误差）**：
  - 问题：`晚餐·南京大牌档(杭州)` 地理编码为 `(120.031913, 30.242111)`，导致「雷峰塔→晚餐」算成 18.8km / 80min，实际应约 5km
  - 原因：`resolveNodeCoord()` 优先调高德 API，带 `(杭州)` 后缀的查询被泛匹配到错误地点；内置校准坐标表仅作为 API 失败后的兜底，永远不生效
  - 修复：`resolveNodeCoord()` 改为**内置餐厅坐标优先**（`lookupRestaurantCoord()` 命中即返回），并新增 `stripPlaceSuffix()` 去掉尾部城市消歧括号后再调 API
  - 验证：坐标变为 `(120.155, 30.251)`，路段 2.5km / 31min；日志 `地理编码命中内置坐标`

- **县城 POI 混入城市行程**：
  - 问题：大理行程中出现「宾川中心1号商业步行街」（距市中心约 25km 的县城地点）
  - 原因：POI 半径过滤阈值 35km 过大，县城也在半径内
  - 修复：`PoiSearchService.MAX_DISTANCE_KM` 35 → 20；同时限制 POI 名称长度 2~20 字符过滤噪声
  - 验证：大理行程地点全部落在市区及近郊（大理古城/喜洲/双廊/蝴蝶泉）

- **通用餐名跨天被误去重**：
  - 问题：`dedupeVisitActivities()` 按名称去重，导致次日的「午餐·XX」因同名被删除，出现「当天无午餐/无晚餐」
  - 原因：去重逻辑对用餐活动未区分「通用餐名」与「具体餐厅」
  - 修复：新增 `isGenericMealName(city, name)`，双方均为通用餐名（`isKnownRestaurant` 为 false、或命中 `isPlaceholderText`、以「美食」结尾、等于城市名+「美食」、等于 `FOOD_KEYWORDS` 单项）时 `continue` 不去重；具体餐厅名仍正常去重
  - 验证：4 日行程每天午餐、晚餐齐全

### 已知遗留（未修复）

- `InlinePlanningService`（trip-service 故障兜底）城市池未补 museum 类条目
- `RouteService` 偶发 `高德公交规划失败: Index 0 out of bounds for length 0`（空路线段解析，已有驾车兜底，不影响结果）
- `planning-worker`（8084）服务 DOWN，为既有遗留状态
- rawInput 描述天数与前端日期区间计算结果不一致时（如「玩两天」但日期跨 4 天），以日期区间为准，需与用户确认

---

## 常见问题排查指南

### 服务与端口

| 服务 | 端口 | 日志 |
|------|------|------|
| auth-service | 8081 | `auth-service/stdout.log` |
| trip-service | 8082 | `trip-service/stdout.log` |
| plan-service | 8083 | `plan-service/stdout.log` |
| planning-worker | 8084 | `planning-worker/stdout.log`（当前 DOWN） |
| notification-service | 8085 | `notification-service/stdout.log` |
| gateway | 8086 | `gateway/stdout.log` |

> 重启：`powershell -ExecutionPolicy Bypass -File D:\agent-trip-planner\restart-all.ps1`
> 构建：先 `Get-Process java | Stop-Process -Force`，再根目录 `mvn.cmd -q package -DskipTests`（存在 jar 锁时必须先停 Java）
> 编译检查：`mvn.cmd -q -pl plan-service -am compile -o`

### 环境

1. **MySQL**：宿主机 `127.0.0.1:3306`，库 `trip_planner`，账号 `root`；Docker `3307` 仅供 planning-worker
2. **Redis**：`127.0.0.1:6379`
3. **中文乱码**：确认 JVM 启动参数包含 `-Dfile.encoding=UTF-8`
4. **Kafka 报错**：可忽略，系统设计为不依赖 Kafka

### 行程数据

- 活动数据存放在 `trip_versions.activities`（非 `activities` 表）
- 关键字段：`poi_name`、`activity_type`、`scheduled_start`、`scheduled_end`、`duration_min`、`travel_duration_min`、`travel_distance_km`
- 查看某行程：`node D:\agent-trip-planner\showtrip.js <tripId>`
- 校验时间/餐次约束：`node D:\agent-trip-planner\check-time.js`（扫描近 2 小时行程版本，输出 `RESULT`/`FAILURES`）
- 多元化校验：`node D:\agent-trip-planner\e2e-diversity.js`（大理 4 日，校验类别数、餐次、时间约束、21:00）

### API

1. **401 未授权** → 检查 Token 是否过期
2. **403 禁止访问** → 检查用户权限
3. **500 服务器错误** → 查看对应服务 `stdout.log`
4. **E2E 走网关** → `http://localhost:8086`，测试账号 `admin@tripplanner.com` / `Admin@123456`
