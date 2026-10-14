package com.tripplanner.auth.initsql;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * init-sql 演示账号口令守卫（ISSUE-053）。
 *
 * <p>曾经的 {@code 03_test_data.sql} 里三个演示账号共用一条手写占位串：
 * 长度不是 BCrypt 标准的 60、base64 主体也不是 53，{@code BCryptPasswordEncoder.matches()}
 * 只会返回 false（或直接抛非法 salt），演示账号根本登不进去；更糟的是口令明文写在
 * 注释里，而这个文件又挂在 docker-entrypoint-initdb.d 下被自动执行。
 *
 * <p>本测试把三件事钉死：
 * <ol>
 *   <li>哈希必须是<b>真</b> BCrypt，且能被 {@code matches()} 验过 —— 手写/复制/截断都会红；</li>
 *   <li>演示数据不得出现在自动初始化层（子目录 manual/ 不会被 MySQL 镜像执行）；</li>
 *   <li>口令明文不写在 SQL 里，只写在 init-sql/README.md 与本文档化的加载方式中。</li>
 * </ol>
 *
 * <p>口令明文出现在这里是必须的：只有拿着明文才能证明"账号真的能登录"。
 * SQL 文件里则不出现（那里的内容会随库 dump / 建库日志扩散）。
 */
class DemoAccountPasswordTest {

    /** 演示账号统一口令；与 init-sql/README.md 保持一致。 */
    private static final String DEMO_PASSWORD = "Test@123";

    /** ISSUE-053 里那条手写占位串 —— 它绝不能在任何 .sql 里再出现。 */
    private static final String FAKE_HASH_MARKER = "N.zmdr9k7uOCQb376NoUnuTJ8iYqiSJFqOQJ8qQ8qQ8qQ8qQ8qQ8q";

    private static final Pattern USER_ROW =
            Pattern.compile("\\('([^']*)',\\s*'([^']*)',\\s*'([^']*)'");

    private static final Pattern BCRYPT =
            Pattern.compile("^\\$2[aby]\\$\\d{2}\\$[./A-Za-z0-9]{53}$");

    private static final Path ROOT = locateRepoRoot();
    private static final Path INIT_DIR = ROOT.resolve("init-sql");
    private static final Path DEMO_SQL = INIT_DIR.resolve("manual/03_test_data.sql");

    // ---------- 位置：演示数据不得出现在自动初始化层 ----------

    @Test
    @DisplayName("演示数据脚本必须位于 manual/ 子目录，不能被 docker 自动执行")
    void demoDataMustLiveOutsideAutoInitLayer() {
        assertTrue(Files.isRegularFile(DEMO_SQL),
                "找不到演示数据脚本：" + DEMO_SQL);
        assertFalse(Files.isRegularFile(INIT_DIR.resolve("03_test_data.sql")),
                "init-sql/03_test_data.sql 仍在自动初始化层 —— MySQL 镜像会执行这一层的 *.sql，"
                        + "弱口令演示账号会被自动灌进每一个新建的库");
    }

