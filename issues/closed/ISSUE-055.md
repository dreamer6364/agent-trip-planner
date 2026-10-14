# ISSUE-055 · maven-wrapper.jar 未入库，无系统 Maven 的全新克隆环境构建失败

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-055 |
| 优先级 | **P2** |
| 模块 | 构建 |
| 类型 | 构建-可靠性 |
| 状态 | **CLOSED**（已修复 · v1.38.55 · 2026-10-14） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发 |
| 复核 | 测试（守卫 20 项全绿 + 真跑 mvnw + 两级反向验证） |

## 位置（原）

`.gitignore:16`；`start-all.ps1:464-478`（`Get-MvnExe`）/ `:497-500`（`Build-Backend`）

## 问题描述（原始）

`.gitignore` 忽略 `.mvn/wrapper/maven-wrapper.jar`，该文件实际存在于磁盘但未入库
（`git ls-files .mvn` 只有 `.properties`）。`start-all.ps1` 的 `Get-MvnExe` 在找不到
系统 `mvn` 时会回退使用该 jar。于是只装 JDK 的干净机器 clone 后构建直接失败，README
的快速开始流程不可复现。

## 根因分析

### 1) `*.jar` 这条规则粒度太粗：把"构建入口"当成了"构建产物"

`.gitignore` 有两条规则会命中它：第 16 行一条专项规则，第 134 行"编译输出"段的
`*.jar`。`*.jar` 的本意是"别提交编译出来的 jar"，但 Maven Wrapper 的引导 jar 是
**构建入口本身** —— 它必须先在仓库里，才能被用来准备 Maven。规则对它一视同仁，
结果是：**文件只在某个人的磁盘上存在，全新克隆里没有它**，而恰恰是"没装 Maven"的
机器才需要它。

> gitignore 的例外必须写在被它覆盖的规则**之后**才生效（后规则覆盖先规则）。
> 本次把 `!.mvn/wrapper/maven-wrapper.jar` 放在文件末尾的「构建引导」段，
> 并在注释里写明这个顺序约束 —— 有人整理 `.gitignore` 时挪动位置就会让它失效。

### 2) 真正难修的是失败方式：静默且指向错误

jar 缺失时 `java -cp <不存在的 jar> org.apache.maven.wrapper.MavenWrapperMain` 只会
打印一句 `Could not find or load main class`。用户看到它，无法判断该去**装 Maven**
还是**重新 clone**（或者怀疑 JDK 坏了）。`start-all.ps1` 也没把路堵在明处 —— 它只在
"Maven 和 Java 都没有"时才报错，"有 Java 但 jar 缺失"这条组合直接掉进上面那句。

### 3) 仓库缺标准 wrapper 入口

此前只有 `.mvn/wrapper/` 里的 jar 与 properties，没有 `mvnw` / `mvnw.cmd`。除了
`start-all.ps1` 内部自己拼 `java -cp`，没有任何"照着 README 敲一行就能构建"的入口。

## 修复内容

1. **`.gitignore`**：删掉第 16 行那条专项忽略（留出说明），在文件末尾新增
   「构建引导」段并写入 `!.mvn/wrapper/maven-wrapper.jar`；`git add -f` 让 63KB 的
   jar 真正入库。
2. **新增 `mvnw`（sh）与 `mvnw.cmd`**：
   - 两者都直接启动仓库内的引导 jar（`org.apache.maven.wrapper.MavenWrapperMain`），
     自身不下载任何东西；由 Wrapper 按 `maven-wrapper.properties` 的 `distributionUrl`
     准备 Maven 3.9.6（仅首次联网，之后缓存在 `~/.m2/wrapper/dists`）；
   - `mvnw` 用 `exec`、`mvnw.cmd` 用 `exit /b %ERRORLEVEL%` —— **退出码必须原样透传**，
     否则构建失败会被吞成成功（`start-all.ps1` 与 CI 都依赖它判成败）；
   - 两者在 jar 缺失时打印 `[mvnw] missing .mvn/wrapper/maven-wrapper.jar` 并给出
     两条下一步（恢复 jar / 装 Maven 3.8+）；
   - **两个脚本全 ASCII**：`cmd.exe` 按系统 ANSI 码页解码 `.cmd`，UTF-8 中文注释会
     变成乱码（首版就变成了 `夈€?@REM`，被当成命令执行）；
   - `mvnw.cmd` 用 `for %%i in ("%~dp0.")` 去掉路径末尾反斜杠：带尾反斜杠的路径放进
     引号会**转义掉结束引号**，把下一个参数吞掉，java 只打印用法（本机实测踩到）；
   - `mvnw` 在 Git Bash / Cygwin 下用 `cygpath -w` 把路径转成 Windows 形式，
     不再依赖 MSYS 的隐式路径转换（`MSYS2_ARG_CONV_EXCL` 一设就失效）。
3. **`start-all.ps1`**：新增 `Get-WrapperJar`；`Build-Backend` 在动用 wrapper 之前
   先 `Test-Path` 引导 jar，缺失时打印三条可执行的下一步（装 Maven 3.8+ / 设
   `$env:MVN_CMD` / `git checkout -- .mvn\wrapper\maven-wrapper.jar`）；有 Maven 时
   仍优先用系统 Maven，`~/.m2/wrapper/dists` 的缓存分发优先于 wrapper jar（不重复下载）。
