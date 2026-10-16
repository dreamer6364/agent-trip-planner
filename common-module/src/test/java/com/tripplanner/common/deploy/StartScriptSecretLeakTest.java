package com.tripplanner.common.deploy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 启动脚本密钥泄露闸门（ISSUE-040）
 *
 * <p>缺陷本体：{@code start-all.ps1} 从 {@code .env} 读出高德 Key 与智谱 LLM Key 后，
 * 用 {@code -Damap.api-key=…} / {@code -DLLM_API_KEY=…} / {@code -DZHIPU_API_KEY=…}
 * 传给 {@code java.exe}。{@code -D} 参数会进入<b>完整命令行</b>，任何本地用户都能用
 * 任务管理器、{@code Get-CimInstance Win32_Process}、{@code wmic} 读到明文 ——
 * 白名单只取指定 key 的设计再正确，也被"取值后走命令行传递"这一步抵消掉了。</p>
 *
 * <p>修法：密钥改走<b>进程环境变量</b>注入。{@code Start-Process} 创建的子进程会在
 * CreateProcess 时继承一份环境快照，密钥不进命令行、不落盘；并且用完即撤，
 * 脚本退出时还原成注入前的值。</p>
 *
 * <p>本测试既做静态扫描（任何平台上都跑），也做一次 Windows 实跑：
 * 解析脚本语法、验证子进程继承机制、跑一遍 {@code -Action status} 后确认环境里
 * 不留任何密钥残留。</p>
 */
class StartScriptSecretLeakTest {

    private static final Path ROOT = locateRepoRoot();
    private static final Path SCRIPT = ROOT.resolve("start-all.ps1");

    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase().contains("win");

    /** 命令行里"一看就是密钥"的 -D 参数名（-DxxxKEY= / -DxxxSECRET= / -DxxxTOKEN= …） */
    private static final Pattern SECRET_JVM_ARG = Pattern.compile(
            "-D[A-Za-z0-9_.-]*(?:KEY|SECRET|PASSWORD|TOKEN|api-key)[A-Za-z0-9_.-]*\\s*=",
            Pattern.CASE_INSENSITIVE);

    /** 服务真正会读、因此必须被注入的密钥（缺一个就会出现"配了却读不到"的静默失效） */
    private static final List<String> REQUIRED_SECRET_KEYS = List.of(
            "AMAP_API_KEY", "AMAP_API_SECRET",
            "BAIDU_API_KEY", "BAIDU_API_SECRET",
            "ZHIPU_API_KEY", "LLM_API_KEY",
            "MYSQL_PASSWORD", "GATEWAY_INTERNAL_TOKEN", "REDIS_PASSWORD");

    /** 删密钥注入时不能顺手删掉的、与密钥无关的 JVM 参数 */
    private static final List<String> KEEP_JVM_ARGS = List.of(
            "-Dfile.encoding=UTF-8", "-Dsun.jnu.encoding=UTF-8", "-Dlogging.file.name");

    // ==========================================================
    // 闸门 1：命令行里不得出现任何密钥
    // ==========================================================

    @Test
    @DisplayName("start-all.ps1 不得用 -D 把任何密钥传进 java.exe 命令行")
    void noSecretMayAppearOnJavaCommandLine() {
        String text = script();
        List<String> offenders = new ArrayList<>();
        Matcher m = SECRET_JVM_ARG.matcher(text);
        while (m.find()) {
            offenders.add(m.group());
        }
        assertThat(offenders)
                .as("以下 -D 参数把密钥放进了 java.exe 命令行（任务管理器 / WMI / wmic 可读明文）：%s", offenders)
                .isEmpty();

        // 逐条钉死本 issue 的三处原文位置，防止后人换个名字又加回来
        for (String legacy : List.of("-Damap.api-key=", "-DLLM_API_KEY=", "-DZHIPU_API_KEY=")) {
            assertThat(text).as("启动脚本不应再出现 %s", legacy).doesNotContain(legacy);
        }
    }

    @Test
    @DisplayName("与密钥无关的 JVM 参数必须保留（防止删过头把 UTF-8 / 日志落盘一起删掉）")
    void nonSecretJvmArgsMustSurvive() {
        String text = script();
        for (String arg : KEEP_JVM_ARGS) {
            assertThat(text).as("启动脚本仍应注入 %s", arg).contains(arg);
        }
    }

