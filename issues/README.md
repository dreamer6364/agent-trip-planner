# TripForge Issue 清单（Open）

> 由测试人员在 2026-10-08 全量审查后登记。优先级：P0 致命 / P1 严重 / P2 一般。
>
> **2026-10-15 更新：ISSUE-001 ~ 058 全部关闭，`issues/open/` 已清空。** 本清单保留全量
> 编号索引（指向 `closed/`），新增 issue 继续按同一格式追加。

| 编号 | 优先级 | 模块 | 标题 |
|------|--------|------|------|
| [ISSUE-001](closed/ISSUE-001.md) | P0 | gateway / common-module | 网关身份头注入链：客户端 X-User-Id 未清洗 + 自身不验签，可冒充任意用户（**已关闭**，1.38.1） |
| [ISSUE-002](closed/ISSUE-002.md) | P0 | auth-service | auth-service 自身 JWT 校验完全不验签，任意伪造令牌可接管任意账号（**已关闭**，1.38.2） |
| [ISSUE-003](closed/ISSUE-003.md) | P0 | notification-service | WebSocket 握手不验签 + Origin 通配 + 订阅零鉴权，可订阅他人推送频道 |
| [ISSUE-004](closed/ISSUE-004.md) | P0 | gateway | 网关 Actuator 完全开放，可枚举内部拓扑并动态注入恶意路由 |
| [ISSUE-005](closed/ISSUE-005.md) | P0 | gateway | 限流体系从未挂载，RedisRateLimiter 与 KeyResolver 全部是死代码 |
| [ISSUE-006](closed/ISSUE-006.md) | P0 | common-module / auth-service | 权限注解无切面消费 + 资源权限评估恒放行，RBAC 名存实亡 |
| [ISSUE-007](closed/ISSUE-007.md) | P0 | trip-service | 换景点 / 备选景点接口零属主校验，任意用户可改写他人行程 |
| [ISSUE-008](closed/ISSUE-008.md) | P0 | trip-service | forkFromVersion 缺属主校验，任意用户可复制他人私有行程全部内容 |
| [ISSUE-009](closed/ISSUE-009.md) | P0 | trip-service | 版本历史 / 版本详情接口无属主校验，可读取他人行程全部版本内容 |
| [ISSUE-010](closed/ISSUE-010.md) | P0 | trip-service | /api/internal/** 全放行且 InternalController 无任何鉴权 |
| [ISSUE-011](closed/ISSUE-011.md) | P0 | planning-worker | 规划完成/失败事件只打日志从不发 Kafka，任务永久卡在 RUNNING |
| [ISSUE-012](closed/ISSUE-012.md) | P0 | init-sql / docker-compose | init-sql 04 迁移与 01_schema 直接冲突，全新环境数据库初始化必然失败 |
| [ISSUE-013](closed/ISSUE-013.md) | P0 | plan-service / init-sql | planning_tasks 表缺 updated_at / retry_count / version 三列，任务状态更新必然 SQL 报错 |
| [ISSUE-014](closed/ISSUE-014.md) | P0 | planning-worker | LLM 规划结果零校验直接落库：空行程 / 超 21:00 / 无餐次 全部标记成功 |
| [ISSUE-015](closed/ISSUE-015.md) | P0 | planning-worker | 多天行程时间全部塌缩到第 1 天，第 2 天起为空 |
| [ISSUE-016](closed/ISSUE-016.md) | P0 | planning-worker | Kafka 重复消费无幂等，同一任务产生多份行程版本 |
| [ISSUE-017](closed/ISSUE-017.md) | P0 | frontend-new | PlanningPage WebSocket onclose 未解绑，组件卸载后产生永不停止的 2 秒轮询 |
| [ISSUE-018](closed/ISSUE-018.md) | P1 | trip-service | ActivityRepository.insertBatch / deleteByVersionId 无 SQL 绑定，分支行程接口必现 500 |
| [ISSUE-019](closed/ISSUE-019.md) | P1 | trip-service | 分享链接的过期时间与访问密码从未生效 |
| [ISSUE-020](closed/ISSUE-020.md) | P1 | plan-service / trip-service | plan-service 规划彻底失败时，行程仍被标记为 completed（空行程） |
| [ISSUE-021](closed/ISSUE-021.md) | P1 | trip-service | listTrips 的 status 过滤在分页之后做内存过滤，分页错乱且总数错误 |
| [ISSUE-022](closed/ISSUE-022.md) | P1 | trip-service | 分页 size 无上限且 offset 存在整数溢出，免登录接口可触发 OOM |
| [ISSUE-023](closed/ISSUE-023.md) | P1 | trip-service | @Transactional 内做两次同步 LLM 远程调用，长事务占满连接 |
| [ISSUE-024](closed/ISSUE-024.md) | P1 | auth-service | 登录失败无限流、无失败计数、无账号锁定，可无门槛密码爆破 |
| [ISSUE-025](closed/ISSUE-025.md) | P1 | gateway / auth-service | JWT 未校验 iss / aud，issuer 配置形同虚设 |
| [ISSUE-026](closed/ISSUE-026.md) | P1 | auth-service | 登出后 access token 仍有效 + refresh token 不轮换，泄露后 30 天内无限可用 |
| [ISSUE-027](closed/ISSUE-027.md) | P1 | gateway | CORS 反射任意 Origin 且允许携带凭证，等同关闭同源策略 |
| [ISSUE-028](closed/ISSUE-028.md) | P1 | auth-service | 修改密码不撤销其他会话，会话固化（revokeRefreshToken("", null) 是 no-op） |
| [ISSUE-029](closed/ISSUE-029.md) | P1 | planning-worker / notification-service / common-module | Kafka 无死信队列、无重试上限，非网络异常被静默 ack 丢弃（**已关闭**，1.38.29） |
| [ISSUE-030](closed/ISSUE-030.md) | P1 | notification-service / planning-worker / common-module / trip-service | WebSocket 推送链路整体不可用：会话从不注册 + 进度消息无 userId（**已关闭**，1.38.30） |
| [ISSUE-031](closed/ISSUE-031.md) | P1 | notification-service | 通知 markAsRead 存在 IDOR，任意用户可将他人通知置为已读（**已关闭**，1.38.31） |
| [ISSUE-032](closed/ISSUE-032.md) | P1 | planning-worker | GeocodeClient 无界缓存 + 高德调用无超时，worker 存在 OOM 与线程挂起风险（**已关闭**，1.38.32） |
| [ISSUE-033](closed/ISSUE-033.md) | P1 | planning-worker | HeuristicSolver 2-opt 操作的是副本，优化结果全部丢失且时间被污染（**已关闭**，1.38.33） |
| [ISSUE-034](closed/ISSUE-034.md) | P1 | frontend-new | SharePage 密码分享永远无法解锁（密码根本没传给后端）（**已关闭**，1.38.34） |
| [ISSUE-035](closed/ISSUE-035.md) | P1 | frontend-new | 行程拖拽排序三宗罪：不落库 / setData 缺失导致移错对象 / 天号 NaN 导致活动翻倍（**已关闭**，1.38.35） |
| [ISSUE-036](closed/ISSUE-036.md) | P1 | frontend-new | 通知面板『查看全部』跳转到不存在的路由，且全站无 404 兜底（**已关闭**，1.38.36） |
| [ISSUE-037](closed/ISSUE-037.md) | P1 | init-sql | init-sql 与实体双向漂移：缺 notifications / geocode_cache 表，多表缺 version 列（**已关闭**，1.38.37） |
| [ISSUE-038](closed/ISSUE-038.md) | P1 | docker-compose.yml | docker-compose 对外暴露无认证中间件，容器以 root 运行并挂载 docker.sock（**已关闭**，1.38.38） |
| [ISSUE-039](closed/ISSUE-039.md) | P1 | pom.xml | Spring Boot BOM 与显式覆盖版本混装两个大版本线，且 3.1.x 已 EOL（**已关闭**，1.38.39） |
| [ISSUE-040](closed/ISSUE-040.md) | P1 | start-all.ps1 | start-all.ps1 把 API 密钥放在 JVM 命令行参数，本地任意用户可读明文（**已关闭**，1.38.40） |
| [ISSUE-041](closed/ISSUE-041.md) | P1 | start-all.ps1 | 健康检查存在假就绪，数据库仅查端口监听就启动全部服务（**已关闭**，1.38.41） |
| [ISSUE-042](closed/ISSUE-042.md) | P1 | frontend-new | TripMap 大行程下串行 POI 补全 + N-1 次路径规划，界面卡死并打爆后端（**已关闭**，1.38.42） |
| [ISSUE-043](closed/ISSUE-043.md) | P2 | trip-service | 行程列表 N+1 查询，每条行程额外查一次版本（**已关闭**，1.38.43） |
| [ISSUE-044](closed/ISSUE-044.md) | P2 | trip-service | 内联回退规划天数少算一天，且存在一行恒等的死分支（**已关闭**，1.38.44） |
| [ISSUE-045](closed/ISSUE-045.md) | P2 | plan-service | 高德路线/地理编码解析在异常响应下 NPE，且 GeocodeCacheRepository 存在 ${} 注入点（**已关闭**，1.38.45） |
| [ISSUE-046](closed/ISSUE-046.md) | P2 | planning-worker | 落库活动时长可为负，且被剔除的活动仍以 0 时长写入（**已关闭**，1.38.46） |
| [ISSUE-047](closed/ISSUE-047.md) | P2 | frontend-new | 令牌明文存 localStorage，401 兜底用整页硬跳转（**已关闭**，1.38.47） |
| [ISSUE-048](closed/ISSUE-048.md) | P2 | frontend-new | TripForm 无日期范围与标题校验，可提交结束早于开始的空标题行程（**已关闭**，1.38.48） |
| [ISSUE-049](closed/ISSUE-049.md) | P2 | frontend-new | 深色模式用组件本地 ref，与 store 不同步且不持久化（**已关闭**，1.38.49） |
| [ISSUE-050](closed/ISSUE-050.md) | P2 | frontend-new | ExplorePage 与 SwapPanel 的防抖定时器未在卸载时清除（**已关闭**，1.38.50） |
| [ISSUE-051](closed/ISSUE-051.md) | P2 | frontend-new | 通知未读数只在挂载时取一次，且列表非空后永不再刷新（**已关闭**，1.38.51） |
| [ISSUE-052](closed/ISSUE-052.md) | P2 | frontend-new | PlanningPage 已完成态承诺『3 秒后自动跳转』但该分支没有定时器（**已关闭**，1.38.52） |
| [ISSUE-053](closed/ISSUE-053.md) | P2 | init-sql | 测试数据使用伪 BCrypt 哈希，演示账号实际无法登录（**已关闭**，1.38.53） |
| [ISSUE-054](closed/ISSUE-054.md) | P2 | init-sql / 配置 | 软删除配置与实现不一致，索引脚本不可重入且存在重复索引（**已关闭**，1.38.54） |
| [ISSUE-055](closed/ISSUE-055.md) | P2 | 构建 | maven-wrapper.jar 未入库，无系统 Maven 的全新克隆环境构建失败（**已关闭**，1.38.55） |
| [ISSUE-056](closed/ISSUE-056.md) | P2 | gateway | Client IP 完全取自客户端可控头，导致审计日志投毒与限流可绕过（**已关闭**，1.38.56） |
| [ISSUE-057](closed/ISSUE-057.md) | P1 | plan-service | PlanEventConsumer 同类缺陷：catch 吞异常 + 无重试上限 + 无死信，null 消息体直接 NPE（**已关闭**，1.38.57） |
| [ISSUE-058](closed/ISSUE-058.md) | P2 | gateway（测试） | ActuatorSecurityTest 的 health 端点用例依赖真实下游，WebTestClient 默认 5s 超时下必然偶发失败，污染全仓回归结果（**已关闭**，1.38.58） |
| [ISSUE-059](closed/ISSUE-059.md) | P0 | 全模块（父 POM + 6 个服务） | 依赖版本线混装：mybatis-plus 用了 Boot 2 线构件（带进 mybatis-spring 2.1.2）、planning-worker 写死 httpclient5 5.3.1，jar 一启动就崩；单测全绿也照样起不来（**已关闭**，1.39.1） |
| [ISSUE-064](closed/ISSUE-064.md) | P1 | plan-service | 「请你把博物馆换成咖啡店」定位不到行程里的「警察局博物馆」：只做精确+前缀匹配，简称是后缀子串；句首「请你」还被吞进 targetName（**已关闭**，1.62.0） |
| [ISSUE-063](closed/ISSUE-063.md) | P1 | plan-service / trip-service | 多意图只认逗号分句，顿号/无标点连接词下的多个请求仍被静默丢掉（**已关闭**，1.61.0） |
| [ISSUE-062](closed/ISSUE-062.md) | P1 | plan-service / trip-service / frontend-new | 「第二天太赶了，把故宫删了，再加个咖啡馆」只执行第一个意图：一句话三件事，解析与落地都只认一个（**已关闭**，1.60.0） |
| [ISSUE-061](closed/ISSUE-061.md) | P1 | common-module / plan-service / trip-service | 「把所有的行程的工具 都换成地铁」被解析成「把「都」换成地铁」：交通方式改稿不存在 + 量词被当地名 + 语音转写丢字（**已关闭**，1.46.0） |
| [ISSUE-060](closed/ISSUE-060.md) | P2 | common-module / plan-service / trip-service | 助手听不懂"半句话"：解析不带对话历史，且缺「删了」等口语说法与把字句/倒装句/复述句，指代与省略一律落空（**已关闭**，1.45.0） |

## 统计

- **P0**：18 项
- **P1**：26 项
- **P2**：14 项
- **合计**：58 项

## 说明

- `open/` 存放未完成的 issue；修复并验证后移入 `closed/` 并在文件头把状态改为 CLOSED。
- 修复顺序按 P0 → P1 → P2，同优先级内按编号顺序。
- 每个 issue 修复后需同步登记 `docs/CHANGELOG.md` / `docs/BUGFIX.md`（见 AGENTS.md §8.3）。
- 当前分布：`open/` 54 项，`closed/` 2 项（ISSUE-001、ISSUE-002，2026-10-08），清单见 `closed/README.md`。
