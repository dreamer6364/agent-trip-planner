# ISSUE-040 · start-all.ps1 把 API 密钥放在 JVM 命令行参数，本地任意用户可读明文

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-040 |
| 优先级 | **P1** |
| 模块 | start-all.ps1 |
| 类型 | 安全-配置 |
| 状态 | **CLOSED**（已修复，v1.38.40） |
| 发现日期 | 2026-10-08 |
| 修复日期 | 2026-10-13 |
| 发现人 | 测试 |
| 修复人 | 开发 |

## 位置

start-all.ps1:342、346-349、67

## 问题描述

脚本从 .env 读取 AMAP_API_KEY / ZHIPU_API_KEY 后，用 -D 参数传给 java.exe。-D 参数进入完整命令行，任何本地用户都能通过任务管理器、Get-CimInstance Win32_Process、wmic 读到明文。$allowedEnvKeys 白名单设计本身是对的，但取值后走命令行传递使保护被抵消。

## 代码证据

```
start-all.ps1:342  ('-Damap.api-key=' + $AmapKey)
start-all.ps1:346-349  ('-DLLM_API_KEY=' + $LlmKey), ('-DZHIPU_API_KEY=' + $LlmKey)
start-all.ps1:67  $allowedEnvKeys 白名单（只取指定 key，设计正确但传递方式泄密）
```

## 影响

高德 Key 与智谱 LLM Key 泄露，可被他人盗用产生资费/配额损失。

## 复现 / 触发条件

启动服务后执行 Get-CimInstance Win32_Process | Select CommandLine，观察密钥明文

## 修复建议

1) 改为通过进程环境变量传递（$env:AMAP_API_KEY = ... 后启动），不进命令行；
2) 或使用 Spring 的 SPRING_APPLICATION_JSON / 环境变量映射；
3) 启动脚本末尾清理临时环境变量。

---

# 修复记录（v1.38.40）

采纳建议 1（进程环境变量）+ 3（用完即撤）。**没有采纳建议 2**：
`SPRING_APPLICATION_JSON` 是把整段 JSON 塞进**一个环境变量**，密钥照样在命令行之外没错，
但它要求脚本自己拼 JSON（转义一旦出错就是启动失败），而且值的可读性与环境变量方案等价、
排查更难；直接用同名环境变量让 Spring 的 relaxed binding 去映射更省事也更不易错。

## 一、密钥离开命令行

删掉三处 `-D`：`-Damap.api-key=` / `-DLLM_API_KEY=` / `-DZHIPU_API_KEY=`，
`Start-Services` 现在只注入与密钥无关的 `-Dfile.encoding` / `-Dsun.jnu.encoding` /
`-Dlogging.file.name`。密钥改由 `Set-InjectedEnv` 写进 **Process 作用域**，
`Start-Process` 创建子进程时由 CreateProcess 复制一份环境快照 —— 不进命令行、不落盘。
已用实跑验证该机制：父进程设 `TF_GUARD_SECRET` → 子进程 `cmd /c set` 读得到该值。

## 二、注入窗口收窄 + 用完即撤

- 白名单 `$allowedEnvKeys` 扩到 9 个（见"附带发现"），并新增 `$llmOnlyKeys`：
  智谱 Key **只在 plan-service 的启动窗口内**注入，`Start-Process` 一返回就撤掉 ——
  子进程的快照已经拿走，此后改动不影响它。这保留了原实现"只有 plan-service 拿得到
  LLM Key"的隔离性（`.env` 里明明有 `LLM_API_KEY`，原脚本却因为它不在白名单里、
  只能靠 `-D` 硬塞，正是这个分工让漏洞产生了）。
- 新增 `Set-InjectedEnv` / `Restore-InjectedEnv`：注入前先记下原值，脚本退出时**还原成原值**
  （原本不存在就传 `$null` 删除）。这样既不会在交互式会话里留下明文，也不会误删用户
  自己预先设好的同名环境变量。