    // ==========================================================
    // 闸门 2：白名单必须覆盖服务真正会读的每一个密钥
    // ==========================================================

    @Test
    @DisplayName("$allowedEnvKeys 必须包含服务真正会读的全部密钥（.env 里有值却没进白名单＝静默失效）")
    void whitelistMustCoverEverySecretTheServicesRead() {
        String text = script();
        String block = extractWhitelistBlock(text);
        assertThat(block)
                .as("脚本里应能定位到 $allowedEnvKeys = @( ... ) 白名单定义")
                .isNotNull();
        List<String> missing = new ArrayList<>();
        for (String key : REQUIRED_SECRET_KEYS) {
            if (!block.contains("'" + key + "'")) {
                missing.add(key);
            }
        }
        assertThat(missing)
                .as("白名单缺少以下密钥（服务读得到 .env 却拿不到值，故障表现为「配了没生效」）：%s", missing)
                .isEmpty();
    }

    // ==========================================================
    // 闸门 3：密钥不得被持久化 / 打印
    // ==========================================================

    @Test
    @DisplayName("不得把密钥写进持久化环境（setx / Machine / User 作用域）")
    void secretsMustNeverBePersisted() {
        String text = script();
        assertThat(text)
                .as("不得用 setx 持久化密钥：注册表里的值对所有进程可见，且删不干净")
                .doesNotContain("setx");

        List<String> offenders = new ArrayList<>();
        Matcher m = Pattern.compile(
                "SetEnvironmentVariable\\s*\\([^)]*'(?:Machine|User)'", Pattern.CASE_INSENSITIVE)
                .matcher(text);
        while (m.find()) {
            offenders.add(m.group());
        }
        assertThat(offenders)
                .as("密钥只能写在 Process 作用域（随进程消亡），不得写 Machine/User：%s", offenders)
                .isEmpty();
    }

    @Test
    @DisplayName("不得把密钥值打印到控制台/日志（Write-* 语句里不得出现密钥变量）")
    void secretsMustNeverBePrinted() {
        String text = script();
        for (String dead : List.of("$AmapKey", "$LlmKey")) {
            assertThat(text)
                    .as("脚本里不应再存在装载密钥明文的变量 %s（它只会被拼进命令行或被打印）", dead)
                    .doesNotContain(dead);
        }
        List<String> offenders = new ArrayList<>();
        Matcher m = Pattern.compile(
                "Write-[A-Za-z]+.*(\\$secrets\\[|\\$env:(?:AMAP|BAIDU|ZHIPU|LLM|MYSQL|GATEWAY|REDIS))",
                Pattern.CASE_INSENSITIVE).matcher(text);
        while (m.find()) {
            offenders.add(m.group());
        }
        assertThat(offenders)
                .as("以下输出语句会把密钥值打到控制台：%s（告警里只能出现密钥的**名字**）", offenders)
                .isEmpty();
    }

    // ==========================================================
    // 闸门 4：注入窗口必须收窄，用完即撤
    // ==========================================================

    @Test
    @DisplayName("智谱 Key 只注入 plan-service 并在启动后立刻撤掉，不得全服务常驻")
    void llmKeyMustBeScopedToPlanService() {
        String text = script();
        assertThat(text)
                .as("应声明 $llmOnlyKeys 把智谱 Key 与其它密钥分开处理")
                .contains("$llmOnlyKeys");
        assertThat(text)
                .as("plan-service 启动后必须立刻撤掉智谱 Key（子进程已复制走环境快照，不受影响）")
                .containsPattern("Restore-InjectedEnv\\s+-Name\\s+\\$llmOnlyKeys");
    }

