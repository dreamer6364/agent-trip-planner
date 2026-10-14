package com.tripplanner.common.schema;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 索引 / 外键 / 软删除策略的一致性闸门（ISSUE-054）
 *
 * <p>四类缺陷的共同点：**都不报错**。重复索引只是白写一棵 B+Tree；缺失外键只在数据
 * 出现孤儿指针后才露出马脚；而 MyBatis-Plus 的 {@code logic-delete-field} 配置在没有任何
 * 实体声明 {@code deleted} 字段时是彻底沉默的死配置 —— 所有人以为 {@code deleteById()}
 * 是逻辑删除，实际每一行都被物理删掉。</p>
 *
 * <p>本测试不连数据库，只做静态对账：</p>
 * <ol>
 *   <li>软删除：<b>配置与实现必须同真同假</b> —— 配了 {@code logic-delete-field}
 *       就要求全库每张表都有 {@code deleted} 列，反之全库都不许有；</li>
 *   <li>重复索引：UNIQUE 约束（含列级 UNIQUE）自带的索引不许再被一个同列同序的
 *       普通 INDEX 复制一遍；</li>
 *   <li>索引脚本可重入：02 里不许出现裸 {@code CREATE INDEX}；</li>
 *   <li>外键：补齐、加之前先清孤儿行、且不许留裸 DDL（重复执行会 ERROR 1061/1826/1452）。</li>
 * </ol>
 */
class SchemaIndexAndDeletePolicyTest {

    private static final List<String> SERVICE_MODULES = List.of(
            "common-module", "auth-service", "trip-service", "plan-service",
            "notification-service", "planning-worker", "gateway");

    private static final Path ROOT = locateRepoRoot();
    private static final Path INIT_DIR = ROOT.resolve("init-sql");
    private static final Path SCHEMA = INIT_DIR.resolve("01_schema.sql");
    private static final Path INDEXES = INIT_DIR.resolve("02_indexes.sql");
    private static final Path MIGRATION = INIT_DIR.resolve("04_migration_20260926.sql");

    private static final Pattern CREATE_TABLE =
            Pattern.compile("CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?`([A-Za-z0-9_]+)`\\s*\\(",
                    Pattern.CASE_INSENSITIVE);

    /** UNIQUE KEY `name` (`a`, `b`) —— 表级唯一约束 */
    private static final Pattern UNIQUE_KEY =
            Pattern.compile("UNIQUE\\s+(?:KEY\\s+)?(?:`[A-Za-z0-9_]+`\\s+)?\\(([^)]*)\\)",
                    Pattern.CASE_INSENSITIVE);

    /** 列级 UNIQUE：`col` VARCHAR(255) NOT NULL UNIQUE, */
    private static final Pattern COLUMN_UNIQUE =
            Pattern.compile("^`([A-Za-z0-9_]+)`\\s+.*\\bUNIQUE\\b", Pattern.CASE_INSENSITIVE);

    /** INDEX `name` (`a`, `b` DESC) —— 含 SPATIAL / FULLTEXT 前缀的也会命中，一并查重 */
    private static final Pattern PLAIN_INDEX =
            Pattern.compile("(?<![A-Za-z_])INDEX\\s+`?([A-Za-z0-9_]+)`?\\s*\\(([^)]*)\\)",
                    Pattern.CASE_INSENSITIVE);

    private static final Pattern DELETED_COLUMN =
            Pattern.compile("^`deleted`\\s", Pattern.MULTILINE | Pattern.CASE_INSENSITIVE);

    // ==========================================================
    // 闸门 1：软删除策略 —— 配置与实现必须同真同假
    // ==========================================================

