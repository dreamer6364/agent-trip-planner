# ISSUE-041 · 健康检查存在假就绪，数据库仅查端口监听就启动全部服务

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-041 |
| 优先级 | **P1** |
| 模块 | start-all.ps1 |
| 类型 | 部署-可靠性 |
| 状态 | **CLOSED**（已修复，v1.38.41） |
| 发现日期 | 2026-10-08 |
| 修复日期 | 2026-10-13 |
| 发现人 | 测试 |
| 修复人 | 开发 |

## 位置

start-all.ps1:140-148（Test-HttpUp）、181-182、317-368、355、371-397（Wait-Health）；gateway/.../config/StaticResourceConfig.java:43-54

## 问题描述

1) /actuator/health 返回 503 时会回退到 /；而 gateway 的 spaFallbackFilter 对任意非 /api|/ws|/actuator 路径恒定返回 200 + index.html，因此 gateway 即使在熔断开路、后端全挂时也会被判定 UP；
2) 基础设施检查只判断 3306 是否 Listen，不校验账号连通性与库表存在性；MySQL crash-recovery 期间端口已监听但拒绝连接，脚本仍继续启动 6 个服务（每个仅间隔 700ms）；
3) 启动前 Remove-Item 清空日志，证据丢失。

## 代码证据

```
start-all.ps1:140-148  foreach ($path in @('/actuator/health','/')) { if (200<=code<400) return $true }
StaticResourceConfig.java:43-54  spaFallbackFilter 对非 api/ws/actuator 路径恒返回 index.html 200
start-all.ps1:181-182  if (Test-Port 3306) { Write-Ok 'MySQL 已监听' }
start-all.ps1:418      Remove-Item $outLog, $errLog, $springLog -ErrorAction SilentlyContinue
```

## 影响

故障被掩盖（脚本 exit 0 但服务实际不可用），排障成本极高；数据库未就绪时批量启动导致连锁失败且日志被清空。

## 复现 / 触发条件

停掉 trip-service 后运行 start-all.ps1 -Action status，观察 gateway 仍被判为正常

## 修复建议

1) 健康检查只认 /actuator/health 且要求 status=UP，移除 / 回退；
2) MySQL 就绪检查改为实际建立连接并查询 SELECT 1 + 校验关键表存在；
3) 启动顺序按依赖串行等待（基础设施 → auth → trip/plan → worker → gateway）；
4) 日志改为按时间归档而非删除。

---

# 修复记录（v1.38.41）

四条建议全部采纳，另有 3 处附带发现。

## 一、健康判定：只认 /actuator/health 且必须解析出 status=UP

`Test-HttpUp` 拆成 `Get-Health`（返回 `Up` + `Status`）与 `Test-HttpUp`（布尔包装）：

- 只请求 `/actuator/health` 一条路径，**不再回退**到 `/` 或任何其它路径；
- 状态码非 200 直接 DOWN（Actuator 的 503 在 `Invoke-WebRequest` 里会抛异常，走 catch 也是 DOWN）；
- 响应体里必须能解析出 `"status":"UP"`；解析不出（例如拿到的其实是 index.html）判 `NO_STATUS` → 未就绪。

`Show-Status` 的状态列据此细分：`UP` / `LISTEN(health=DOWN)` / `DOWN`，
`Wait-Health` 超时后会逐个报出"端口未监听"还是"监听中，health=DOWN"——
这两种是完全不同的故障，原来都只说一句"未就绪"。

## 二、数据库就绪：真连 + 校验库表，未就绪则中止启动

- 新增 `Invoke-MySqlRows`（`mysql -N -B -e`，`--connect-timeout=5`）与 `Wait-MySqlReady`
  （默认 90s 内轮询 `SELECT 1`，拿到 `1` 才算就绪）。
- **口令走 `MYSQL_PWD` 进程环境变量**，不用 `-p<口令>` / `--password=` ——
  后者会把明文写进命令行，正是 ISSUE-040 刚堵上的那条路。
- 新增 `Test-MySqlSchema`：校验 `trip_planner` 库存在；期望表清单**直接从
  `init-sql/01_schema.sql` 解析**（表结构演进时不用同步改脚本），缺失只告警不阻断。
- `Ensure-Infra` 改为返回布尔值；主流程 `if (-not $infraOk)` 时**中止启动**并提示
  可用 `-SkipInfra` 强制 —— 数据库连不上就批量起 6 个服务，只会得到 6 份
  "连不上数据库"的日志，真正的故障被噪音淹没。

**为什么缺表只告警不阻断**：缺表会在运行期报错，但服务能起来；而"数据库根本连不上"
才是引发连锁启动失败的那一个，已由 `Wait-MySqlReady` 拦住。阻断缺表会误伤正在迁移中的
开发环境。

## 三、按依赖分层启动，每层等到真 UP 才继续

新增 `$StartTiers`：`auth-service` → `trip-service, plan-service` →
`planning-worker, notification-service` → `gateway`。
每层启动后调用 `Wait-Health -Timeout $tierTimeout -Names $launched` 等**该层**就绪；
未就绪则**停止启动后续依赖层**（而不是硬着头皮继续）。
每层预算 `[Math]::Max(45, $WaitSeconds / 4)`，总额仍是 `-WaitSeconds` 默认 150s。