    @Test
    @DisplayName("密钥还原必须覆盖所有退出路径：要么每个提前 exit 前都还原，要么由 finally 统一兜住")
    void everyEarlyExitMustRestoreSecretsFirst() {
        List<String> lines = script().lines().toList();
        Pattern earlyExit = Pattern.compile("(?i)\\bexit\\s+\\d+");

        List<String> offenders = new ArrayList<>();
        int guarded = 0;
        boolean inBlockComment = false;
        for (int i = 0; i < lines.size(); i++) {
            String raw = lines.get(i);
            // 块注释 <# ... #> 里的文字（例如解释"故障被 exit 0 掩盖"）不是退出语句；
            // 只按行首 # 跳过会漏掉块注释，往后每写一条解释性注释都可能误报
            if (inBlockComment) {
                if (raw.contains("#>")) {
                    inBlockComment = false;
                }
                continue;
            }
            if (raw.contains("<#")) {
                if (!raw.contains("#>")) {
                    inBlockComment = true;
                }
                continue;
            }
            if (raw.trim().startsWith("#")) {
                continue;
            }
            if (!earlyExit.matcher(raw).find()) {
                continue;
            }
            boolean restored = raw.contains("Restore-InjectedEnv")
                    || (i > 0 && lines.get(i - 1).contains("Restore-InjectedEnv"));
            if (restored) {
                guarded++;
            } else {
                offenders.add((i + 1) + ": " + raw.trim());
            }
        }
        assertThat(offenders)
                .as("以下提前 exit 会跳过密钥还原，把明文留在调用者的会话里：%s", offenders)
                .isEmpty();

        String text = script();
        // 还原路径必须真的存在，且允许两种形态：逐个守在提前 exit 旁，或由 finally 统一兜住。
        // 后者更强 —— 以后新增退出路径时不需要每处都记得补一行还原。
        boolean finallyGuarded = Pattern.compile("finally\\s*\\{[^}]*Restore-InjectedEnv", Pattern.DOTALL)
                .matcher(text).find();
        assertThat(guarded > 0 || finallyGuarded)
                .as("没有任何密钥还原路径：既没有守着提前 exit 的 Restore-InjectedEnv，"
                        + "也没有 finally 块里的统一还原 —— 还原调用是否被误删？")
                .isTrue();

        assertThat(text)
                .as("主流程应收敛为单一出口 exit $exitCode，还原放在出口前统一执行")
                .contains("exit $exitCode");
        assertThat(text.indexOf("Restore-InjectedEnv"))
                .as("末尾的密钥还原必须在 exit $exitCode 之前")
                .isLessThan(text.lastIndexOf("exit $exitCode"));
    }

    // ==========================================================
    // 闸门 5：子进程必须能继承到环境变量
    // ==========================================================

    @Test
    @DisplayName("不得使用 -UseNewEnvironment（它会让子进程拿不到注入的密钥）")
    void childProcessesMustInheritEnvironment() {
        assertThat(script())
                .as("-UseNewEnvironment 会丢弃本进程环境，密钥注入链路会整条断掉")
                .doesNotContain("-UseNewEnvironment");
    }

    // ==========================================================
    // 闸门 6：.env 不得入库
    // ==========================================================

    @Test
    @DisplayName(".gitignore 必须忽略 .env（密钥文件的最后一道保险）")
    void dotEnvMustBeGitIgnored() {
        Path gitignore = ROOT.resolve(".gitignore");
        assertThat(Files.exists(gitignore)).as("找不到 .gitignore").isTrue();
        List<String> lines = readText(gitignore).lines().map(String::trim).toList();
        assertThat(lines)
                .as(".gitignore 里应有独立一行 .env")
                .contains(".env");
    }

    // ==========================================================
    // 闸门 7：Windows 实跑 —— 语法可解析、子进程能继承、跑完不留残留
    // ==========================================================