    @Test
    @DisplayName("logic-delete-field 配置与 deleted 列必须同真同假，不许只有一端")
    void logicDeleteConfigMatchesSchema() throws Exception {
        Map<String, String> bodies = createTableBodies(read(SCHEMA));
        assertThat(bodies).as("应解析到建表语句").isNotEmpty();

        List<String> ymlWithConfig = new ArrayList<>();
        for (Path yml : resourceYmls()) {
            // 必须先剥注释：解释「为什么删掉这段配置」的注释本身就写着 logic-delete-field，
            // 直接 contains 会把"已删除"误判成"仍在配"
            if (stripYamlComments(Files.readString(yml, StandardCharsets.UTF_8)).contains("logic-delete-field")) {
                ymlWithConfig.add(ROOT.relativize(yml).toString());
            }
        }

        List<String> tablesWithDeleted = new ArrayList<>();
        for (Map.Entry<String, String> t : bodies.entrySet()) {
            if (DELETED_COLUMN.matcher(t.getValue()).find()) {
                tablesWithDeleted.add(t.getKey());
            }
        }

        if (ymlWithConfig.isEmpty()) {
            assertThat(tablesWithDeleted)
                    .as("没有配置 logic-delete-field，却有表定义了 deleted 列 —— "
                            + "两端必须同真同假，否则 MyBatis-Plus 的全局逻辑删除是死的：%s", tablesWithDeleted)
                    .isEmpty();
        } else {
            assertThat(tablesWithDeleted)
                    .as("这些文件配了 logic-delete-field，但只有 %d/%d 张表有 deleted 列 —— "
                                    + "全局逻辑删除只对「实体真有该字段」的表生效，其余表仍是物理删除（配置来源：%s）",
                            tablesWithDeleted.size(), bodies.size(), ymlWithConfig)
                    .hasSize(bodies.size());
        }
    }

    @Test
    @DisplayName("软删除必须真的由业务代码按 status 列实现（配置删掉后要有落地的替代）")
    void softDeleteIsImplementedByStatusColumn() throws Exception {
        List<String> hits = new ArrayList<>();
        for (Path java : javaSources()) {
            String text = Files.readString(java, StandardCharsets.UTF_8);
            if (text.contains("status != 'deleted'") || text.contains("status NOT IN ('deleted'")
                    || text.contains("\"deleted\".equals")) {
                hits.add(ROOT.relativize(java).toString());
            }
        }
        assertThat(hits)
                .as("软删除配置已移除，但代码里找不到任何按 status 过滤软删除记录的写法 —— "
                        + "说明策略既没落地在配置上，也没落地在代码上")
                .isNotEmpty();
    }

    // ==========================================================
    // 闸门 2：不许有与 UNIQUE 约束完全重复的普通索引
    // ==========================================================

    @Test
    @DisplayName("普通 INDEX 不得与 UNIQUE 约束（含列级 UNIQUE）的列组完全重复")
    void noIndexDuplicatingUniqueConstraint() throws Exception {
        Map<String, String> bodies = createTableBodies(read(SCHEMA));
        assertThat(bodies).as("应解析到建表语句").isNotEmpty();

        List<String> offenders = new ArrayList<>();
        for (Map.Entry<String, String> t : bodies.entrySet()) {
            List<String> uniqueSigs = uniqueSignatures(t.getValue());
            Matcher i = PLAIN_INDEX.matcher(t.getValue());
            while (i.find()) {
                String sig = normalizeColumns(i.group(2));
                if (uniqueSigs.contains(sig)) {
                    offenders.add(t.getKey() + "." + i.group(1) + " 与 UNIQUE (" + sig + ") 重复");
                }
            }
        }

        assertThat(offenders)
                .as("与 UNIQUE 约束重复的索引（每次写入多维护一棵 B+Tree，优化器还会随机挑）：%s", offenders)
                .isEmpty();
    }

    @Test
    @DisplayName("ISSUE-054 点名的两个重复索引（users.idx_email / trips.idx_share_token）不得复活")
    void knownDuplicateIndexesAreGone() throws Exception {
        Map<String, String> bodies = createTableBodies(read(SCHEMA));
        String users = bodies.get("users");
        String trips = bodies.get("trips");
        assertThat(users).as("应解析到 users 表").isNotNull();
        assertThat(trips).as("应解析到 trips 表").isNotNull();
        assertThat(users).as("users 又建了与 email UNIQUE 重复的 idx_email")
                .doesNotContain("INDEX `idx_email`").doesNotContain("INDEX idx_email");
        assertThat(trips).as("trips 又建了与 share_token UNIQUE 重复的 idx_share_token")
                .doesNotContain("INDEX `idx_share_token`").doesNotContain("INDEX idx_share_token");
    }

