package com.tripplanner.common.deploy;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 启动脚本"假就绪"闸门（ISSUE-041）
 *
 * <p>缺陷本体，三条互相独立的假信号：</p>
 * <ol>
 *   <li>{@code Test-HttpUp} 依次试 {@code /actuator/health} 与 {@code /}，只要拿到
 *       2xx/3xx 就判 UP。gateway 的 {@code spaFallbackFilter} 对任意非
 *       {@code /api|/ws|/actuator} 路径恒返回 200 + index.html，于是 health 返回 503
 *       时会回退到 {@code /} 拿到 200 —— 熔断开路、下游全挂时 gateway 照样被判 UP。</li>
 *   <li>基础设施只做 {@code Test-Port 3306}。MySQL crash-recovery 期间端口已监听但
 *       拒绝连接，脚本照样把 6 个服务丢出去（每个仅隔 700ms），故障被淹没在噪音里。</li>
 *   <li>启动前 {@code Remove-Item} 清空日志 —— "上次为什么崩"恰好就写在里面。</li>
 * </ol>
 *
 * <p>本测试既做静态扫描（任何平台都跑），也在 Windows 上做端到端实跑：用 JDK 自带的
 * {@code HttpServer} 在 8086 上模拟一个"health 503 + SPA 兜底 200"的 gateway，
 * 跑一遍 {@code -Action status} 断言它<b>不再</b>被判 UP；再用 health 200 做正对照，
 * 证明检查不是"一律判死"。</p>
 */
class StartScriptFalseReadyTest {

    private static final Path ROOT = locateRepoRoot();
    private static final Path SCRIPT = ROOT.resolve("start-all.ps1");

    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase().contains("win");

    /** gateway 端口：静态资源兜底就发生在这个服务上，本 issue 的主战场 */
    private static final int GATEWAY_PORT = 8086;

    // ==========================================================
    // 闸门 1：健康判定不得回退到 SPA 兜底路径
    // ==========================================================

    @Test
    @DisplayName("就绪判定只认 /actuator/health，不得再回退到 / 等任何其它路径")
    void healthProbeMustNotFallBackToSpaIndex() {
        String text = script();
        assertThat(text)
                .as("脚本应探测 /actuator/health")
                .contains("/actuator/health");
        for (String legacy : List.of("'/actuator/health', '/'", "foreach ($path in @(")) {
            assertThat(text)
                    .as("就绪判定不应再有候选路径列表 %s —— gateway 的 SPA fallback 会让"
                            + "任何非 /api|/ws|/actuator 路径恒返回 200，把 503 的 health 掩盖掉", legacy)
                    .doesNotContain(legacy);
        }
    }

    @Test
    @DisplayName("必须解析 health 响应体里的 status 字段，不得只看 2xx/3xx")
    void healthProbeMustParseStatusField() {
        String text = script();
        assertThat(text)
                .as("必须解析响应体里的 status 字段并拿它和 UP 比较；"
                        + "只看状态码的话，任何返回 200 的路径都会被当成 UP")
                .containsPattern("\"status\"");
        assertThat(text)
                .as("拿不到 status 字段（例如返回的是 index.html）必须判为未就绪")
                .contains("NO_STATUS");
        assertThat(text)
                .as("不得保留『只要不是 4xx/5xx 就算通过』的宽松判定")
                .doesNotContain("StatusCode -ge 200");
    }

    // ==========================================================
    // 闸门 2：数据库就绪必须是真实连接，不是端口监听
    // ==========================================================

    @Test
    @DisplayName("MySQL 就绪必须真连并查出结果，不得只判断端口在 Listen")
    void mysqlReadinessMustBeARealConnection() {
        String text = script();
        assertThat(text)
                .as("应有真实连通性探测（建连接 + SELECT 1），而不是 Test-Port")
                .contains("Wait-MySqlReady");
        assertThat(text)
                .as("应真的执行一条查询来验证账号可用")
                .contains("SELECT 1");
        assertThat(text)
                .as("不应再用 Test-Port 3306 代表『MySQL 已就绪』：crash-recovery 期间"
                        + "端口在 Listen 但拒绝连接，光看端口会放行")
                .doesNotContain("Test-Port 3306");
    }

    @Test
    @DisplayName("必须校验库与关键表存在（缺表是运行期 500 的高发原因）")
    void schemaMustBeVerified() {
        String text = script();
        assertThat(text).as("应校验数据库是否存在").contains("information_schema.schemata");
        assertThat(text).as("应校验关键表是否存在").contains("information_schema.tables");
        assertThat(text)
                .as("期望表清单应从 init-sql/01_schema.sql 解析，表结构演进时无需同步改脚本")
                .contains("01_schema.sql");
    }

