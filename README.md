# TripForge · Agent Trip Planner

> AI 智能行程规划系统：用自然语言描述需求，系统自动解析并生成**结构化、可执行、带地图路线的每日行程**，支持在线编辑、版本管理与公开分享。

输入示例：`想 11 月去成都玩三天，喜欢熊猫和老街，节奏别太赶` → 系统自动生成逐日景点/餐厅/交通安排、游玩时长与路程时间校验后的完整行程。

---

## 功能特性

- **自然语言输入**：LLM 解析目的地、日期、偏好、节奏（紧凑/适中/宽松）等结构化约束
- **AI 行程规划**：启发式编排每日景点、餐次保底、营业时间与 21:00 闭园约束、真实路程时间；LLM 不可用时内联模板兜底
- **行程版本管理**：规划产出多版本，支持查看、回滚、派生与换版
- **对话改稿**：自然语言“把故宫换成颐和园”“午餐改素食”，意图解析与落地分离
- **公开行程广场**：发布/浏览公开行程，按**城市、景点、餐厅等地点名称**搜索，展示作者名
- **地图能力**：高德地图地理编码 / 路线规划，交通段与地图线路点击导航
- **账号体系**：JWT (RS256) 认证、刷新令牌轮换、吊销名单、RBAC 权限
- **行程导出**：JSON / ICS / PDF / 模板导出
- **规划进度**：STOMP 服务端已就绪；前端当前以轮询兜底

## 系统架构

```
浏览器 (Vue 3 SPA)
     │  :8086
     ▼
┌─────────────────────────────────────────────────────────────┐
│ Gateway  路由 · JWT 验签 · 限流 · CORS · 前端静态资源         │
└─────────────────────────────────────────────────────────────┘
     ├──────────────┬──────────────┬──────────────┬─────────────┐
     ▼              ▼              ▼              ▼             ▼
 Auth :8081     Trip :8082     Plan :8083    Notification :8085
 认证/用户        行程 CRUD       LLM 解析/规划   STOMP/通知
 RBAC/偏好        版本/分享/导出   地图/POI/澄清
                    │  │
                    │  └── Feign（创建行程同步解析+规划）──► Plan
                    │
                    └── Kafka planning.replan.jobs ──► Planning Worker :8084
                                                          └── 结果 HTTP 回写 Trip
                                                          └── planning.events / Redis 进度
```

**基础设施**：MySQL 8.0 · Redis 7 · Kafka + ZooKeeper · 可选 VictoriaMetrics / Jaeger / Vector（监控链路）

| 服务 | 端口 | 职责 |
|------|------|------|
| gateway | 8086 | 统一入口：路由、鉴权、限流、前端静态资源 |
| auth-service | 8081 | 用户认证、JWT 签发、用户偏好 |
| trip-service | 8082 | 行程 CRUD、版本管理、分享、导出、对话改稿 |
| plan-service | 8083 | 自然语言解析（LLM）、Agent 规划、地图/POI |
| planning-worker | 8084 | Kafka 消费、异步重规划、求解、结果回写（无业务 HTTP） |
| notification-service | 8085 | 通知中心、STOMP WebSocket、进度推送 |

> 创建行程是**同步**链路（Gateway → Trip → Feign Plan）；反馈重规划才走 Kafka。
> `geo-service` 未实现，`pom.xml` 中模块仍被注释；地图能力集中在 `plan-service`。

## 技术栈

| 层 | 技术 |
|----|------|
| 后端 | Java 21 · Spring Boot 3.5.16 · Spring Cloud 2025.0.3 · MyBatis-Plus 3.5.10.1 · Flyway · Lombok · LangChain4j 0.35.0 · Hutool |
| 前端 | Vue 3.4 · TypeScript · Vite 5 · Pinia · Vue Router · vue-i18n · Tailwind CSS |
| 基础设施 | MySQL 8.0 · Redis 7 · Kafka（`cp-kafka:7.5.0`）· Docker Compose（可选全量基础设施） |
| LLM | 智谱 GLM（`glm-4.5-flash`，OpenAI 兼容接口可替换） |
| 地图 | 高德 Web 服务 API + JS API 2.0（百度为部分降级） |

## 快速开始

### 环境要求

- JDK 21、Node.js 18+
- Maven 3.8+（也可以不装：仓库自带 [`mvnw.cmd`](mvnw.cmd) / [`mvnw`](mvnw)，会按 `.mvn/wrapper/maven-wrapper.properties` 自动准备 Maven 3.9.6，仅首次需要联网）
- MySQL 8.0、Redis 7、Kafka + ZooKeeper（本机服务或 Docker 任一）

### 1. 获取代码并配置环境变量

