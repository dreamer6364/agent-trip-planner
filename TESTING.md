# TESTING.md - 测试规范与指南（As-Built）

> **最后核对**：2026-12-09（版本 1.59.1）
> **当前基线**：172 个 `*Test.java`、175 份 Surefire 报告、**1364 项测试**，
> 0 失败 / 0 错误 / 1 跳过。
> 本文描述仓库里**实际存在**的测试方式，不描述未采用的 Testcontainers/分层目录方案。

---

## 1. 测试策略

本项目采用“**单元测试为主 + 关键链路 Spring 上下文测试 + 少量端到端脚本**”的组合：

```
┌──────────────────────────────────────────┐
│ e2e-*.js / verify-*.mjs（需服务启动）      │  少量，手工/按需
├──────────────────────────────────────────┤
│ @SpringBootTest（网关安全/限流/路由）      │  少量，进程内闭环
├──────────────────────────────────────────┤
│ JUnit 5 + Mockito 单元测试                │  主体，全量 CI
└──────────────────────────────────────────┘
```

| 层级 | 工具 | 执行时机 | 依赖 |
|------|------|----------|------|
| 单元测试 | JUnit 5、Mockito、AssertJ | 每次提交/CI | 无外部服务 |
| 上下文测试 | `@SpringBootTest`、`WebTestClient` | CI | 网关测试用进程内桩，不依赖真实下游 |
| 端到端脚本 | Node.js 脚本 | 手工/发布前 | 需 8081–8086 已启动 |
| 初始化校验 | `scripts/verify-init-sql.sh` | 改 `init-sql/**` 时 | 一次性 MySQL |

> 仓库虽然声明了 Testcontainers 依赖（部分模块 `pom.xml`），但**当前没有任何测试使用它**；
> 这是待清理的依赖，不是测试规范的一部分。

---

## 2. 目录结构（实际）

测试代码就在各模块标准的 `src/test/java` 下，**没有** `unit/`、`integration/`、`e2e/` 分层目录。

```
common-module/src/test/java/com/tripplanner/common/
├── annotation/ aspect/ config/ exception/ messaging/ response/ security/ util/ …

auth-service/src/test/java/com/tripplanner/auth/
├── controller/ service/ security/ util/ …

trip-service/src/test/java/com/tripplanner/trip/
├── controller/ service/ repository/ security/ util/ event/ …

plan-service/src/test/java/com/tripplanner/plan/
├── agent/ controller/ service/ util/ …

planning-worker/src/test/java/com/tripplanner/worker/
├── consumer/ service/ solver/ config/ …

notification-service/src/test/java/com/tripplanner/notification/
├── config/ controller/ service/ …

gateway/src/test/java/com/tripplanner/gateway/
├── architecture/   ServiceBoundaryTest（ArchUnit）
├── config/         安全、限流、路由、CORS、Actuator、StubDownstreamServers
├── filter/         JWT、客户端 IP
└── util/
```

### 各模块测试数量（当前）

| 模块 | 测试类数 |
|------|----------|
| common-module | 26 |
| auth-service | 12 |
| trip-service | 49 |
| plan-service | 40 |
| planning-worker | 17 |
| notification-service | 14 |
| gateway | 14 |
| **合计** | **172** |

Surefire 报告 175 份（部分测试类含嵌套/参数化，报告数与类数不完全一一对应）。

---

## 3. 命名与写法

### 3.1 类名

- 单元测试：`XxxTest`，与被测类同包或放在对应子包。
- 架构测试：`ServiceBoundaryTest`。
- 测试替身：`StubXxx` / `FakeXxx`，不叫 `MockXxx`（避免与 Mockito mock 混淆）。

### 3.2 方法名

```java
@Test
@DisplayName("创建行程 - 空标题 - 应抛出校验异常")
void createTrip_emptyTitle_shouldThrowValidationError() {
    // Given
    // When
    // Then
}
```

- 使用 `@DisplayName` 写中文场景。
- Given / When / Then 三段式，断言用 AssertJ。
- 一个测试只验证一个行为；异常场景单独成例。

### 3.3 Mock 原则