    @Test
    @DisplayName("脚本能被 PowerShell 解析、子进程能继承进程级环境变量、跑完不在环境里留下密钥")
    void scriptParsesAndLeavesNoSecretResidue() throws Exception {
        assumeTrue(IS_WINDOWS, "该闸门依赖 Windows 上的 PowerShell");

        Path probe = Files.createTempFile("tf-secret-guard", ".ps1");
        Files.writeString(probe, PROBE.replace("__SCRIPT__", SCRIPT.toString()), StandardCharsets.UTF_8);
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    "powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                    "-File", probe.toString());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int code = p.waitFor();
            assertThat(code)
                    .as("PowerShell 探针失败（2=语法错误 3=子进程继承不到 4=密钥残留 5=脚本没跑起来），输出：%s", output)
                    .isZero();
        } catch (IOException e) {
            assumeTrue(false, "本机没有可用的 powershell，跳过实跑闸门：" + e.getMessage());
        } finally {
            Files.deleteIfExists(probe);
        }
    }

    // ==========================================================
    // 辅助
    // ==========================================================

    private static final String PROBE = """
            $ErrorActionPreference = 'Continue'
            $script = '__SCRIPT__'
            if (-not (Test-Path $script)) { Write-Host "NO_SCRIPT"; exit 6 }

            # 1) the launcher must be parseable by PowerShell
            $errs = $null; $tokens = $null
            [System.Management.Automation.Language.Parser]::ParseFile($script, [ref]$tokens, [ref]$errs) | Out-Null
            if ($errs.Count -gt 0) { $errs | Select-Object -First 3 | ForEach-Object { Write-Host $_.Message }; exit 2 }

            # 2) drop env vars that differ only in case: .NET's ProcessStartInfo env dictionary is
            #    case-insensitive, so http_proxy + HTTP_PROXY makes Start-Process throw
            #    "item has already been added" - unrelated to what this gate is verifying
            $seen = @{}
            foreach ($n in @([Environment]::GetEnvironmentVariables('Process').Keys | ForEach-Object { [string]$_ })) {
                $l = $n.ToLowerInvariant()
                if ($seen.ContainsKey($l)) { [Environment]::SetEnvironmentVariable($n, $null, 'Process') } else { $seen[$l] = $true }
            }

            # 3) the child must inherit process-scope env vars - the only mechanism this fix relies on
            $name = 'TF_GUARD_SECRET'; $val = 'zz-plain-123'
            [Environment]::SetEnvironmentVariable($name, $val, 'Process')
            $out = Join-Path $env:TEMP ('tf-guard-' + $PID + '.txt')
            Remove-Item $out -ErrorAction SilentlyContinue
            Start-Process -FilePath "$env:ComSpec" -ArgumentList @('/c', "set $name") -RedirectStandardOutput $out -WindowStyle Hidden -Wait
            $inherited = $false
            if (Test-Path $out) { $inherited = ((Get-Content $out -Raw) -match [regex]::Escape($val)) }
            Remove-Item $out -ErrorAction SilentlyContinue
            [Environment]::SetEnvironmentVariable($name, $null, 'Process')
            if (-not $inherited) { Write-Host 'CHILD_DID_NOT_INHERIT'; exit 3 }

            # 4) run the launcher (the status branch starts nothing) and require zero secret residue
            $keys = @('AMAP_API_KEY','AMAP_API_SECRET','BAIDU_API_KEY','BAIDU_API_SECRET','ZHIPU_API_KEY','LLM_API_KEY','MYSQL_PASSWORD','GATEWAY_INTERNAL_TOKEN','REDIS_PASSWORD')
            $before = @{}
            foreach ($k in $keys) { $before[$k] = [Environment]::GetEnvironmentVariable($k, 'Process') }
            $statusLog = Join-Path $env:TEMP ('tf-status-' + $PID + '.txt')
            Remove-Item $statusLog -ErrorAction SilentlyContinue
            & $script -Action status *> $statusLog
            foreach ($k in $keys) {
                if ([Environment]::GetEnvironmentVariable($k, 'Process') -ne $before[$k]) { Write-Host "RESIDUE:$k"; exit 4 }
            }
            $ran = (Test-Path $statusLog) -and ((Get-Content $statusLog -Raw) -match '\\u670d\\u52a1\\u72b6\\u6001')
            Remove-Item $statusLog -ErrorAction SilentlyContinue
            if (-not $ran) { Write-Host 'SCRIPT_DID_NOT_RUN'; exit 5 }
            exit 0
            """;

    private static String script() {
        assertThat(Files.exists(SCRIPT)).as("找不到 start-all.ps1").isTrue();
        return readText(SCRIPT);
    }

    /** 取出 {@code $allowedEnvKeys = @( ... )} 的括号内容 */
    private static String extractWhitelistBlock(String text) {
        Matcher start = Pattern.compile("\\$allowedEnvKeys\\s*=\\s*@\\(").matcher(text);
        if (!start.find()) {
            return null;
        }
        int depth = 1;
        int i = start.end();
        while (i < text.length() && depth > 0) {
            char c = text.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            }
            i++;
        }
        return depth == 0 ? text.substring(start.end(), i - 1) : null;
    }

    private static String readText(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取失败: " + file, e);
        }
    }

    private static Path locateRepoRoot() {
        Path cursor = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        for (int i = 0; i < 8 && cursor != null; i++) {
            if (Files.isDirectory(cursor.resolve("init-sql"))) {
                return cursor;
            }
            cursor = cursor.getParent();
        }
        throw new IllegalStateException("未能定位仓库根：任何父目录都没有 init-sql/（user.dir="
                + System.getProperty("user.dir") + "）");
    }
}