    // ==========================================================
    // 闸门 3：索引脚本必须可重入
    // ==========================================================

    @Test
    @DisplayName("02_indexes.sql 不得出现裸 CREATE INDEX（重复执行会 ERROR 1061）")
    void indexScriptIsReentrant() throws Exception {
        String sql = read(INDEXES);
        List<String> bare = new ArrayList<>();
        for (String raw : sql.split("\n")) {
            String line = raw.trim().toUpperCase(Locale.ROOT);
            if (line.startsWith("CREATE INDEX") || line.startsWith("CREATE UNIQUE INDEX")) {
                bare.add(raw.trim());
            }
        }
        assertThat(bare).as("裸 CREATE INDEX 语句（已存在的索引会让整串初始化中断）：%s", bare).isEmpty();

        // 注意调用点写作 CALL `tp_create_index_if_absent`(...) —— 名字后面紧跟一个反引号
        long guardedCalls = Pattern.compile("tp_create_index_if_absent`?\\s*\\(").matcher(sql).results().count();
        assertThat(guardedCalls)
                .as("走 information_schema 守卫的建索引调用应覆盖全部索引，实际只有 %d 处", guardedCalls)
                .isGreaterThanOrEqualTo(6);
    }

    // ==========================================================
    // 闸门 4：外键 —— 补齐、清孤儿、可重入
    // ==========================================================

    @Test
    @DisplayName("trips.current_version_id 与 audit_logs.user_id 必须有外键")
    void coreForeignKeysAreDefined() throws Exception {
        String migration = read(MIGRATION);
        assertThat(migration)
                .as("04_migration 应补上 trips.current_version_id → trip_versions(id) 的外键")
                .contains("fk_trips_current_version");
        assertThat(migration)
                .as("04_migration 应补上 audit_logs.user_id → users(id) 的外键")
                .contains("fk_audit_user");
        assertThat(migration)
                .as("外键必须是 ON DELETE SET NULL：删行程会级联删掉它的所有版本，"
                        + "RESTRICT 会让「删除行程」这个最基础的操作直接失败")
                .contains("ON DELETE SET NULL");
    }

    @Test
    @DisplayName("加外键前必须先清孤儿行，否则存量库会 ERROR 1452 中断迁移")
    void orphanRowsAreCleanedBeforeAddingForeignKey() throws Exception {
        String migration = read(MIGRATION);
        assertThat(migration)
                .as("未找到对 trips.current_version_id 的孤儿清理 —— 只要有一行指向不存在的版本，"
                        + "ADD CONSTRAINT 就 ERROR 1452，且之前的步骤已提交、库停在一半")
                .containsPattern("(?s)UPDATE\\s+`trips`.*current_version_id`\\s*=\\s*NULL");
        assertThat(migration)
                .as("未找到对 audit_logs.user_id 的孤儿清理")
                .containsPattern("(?s)UPDATE\\s+`audit_logs`.*user_id`\\s*=\\s*NULL");
    }

    @Test
    @DisplayName("建/删索引与外键都不得用裸 DDL（重复执行会 ERROR 1061/1826/1091）")
    void noBareDdlForIndexesAndForeignKeys() throws Exception {
        for (Path file : List.of(SCHEMA, INDEXES, MIGRATION)) {
            String sql = read(file);
            List<String> bare = new ArrayList<>();
            for (String raw : sql.split("\n")) {
                String line = raw.trim().toUpperCase(Locale.ROOT);
                if (line.startsWith("ALTER TABLE") && line.contains("ADD CONSTRAINT")) {
                    bare.add("ADD CONSTRAINT: " + raw.trim());
                } else if (line.startsWith("DROP INDEX")) {
                    bare.add("DROP INDEX: " + raw.trim());
                }
            }
            assertThat(bare)
                    .as("%s 里有裸 DDL（必须走 information_schema 守卫的存储过程）：%s",
                            ROOT.relativize(file), bare)
                    .isEmpty();
        }
    }