- 单元测试 mock 掉外部依赖（Repository、Redis、Kafka、WebClient）。
- 不 mock 被测类自身。
- 对 `WebClient` 用 `exchangeFunction` 打桩，避免起真实 HTTP 服务。
- 需要验证 JSON 序列化时用真实 `ObjectMapper`，不要 mock。

### 3.4 网关上下文测试

`@SpringBootTest` 的网关测试必须把下游指向进程内替身：

```java
@DynamicPropertySource
static void stubDownstreamUrls(DynamicPropertyRegistry registry) {
    StubDownstreamServers.register(registry);
}
```

`StubDownstreamServers` 用 JDK `HttpServer` 在随机端口起一个只返回 200 的替身，
把 `gateway.downstream.*.url` 指过去，避免：

- 开发机 8081–8085 正在运行，下游 401/403 覆盖测试断言；
- 未启动下游时连接超时把测试拖红。

限流测试再 mock `RedisTokenBucketRateLimiter`，不依赖真实 Redis。

---

## 4. 执行方式

### 4.1 后端全量测试

```powershell
# Windows（仓库自带 wrapper，无需预装 Maven）
.\mvnw.cmd -o test

# Linux / macOS
./mvnw -o test
```

- `-o` 离线模式；首次构建需要联网拉依赖，之后可离线。
- 只跑单模块：

```powershell
.\mvnw.cmd -o -pl trip-service test
```

- 只跑单个类：

```powershell
.\mvnw.cmd -o -pl trip-service test -Dtest=TripServiceTest
```

- 测试报告：各模块 `target/surefire-reports/`。

### 4.2 前端检查

```bash
cd frontend-new
npm ci
npm run typecheck     # vue-tsc --noEmit
npm run build         # typecheck + vite build
```

前端目前没有单元测试框架；以类型检查、构建和端到端脚本为主。

### 4.3 端到端脚本（需服务已启动）

```bash
node verify-rest.js          # REST 回归
node e2e-pace.js             # 节奏分档（创建真实行程，约 1–2 分钟）
node e2e-diversity.js        # 多样化与时间约束
node e2e-dedupe.js           # 去重
node e2e-distance.js         # 距离/路程校验
node check-time.js           # 校验近 2 小时行程版本的时间/餐次约束
node check-meals.js          # 餐次校验
```

`scripts/` 下还有一批浏览器侧验证脚本（`.mjs`），覆盖：

| 脚本 | 验证点 |
|------|--------|
| `verify-token-storage.mjs` | 令牌不再落 localStorage |
| `verify-chat-edit.mjs` | 对话改稿 |
| `verify-chat-recommend.mjs` | 推荐地点 |
| `verify-clarify-selection.mjs` | 澄清选择 |
| `verify-share-password.mjs` | 分享密码 |
| `verify-notification-refresh.mjs` | 通知刷新 |
| `verify-planning-ws-unbind.mjs` | 规划页 WebSocket 解绑/轮询清理 |
| `verify-task-disposal.mjs` | 定时器/请求清理 |
| `verify-tripmap-throttle.mjs` | 地图节流 |
| `verify-trip-form-validation.mjs` | 表单校验 |
| `verify-route-404.mjs` | 路由兜底 |
| `verify-theme-sync.mjs` | 主题同步 |
| `verify-day-fit.mjs` | 单日容量 |
| `verify-transport.mjs` | 交通方式 |
| `verify-anaphora.mjs` | 指代消解 |
| `verify-assistant-insights.mjs` | 助手洞察 |
| `verify-auto-redirect.mjs` | 完成自动跳转 |
| `verify-drag-reorder.mjs` | 拖拽排序 |
| `verify-build-bootstrap.mjs` | 构建引导 |
| `verify-diagnose.mjs` | 诊断页 |

> 这些脚本不是 CI 必跑项；改动对应功能时应至少跑相关脚本。

### 4.4 数据库初始化校验

```bash
bash scripts/verify-init-sql.sh
```

在一次性数据库上回放 `init-sql/*.sql`，再复跑一次验证幂等。CI 中由
`init-sql-check.yml` 自动执行。

---

## 5. CI 工作流（3 个）