- 主流程改成**单一出口**（各分支只写 `$exitCode`，末尾 `Restore-InjectedEnv; exit $exitCode`）。
  原来 5 个分支各自 `exit`，任何一条都会跳过清理。构建失败等 4 条提前退出的路径也补了还原。

## 三、附带发现（issue 原文未提）

1. **白名单漏了 4 个密钥**，导致"`.env` 里配了、服务却读不到"的静默失效：
   `AMAP_API_SECRET`、`BAIDU_API_KEY`、`BAIDU_API_SECRET`，以及 `LLM_API_KEY`
   （plan-service 的 `llm.api-key: ${LLM_API_KEY:}` 一直读它，可它不在白名单里，
   原脚本只能拿 `ZHIPU_API_KEY` 去冒充）。现已全部进白名单，并加了双向补齐：
   `.env` 只写 `ZHIPU_API_KEY` 或只写 `LLM_API_KEY` 都能工作（两者本就是同一个智谱 Key）。
2. **原脚本把 `ZHIPU_API_KEY` 留在了进程环境里不管**（`[Environment]::SetEnvironmentVariable(..., 'Process')`
   之后没有任何清理）。在交互式 PowerShell 会话里跑完脚本，密钥会一直挂在那个会话上，
   session 内后续启动的任何进程都能读到 —— 这是同一缺陷的另一半。反向验证时探针
   抓到的 `RESIDUE:ZHIPU_API_KEY` 就是它。
3. 本机 `AMAP_API_KEY` **已被历史 `run.bat` 的 `setx` 持久化到用户级环境变量**
   （实测 User 作用域有值）。这不在脚本改动范围内，但建议手工清掉：
   `[Environment]::SetEnvironmentVariable('AMAP_API_KEY', $null, 'User')`。

## 四、守卫

新增 `common-module` → `com.tripplanner.common.deploy.StartScriptSecretLeakTest`（10 项）：

静态层：命令行不得出现任何"密钥型 `-D` 参数"；非密钥的 `-Dfile.encoding` 等必须还在
（防删过头）；白名单必须覆盖服务真正会读的全部 9 个密钥；不得用 `setx` / `Machine` /
`User` 作用域持久化；不得把密钥值打进 `Write-*`；智谱 Key 必须按服务收窄并即时撤除；
每个提前 `exit` 前必须已还原密钥、且末尾存在单一出口；不得用 `-UseNewEnvironment`
（它会让子进程继承不到）；`.gitignore` 必须忽略 `.env`。

实跑层（Windows + PowerShell）：解析脚本语法、验证 `Start-Process` 子进程能继承
进程级环境变量、跑一遍 `-Action status` 后断言 9 个密钥**一个都没残留**。

**反向验证**：`start-all.ps1` 还原到 HEAD 后 **6/10 变红**（密钥型 `-D` 参数、
`$AmapKey` 变量残留、白名单缺 4 个密钥、`$llmOnlyKeys` 缺失、10 处提前 exit 未还原、
实跑探针报 `RESIDUE:ZHIPU_API_KEY`），恢复后 10/10 全绿。

全仓 `mvn -B clean test`：**BUILD SUCCESS，733 全绿**（723 + 新增 10）。

## 五、遗留

1. 未做"真实启动 6 个服务后读 java.exe 命令行"的端到端验证：本机 `target/` 已被
   `mvn clean` 清空，`-Action start` 会触发全量打包（数分钟）且需要 MySQL/Redis 就绪。
   命令行干净这一点由静态闸门 + 子进程继承机制实跑共同保证；建议下次起服务时顺手
   `Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Select CommandLine` 复核一次。
2. 新增 `BAIDU_API_KEY` / `BAIDU_API_SECRET` / `AMAP_API_SECRET` 的注入目前**不改变行为**：
   这三个配置在 `MapApiConfig` 里只是被持有（plan-service 的地理编码实际只用 `amap`
   provider）。注入是为了"配了就该生效"，若将来接百度通道则直接可用。