    @Test
    @DisplayName("activities.poi_id 不建外键的决定必须写明理由（显式豁免，而非遗漏）")
    void poiIdExemptionIsDocumented() throws Exception {
        String schema = read(SCHEMA);
        int at = schema.indexOf("`poi_id`");
        assertThat(at).as("01_schema.sql 里应能找到 activities.poi_id").isGreaterThan(0);
        String around = schema.substring(Math.max(0, at - 900), Math.min(schema.length(), at + 300));
        assertThat(around)
                .as("poi_id 不建外键必须写明理由：pois 是缓存表、POI 行可能未缓存或被清理，"
                        + "加外键会让未缓存 POI 的活动落库报 ERROR 1452")
                .contains("外键");
    }

    // ==========================================================
    // 小工具
    // ==========================================================

    /** 解析全部 CREATE TABLE 的表名 → 表体（已剥掉 -- 行注释） */
    private static Map<String, String> createTableBodies(String sql) {
        Map<String, String> bodies = new TreeMap<>();
        Matcher create = CREATE_TABLE.matcher(sql);
        while (create.find()) {
            bodies.putIfAbsent(create.group(1), stripLineComments(balancedParenBody(sql, create.end() - 1)));
        }
        return bodies;
    }

    /** 表体里所有唯一约束的列组签名：表级 UNIQUE KEY + 列级 UNIQUE */
    private static List<String> uniqueSignatures(String body) {
        List<String> sigs = new ArrayList<>();
        Matcher u = UNIQUE_KEY.matcher(body);
        while (u.find()) {
            sigs.add(normalizeColumns(u.group(1)));
        }
        for (String raw : body.split("\n")) {
            Matcher c = COLUMN_UNIQUE.matcher(raw.trim());
            if (c.find()) {
                sigs.add(c.group(1).toLowerCase(Locale.ROOT) + ";");
            }
        }
        return sigs;
    }

    /** 列组签名：去反引号、压缩空白、统一小写（保留 DESC 以区分不同排序的索引） */
    private static String normalizeColumns(String raw) {
        StringBuilder sb = new StringBuilder();
        for (String part : raw.split(",")) {
            String token = part.trim().replace("`", "").replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
            if (!token.isEmpty()) {
                sb.append(token).append(';');
            }
        }
        return sb.toString();
    }

    private static String stripLineComments(String sql) {
        return sql.replaceAll("(?m)--.*$", "");
    }

    /** 剥掉 YAML 的整行注释（只判断"是否真的配了某个 key"时必须先剥） */
    private static String stripYamlComments(String yaml) {
        return yaml.replaceAll("(?m)^\\s*#.*$", "");
    }

    private static List<Path> resourceYmls() throws IOException {
        List<Path> out = new ArrayList<>();
        for (String module : SERVICE_MODULES) {
            Path base = ROOT.resolve(module).resolve("src").resolve("main").resolve("resources");
            if (!Files.isDirectory(base)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(base)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".yml") || p.toString().endsWith(".yaml"))
                        .sorted(Comparator.naturalOrder())
                        .forEach(out::add);
            }
        }
        return out;
    }

    private static List<Path> javaSources() throws IOException {
        List<Path> out = new ArrayList<>();
        for (String module : SERVICE_MODULES) {
            Path base = ROOT.resolve(module).resolve("src").resolve("main").resolve("java");
            if (!Files.isDirectory(base)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(base)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".java"))
                        .sorted(Comparator.naturalOrder())
                        .forEach(out::add);
            }
        }
        return out;
    }

    private static String read(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取失败：" + p, e);
        }
    }

    private static String balancedParenBody(String sql, int open) {
        int depth = 0;
        boolean inString = false;
        boolean inBacktick = false;
        for (int i = open; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '\'') {
                    inString = false;
                }
                continue;
            }
            if (inBacktick) {
                if (c == '`') {
                    inBacktick = false;
                }
                continue;
            }
            if (c == '\'') {
                inString = true;
            } else if (c == '`') {
                inBacktick = true;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return sql.substring(open + 1, i);
                }
            }
        }
        throw new IllegalStateException("建表语句括号未闭合");
    }

    /** Maven surefire 的工作目录是模块根，向上找含 init-sql 的目录即仓库根 */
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
