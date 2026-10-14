# 开发提示词投递顺序

> 按 P0 → P1 → P2，同优先级按编号。**一次只投递一个**，开发完成并验证后再投下一个，避免堵塞。

| 顺序 | 编号 | 优先级 | 模块 | 标题 | 提示词 |
|------|------|--------|------|------|--------|
| 1 | ISSUE-001 | P0 | gateway / common-module | 网关身份头注入链：客户端 X-User-Id 未清洗 + 自身不验签，可冒充任意用户 | [已完成](../closed/ISSUE-001.md) |
| 2 | ISSUE-002 | P0 | auth-service | auth-service 自身 JWT 校验完全不验签，任意伪造令牌可接管任意账号 | [已完成](../closed/ISSUE-002.md) |
| 3 | ISSUE-003 | P0 | notification-service | WebSocket 握手不验签 + Origin 通配 + 订阅零鉴权，可订阅他人推送频道 | [已完成](../closed/ISSUE-003.md) |
| 4 | ISSUE-004 | P0 | gateway | 网关 Actuator 完全开放，可枚举内部拓扑并动态注入恶意路由 | [已完成](../closed/ISSUE-004.md) |
| 5 | ISSUE-005 | P0 | gateway | 限流体系从未挂载，RedisRateLimiter 与 KeyResolver 全部是死代码 | [已完成](../closed/ISSUE-005.md) |
| 6 | ISSUE-006 | P0 | common-module / auth-service | 权限注解无切面消费 + 资源权限评估恒放行，RBAC 名存实亡 | [已完成](../closed/ISSUE-006.md) |
| 7 | ISSUE-007 | P0 | trip-service | 换景点 / 备选景点接口零属主校验，任意用户可改写他人行程 | [已完成](../closed/ISSUE-007.md) |
| 8 | ISSUE-008 | P0 | trip-service | forkFromVersion 缺属主校验，任意用户可复制他人私有行程全部内容 | [已完成](../closed/ISSUE-008.md) |
| 9 | ISSUE-009 | P0 | trip-service | 版本历史 / 版本详情接口无属主校验，可读取他人行程全部版本内容 | [已完成](../closed/ISSUE-009.md) |
| 10 | ISSUE-010 | P0 | trip-service | /api/internal/** 全放行且 InternalController 无任何鉴权 | [已完成](../closed/ISSUE-010.md) |
| 11 | ISSUE-011 | P0 | planning-worker | 规划完成/失败事件只打日志从不发 Kafka，任务永久卡在 RUNNING | [已完成](../closed/ISSUE-011.md) |
| 12 | ISSUE-012 | P0 | init-sql / docker-compose | init-sql 04 迁移与 01_schema 直接冲突，全新环境数据库初始化必然失败 | [已完成](../closed/ISSUE-012.md) |
| 13 | ISSUE-013 | P0 | plan-service / init-sql | planning_tasks 表缺 updated_at / retry_count / version 三列，任务状态更新必然 SQL 报错 | [已完成](../closed/ISSUE-013.md) |
| 14 | ISSUE-014 | P0 | planning-worker | LLM 规划结果零校验直接落库：空行程 / 超 21:00 / 无餐次 全部标记成功 | [已完成](../closed/ISSUE-014.md) |
| 15 | ISSUE-015 | P0 | planning-worker | 多天行程时间全部塌缩到第 1 天，第 2 天起为空 | [已完成](../closed/ISSUE-015.md) |
| 16 | ~~ISSUE-016~~ | P0 | planning-worker / trip-service | Kafka 重复消费无幂等，同一任务产生多份行程版本 | ✅ 已修复 1.38.16（[归档](../closed/ISSUE-016.md)） |
| 17 | ~~ISSUE-017~~ | P0 | frontend-new | PlanningPage WebSocket onclose 未解绑，组件卸载后产生永不停止的 2 秒轮询 | ✅ 已修复 1.38.17（[归档](../closed/ISSUE-017.md)） |
| 18 | ~~ISSUE-018~~ | P1 | trip-service / init-sql | ActivityRepository.insertBatch / deleteByVersionId 无 SQL 绑定，分支行程接口必现 500 | ✅ 已修复 1.38.18（[归档](../closed/ISSUE-018.md)） |
| 19 | ~~ISSUE-019~~ | P1 | trip-service | 分享链接的过期时间与访问密码从未生效 | ✅ 已修复 1.38.19（[归档](../closed/ISSUE-019.md)） |
| 20 | ~~ISSUE-020~~ | P1 | plan-service / trip-service | plan-service 规划彻底失败时，行程仍被标记为 completed（空行程） | ✅ 已修复 1.38.20（[归档](../closed/ISSUE-020.md)） |
| 21 | ~~ISSUE-021~~ | P1 | trip-service | listTrips 的 status 过滤在分页之后做内存过滤，分页错乱且总数错误 | ✅ 已修复 1.38.21（[归档](../closed/ISSUE-021.md)） |
| 22 | ~~ISSUE-022~~ | P1 | trip-service | 分页 size 无上限且 offset 存在整数溢出，免登录接口可触发 OOM | ✅ 已修复 1.38.22（[归档](../closed/ISSUE-022.md)） |
| 23 | ~~ISSUE-023~~ | P1 | trip-service | @Transactional 内做两次同步 LLM 远程调用，长事务占满连接 | ✅ 已修复 1.38.23（[归档](../closed/ISSUE-023.md)） |
| 24 | ~~ISSUE-024~~ | P1 | auth-service | ~~登录失败无限流、无失败计数、无账号锁定，可无门槛密码爆破~~ → **已修复 1.38.24** | [归档](../closed/ISSUE-024.md) |
| 25 | ~~ISSUE-025~~ | P1 | gateway / auth-service | ~~JWT 未校验 iss / aud，issuer 配置形同虚设~~ → **已修复 1.38.25** | [归档](../closed/ISSUE-025.md) |
| 26 | ~~ISSUE-026~~ | P1 | auth-service | ~~登出后 access token 仍有效 + refresh token 不轮换，泄露后 30 天内无限可用~~ → **已修复 1.38.26** | [归档](../closed/ISSUE-026.md) |
| 27 | ~~ISSUE-027~~ | P1 | gateway | ~~CORS 反射任意 Origin 且允许携带凭证，等同关闭同源策略~~ → **已修复 1.38.27** | [归档](../closed/ISSUE-027.md) |
| 28 | ~~ISSUE-028~~ | P1 | auth-service | ~~修改密码不撤销其他会话，会话固化（revokeRefreshToken("", null) 是 no-op）~~ → **已修复 1.38.28**（改调 revokeAllRefreshTokens + 用户级令牌代次） | [归档](../closed/ISSUE-028.md) |
| 29 | ~~ISSUE-029~~ | P1 | planning-worker / notification-service / common-module | ~~Kafka 无死信队列、无重试上限，非网络异常被静默 ack 丢弃~~ → **已修复 1.38.29**（DefaultErrorHandler + DLQ `<topic>.DLT`，重试上限 3 次 × 指数退避） | [归档](../closed/ISSUE-029.md) |
| 30 | ~~ISSUE-030~~ | P1 | notification-service / planning-worker / common-module / trip-service | ~~WebSocket 推送链路整体不可用：会话从不注册 + 进度消息无 userId~~ → **已修复 1.38.30**（监听器挂载 + userId 全链路 + 会话生命周期 + 去掉 `/user` broker 前缀） | [归档](../closed/ISSUE-030.md) |
| 31 | ~~ISSUE-031~~ | P1 | notification-service | ~~通知 markAsRead 存在 IDOR，任意用户可将他人通知置为已读~~ → **已修复 1.38.31**（UPDATE 加 user_id 属主条件 + /api/ws-test/** 收口 ADMIN 且默认不注册） | [归档](../closed/ISSUE-031.md) |
| 32 | ~~ISSUE-032~~ | P1 | planning-worker | ~~GeocodeClient 无界缓存 + 高德调用无超时，worker 存在 OOM 与线程挂起风险~~ → **已修复 1.38.32**（Caffeine 有界缓存 + 坐标/城市/出行方式的等价类键 + 三处 `.timeout()` 收口） | [归档](../closed/ISSUE-032.md) |
| 33 | ~~ISSUE-033~~ | P1 | planning-worker | ~~HeuristicSolver 2-opt 操作的是副本，优化结果全部丢失且时间被污染~~ → **已修复 1.38.33**（2-opt 写回 + 重算改纯函数 + 原始时间窗快照 + 改进按在途时间判定 + wall-clock 预算） | [归档](../closed/ISSUE-033.md) |
| 34 | ~~ISSUE-034~~ | P1 | frontend-new | ~~SharePage 密码分享永远无法解锁（密码根本没传给后端）~~ → **已修复 1.38.34**（密码经 X-Share-Password 头下发 + 401/404 分流 + 分享 401 不触发令牌刷新） | [归档](../closed/ISSUE-034.md) |
| 35 | ~~ISSUE-035~~ | P1 | frontend-new | ~~行程拖拽排序三宗罪：不落库 / setData 缺失导致移错对象 / 天号 NaN 导致活动翻倍~~ → **已修复 1.38.35**（saveActivities 落库 + dragFromIndex 取真实下标 + dayNumberOf 统一天号口径 + seq 全局重编 + 天内排序改 seq 主键） | [归档](../closed/ISSUE-035.md) |
| 36 | ~~ISSUE-036~~ | P1 | frontend-new | ~~通知面板『查看全部』跳转到不存在的路由，且全站无 404 兜底~~ → **已修复 1.38.36**（新增 NotificationPage + /notifications 路由、NotFoundPage + catch-all 兜底、跳转改按路由名、侧边栏 /trips/new 与 /trips 两个坏入口一并修掉） | [归档](../closed/ISSUE-036.md) |
| 37 | ~~ISSUE-037~~ | P1 | init-sql | ~~init-sql 与实体双向漂移：缺 notifications / geocode_cache 表，多表缺 version 列~~ → **已修复 1.38.37**（补 notifications / geocode_cache DDL、补 users/trips/trip_versions 的 version BIGINT、三个几何列统一 VARCHAR(100)、04 migration 新增 tp_ensure_column / tp_convert_point_to_latlng、新增全实体与脚本静态对账守卫） | [归档](../closed/ISSUE-037.md) |
| 38 | ~~ISSUE-038~~ | P1 | docker-compose.yml | ~~docker-compose 对外暴露无认证中间件，容器以 root 运行并挂载 docker.sock~~ → **已修复 1.38.38**（所有端口改绑 127.0.0.1、redis 加 --requirepass 且口令走环境变量、jaeger 移除 user: root、vector 挂 docker.sock 改为 observability profile 默认不启动、MySQL 健康检查去掉明文口令；并连带修掉 6 个服务 spring.redis.* 前缀失效的问题） | [归档](../closed/ISSUE-038.md) |
| 39 | ~~ISSUE-039~~ | P1 | pom.xml | ~~Spring Boot BOM 与显式覆盖版本混装两个大版本线，且 3.1.x 已 EOL~~ → **已修复 1.38.39**（Boot 3.1.5→3.5.16 + Cloud 2022.0.5→2025.0.3、删掉全部 BOM 覆盖属性与 lettuce/kafka 孤儿 pin、spring-boot-maven-plugin 显式对齐（此前按 LATEST 解析到 4.x）、Nimbus pin 对齐 Security 6.5.11 的 9.37.4、springdoc 收敛到父 POM 2.8.17、新增 security-scan profile；代码仅网关 HttpRequest#getMethodValue() 一处需改） | [归档](../closed/ISSUE-039.md) |
| 40 | ~~ISSUE-040~~ | P1 | start-all.ps1 | ~~start-all.ps1 把 API 密钥放在 JVM 命令行参数，本地任意用户可读明文~~ → **已修复 1.38.40**（三处 -D 密钥参数删除，改走进程环境变量由子进程继承；智谱 Key 只注入 plan-service 的启动窗口、用完即撤；主流程收敛为单一出口保证还原；白名单补齐 AMAP_API_SECRET/BAIDU_*/LLM_API_KEY 四个漏配的密钥并做 ZHIPU↔LLM 双向补齐。附带修掉"ZHIPU_API_KEY 注入后从不清理"的残留泄漏） | [归档](../closed/ISSUE-040.md) |
| 41 | ~~ISSUE-041~~ | P1 | start-all.ps1 | ~~健康检查存在假就绪，数据库仅查端口监听就启动全部服务~~ → **已修复 1.38.41**（就绪判定只认 /actuator/health 且必须解析 status=UP，不再回退到被 SPA fallback 恒 200 的 /；MySQL 改为真连 SELECT 1 + 校验库表、口令走 MYSQL_PWD 不进命令行，未就绪即中止启动；启动按 auth→trip/plan→worker/notification→gateway 分层并每层等到真 UP；旧日志按时间戳归档到 logs\archive\ 而非删除。附带修掉三处：端口被别的进程占用也被判 UP、Redis 只看端口、ISSUE-040 守卫会扫注释里的 exit 0） | [归档](../closed/ISSUE-041.md) |
| 42 | ~~ISSUE-042~~ | P1 | frontend-new | ~~TripMap 大行程下串行 POI 补全 + N-1 次路径规划，界面卡死并打爆后端~~ → **已修复 1.38.42**（POI 补全改按查询名聚合 + 有界缓存 + `mapWithConcurrency` 并发 3，新增 `searchPoiCoord` 带 8s 超时兜底防回调永不触发挂死；路径规划按 `routeSegmentKey` 去重 + 段缓存 + 并发 3；watcher 去 `deep:true` 改指纹比对 + 300ms 防抖 + 卸载取消；新增纯函数模块 `utils/mapPerf.ts` 与 27 项守卫脚本 `scripts/verify-tripmap-throttle.mjs`。反向验证 10 项契约全红 → 恢复 27/27 全绿） | [归档](../closed/ISSUE-042.md) |
| 43 | ~~ISSUE-043~~ | P2 | trip-service | ~~行程列表 N+1 查询，每条行程额外查一次版本~~ → **已修复 1.38.43**（`loadCurrentVersions` 一次 `where id in (...)` 批量取回 + 内存映射，`listTrips`/`listPublicTrips` 各只查 1 次；批量查询显式 `select(id,stats,activities)`；活动数优先取 `stats.totalActivities`、超 512KB 跳过解析；**关键：用 `QueryWrapper` 列名常量而非 `LambdaQueryWrapper` 方法引用** —— 后者依赖 Spring 初始化的 lambda 缓存，拿不到时抛 `can not find lambda cache` 被 fail-open catch 静默吞掉、悄悄退回 N+1。附带修掉：详情路径同一版本查两次、`Map.of().get(null)` 让草稿行程列表 500、空白 versionId 也查库。新增 12 项守卫，反向验证 9/12 变红 → 恢复 12/12 全绿；全仓 756 全绿） | [归档](../closed/ISSUE-043.md) |
| 44 | ISSUE-044 | P2 | trip-service | 内联回退规划天数少算一天，且存在一行恒等的死分支 | **已关闭 1.38.44** |
| 45 | ISSUE-045 | P2 | plan-service | 高德路线/地理编码解析在异常响应下 NPE，且 GeocodeCacheRepository 存在 ${} 注入点 | **已关闭 1.38.45** |
| 46 | ~~ISSUE-046~~ | P2 | planning-worker | ~~落库活动时长可为负，且被剔除的活动仍以 0 时长写入~~ → **已修复 1.38.46**（`resolveDurationMin` 时长下限 + `isPersistable` 剔除活动不落库 + `buildStats` 同口径 + `parseTimeToMinutes` 改返回 `Integer`，缺 endTime 按 durationMin 补齐；新增 22 项守卫，反向验证 14 项变红） | [归档](../closed/ISSUE-046.md) |
| 47 | ~~ISSUE-047~~ | P2 | frontend-new | ~~令牌明文存 localStorage，401 兜底用整页硬跳转~~ → **已修复 1.38.47**（新增 `utils/tokenStorage.ts`：access 落 sessionStorage、refresh 仅内存，Storage 不可用时降级；`migrateLegacyTokens` 擦除旧 localStorage 令牌；新增 `utils/authRedirect.ts` 让 401 改走带 redirect 的 `router.push` 并做并发去重；AuthPage 回跳拒绝协议相对/站外地址。新增 20 项守卫，反向验证 10 项契约全红） | [归档](../closed/ISSUE-047.md) |
| 48 | ~~ISSUE-048~~ | P2 | frontend-new | ~~TripForm 无日期范围与标题校验，可提交结束早于开始的空标题行程~~ → **已修复 1.38.48**（新增 `utils/tripValidation.ts`：`validateTripDateRange` 严格递增 + 手写日期解析回读防溢出 + 日历日口径；`buildTripTitle` 四级兜底；`MAX_PLANNING_DAYS/MAX_TITLE_LENGTH` 与后端对账；TripForm 加 `:min`、行内提示与 toast，并拆分 `canSaveDraft` 让草稿不受 60 天限制；顺带把 TripCard 的 `Math.ceil(时长/24h)+1` 换成同一口径。新增 25 项守卫，反向验证 A 组件还原 8 项红、B 语义退化 9 项红） | [归档](../closed/ISSUE-048.md) |
| 49 | ~~ISSUE-049~~ | P2 | frontend-new | ~~深色模式用组件本地 ref，与 store 不同步且不持久化~~ → **已修复 1.38.49**（新增 `utils/themeManager.ts` 收口「读存储 / 跟系统 / 落 DOM」三件事，`toggle` 改幂等两参形式，Storage 与 matchMedia 异常静默降级；AppNavbar 删掉本地 ref 改读 `appStore.darkMode`；store 初值改 `resolveInitialTheme()` 消除首帧闪白，`initTheme` 幂等化，新增 `setTheme` 让 ProfilePage 从「比较 + toggle」改为按值直设。新增 19 项守卫，反向验证 A 三文件还原红 7 项、B 语义退化红 4 项） | [归档](../closed/ISSUE-049.md) |
| 50 | ~~ISSUE-050~~ | P2 | frontend-new | ~~ExplorePage 与 SwapPanel 的防抖定时器未在卸载时清除~~ → **已修复 1.38.50**（新增 `utils/taskScope.ts` 把「延时 + 异步」收进一个作用域，卸载时一次性作废；`run` 让结果只在存活时回写、已释放则连请求都不发；六个文件接入；顺带清扫另外四处同源裸定时器，其中 `NotificationPanel` 的延时挂监听与 `onUnmounted` 存在竞态、会把监听器永久留在 document 上。新增 25 项守卫，反向验证 A 组件还原红 10 项、B 语义退化红 6 项） | [归档](../closed/ISSUE-050.md) |
| 51 | ~~ISSUE-051~~ | P2 | frontend-new | ~~通知未读数只在挂载时取一次，且列表非空后永不再刷新~~ → **已修复 1.38.51**（新增 `utils/notificationRefresh.ts`：轮询器 `createUnreadPoller` 每轮自排下一轮、后台标签页跳过当次但链条不断、失败后继续、`stop()` 后连已排好的一轮都不执行；`shouldRefresh` 把「没时间戳」一律判为要刷 —— 这正是旧代码只能用「列表是否为空」当代跑指标的根因。NotificationBell 改为读 store，挂载 + 30s 轮询 + 路由变化 + 标签页重新可见 + 每次开面板五个时机都会取一次，定时器挂 taskScope；store 加 `lastListFetchAt`（仅成功后写）/ `refreshList` 2s 节流，已读后回服务端对账。新增 25 项守卫，反向验证 A 两文件还原红 11 项、B 语义退化红 6 项） | [归档](../closed/ISSUE-051.md) |
| 52 | ~~ISSUE-052~~ | P2 | frontend-new | ~~PlanningPage 已完成态承诺『3 秒后自动跳转』但该分支没有定时器~~ → **已修复 1.38.52**（新增 `utils/autoRedirect.ts` 把「倒计时 → 跳转」收成一个对象，剩余秒数回传给模板，因此文案秒数与真的跳转不可能再对不上；PlanningPage 新增进完成态的唯一入口 `markCompleted()`，三条完成路径全部改走它 —— 原先「行程本就已完成」与「已完成任务」两条分支只设状态就 return、漏排定时器；失败分支补 `stopMonitoring()` 与错误文案；模板改条件渲染并真实递减 3→2→1。新增 19 项守卫，反向验证 A 还原页面红 8 项、B 语义退化红 7 项） | [归档](../closed/ISSUE-052.md) |
| 53 | ~~ISSUE-053~~ | P2 | init-sql | ~~测试数据使用伪 BCrypt 哈希，演示账号实际无法登录~~ → **已修复 1.38.53**（三个哈希换成 `BCryptPasswordEncoder(10)` 真值、各自独立加盐，逐条 `matches("Test@123")` 验过；口令明文从 SQL 注释删除，只留在新增的 `init-sql/README.md`；文件移到 `init-sql/manual/03_test_data.sql` —— MySQL 镜像只执行 `docker-entrypoint-initdb.d/*` 这一层，子目录被忽略，演示数据不再随建库自动灌入；新增 `scripts/demo-password-hash.java` 供重新生成；`verify-init-sql.sh` 漂移库基线与仓库 README 的路径同步。新增 `auth-service` 的 `DemoAccountPasswordTest` 10 项，反向验证 A 旧文件还原回自动层红 3 项、B 语义退化红 3 项） | [归档](../closed/ISSUE-053.md) |
| 54 | ISSUE-054 | P2 | init-sql / 配置 | 软删除配置与实现不一致，索引脚本不可重入且存在重复索引 | [打开](prompts/ISSUE-054.md) |
| 55 | ISSUE-055 | P2 | 构建 | maven-wrapper.jar 未入库，无系统 Maven 的全新克隆环境构建失败 | [打开](prompts/ISSUE-055.md) |
| 56 | ISSUE-056 | P2 | gateway | Client IP 完全取自客户端可控头，导致审计日志投毒与限流可绕过 | [打开](prompts/ISSUE-056.md) |
| 57 | ISSUE-057 | P1 | plan-service | PlanEventConsumer 同类缺陷：catch 吞异常 + 无重试上限 + 无死信，null 消息体直接 NPE | [打开](open/ISSUE-057.md) |
| 58 | ISSUE-058 | P2 | gateway | ActuatorSecurityTest 的 health 端点用例依赖真实下游，WebTestClient 默认 5s 超时下必然偶发失败，污染全仓回归结果 | [打开](open/ISSUE-058.md) |