    @Test
    @DisplayName("自动初始化层（init-sql/*.sql）不得包含演示/测试数据脚本")
    void autoInitLayerHasNoDemoData() {
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.list(INIT_DIR)) {
            for (Path p : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                String name = p.getFileName().toString();
                if (name.endsWith(".sql") && name.toLowerCase().matches(".*(test[_\\-]?data|demo|seed).*")) {
                    offenders.add(name);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        assertEquals(List.of(), offenders,
                "自动初始化层出现了演示/测试数据脚本，它们会随建库被自动执行");
    }

    // ---------- 哈希本身：真 BCrypt + 能登录 ----------

    @Test
    @DisplayName("三个演示账号都要有独立加盐的 BCrypt 哈希")
    void eachAccountHasItsOwnSaltedHash() {
        List<String[]> rows = userRows();
        assertEquals(3, rows.size(), "演示账号应有 3 个，实际 " + rows.size());

        Set<String> hashes = new HashSet<>();
        Set<String> salts = new HashSet<>();
        for (String[] row : rows) {
            String hash = row[2];
            assertTrue(BCRYPT.matcher(hash).matches(),
                    "不是合法的 BCrypt 哈希（需 $2a|$2b|$2y + $nn$ + 53 字符 base64，总长 60）："
                            + hash + "（实际长度 " + hash.length() + "）");
            hashes.add(hash);
            salts.add(hash.substring(0, Math.min(29, hash.length())));
        }
        assertEquals(3, hashes.size(),
                "三个演示账号的哈希完全相同 —— 说明是复制粘贴的占位串，未独立加盐");
        assertEquals(3, salts.size(), "三个哈希的 salt 前 29 字符相同，不是各自加盐");
    }

    @Test
    @DisplayName("每个哈希都能被 BCryptPasswordEncoder(10) 验过 —— 演示账号真的能登录")
    void everyHashMatchesDemoPassword() {
        BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(10);
        for (String[] row : userRows()) {
            String email = row[1];
            String hash = row[2];
            try {
                assertTrue(encoder.matches(DEMO_PASSWORD, hash),
                        "用文档里的演示口令登录 " + email + " 会失败：matches() 返回 false");
            } catch (RuntimeException ex) {
                fail("校验 " + email + " 的哈希时抛异常（伪哈希的典型症状）：" + ex, ex);
            }
        }
    }

    @Test
    @DisplayName("三个演示邮箱都在，且与文档一致")
    void demoEmailsPresent() {
        List<String> emails = new ArrayList<>();
        for (String[] row : userRows()) {
            emails.add(row[1]);
        }
        assertTrue(emails.contains("admin@tripplanner.com"), "缺 admin@tripplanner.com");
        assertTrue(emails.contains("test@tripplanner.com"), "缺 test@tripplanner.com");
        assertTrue(emails.contains("demo@tripplanner.com"), "缺 demo@tripplanner.com");
    }

    // ---------- 明文口令与已知伪哈希 ----------

    @Test
    @DisplayName("SQL 文件里不得出现明文口令")
    void noPlainPasswordInsideSql() {
        String sql = read(DEMO_SQL);
        assertFalse(sql.contains(DEMO_PASSWORD),
                "演示数据 SQL 里出现了口令明文 —— 它会随库 dump / 建库日志扩散；"
                        + "口令只应写在 init-sql/README.md");
        assertFalse(sql.contains("密码均为"), "仍在用「密码均为: xxx」式注释");
    }

    @Test
    @DisplayName("init-sql 全目录不得残留 ISSUE-053 的手写伪哈希")
    void noFakeHashAnywhere() throws IOException {
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(INIT_DIR)) {
            for (Path p : (Iterable<Path>) files.filter(x -> x.toString().endsWith(".sql"))::iterator) {
                if (read(p).contains(FAKE_HASH_MARKER)) {
                    offenders.add(ROOT.relativize(p).toString());
                }
            }
        }
        assertEquals(List.of(), offenders, "这些文件仍写着 ISSUE-053 的手写伪哈希");
    }

    // ---------- 文档与工具链同步 ----------

    @Test
    @DisplayName("init-sql/README.md 写明了手动加载方式与演示口令")
    void initSqlReadmeDocumentsManualLoad() {
        Path readme = INIT_DIR.resolve("README.md");
        assertTrue(Files.isRegularFile(readme), "缺少 init-sql/README.md");
        String text = read(readme);
        assertTrue(text.contains("manual/03_test_data.sql"),
                "README 未说明演示数据的实际路径");
        assertTrue(text.contains(DEMO_PASSWORD),
                "README 未写明演示口令 —— 口令明文应当只出现在这份文档里");
    }

    @Test
    @DisplayName("verify-init-sql.sh 的漂移基线要从 manual/ 取演示数据")
    void verifyScriptPointsAtManualDir() {
        String sh = read(ROOT.resolve("scripts/verify-init-sql.sh"));
        assertTrue(sh.contains("manual/03_*.sql"),
                "verify-init-sql.sh 仍在用 init-sql/03_*.sql —— 文件已移到 manual/，"
                        + "漂移库基线会取不到数据，脚本会在基线初始化那一步失败");
    }

    @Test
    @DisplayName("仓库 README 的加载命令指向 manual/")
    void rootReadmePointsAtManualDir() {
        String md = read(ROOT.resolve("README.md"));
        assertFalse(md.contains("init-sql/03_test_data.sql"),
                "README 仍在引用 init-sql/03_test_data.sql（已移到 manual/）");
        assertTrue(md.contains("init-sql/manual/03_test_data.sql"),
                "README 未更新演示数据的加载路径");
    }

    // ---------- 辅助 ----------

    /** 取 users 的 INSERT 行，返回 {id, email, password_hash}。 */
    private static List<String[]> userRows() {
        String sql = read(DEMO_SQL);
        int at = sql.indexOf("INSERT IGNORE INTO `users`");
        assertTrue(at >= 0, "演示数据里找不到 users 的 INSERT");
        int end = sql.indexOf(';', at);
        String block = sql.substring(at, end < 0 ? sql.length() : end);
        List<String[]> rows = new ArrayList<>();
        Matcher m = USER_ROW.matcher(block);
        while (m.find()) {
            rows.add(new String[]{m.group(1), m.group(2), m.group(3)});
        }
        return rows;
    }

    private static String read(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return fail("读取失败：" + p + " -> " + e);
        }
    }

    /** surefire 的工作目录是模块目录，逐级向上找到含 init-sql 的仓库根。 */
    private static Path locateRepoRoot() {
        Path dir = Paths.get("").toAbsolutePath();
        while (dir != null) {
            if (Files.isDirectory(dir.resolve("init-sql"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        return fail("未找到仓库根（含 init-sql 目录）");
    }
}