| 工作流 | 触发 | 内容 |
|--------|------|------|
| `.github/workflows/build-test.yml` | push / PR / 手动 | MySQL 8 + Redis 7 service；JDK 21；`npm ci && npm run build`；同步前端产物；`./mvnw -B test`；打包并上传 jar |
| `.github/workflows/init-sql-check.yml` | 改动 `init-sql/**` / 脚本 / compose | 一次性 MySQL 回放全部 SQL，并复跑验证幂等 |
| `.github/workflows/quality-gate.yml` | 改动 Java 源码 / 棘轮脚本 | 运行 `scripts/check-forbidden-patterns.ps1`，新增禁止模式即失败 |

### 5.1 禁止模式棘轮

`scripts/forbidden-patterns-baseline.txt` 记录存量。当前门禁拦截新增：

- `System.out.println`
- 新增 `@SuppressWarnings`
- `Thread.sleep(`

只允许“存量不增加”，清理后应同步更新 baseline。运行：

```powershell
.\scripts\check-forbidden-patterns.ps1
```

### 5.2 CI 与本地差异

- CI 使用 MySQL/Redis service；本地上下文测试已用 mock/桩隔离，不强制要求基础设施。
- CI 在 Linux 上跑，路径分隔符/换行/文件权限问题只能在 CI 暴露。
- 前端构建产物会复制到 `gateway/src/main/resources/static` 后再打包。

---

## 6. 覆盖要求与现状

`AGENTS.md` 给出的目标覆盖率（Service 80% / Repository 70% / Controller 60% / 工具类 90%）
仍是代码评审参考，但**当前没有接入 JaCoCo**，CI 不产出覆盖率报告，也不做阈值卡点。

实际质量保障依靠：

1. 针对回归缺陷的定向测试（多数测试类注释直接引用 ISSUE 编号）。
2. 关键安全语义测试（JWT 轮换/吊销、分享密码、内部路由封禁、Actuator 权限）。
3. Kafka 重试/DLT/幂等测试。
4. 时间窗/餐次/交通约束测试。
5. ArchUnit 模块边界测试。

后续若要真正卡覆盖率，需要先引入 JaCoCo 并设定与现状匹配的基线，避免一次性红。

---

## 7. 写测试时的常见坑

| 坑 | 规避方式 |
|----|----------|
| 测试依赖本机 8081–8085 | 网关测试用 `StubDownstreamServers`；其它模块 mock 客户端 |
| 测试依赖真实 Redis/Kafka | 单元测试 mock；上下文测试关闭外溢路径 |
| `WebTestClient` 默认 5s 超时 | 测试属性里缩短连接/响应超时，或 mock 下游 |
| 用 `Thread.sleep` 等异步 | 用 Awaitility/轮询断言，或直接验证同步返回值 |
| 断言日志文本 | 断言行为/状态，不断言日志措辞 |
| 只测 happy path | 每个校验分支至少一个失败用例 |
| 测试数据写死时间 | 用相对当前时间构造，避免“过几天就红” |
| 中文乱码 | 文件 UTF-8；PowerShell 先设 `[Console]::OutputEncoding=[Text.Encoding]::UTF8` |

---

## 8. 提交前检查清单

- [ ] `.\mvnw.cmd -o test` 全绿（至少受影响模块）
- [ ] 前端改动：`npm run typecheck` + `npm run build`
- [ ] 新增/修改的接口有对应测试或端到端脚本
- [ ] 安全相关改动覆盖失败路径（未登录、越权、吊销、限流）
- [ ] 数据库改动有迁移脚本且幂等（V6+，不可改历史脚本）
- [ ] 新增禁止模式？跑 `check-forbidden-patterns.ps1`
- [ ] 更新 `docs/CHANGELOG.md` / `docs/BUGFIX.md`
- [ ] 没有把密钥、真实用户数据、日志中的令牌带进提交

---

## 9. 当前基线记录

| 指标 | 数值 |
|------|------|
| 测试类 | 172 |
| Surefire 报告 | 175 |
| 测试总数 | 1364 |
| 失败 | 0 |
| 错误 | 0 |
| 跳过 | 1 |
| 统计时间 | 2026-12-09 |

复现命令：

```powershell
.\mvnw.cmd -o test
# 然后统计 target/surefire-reports/TEST-*.xml
```

> 测试数量会随功能变化；更新本表时请以实际 Surefire 结果为准，不要凭记忆填数。