```bash
git clone git@github.com:dreamer6364/agent-trip-planner.git
cd agent-trip-planner
copy .env.example .env    # Windows；然后编辑 .env
```

`.env` 中至少配置（**不会提交到仓库**，已由 `.gitignore` 忽略）：

- `AMAP_API_KEY` — 高德地图（[申请](https://lbs.amap.com/)），缺失会导致地标/路程缺失
- `ZHIPU_API_KEY` / `LLM_API_KEY` — LLM 规划与解析，缺失会导致 AI 规划失败
- `MYSQL_PASSWORD` — 数据库密码（配置文件不再内置默认值，由启动脚本注入）

### 2. 准备基础设施

**方式 A（本机，推荐）**：Windows 服务运行 MySQL80 (3306) 与 Redis (6379)，Kafka/ZooKeeper 用 Docker：

```bash
docker compose up -d zookeeper kafka
mysql -uroot -p -e "CREATE DATABASE IF NOT EXISTS trip_planner DEFAULT CHARSET utf8mb4 COLLATE utf8mb4_unicode_ci;"
```

**只需创建空库**。表结构由 `trip-service` 启动时的 **Flyway** 自动迁移：

- 全新空库：顺序执行 `V1__schema.sql` → `V5__migration_20261022.sql`
- 存量库（此前手工跑过 `init-sql`）：`baseline-on-migrate=true` + `baseline-version=5`，只登记历史，不重放

迁移脚本位置：`trip-service/src/main/resources/db/migration/`。
`init-sql/` 仍是脚本来源与 CI 回放输入，映射关系见 [`init-sql/README.md`](init-sql/README.md)。

**可选：演示数据**（含演示账号，仅限本地）：

```bash
# Bash / cmd
mysql -uroot -p trip_planner < init-sql/manual/03_test_data.sql

# PowerShell（不支持 < 重定向）
Get-Content init-sql/manual/03_test_data.sql -Raw -Encoding UTF8 | mysql -uroot -p trip_planner
```

脚本幂等（`INSERT IGNORE`），重复执行不会产生重复行。

**方式 B（全 Docker 基础设施）**：`docker compose up -d` 启动 MySQL/Redis/Kafka 等
（MySQL 映射 3307，需相应调整 `.env` 与服务连接参数）。

### 3. 生成 JWT 密钥（仅首次克隆）

JWT 使用 RS256，密钥文件不入库（`.gitignore` 忽略）。首次克隆需生成并放置：

```bash
openssl genrsa -out auth-service/src/main/resources/keys/private_key.pem 2048
openssl rsa -in auth-service/src/main/resources/keys/private_key.pem -pubout \
  -out auth-service/src/main/resources/keys/public_key.pem
# 公钥复制为 gateway 与 notification-service 的 resources/keys/public_key.pem
# gateway 只做验签，不需要私钥
```

### 4. 一键启动

```powershell
# Windows
.\start-all.ps1              # 或双击 run.bat
```

```bash
# Linux / macOS
./start-all.sh
```

脚本会按顺序做完这些事，中间任何一步不成立都会停下来并告诉你去哪看：

1. 检查基础设施：MySQL 真连一次库表、Redis 真发一次 PING、Docker 拉起 zookeeper/kafka
2. 后端 jar 缺失时自动打包（**先离线、失败自动联网重试**，首次构建需联网一次）
3. 按依赖分 4 层启动 6 个服务，**每层 `/actuator/health` 真的 UP 才启动下一层**
4. 汇总状态并打开浏览器

改了前端才需要加 `--frontend`（Windows：`-BuildFrontend`）重建静态资源并同步到 gateway。

### 5. 访问系统

- 前端：<http://localhost:8086>
- 演示账号（需先加载 `init-sql/manual/03_test_data.sql`）：
  `admin@tripplanner.com` / `Test@123`
- 各服务健康检查：`http://localhost:8081~8086/actuator/health`

## 常用命令

| 用途 | Windows | Linux / macOS |
|------|---------|---------------|
| 启动（缺 jar 自动构建） | `.\start-all.ps1` | `./start-all.sh` |
| 查看 6 服务状态 | `.\start-all.ps1 -Action status` | `./start-all.sh --action status` |
| 停止本项目服务 | `.\start-all.ps1 -Action stop` | `./start-all.sh --action stop` |
| 重启 | `.\start-all.ps1 -Action restart` | `./start-all.sh --action restart` |
| 看日志（按 UTF-8） | `.\start-all.ps1 -Action logs -Service plan-service` | `./start-all.sh --action logs --service plan-service` |
| 重建前端 + 后端再启动 | `.\start-all.ps1 -BuildFrontend -Build` | `./start-all.sh --frontend --build` |

服务日志在 `logs\`：`<服务名>-spring.log` 是 Spring 应用日志，`<服务名>.log` 是进程 stdout；
每次重启会把旧日志按时间戳归档到 `logs\archive\`（保留最近 5 份，不删证据）。

## 测试

```bash
.\mvnw.cmd -o test          # 后端全量单测（无需预装 Maven）
./mvnw -o test              # Linux / macOS

node verify-rest.js         # REST 回归（需服务已启动）
node e2e-pace.js            # 节奏分档端到端（创建真实行程，约 1-2 分钟）
node e2e-diversity.js       # 多样化与时间约束端到端
node check-time.js          # 校验近 2 小时行程版本的时间/餐次约束
```

当前基线：172 个测试类、1364 项测试，0 失败 / 0 错误 / 1 跳过。
详见 [TESTING.md](TESTING.md)。改动版本必须同步登记
[docs/CHANGELOG.md](docs/CHANGELOG.md) / [docs/BUGFIX.md](docs/BUGFIX.md)。

### CI 门禁

- `build-test.yml`：push/PR 自动执行前端 `npm ci && npm run build`、Maven 全量测试与打包，并上传 jar 产物；自带 MySQL/Redis service，不依赖本机已启动的微服务。
- `init-sql-check.yml`：在一次性数据库上回放 `init-sql/*.sql`，验证全新初始化与幂等性。
- `quality-gate.yml`：禁止模式棘轮检查，新增 `System.out.println` / `@SuppressWarnings` / `Thread.sleep(` 会让 CI 失败（存量见 `scripts/forbidden-patterns-baseline.txt`）。

### 已知前端警告

高德 JS API 2.0 内部会调用 Canvas `getImageData`，Chrome 控制台可能出现
`Canvas2D: Multiple readback operations using getImageData are faster with willReadFrequently`。
这是 SDK 内部实现产生的性能提示，不是业务代码缺陷，也不影响地图功能。
如对性能敏感，可在 `.env` 设置 `VITE_AMAP_ENABLE_SATELLITE=false`：前端会隐藏卫星图层切换按钮，
减少一类额外的 Canvas 读回。

## 项目结构

```
├── gateway/                 # Spring Cloud Gateway（8086，含前端静态资源）
├── auth-service/            # 认证服务（8081）
├── trip-service/            # 行程服务（8082，Flyway 唯一执行方）
├── plan-service/            # 规划解析服务（8083，LLM/地图/Agent）
├── planning-worker/         # 规划 Worker（8084，Kafka 消费）
├── notification-service/    # 通知服务（8085，STOMP WebSocket）
├── common-module/           # 公共模块（响应/异常/安全/Kafka 工具）
├── frontend-new/            # Vue 3 前端（构建产物 → gateway/static）
├── init-sql/                # 初始化脚本来源 + 演示数据（Flyway 为准）
├── docs/                    # API · 架构 · 需求 · CHANGELOG · BUGFIX
├── start-all.ps1 / start-all.sh / run.bat  # 一键启动入口
├── e2e-*.js / verify-*.js   # 端到端与回归脚本
└── docker-compose.yml       # 基础设施编排（MySQL/Redis/Kafka/监控）
```

## 文档

| 文档 | 说明 |
|------|------|
| [AGENTS.md](AGENTS.md) | 开发约束规范：架构边界、编码规范、版本文档制度（**贡献前必读**）|
| [TESTING.md](TESTING.md) | 测试矩阵、执行方式与 CI |
| [docs/架构设计.md](docs/架构设计.md) | As-Built 架构、链路、数据与安全 |
| [docs/后端模块架构.md](docs/后端模块架构.md) | 模块包结构、端口、Kafka、数据库 |
| [docs/API.md](docs/API.md) | REST API 全量文档（8086 入口） |
| [docs/需求文档.md](docs/需求文档.md) | 需求与实现状态矩阵 |
| [docs/CHANGELOG.md](docs/CHANGELOG.md) / [docs/BUGFIX.md](docs/BUGFIX.md) | 版本变更 / 修复记录 |
| [init-sql/README.md](init-sql/README.md) | 初始化脚本与 Flyway 的映射关系 |

## 开发规范速览

- 提交信息遵循 Conventional Commits：`feat(trip): …` / `fix(plan): …` / `chore: …`
- 每次功能/修复**当场**写入 CHANGELOG / BUGFIX 对应版本条目（规则见 AGENTS.md §8.3）
- 微服务间只经 Kafka 或 HTTP（Feign/WebClient）通信，禁止跨库直连与循环依赖
- 敏感信息一律走 `.env` / 环境变量，禁止硬编码入库