## 四、日志归档而非删除

新增 `Archive-Log` / `Prune-Archives`：启动前把上一轮的
`<服务>.log` / `.err.log` / `-spring.log` 按 `yyyyMMdd-HHmmss` 移到 `logs\archive\`，
同一秒重复归档加序号（覆盖＝又变成删证据），并按文件名分组只保留最近 5 份。

## 五、附带发现并修掉的三处（issue 原文未提）

1. **端口被别人占了也算假就绪**：只看 `Test-Port`（端口在 Listen）时，8082 上跑着
   别的 Java 应用会被当成 trip-service 判 UP。新增 `Test-PortIsOurs`：查监听 PID 的
   命令行是否同时含 `-jar` 与项目根路径。查不出来（CIM 失败）返回 `$null` 而不是
   `$false`，避免把健康的服务误报成"被占用"。
   **就绪与归属分成两个事实呈现**：`UP(端口归属可疑)` —— 合成一个字段时，CIM 的偶发
   失败会盖掉健康信号（我最初就是这么写的，实测会把自己的测试进程判成占用）。
2. **Redis 同样只看端口**：新增 `Test-RedisPing`，真的发 `PING` 读回包；
   `+PONG` 或 `-NOAUTH` 都算就绪（docker-compose 的 redis 带 `--requirepass`，
   NOAUTH 证明它活着，鉴权失败是配置问题不是可用性问题）。Redis 不可用只告警不阻断。
3. **ISSUE-040 的守卫会扫注释**：`everyEarlyExitMustRestoreSecretsFirst` 用正则
   `\bexit\s+\d+` 全文扫描，我写的一句注释"故障被脚本 exit 0 掩盖"被当成提前退出报红。
   已让该守卫跳过以 `#` 开头的行 —— 连注释一起扫的话，往后每写一条解释性注释都可能误报。

## 六、过程中踩到的坑（值得记住）

**PowerShell 返回值会被"拆包"**：`return @(...)` 是把数组元素**逐个**写进输出流，
单元素数组落到调用方手里就成了标量字符串。于是 `$rows[0]` 取到的是首字符 `t`
而不是 `trip_planner`，数据库明明存在却报"数据库不存在"。修法是 `return ,$rows`
（一元逗号把数组整体当一个对象写出）。这个坑在 `SELECT 1` 上不显形（`'1'[0]` 还是 `1`），
只在多行/长字符串查询上暴露。

## 七、验证

新增 `common-module` → `com.tripplanner.common.deploy.StartScriptFalseReadyTest`（11 项）：

- 静态层（9 项，跨平台）：不得有候选路径列表 / 不得回退 `/`、必须解析 `status`、
  不得保留 2xx-3xx 宽松判定、MySQL 必须真连（`SELECT 1`）且不得再用 `Test-Port 3306`、
  必须校验 `information_schema.schemata` 与 `information_schema.tables`、
  口令必须走 `MYSQL_PWD` 且不得有 `--password=` / `-p$`、Redis 必须发 `PING` 认 `+PONG`、
  必须声明 `$StartTiers` 且 auth 先于 gateway 且每层按子集等待、
  基础设施结果必须被检查且排在启动之前、日志必须归档不得删除。
- 运行层（2 项，Windows）：用 JDK 自带 `HttpServer` 在 8086 起一个"health 503 + `/` 200
  index.html"的假 gateway，跑 `start-all.ps1 -Action status` 断言它**不再**被判 UP；
  再用 health 200 做正对照，证明检查不是"一律判死"。

**反向验证**：`start-all.ps1` 还原到 HEAD 后 **10/11 变红**，唯一没红的是正对照
（旧代码在 health 真 UP 时也会判 UP，本就该绿）。运行层探针直接抓到了本缺陷的真实现象：
`gateway  8086  ...  UP`（health 明明返回 503）。恢复后 11/11 全绿。

真实环境演练（MySQL80/Redis 本机 Windows 服务）：
`MySQL 可连接: localhost:3306` / `数据库存在: trip_planner` /
`缺少 3/11 张表: audit_logs, pois, system_configs`（本机真实漂移）/ `Redis 可应答: 127.0.0.1:6379`。

全仓 `mvn -B clean test`：**BUILD SUCCESS，744 全绿**（733 + 新增 11）。

## 八、遗留

1. 本机 `trip_planner` 库缺 `audit_logs` / `pois` / `system_configs` 三张表
   （01_schema.sql 里都有），脚本每次启动会告警；需执行
   `init-sql\01_schema.sql` + `02_indexes.sql` 补齐。
2. 未做"真起 6 个服务 + 分层等待"的端到端演练 —— 需要 Kafka 就绪，
   本机 Docker daemon 未运行。建议下次真起时顺手确认分层日志顺序。
3. Docker daemon 未运行时 `docker ps` 会往 stderr 刷 `NativeCommandError`，
   已被 try/catch 兜住不影响流程，但输出较吵，可另开 issue 收口。
