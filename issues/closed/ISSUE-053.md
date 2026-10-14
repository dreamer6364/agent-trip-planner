# ISSUE-053 · 测试数据使用伪 BCrypt 哈希，演示账号实际无法登录

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-053 |
| 优先级 | **P2** |
| 模块 | init-sql |
| 类型 | 数据-测试 |
| 状态 | **CLOSED**（已修复 · v1.38.53 · 2026-10-14） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发 |
| 复核 | 测试（守卫 10 项全绿 + 两级反向验证） |

## 位置（原）

`init-sql/03_test_data.sql:11-15`

## 问题描述（原始）

注释声明"密码均为: Test@123 (BCrypt 加密)"，但三个用户的 `password_hash` 完全相同，
且该哈希 base64 主体长 56 字符（BCrypt 标准必须 53，总长 60），是手写占位串。
同时明文口令写在注释里，且脚本被 docker-compose 挂进 init 目录自动执行。

## 根因分析

### 表层：哈希是"手写出来的"，不是算出来的

```
$2a$10$N.zmdr9k7uOCQb376NoUnuTJ8iYqiSJFqOQJ8qQ8qQ8qQ8qQ8qQ8q
     ^^^^ 看起来像 salt，但 base64 主体长度不对（56 ≠ 53）
```

BCrypt 的 53 字符主体 = 16 字节 salt + bcrypt 摘要的自定义 base64 编码，**只能由
实现产出**。手写必然长度/字符集不对，`BCryptPasswordEncoder.matches()` 只会返回
false（严重些直接抛非法 salt）—— 三个演示账号因此**全都登不进去**。

### 深层：三份相同 —— 说明连"独立加盐"这件事都没意识到

BCrypt 的核心性质就是**每个哈希自带随机 salt**，同一明文编码两次结果也不同。
三个账号共用一条哈希，说明作者把 `password_hash` 当成"口令的常量映射"来理解，
即把它当成 MD5 那种无盐摘要。这正是它只能是手写占位串的原因。

### 放大项：脚本被自动执行 + 口令明文在注释里

`docker-compose.yml` 把整个 `init-sql/` 挂到 `/docker-entrypoint-initdb.d`，
MySQL 镜像会执行这一层的每个 `*.sql`。于是：

- 弱口令演示账号会被灌进**每一个新建的库**（包括别人本地、CI、乃至误用的类生产库）；
- 口令明文随库 dump、建库日志一起扩散。

## 影响

演示/测试账号无法登录，e2e 与联调受阻；弱口令账号随建库自动分发。

## 修复方案

1. **真哈希**：用 `BCryptPasswordEncoder(10)`（与 `SecurityConfig` 同一强度）生成三条，
   各自独立加盐。口令仍是 `Test@123`（满足 8-72 且含大小写+数字+特殊字符）。
   生成工具固化为 `scripts/demo-password-hash.java`（JDK 21 单文件源码执行）。
2. **移出自动初始化层**：`init-sql/03_test_data.sql` → `init-sql/manual/03_test_data.sql`。
   MySQL 镜像的入口脚本用 `/docker-entrypoint-initdb.d/*` 遍历并按扩展名分派，
   子目录名不匹配 `*.sql` 会被忽略 —— 演示数据从此必须显式手工执行。
   编号 03 保留，维持 01 → 02 → 03 → 04 的阅读顺序。
3. **口令明文只留一处**：从 SQL 注释删除，写进新增的 `init-sql/README.md`
   （含"哪些文件自动执行"、手工加载命令、账号表）。守卫测试里保留明文是**必须的** ——
   只有拿着明文才能证明"账号真的能登录"。
4. **工具链同步**：`scripts/verify-init-sql.sh` 的漂移库基线改从 `manual/` 取演示数据
   （否则基线初始化那一步就会失败）；仓库 `README.md` 的加载命令同步更新。

## 验证

新增 `auth-service/src/test/java/com/tripplanner/auth/initsql/DemoAccountPasswordTest.java`
（10 项，全绿）：

| 类别 | 断言 |
|---|---|
| 行为 | 三个哈希逐个 `BCryptPasswordEncoder(10).matches("Test@123", h)` 为真 |
| 格式 | 正则 `^\$2[aby]\$\d{2}\$[./A-Za-z0-9]{53}$`，总长 60 |
| 加盐 | 三个哈希互不相同；salt 前 29 字符互不相同 |
| 位置 | 演示脚本在 `manual/`；`init-sql/*.sql` 这一层无演示数据脚本 |
| 明文 | SQL 里无口令明文、无"密码均为"式注释 |
| 残留 | init-sql 全目录不含 ISSUE-053 那条伪哈希 |
| 同步 | `init-sql/README.md` / `verify-init-sql.sh` / `README.md` 三处路径一致 |

**反向验证 A**（旧文件还原回自动初始化层）：`git checkout HEAD -- init-sql/03_test_data.sql`
→ **红 3 项**：

```
init-sql/03_test_data.sql 仍在自动初始化层 —— MySQL 镜像会执行这一层的 *.sql，
    弱口令演示账号会被自动灌进每一个新建的库
自动初始化层出现了演示/测试数据脚本，它们会随建库被自动执行
这些文件仍写着 ISSUE-053 的手写伪哈希
```

**反向验证 B**（新文件是重命名，HEAD 无对应版本，改用语义退化）：
三账号共用同一哈希 + 第三个截断到 56 字符 + 明文口令写回注释 → **红 3 项**，取证：

```
不是合法的 BCrypt 哈希（需 $2a|$2b|$2y + $nn$ + 53 字符 base64，总长 60）：
    $2a$10$EeeNtJieRVWkvMKol9QVHOwFXfORA.YfgFx.5UlkIho8DCPla（实际长度 56）
用文档里的演示口令登录 demo@tripplanner.com 会失败：matches() 返回 false
演示数据 SQL 里出现了口令明文 —— 它会随库 dump / 建库日志扩散
```

单独只退化成"三账号共用同一条真哈希"（长度合法、能 matches，只是没各自加盐）→
**红 1 项**：

```
三个演示账号的哈希完全相同 —— 说明是复制粘贴的占位串，未独立加盐
```

恢复后 **10/10 全绿**；`bash -n scripts/verify-init-sql.sh` 语法通过；
全仓 `mvn -B clean test` 通过。

## 复核结论

哈希由真实实现产出且逐条验过 `matches()`，演示数据不再随建库自动灌入，口令明文
收敛到一份文档。两级反向验证都能复现修复前的失效模式（伪哈希、字面量复制、
明文回注释、脚本回到自动执行层）。**同意关闭。**

## 遗留

- `scripts/verify-init-sql.sh` 需要真实 MySQL 客户端才能跑（本机库缺表，未实跑）；
  本次只做了 `bash -n` 语法校验与路径同步的静态断言。
- 演示口令 `Test@123` 仍是弱口令：它只为本地联调存在，**任何共享/生产环境都不要
  加载 `manual/03_test_data.sql`**，已在 `init-sql/README.md` 顶部用表格与警示写明。