    @Test
    @DisplayName("MySQL 口令不得出现在命令行上（走 MYSQL_PWD 进程环境变量）")
    void mysqlPasswordMustStayOffCommandLine() {
        String text = script();
        assertThat(text)
                .as("口令应经 MYSQL_PWD 进程环境变量传递（-p<口令> / --password= 会完整"
                        + "出现在命令行里，任务管理器 / WMI 都能读到明文）")
                .contains("MYSQL_PWD");
        for (String leak : List.of("--password=", "-p$")) {
            assertThat(text).as("不得用 %s 把口令拼进命令行", leak).doesNotContain(leak);
        }
    }

    @Test
    @DisplayName("Redis 就绪必须是真的 PING 回包，不是端口监听")
    void redisMustBeProbedWithRealPing() {
        String text = script();
        assertThat(text).as("应真的发一个 PING 并读回包").contains("PING");
        assertThat(text).as("应识别 +PONG").contains("+PONG");
    }

    // ==========================================================
    // 闸门 3：按依赖分层启动，每层等到真的 UP 才继续
    // ==========================================================

    @Test
    @DisplayName("启动必须按依赖分层，auth 在最先、gateway 在最后，且每层要等到真 UP")
    void startupMustBeDependencyTiered() {
        String text = script();
        assertThat(text).as("应声明 $StartTiers 描述分层启动顺序").contains("$StartTiers");
        assertThat(text)
                .as("auth-service 必须在第一层（其它服务都要拿它的公钥验签）")
                .contains("@('auth-service')");
        assertThat(text)
                .as("gateway 必须在最后一层（它要把请求转发给前面所有服务）")
                .contains("@('gateway')");
        assertThat(text.indexOf("@('auth-service')"))
                .as("auth-service 应在 gateway 之前启动")
                .isLessThan(text.indexOf("@('gateway')"));
        assertThat(text)
                .as("每层启动后必须按该层服务子集等待就绪，而不是无差别 sleep 后继续")
                .containsPattern("Wait-Health\\s+-Timeout\\s+\\$tierTimeout\\s+-Names");
    }

    // ==========================================================
    // 闸门 4：基础设施未就绪必须中止，而不是照常批量启动
    // ==========================================================

    @Test
    @DisplayName("基础设施未就绪时必须中止启动，不得照常把 6 个服务一起丢出去")
    void infraFailureMustAbortBeforeStartingServices() {
        String text = script();
        assertThat(text)
                .as("Ensure-Infra 必须返回就绪与否，供主流程判断")
                .contains("return $infraOk");
        assertThat(text)
                .as("主流程必须检查基础设施结果")
                .contains("if (-not $infraOk)");
        assertThat(text.indexOf("if (-not $infraOk)"))
                .as("启动服务的调用必须在基础设施检查之后（未就绪就批量启动＝连锁失败的开端）")
                .isLessThan(text.lastIndexOf("Start-Services | Out-Null"));
    }

    // ==========================================================
    // 闸门 5：日志归档而不是删除
    // ==========================================================

    @Test
    @DisplayName("重启时必须归档旧日志而不是删除（日志是唯一的事故证据）")
    void logsMustBeArchivedNotDeleted() {
        String text = script();
        assertThat(text).as("应有日志归档").contains("Archive-Log");
        for (String destructive : List.of("Remove-Item $outLog", "Remove-Item $springLog")) {
            assertThat(text)
                    .as("不得直接删除上一轮日志 %s —— 上一轮为什么崩就写在里面", destructive)
                    .doesNotContain(destructive);
        }
    }

    // ==========================================================
    // 闸门 6/7：Windows 端到端实跑 —— 假 gateway 不得被判 UP
    // ==========================================================

    @Test
    @DisplayName("gateway 的 /actuator/health 返回 503 时，status 不得把它报成 UP")
    void gatewayWithDownHealthMustNotBeReportedUp() throws Exception {
        assumeTrue(IS_WINDOWS, "该闸门依赖 Windows 上的 PowerShell");
        String line = statusLineWithFakeGateway(503, "{\"status\":\"DOWN\"}", "<html>index</html>");
        assertThat(line)
                .as("health 返回 503 时，即便 / 能返回 200 + index.html 也不得判 UP（实际状态行：%s）", line)
                .doesNotContain("UP");
    }

    @Test
    @DisplayName("正对照：gateway 的 /actuator/health 返回 UP 时，status 必须报 UP")
    void gatewayWithUpHealthMustBeReportedUp() throws Exception {
        assumeTrue(IS_WINDOWS, "该闸门依赖 Windows 上的 PowerShell");
        String line = statusLineWithFakeGateway(200, "{\"status\":\"UP\"}", "<html>index</html>");
        assertThat(line)
                .as("health 确实返回 UP 时必须判 UP，否则说明检查被写成了『一律判死』（实际状态行：%s）", line)
                .contains("UP");
    }

    // ==========================================================
    // 辅助
    // ==========================================================

