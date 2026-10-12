# 已关闭的 Issue

本目录存放**已修复并验证通过**的 issue。

## 流转规则

1. 开发人员按 `PROMPT-QUEUE.md` 的顺序领取任务；
2. 修复完成并通过验收（见对应提示词的「验收标准 DoD」）后，把 `issues/open/ISSUE-XXX.md` 移动到本目录；
3. 移动时需在文件头补充：

```
| 状态 | **CLOSED**（已修复） |
| 修复人 | <姓名> |
| 修复日期 | YYYY-MM-DD |
| 实际改动 | <一句话摘要 + 关键 PR / commit> |
```

4. 同时把该 issue 从 `PROMPT-QUEUE.md` 的待投递列表中移除或标注为已完成；
5. 同步登记 `docs/CHANGELOG.md` / `docs/BUGFIX.md`。

## 关闭标准（缺一不可）

- [ ] 复现路径已无法重现，附验证证据
- [ ] 单元测试 / 集成测试覆盖该场景，`mvn -o test` 全绿
- [ ] 未引入回归（相关模块原有用例通过）
- [ ] 文档（API / CHANGELOG / BUGFIX）已同步
- [ ] 由测试人员复核签字，而非开发自测通过即关闭

---

## 已关闭列表

| 编号 | 优先级 | 模块 | 关闭日期 | 版本 | 验证 |
|------|--------|------|----------|------|------|
| [ISSUE-001](ISSUE-001.md) | P0 | gateway / common-module | 2026-10-08 | 1.38.1 | `mvn -o -pl gateway,common-module -am test` 26/26 通过 |
| [ISSUE-002](ISSUE-002.md) | P0 | auth-service | 2026-10-08 | 1.38.2 | `mvn -o -pl auth-service -am test` 19/19 通过（含修复前 3/3 失败取证） |
| [ISSUE-003](ISSUE-003.md) | P0 | notification-service | 2026-10-08 | 1.38.3 | `mvn -o -pl notification-service -am test` 17/17 通过；真实链路对照 修复前 3/6 + 3/7 → 修复后 6/6 + 7/7 |
| [ISSUE-004](ISSUE-004.md) | P0 | gateway | 2026-10-09 | 1.38.4 | `mvn -o -pl gateway -am test` 15/15 通过（新增 ActuatorSecurityTest 10 例）；网关对照 拓扑枚举 200 → 401/403/404、路由注入 201 → 401 |
| [ISSUE-005](ISSUE-005.md) | P0 | gateway | 2026-10-09 | 1.38.5 | `mvn -o -pl gateway -am test` 39/39 通过（新增 24 例）；真实压测对照 三档 429=0/0/0 → 240/219/168 |
| [ISSUE-006](ISSUE-006.md) | P0 | common-module / auth-service | 2026-10-09 | 1.38.6 | `mvn -o -pl common-module,trip-service -am test` 47 + 56 通过（新增 31 例）；真实服务对照 B 用户读 A 私有行程版本历史 200 泄露 → 403，属主与公开只读路径不变 |
| [ISSUE-007](ISSUE-007.md) | P0 | trip-service | 2026-10-09 | 1.38.7 | 新增 `AlternativeServiceOwnershipTest` 9/9；真实服务对照 B 用户读备选项/换景点 200 → 403、匿名 200 → 403，属主与公开只读路径不变 |
| [ISSUE-008](ISSUE-008.md) | P0 | trip-service | 2026-10-09 | 1.38.8 | 新增 `TripVersionServiceForkOwnershipTest` 6/6；真实服务对照 B fork 公开行程 403（误伤）→ 201 恢复，私有行程仍 403 |
| [ISSUE-009](ISSUE-009.md) | P0 | trip-service | 2026-10-09 | 1.38.9 | 新增 `AccessGuardsTest` 8/8 + `TripVersionServiceVisibilityTest` 7/7；真实服务回归 B 读他人版本历史 403、公开行程 200、属主回滚 201 |
| [ISSUE-010](ISSUE-010.md) | P0 | trip-service / gateway | 2026-10-09 | 1.38.10 | 新增 `InternalServiceAuthFilterTest` 6/6 + `InternalRouteDenyTest` 3/3；真实服务对照 无令牌读行程/建版 200 → 401、正确令牌 200 不变 |
| [ISSUE-011](ISSUE-011.md) | P0 | planning-worker / plan-service | 2026-10-09 | 1.38.11 | 新增 3 个测试类共 16/16（事件真的进 planning.events、REPLAN_* 类型、超时补偿）；本机无 Kafka，端到端不可测 |
| [ISSUE-012](ISSUE-012.md) | P0 | init-sql / docker-compose / CI | 2026-10-09 | 1.38.12 | 修复前真实复现 ERROR 1060（04 重复建列）+ ERROR 1252（SPATIAL INDEX 列可空）；修复后 `scripts/verify-init-sql.sh` 全新库回放 + 幂等复跑全通过，9 表建齐 |
| [ISSUE-013](ISSUE-013.md) | P0 | plan-service / init-sql | 2026-10-09 | 1.38.13 | 修复前旧列清单复现 ERROR 1054 Unknown column 'retry_count'；修复后 04 迁移在本机真实库补齐三列（NOT NULL）并跑通 MP insert+updateById；新增 7 例测试，plan-service 12/12 |
| [ISSUE-014](ISSUE-014.md) | P0 | planning-worker | 2026-10-09 | 1.38.14 | 新增 ItinerarySanitizerTest 11 例 + PlanningJobConsumerLlmFailureTest 3 例（success=false 走降级而非落空行程、21:00 约束、餐次保底、中文餐次匹配）；worker 20/20、common 61/61 |
| [ISSUE-015](ISSUE-015.md) | P0 | planning-worker | 2026-10-09 | 1.38.15 | 新增 PlanningJobConsumerMultiDayTest 4 例（3 天行程 → 0/1440/2940 分钟，换算回 ISO 落在第 3 天）+ sanitizer 2 例；worker 26/26、common 61/61 |
| [ISSUE-016](ISSUE-016.md) | P0 | planning-worker / trip-service | 2026-10-09 | 1.38.16 | 新增 18 例（Redis 守卫 9 / 消费者重投 5 / 版本幂等 4）；worker 40/40、common 61/61、trip-service 82/82；真实 MySQL 验证按 taskId 命中已有版本。本机无 Kafka/Redis，kill -9 端到端不可测 |
| [ISSUE-017](ISSUE-017.md) | P0 | frontend-new | 2026-10-09 | 1.38.17 | `npm run build`（vue-tsc + vite）通过；新增 `scripts/verify-planning-ws-unbind.mjs` 控制流模拟：修复前卸载后 5 个周期仍打后端 4 次 → 修复后 0 次；robocopy 同步 exit 3。无前端测试框架，非真实组件测试 |
| [ISSUE-018](ISSUE-018.md) | P1 | trip-service / init-sql | 2026-10-09 | 1.38.18 | 修复前同一组用例 3 例 2 失败 1 报错（`hasStatement` 为 false）；修复后 3/3 通过。全新库按 init-sql 建库后真实执行 3 行批量插入 + 按版本删除（created_at 自动填充、删除后 0 行）；新增 7 例（绑定 3 / fork 活动复制 3 / Mapper 绑定闸门 1）；trip-service 89/89、common 61/61 |
| [ISSUE-019](ISSUE-019.md) | P1 | trip-service | 2026-10-09 | 1.38.19 | 静态证据：修复前 `git grep validateShareAccess <HEAD>` 只有声明一行（无调用点）；新增 18 例（分享策略 13 / 访问入口委派 5，含过期 404、密码缺失或错误 401、格式异常 fail-closed、preferences 为 null 不崩）；trip-service 107/107、common 61/61 |
| [ISSUE-020](ISSUE-020.md) | P1 | plan-service / trip-service / planning-worker | 2026-10-10 | 1.38.20 | 修复前实跑复现：Controller 4 例「期望 false 实际 true」、空行程 3 例「expected failed but was completed」、信封解包 4 例（含 `activities` 恒缺失 NPE —— LLM 结果从未被消费者读到）；修复后新增 15 例全通过，trip-service 111/111、plan-service 124/124、planning-worker 45/45，并对 8083 做 HTTP 冒烟确认成功路径未被误判 |
| [ISSUE-021](ISSUE-021.md) | P1 | trip-service | 2026-10-10 | 1.38.21 | MySQL 临时库 `tp_iss021`（100 行 = 20 completed + 80 draft）实测：旧写法 `LIMIT 0,20` 后内存过滤只剩 4 行且 total 被写成 4（另 16 条不可达）；新写法 count=20、第 1 页 20 行、第 2 页 0 行。新增 11 例（service 6 + BoundSql 5）；trip-service 122/122，全仓库 test-compile 通过 |
| [ISSUE-022](ISSUE-022.md) | P1 | trip-service | 2026-10-10 | 1.38.22 | 修复前 Mockito 抓到传给 SQL 的真实参数是 `findPublicTrips(-2, 2147483647)` / `findByTripId(trip, -2, 2147483647)`（offset 溢出为负）；HTTP 冒烟（免登录 8082）：`page=3&size=2147483647` → 200 且 size 收敛到 100、`page=2000000&size=100` → 400 VALIDATION_ERROR。新增 16 例；trip-service 138/138 |
| [ISSUE-023](ISSUE-023.md) | P1 | trip-service | 2026-10-10 | 1.38.23 | 用真实 Spring 事务代理（`TransactionSynchronizationManager`）实测：修复前 `createTrip`/`triggerPlanning` 的 parseInput 处、以及列表 auth Feign 富化处**事务均活跃**，readTimeout 实测 300000ms；跑一次单测就在 `trip-service/` 留下 **8311 字节 agent-fallback-debug.txt**。修复后新增 11 例全通过，trip-service 149/149，真实启动（8082 + 本机 MySQL）健康检查 UP |
| [ISSUE-024](ISSUE-024.md) | P1 | auth-service | 2026-10-10 | 1.38.24 | 修复前反射兼容用例实测：连续 20 次错误密码仍返回 `INVALID_CREDENTIALS`，`recordFailure` / `assertNotLocked` 均 *Wanted but not invoked*。真实 HTTP 冒烟（8081 + 本机 MySQL/Redis）：第 1~5 次 401、第 6 次 **429 TOO_MANY_ATTEMPTS** `retryAfterSeconds=900`。新增 22 例；auth-service 41/41，全仓库 test-compile 通过；冒烟账号已从 `trip_planner.users` 清除 |
| [ISSUE-034](ISSUE-034.md) | P1 | frontend-new / gateway | 2026-10-12 | 1.38.34 | `fetchSharedTrip(pwd?: string)` 收了 `pwd` 却在函数体里从未使用，`submitPassword()` 同样调裸请求，`api/trip.ts` 的 `getSharedTrip(token)` 签名里根本没有密码参数 —— 密码保护 100% 不可用，**类型检查完全查不出来**（未使用参数只是 lint 警告）。比 issue 原文多两条：①状态码映射全错 —— 前端把 403 当「需要密码」，而后端 `TripShareService.validateShareAccess`（ISSUE-019）实际返回 401（需要密码/密码错误）与 404（链接无效/过期），于是密码链接首次加载被判成「行程不存在」，提交密码后又把 401/404/网络故障一律报成「密码错误」；②响应拦截器见到 401 就刷令牌，匿名访客被 `window.location.href='/login'` 直接弹走，连提示都看不到。修复：密码走 `X-Share-Password` 头（含非 Latin-1 字符时退回 query，因 Tomcat 按 ISO-8859-1 解析头）、401/404/403 按后端语义分流、拦截器用 `SHARE_URL_RE` 排除分享 401、网关 CORS 允许该头。新增 `scripts/verify-share-password.mjs` 14 项（4 项**真实执行** trip.ts 里 `sharePasswordTransport` 的源码文本，10 项契约断言）；反向验证：4 个源文件还原 HEAD 后 **0/14**，恢复后 14/14。`npm run build` 通过并 robocopy 同步。gateway 75（+1 CORS 用例），全仓 700 |
| [ISSUE-033](ISSUE-033.md) | P1 | planning-worker | 2026-10-12 | 1.38.33 | `tryTwoOpt` 取 `solution.getScheduled()` 的防御性拷贝后只反转副本、从不 `setScheduled`，**顺序改进 100% 丢失**（优化跑完和贪心结果一模一样）；紧接着的 `recomputeSchedule` 又直接 `act.setEarliestMin(...)` 改共享对象（浅拷贝里装的就是 solution 那批对象），把「试算顺序」的时刻贴回「原顺序」的活动，行程时间前后倒流。更隐蔽的是**两个错误互相掩盖**：`recomputeAndCheck` 拿的是被排定后的 `earliestMin` 当下界，反转必然把时间推过原排定结束时刻 → 可行性恒 false → 2-opt 连污染那一步都走不到，直接返回 false，所以只修「不写回」是**无效**的，必须先修时间窗。另外 `tryTwoOpt` / `tryRelocate` 只要「能换/能插」就返回 true，而目标函数只累加优先级权重、与顺序无关，改进恒为假 → 局部搜索空转 1000 次；模拟退火只等温度降到 0.1，与 `maxTimeSeconds=30` 脱节。修复：2-opt 挑在途时间下降最多的区段并写回、`recomputeSchedule` 改纯函数返回新对象、`Solution.baseWindow()` 快照原始时间窗、改进按总在途时间严格下降判定、局部搜索与退火共用 wall-clock 截止时间。新增 `HeuristicSolverTwoOptTest` 4 例（planning-worker 首次覆盖求解器）；反向验证：主代码还原 HEAD 后 `Tests run: 4, Failures: 3`（耗时 6892ms / 时间自洽 / 总在途三条全红），恢复后 4/4。worker 77，全仓 699 |
| [ISSUE-032](ISSUE-032.md) | P1 | planning-worker | 2026-10-12 | 1.38.32 | 修复前两处都在裸奔：`geocodeCache` / `matrixCache` 是两个永不驱逐的 `ConcurrentHashMap`（matrix 条目是 O(n²) 的距离矩阵，50 景点即 2500 个 double，长跑必然 OOM），而 matrix 的键是 `mode|city|ids`，ids 取自 `PlanningOrchestrator` 里 `pickStr(m, "id", UUID.randomUUID())` —— **每次规划都是新 UUID，命中率恒为 0**，等于一边无限涨一边一次都不命中；三个高德调用（geocode / matrix / route）与 `ResultPersistService` 的三处 `.block()` 全都没有 `.timeout()`，下游一挂就把 Kafka 消费线程永久吊住，越过 `max.poll.interval.ms`(600000) 触发反复 rebalance。修复：换 Caffeine（`maximumSize` + `maximumWeight` 按 size² 计权 + `expireAfterWrite`），键改为 `mode|city|坐标序列` 的 SHA-256（同一组景点换一批 id 也能命中），三处调用加 `.timeout()` 复用既有降级分支，超时/上限/TTL 全部走配置。反向验证：把键改回 id-based、去掉 `.timeout()` 后 2 例立刻变红且**在 15s 内失败而非挂死**。新增 7 例；worker 73，全仓 695（common 94 / auth 94 / trip 153 / plan 124 / worker 73 / notification 83 / gateway 74）|
| [ISSUE-031](ISSUE-031.md) | P1 | notification-service | 2026-10-12 | 1.38.31 | 修复前 `updateReadByIds` 的 UPDATE 只按 `id IN (...)` 更新，没有 `user_id` 条件 —— 读路径（`findByUserId` / `findUnreadByUserId` / `deleteOldNotifications`）全都带了属主条件，**唯独写路径漏了**，于是"读得到自己的、改得了所有人的"：任意登录用户在 `PUT /api/notifications/read` 里放他人通知 id 就能把别人的告警静默置为已读。另 `/api/ws-test/**` 落到 `anyRequest().authenticated()`，其中 `/broadcast` 可向 `/topic/system` 广播伪造公告、`/kickout` 可踢掉任意用户会话。修复：UPDATE 加 `AND user_id = #{userId}` 且 userId 置于首参（漏传编译不过）、Service 透传并返回更新条数、未命中 id 静默忽略只记 warn（返回 403/404 会变成 id 存在性探测器）、`/api/ws-test/**` 收口 `hasRole("ADMIN")` 且控制器方法入口再判一次、整类加 `@ConditionalOnProperty(ws.test.enabled)` 默认不注册。附带修掉一处 NPE：`@AuthenticationPrincipal UserDetails` 与网关实际身份 `JwtAuthenticationToken` 类型不匹配，Spring 注入 null 后 `getUsername()` 直接 NPE，这些端点原本一直是 500。新增 18 例；SQL 契约测试已反向验证（删掉属主条件立刻变红）；notification 83 |
| [ISSUE-030](ISSUE-030.md) | P1 | notification-service / planning-worker / common-module / trip-service | 2026-10-12 | 1.38.30 | 修复前这条链路上断着四处，issue 原文只点出两处：`ProgressEventListener` 实现了 MessageListener 却从未挂到任何 RedisMessageListenerContainer（onMessage 一次没跑过）；发布体里根本没有 userId（100% 走进 null 分支丢弃）；`registerSession` 全仓无调用点，在线表恒空；`enableSimpleBroker("/queue","/topic","/user")` 把用户目标前缀也注册成了 broker 前缀 —— 订阅落在 `/user/queue/progress`、推送发往 `/queue/progress-user{sessionId}`，消息全部进空订阅，**不抛异常、不写日志**，连接正常、用户在线，客户端就是一条都收不到（服务端日志反而一路 "Processing MESSAGE"，极具迷惑性）。修复：新增 `RedisProgressListenerConfig` 挂载监听器、`WebSocketSessionLifecycleListener` 在 Connect/Disconnect 上登记注销、common `PlanningTaskKeys` 统一 userId 字段与 taskId→userId 映射键、trip-service 下发任务时写入归属用户、握手 handler 以验签 userId 作为 Principal、并从 enableSimpleBroker 中移除 `/user`。兜底映射只能由推送侧写：planning-worker 用 Redis db 3、notification-service 用 db 4，发布方写的看不到。端到端冒烟（真实 Redis + 真实 STOMP 客户端走生产 SockJS 端点）：客户端收到含 taskId 与 userId 的推送；缺 userId 时一条都收不到。common 94、auth 94、gateway 74、notification 65、trip 153、plan 124、worker 66 |
| [ISSUE-029](ISSUE-029.md) | P1 | planning-worker / notification-service / common-module | 2026-10-11 | 1.38.29 | 修复前容器从未 setCommonErrorHandler：可重试异常无限重投（毒丸消息堵死分区），其余被 ack 丢弃（无告警无留痕）；判定依据是异常消息里有没有 timeout/connection/unavailable 三个关键字 —— "Read timed out" 这种真·抖动反而被丢。修复：common-module 新增 `KafkaDlqTopics`（`.DLT`）、`KafkaRetryBackOff`（3 次 × 1s/2s/4s）、`MessageRetryClassifier` + `NonRetryableMessageException`；planning-worker 容器装 DefaultErrorHandler + DeadLetterPublishingRecoverer；notification-service 只声明唯一的 CommonErrorHandler bean（Boot 自动装配）+ 补生产者；三个消费端失败分支改为原样抛出。真实 broker 冒烟（EmbeddedKafka）：不可重试 1 次投递即进 DLQ、可重试共 4 次投递后进 DLQ。新增 34 例；common 89、auth 94、gateway 74、notification 36、trip 149、plan 124、worker 60 |
| [ISSUE-028](ISSUE-028.md) | P1 | auth-service / gateway / notification-service / common-module | 2026-10-10 | 1.38.28 | 修复前取证（2 例）：复刻 updatePassword 全部动作后，另一台设备的 access token `validateToken` 仍为 true，令牌里也没有任何代次声明。修复：引入用户级「令牌代次」——common-module 增 `auth:user:token-ver:{userId}` 键与 `tver` 声明契约；auth-service `UserTokenVersionService` 签发时写入、校验时比对、改密时自增；gateway 解码器与 notification WS 握手同步查询。读取 fail-open、自增 fail-closed、只判落后不判超前。真实冒烟（本机 MySQL + Redis 启动 auth-service）：A/B 双设备登录 → 改密 → `/api/auth/me` **A 401（jti 名单）、B 401（代次落后）**，改密前均 200，新密码登录 200、旧密码 401。新增 20 例；common 79、auth 94、gateway 74、notification 27、trip 149、plan 124、worker 45 |
| [ISSUE-027](ISSUE-027.md) | P1 | gateway | 2026-10-10 | 1.38.27 | 修复前取证（代码还原 HEAD，4 例）：evil.com 预检 200 且 `ACAO: http://evil.com` + `Allow-Credentials: true` + `Allow-Headers: *`；匿名路径 GET 同样反射；无 Origin 回写 `ACAO: null`；`/actuator/metrics`（需 ROLE_ADMIN）预检 200 + 反射。修复后：删除手写 corsWebFilter，改由 CorsPolicyConfig 提供 CorsConfigurationSource、`ServerHttpSecurity.cors()` 挂到安全链最前面；白名单 `gateway.cors.allowed-origins` 默认空、含 `*` 直接启动失败；Allow-Headers 收敛为 6 个实际使用的头；移除 `OPTIONS /** → permitAll`。真实冒烟：evil 预检 **403** 无 CORS 头、白名单预检 **200** 且回写精确值、`/actuator/metrics` 预检 **403**、无 Origin 无 ACAO。新增 19 例；gateway 70/70、common 77/77、auth 79/79、trip 149/149、plan 124/124、worker 45/45、notification 21/21 |
| [ISSUE-026](ISSUE-026.md) | P1 | auth-service / gateway / notification-service / common-module | 2026-10-10 | 1.38.26 | 修复前取证（主代码还原到 HEAD，8 例）：logout 的 `verifyNoMoreInteractions` 证明 access token 零处理、refresh 响应 `refreshToken` 与请求值完全相同、同一张 refresh token 连用 5 次次次成功、反查走 `KEYS refresh_token:*:device`。真实冒烟（本机 MySQL + Redis）：登出前 `/api/auth/me` 200 → 登出后 **401**；refresh 返回新 token 与旧的不同，旧 token 再刷新 **401 REFRESH_TOKEN_REPLAY**。新增 41 例；common 77/77、auth 79/79、notification 21/21、gateway 51/51，连带 trip 149/149、plan 124/124、worker 45/45 |
| [ISSUE-025](ISSUE-025.md) | P1 | gateway / auth-service / notification-service | 2026-10-10 | 1.38.25 | 修复前四处主代码还原到 HEAD 后实测：uat 环境签发的令牌在 gateway / auth / notification 三处**全部照收**（`nothing was thrown`），且签发端 `aud` 为 `null`。修复后新增 19 例；common 71/71、auth 45/45、gateway 19/19、notification 45/45，连带 trip 149/149、plan 124/124、worker 45/45 |