4. **README**：环境要求写明"Maven 3.8+，也可不装（仓库自带 mvnw）"；测试段补
   `.\mvnw.cmd -o test`。
5. **`.gitattributes`**：补 `mvnw text eol=lf` / `mvnw.cmd text eol=crlf`，并
   `git update-index --chmod=+x mvnw`。`mvnw` **没有扩展名**，不受既有 `*.sh text eol=lf`
   规则保护，而本机 `core.autocrlf=true` 会把它检成 CRLF —— Linux 上 shebang 变成
   `#!/bin/sh^M` 直接 `bad interpreter`，恰好毁掉它最该派上用场的环境（这类问题在
   Windows 上完全看不出来，只会在别人的 CI 里爆）。
6. 新增 `scripts/verify-build-bootstrap.mjs`（20 项）。

## 守卫与反向验证

**正向 20/20 全绿**（8 行为 + 12 契约）：

- 行为：`git check-ignore --no-index` 退出 1（**必须带 `--no-index`**，否则 jar 已在
  索引里会被直接判"未被忽略"，测不出干净克隆的情形）、`git ls-files .mvn` 含该 jar、
  jar 魔数为 `PK` 且含 `MavenWrapperMain.class`、`mvnw.cmd -v` 与 `bash mvnw -v` 真跑出
  `Apache Maven 3.9.6`、**把 jar 藏起来后两个脚本都报 missing 而不是 class not found**、
  "模拟干净克隆：只带 `.mvn` + `pom.xml` + `mvnw` 也能起 Maven"。
- 契约：例外必须在 `*.jar` 之后、无残留直接忽略规则、两个脚本的 jar 路径 / 主类 /
  退出码 / ASCII / `exec "$@"`、`start-all.ps1` 里 `Test-Path` 必须**早于**
  `MavenWrapperMain` 调用、提示含 `Maven 3.8+` 与 `MVN_CMD`、`distributionUrl`
  为 https 且锁 3.9.6、`.gitattributes` 把 `mvnw` 钉成 LF、`mvnw` 在 git 索引里是
  100755、README 提到 mvnw。

**反向验证 A**（`.gitignore` / `start-all.ps1` / `README.md` 还原 HEAD）→ **红 6 项**：

- `check-ignore 退出码 0（1 = 未被忽略，0 = 被忽略）`
- `.gitignore 里找不到 !.mvn/wrapper/maven-wrapper.jar 例外`
- `第 16 行仍在直接忽略 .mvn/wrapper/maven-wrapper.jar`
- `Build-Backend 里没有 Test-Path 检查引导 jar —— jar 缺失时会退化成 class not found`
- `提示里没说需要 Maven 3.8+`
- `README 没提 mvnw（没装 Maven 的人无从下手）`

**反向验证 B**（新增文件无 HEAD 版本，改用语义退化）各红：

| 退化 | 红 | 取证 |
|---|---|---|
| `mvnw.cmd` 去掉 jar 存在性检查 | 1 | `没有说清楚缺的是什么，实际输出：错误: 找不到或无法加载主类 ...MavenWrapperMain` |
| `mvnw.cmd` 退出码吞成 0 | 1 | `没有透传退出码（构建失败会被吞成 0）` |
| `.gitignore` 例外搬到 `*.jar` 之前 | 2 | `例外在第 13 行，却被第 14 行的 *.jar 覆盖了` / `check-ignore 退出码 0` |
| `mvnw` 去掉 `exec` | 1 | `没有用 exec —— 退出码与信号都会被脚本吞掉` |
| 去掉 `.gitattributes` 的 eol 规则 | 1 | `.gitattributes 里没有 mvnw text eol=lf —— 本机 core.autocrlf=true 会把它检成 CRLF` |
| `git update-index --chmod=-x mvnw` | 1 | `mvnw 的索引模式是 100644，应为 100755（可执行）` |

恢复后 20/20 全绿。`start-all.ps1` 经 PowerShell `Parser::ParseFile` 语法检查通过；
全仓 `mvn -B clean test` 通过。

## 复核结论

"构建能不能起得来"这件事原本完全依赖"谁的机器上碰巧有这个 jar"，且失败时给出的
信息指向错误。现在引导 jar 随仓库分发、有标准入口、缺件时报的是可执行动作，并且
每一条都有断言盯住（含"例外必须在 `*.jar` 之后"这种最容易被人整理文件时挪坏的约束）。
两级反向验证均能复现修复前的失效模式。**同意关闭。**

## 遗留

- `mvnw` 首次运行仍需联网下载 Maven 3.9.6 分发（缓存在 `~/.m2/wrapper/dists`）。
  完全离线的环境需预置该目录，或把分发打进镜像。
- 未真机验证 Linux/macOS 上的 `./mvnw`（本机为 Windows，sh 版仅在 Git Bash 下跑通）；
  `cygpath` 分支在纯 Linux 不生效，路径保持原样。