    /**
     * 在本机 gateway 端口上起一个假服务：{@code /actuator/health} 返回指定状态，
     * 其它路径一律返回 200 + index.html（模拟 gateway 的 SPA fallback），
     * 然后跑一遍 {@code start-all.ps1 -Action status}，返回状态表里 gateway 那一行。
     */
    private static String statusLineWithFakeGateway(int healthCode, String healthBody, String indexBody)
            throws Exception {
        HttpServer server;
        try {
            server = HttpServer.create(new InetSocketAddress(GATEWAY_PORT), 0);
        } catch (IOException e) {
            assumeTrue(false, "端口 " + GATEWAY_PORT + " 绑定失败（可能正跑着真实 gateway），跳过实跑闸门");
            return "";
        }
        var pool = Executors.newSingleThreadExecutor();
        try {
            byte[] health = healthBody.getBytes(StandardCharsets.UTF_8);
            byte[] index = indexBody.getBytes(StandardCharsets.UTF_8);
            server.createContext("/actuator/health", ex -> {
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(healthCode, health.length);
                ex.getResponseBody().write(health);
                ex.close();
            });
            server.createContext("/", ex -> {
                ex.getResponseHeaders().add("Content-Type", "text/html");
                ex.sendResponseHeaders(200, index.length);
                ex.getResponseBody().write(index);
                ex.close();
            });
            server.setExecutor(pool);
            server.start();
            return runStatusAndPickGatewayLine();
        } finally {
            server.stop(0);
            pool.shutdownNow();
        }
    }

    /** 跑一遍 {@code -Action status}，把状态表里 gateway 那一行的状态文本取回来 */
    private static String runStatusAndPickGatewayLine() throws Exception {
        Path probe = Files.createTempFile("tf-ready-guard", ".ps1");
        Path result = Files.createTempFile("tf-ready-result", ".txt");
        Files.deleteIfExists(result);
        Files.writeString(probe,
                PROBE.replace("__SCRIPT__", SCRIPT.toString())
                        .replace("__RESULT__", result.toString()),
                StandardCharsets.UTF_8);
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    "powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                    "-File", probe.toString());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String stdout = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int code = p.waitFor();
            String verdict = Files.exists(result)
                    ? Files.readString(result, StandardCharsets.UTF_8)
                    : "";
            assertThat(code)
                    .as("PowerShell 探针失败，输出：%s", stdout)
                    .isZero();
            assumeTrue(verdict.contains("LINE=["),
                    "探针没取到 gateway 状态行，输出：" + stdout);
            // 只返回状态文本本身：连同 VERDICT=NOT_UP 一起返回的话，
            // 判"不含 UP"的断言会被探针自己的标记词污染
            int from = verdict.indexOf("LINE=[");
            int to = verdict.indexOf("]", from);
            return to > from ? verdict.substring(from + 6, to) : verdict;
        } catch (IOException e) {
            assumeTrue(false, "本机没有可用的 powershell，跳过实跑闸门：" + e.getMessage());
            return "";
        } finally {
            Files.deleteIfExists(probe);
            Files.deleteIfExists(result);
        }
    }

    /**
     * 探针本体：纯 ASCII（PS 5.1 会把无 BOM 的 .ps1 当 ANSI 读，中文会乱码）。
     * 结果写文件而不是靠 stdout —— PS 5.1 的 Write-Host 未必进得了 Java 的 stdout。
     */
    private static final String PROBE = """
            $ErrorActionPreference = 'Continue'
            $script = '__SCRIPT__'
            $result = '__RESULT__'
            $log = Join-Path $env:TEMP ('tf-status-' + $PID + '.txt')
            Remove-Item $log -ErrorAction SilentlyContinue
            & $script -Action status *> $log
            $txt = ''
            if (Test-Path $log) { $txt = Get-Content $log -Raw }
            Remove-Item $log -ErrorAction SilentlyContinue
            $line = ''
            foreach ($l in ($txt -split "`r?`n")) {
              if ($l -match 'gateway' -and $l -match '8086') { $line = $l.Trim(); break }
            }
            Set-Content -Path $result -Value ('LINE=[' + $line + ']') -Encoding UTF8
            if ($line -match '\\bUP\\b') { Add-Content -Path $result -Value 'VERDICT=UP' -Encoding UTF8 }
            else { Add-Content -Path $result -Value 'VERDICT=NOT_UP' -Encoding UTF8 }
            exit 0
            """;

    private static String script() {
        assertThat(Files.exists(SCRIPT)).as("找不到 start-all.ps1").isTrue();
        return readText(SCRIPT);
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
        List<String> tried = new ArrayList<>();
        for (int i = 0; i < 8 && cursor != null; i++) {
            if (Files.isDirectory(cursor.resolve("init-sql"))) {
                return cursor;
            }
            tried.add(cursor.toString());
            cursor = cursor.getParent();
        }
        throw new IllegalStateException("未能定位仓库根：这些目录都没有 init-sql/ —— " + tried);
    }
}
