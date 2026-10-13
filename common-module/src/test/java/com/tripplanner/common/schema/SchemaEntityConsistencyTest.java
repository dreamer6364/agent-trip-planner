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
 * init-sql 与 MyBatis-Plus 实体的静态一致性闸门（ISSUE-037）
 *
 * <p>缺陷本体：{@code Notification}/{@code GeocodeCache} 两个实体有 {@code @TableName} 却在整个
 * init-sql 里没有建表语句；{@code User}/{@code Trip}/{@code TripVersion} 声明了
 * {@code @TableField("version")} 而三张表都没有该列；{@code activities.poi_location} 在 DDL 里是
 * {@code POINT SRID 4326} 而实体是 {@code String}（WKT）。三者共同点：**不导致编译失败，也不在
 * 启动时报错** —— MyBatis-Plus 是运行时拼 SQL 的，只在真正被执行的那一句才炸；而本地开发库是
 * 手工建的、早已不按 init-sql 走，漂移因此长期无人发现。</p>
 *
 * <p>本测试在**没有数据库**的前提下做同一件事：把 init-sql 的全部 CREATE TABLE 与
 * {@code tp_add_column_if_absent} / {@code tp_ensure_column} 调用解析成「表 → 列 → 列定义」，
 * 再把四个服务里所有 {@code @TableName} 实体解析成「表 → 列」，逐一比对。
 * 从此新增实体字段却忘记改建表语句会立刻变红。</p>
 */
class SchemaEntityConsistencyTest {

    private static final List<String> SERVICE_MODULES =
            List.of("auth-service", "trip-service", "plan-service", "notification-service");

    private static final Pattern TABLE_ANNOTATION =
            Pattern.compile("@TableName\\s*\\(\\s*\"([A-Za-z0-9_]+)\"\\s*\\)");

    private static final Pattern JPA_ANNOTATION =
            Pattern.compile("@Table(?:Field|Id)\\s*\\(");

    private static final Pattern FIELD_DECLARATION =
            Pattern.compile("private\\s+([A-Za-z0-9_.<>,\\s\\[\\]]+?)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*;");

    private static final Pattern TABLE_FIELD_VALUE =
            Pattern.compile("@TableField\\s*\\(\\s*(?:value\\s*=\\s*)?\"([A-Za-z0-9_]+)\"");

    private static final Pattern CREATE_TABLE =
            Pattern.compile("CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?`([A-Za-z0-9_]+)`\\s*\\(",
                    Pattern.CASE_INSENSITIVE);

    private static final Pattern COLUMN_DEF =
            Pattern.compile("^`([A-Za-z0-9_]+)`\\s+(.+)$");

    /** 04_migration 里给存量库补列 / 对齐类型的幂等存储过程调用 */
    private static final Pattern ENSURE_COLUMN =
            Pattern.compile("tp_(?:add_column_if_absent|ensure_column|convert_point_to_wkt)"
                    + "\\s*\\(\\s*'([A-Za-z0-9_]+)'\\s*,\\s*'([A-Za-z0-9_]+)'");

    private static final String CONVERT_PROC = "tp_convert_point_to_latlng";

    private static final List<String> NON_COLUMN_PREFIXES = List.of(
            "PRIMARY KEY", "UNIQUE", "KEY", "INDEX", "CONSTRAINT", "FULLTEXT", "SPATIAL", "CHECK", "FOREIGN KEY");

    private static final Path ROOT = locateRepoRoot();

    // ==========================================================
    // 闸门 1 & 2：实体的表、列必须在 init-sql 里有对应定义
    // ==========================================================

    @Test
    @DisplayName("每个 @TableName 实体的表都必须在 init-sql 里有建表语句")
    void everyEntityTableIsCreated() throws Exception {
        Map<String, Map<String, String>> ddl = parseSqlSchema();
        Map<String, EntityTable> entities = parseEntities();

        assertThat(entities).as("至少应扫描到一个 @TableName 实体").isNotEmpty();

        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, EntityTable> e : entities.entrySet()) {
            if (!ddl.containsKey(e.getKey())) {
                missing.add(e.getKey() + "（" + e.getValue().source() + "）");
            }
        }

        assertThat(missing)
                .as("init-sql 里没有建表语句的表（全新建库后一律 ERROR 1146）：%s", missing)
                .isEmpty();
    }

    @Test
    @DisplayName("实体的每个持久化列都必须在建表语句里存在")
    void everyEntityColumnIsDefined() throws Exception {
        Map<String, Map<String, String>> ddl = parseSqlSchema();
        Map<String, EntityTable> entities = parseEntities();

        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, EntityTable> e : entities.entrySet()) {
            Map<String, String> columns = ddl.get(e.getKey());
            if (columns == null) {
                continue;   // 缺表由 everyEntityTableIsCreated 负责报错，这里不重复
            }
            for (String column : e.getValue().columns().keySet()) {
                if (!columns.containsKey(column)) {
                    missing.add(e.getKey() + "." + column + "（" + e.getValue().source() + "）");
                }
            }
        }

        assertThat(missing)
                .as("实体声明了但建表语句里没有的列（MyBatis-Plus 会直接 Unknown column）：%s", missing)
                .isEmpty();
    }

    // ==========================================================
    // 闸门 3：version 乐观锁列口径必须统一
    // ==========================================================

    @Test
    @DisplayName("version 列必须存在且统一为 BIGINT（线上曾同时出现 int / bigint 两种）")
    void versionColumnIsUniformlyBigint() throws Exception {
        Map<String, Map<String, String>> ddl = parseSqlSchema();
        Map<String, EntityTable> entities = parseEntities();

        assertThat(entities.values()).as("至少应有一个实体带 version 列")
                .anyMatch(t -> t.columns().containsKey("version"));

        List<String> offenders = new ArrayList<>();
        for (Map.Entry<String, EntityTable> e : entities.entrySet()) {
            if (!e.getValue().columns().containsKey("version")) {
                continue;
            }
            Map<String, String> columns = ddl.get(e.getKey());
            String def = columns == null ? null : columns.get("version");
            if (def == null) {
                offenders.add(e.getKey() + ".version：建表语句缺失");
                continue;
            }
            String type = leadingType(def);
            if (!"BIGINT".equals(type)) {
                offenders.add(e.getKey() + ".version：期望 BIGINT，实际 " + type);
            }
        }

        assertThat(offenders)
                .as("version 列口径不一致：%s", offenders)
                .isEmpty();
    }

    // ==========================================================
    // 闸门 4：几何列的类型必须与 String(WKT) 使用者一致
    // ==========================================================

    @Test
    @DisplayName("实体用 String 存 WKT 的几何列，DDL 不得声明成 POINT/GEOMETRY")
    void wktColumnsMustNotBeSpatialTypes() throws Exception {
        Map<String, Map<String, String>> ddl = parseSqlSchema();
        Map<String, EntityTable> entities = parseEntities();

        assertThat(entities.values()).as("应至少解析到一个按 WKT 使用的 String 几何列")
                .anyMatch(t -> t.columns().values().stream()
                        .anyMatch(f -> "String".equals(f.javaType()) && f.comment().contains("WKT")));

        List<String> offenders = new ArrayList<>();
        for (Map.Entry<String, EntityTable> e : entities.entrySet()) {
            Map<String, String> columns = ddl.get(e.getKey());
            if (columns == null) {
                continue;
            }
            for (Map.Entry<String, FieldInfo> f : e.getValue().columns().entrySet()) {
                FieldInfo field = f.getValue();
                if (!"String".equals(field.javaType()) || !field.comment().contains("WKT")) {
                    continue;
                }
                String def = columns.get(f.getKey());
                if (def == null) {
                    continue;
                }
                String type = leadingType(def);
                if (isSpatialType(type)) {
                    offenders.add(e.getKey() + "." + f.getKey() + "：Java 侧按 WKT 字符串使用，"
                            + "DDL 却是空间类型 " + type + "（" + e.getValue().source() + "）");
                }
            }
        }

        assertThat(offenders)
                .as("WKT 字符串写空间类型列会被 MySQL 拒绝，读回来则是无法解析的二进制：%s", offenders)
                .isEmpty();
    }

    // ==========================================================
    // 闸门 5：确保扫描面本身足够大（解析器哑掉时不能静默放行）
    // ==========================================================

    @Test
    @DisplayName("解析到的实体 / 表数量必须与当前代码规模匹配，防止正则失效导致空跑")
    void scannerCoversExpectedSurface() throws Exception {
        Map<String, Map<String, String>> ddl = parseSqlSchema();
        Map<String, EntityTable> entities = parseEntities();

        assertThat(ddl.keySet())
                .as("init-sql 至少应有 users/trips/trip_versions/activities/notifications/geocode_cache 等表")
                .contains("users", "trips", "trip_versions", "activities", "notifications", "geocode_cache");

        assertThat(entities.keySet())
                .as("四个服务的 @TableName 实体都应被扫描到")
                .contains("users", "trips", "trip_versions", "activities", "notifications", "geocode_cache",
                        "planning_tasks", "user_preferences");

        assertThat(ddl.get("activities")).as("activities 列不应为空").isNotEmpty();
        assertThat(entities.get("activities").columns()).as("Activity 实体列不应为空").isNotEmpty();
    }

    // ==========================================================
    // 解析：init-sql
    // ==========================================================

    private static Map<String, Map<String, String>> parseSqlSchema() throws IOException {
        Map<String, Map<String, String>> schema = new TreeMap<>();
        Path dir = ROOT.resolve("init-sql");
        assertThat(Files.isDirectory(dir)).as("未找到 init-sql 目录：%s", dir).isTrue();

        List<Path> files = new ArrayList<>();
        try (Stream<Path> walk = Files.list(dir)) {
            walk.filter(p -> p.toString().endsWith(".sql")).sorted(Comparator.naturalOrder()).forEach(files::add);
        }
        assertThat(files).as("init-sql 下应有 .sql 文件").isNotEmpty();

        for (Path file : files) {
            String sql = stripLineComments(Files.readString(file, StandardCharsets.UTF_8));

            Matcher create = CREATE_TABLE.matcher(sql);
            while (create.find()) {
                String body = balancedParenBody(sql, create.end() - 1);
                schema.computeIfAbsent(create.group(1), k -> new LinkedHashMap<>())
                        .putAll(parseColumnDefs(body));
            }

            Matcher ensure = ENSURE_COLUMN.matcher(sql);
            while (ensure.find()) {
                Map<String, String> table = schema.computeIfAbsent(ensure.group(1), k -> new LinkedHashMap<>());
                if (sql.startsWith(CONVERT_PROC, ensure.start())) {
                    // 该过程保证列最终形态是 WKT 字符串（01 已改好，这里记它的最终类型）
                    table.put(ensure.group(2), "VARCHAR(100) NULL");
                    continue;
                }
                String ddl = readThirdArgument(sql, ensure.end());
                if (!ddl.isEmpty()) {
                    table.put(ensure.group(2), ddl);
                }
            }
        }
        return schema;
    }

    private static Map<String, String> parseColumnDefs(String body) {
        Map<String, String> columns = new LinkedHashMap<>();
        for (String rawLine : body.split("\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            String upper = line.toUpperCase(Locale.ROOT);
            if (NON_COLUMN_PREFIXES.stream().anyMatch(upper::startsWith)) {
                continue;
            }
            Matcher m = COLUMN_DEF.matcher(line);
            if (m.find()) {
                columns.put(m.group(1), m.group(2));
            }
        }
        return columns;
    }

    /** 读 {@code tp_xxx('tbl','col', "…")} 里第三个字符串参数literal（处理 \` 转义） */
    private static String readThirdArgument(String sql, int from) {
        for (int i = from; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '"' || c == '\'') {
                return unescape(readQuoted(sql, i));
            }
        }
        return "";
    }

    private static String readQuoted(String sql, int open) {
        char quote = sql.charAt(open);
        StringBuilder sb = new StringBuilder();
        for (int i = open + 1; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\\' && i + 1 < sql.length()) {
                sb.append('\\').append(sql.charAt(i + 1));
                i++;
            } else if (c == quote) {
                break;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String unescape(String raw) {
        return raw.replace("\\`", "`");
    }

    // ==========================================================
    // 解析：@TableName 实体
    // ==========================================================

    private static Map<String, EntityTable> parseEntities() throws IOException {
        Map<String, EntityTable> entities = new TreeMap<>();
        for (String module : SERVICE_MODULES) {
            Path base = ROOT.resolve(module).resolve("src").resolve("main").resolve("java");
            if (!Files.isDirectory(base)) {
                continue;
            }
            List<Path> sources = new ArrayList<>();
            try (Stream<Path> walk = Files.walk(base)) {
                walk.filter(p -> p.toString().endsWith(".java")).sorted(Comparator.naturalOrder())
                        .forEach(sources::add);
            }
            for (Path source : sources) {
                String java = Files.readString(source, StandardCharsets.UTF_8);
                Matcher t = TABLE_ANNOTATION.matcher(java);
                if (!t.find()) {
                    continue;
                }
                String relative = ROOT.relativize(source).toString().replace('\\', '/');
                entities.put(t.group(1), new EntityTable(relative, parseEntityColumns(java)));
            }
        }
        return entities;
    }

    private static Map<String, FieldInfo> parseEntityColumns(String java) {
        Map<String, FieldInfo> columns = new LinkedHashMap<>();

        Matcher scan = JPA_ANNOTATION.matcher(java);
        while (scan.find()) {
            int argsEnd = matchingParen(java, scan.end() - 1);
            String annotation = java.substring(scan.start(), argsEnd + 1);
            if (annotation.contains("exist = false") || annotation.contains("exist=false")) {
                continue;   // 显式声明为非数据库字段
            }
            Matcher decl = FIELD_DECLARATION.matcher(java);
            if (!decl.find(argsEnd)) {
                continue;
            }
            // @TableId 不指定 value 时同样走 MyBatis-Plus 默认的驼峰→下划线
            // （UserPreference.userId -> user_id，就是这个分支）
            String column = explicitColumn(annotation);
            if (column == null) {
                column = camelToSnake(decl.group(2));
            }
            FieldInfo info = new FieldInfo(
                    stripGenerics(decl.group(1).trim()),
                    decl.group(2),
                    nearbyComment(java, Math.max(0, scan.start() - 200), decl.end() + 80));
            columns.putIfAbsent(column, info);
        }
        return columns;
    }

    private static String explicitColumn(String annotation) {
        Matcher m = TABLE_FIELD_VALUE.matcher(annotation);
        return m.find() ? m.group(1) : null;
    }

    /** 收集注解前后这段源码里所有行注释 —— 实体的 WKT 约定写在这些注释上 */
    private static String nearbyComment(String java, int from, int to) {
        StringBuilder acc = new StringBuilder();
        for (String raw : java.substring(from, Math.min(java.length(), to)).split("\n")) {
            int idx = raw.indexOf("//");
            if (idx >= 0) {
                acc.append(raw, idx, raw.length()).append(' ');
            }
        }
        return acc.toString();
    }

    // ==========================================================
    // 小工具
    // ==========================================================

    /** 取列定义的首个 token 作为类型：兼容 "`col` TYPE ..." 与 "TYPE ..." 两种形态 */
    private static String leadingType(String columnDef) {
        String def = unescape(columnDef).trim();
        if (def.startsWith("`")) {
            int close = def.indexOf('`', 1);
            if (close > 0) {
                def = def.substring(close + 1).trim();
            }
        }
        int space = def.indexOf(' ');
        String head = space < 0 ? def : def.substring(0, space);
        int paren = head.indexOf('(');
        return (paren > 0 ? head.substring(0, paren) : head).toUpperCase(Locale.ROOT);
    }

    private static boolean isSpatialType(String type) {
        return type.equals("POINT") || type.equals("GEOMETRY")
                || type.equals("LINESTRING") || type.equals("POLYGON")
                || type.equals("GEOMCOLLECTION");
    }

    private static String stripGenerics(String type) {
        int lt = type.indexOf('<');
        return lt < 0 ? type : type.substring(0, lt);
    }

    private static String camelToSnake(String name) {
        StringBuilder sb = new StringBuilder();
        for (char c : name.toCharArray()) {
            if (Character.isUpperCase(c)) {
                sb.append('_').append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String stripLineComments(String sql) {
        return sql.replaceAll("(?m)--\\s.*$", "");
    }

    private static int matchingParen(String text, int open) {
        int depth = 0;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return text.length() - 1;
    }

    /** 取 {@code open} 指向的 '(' 到其配对 ')' 之间的内容（跳过字符串与反引号里的内容） */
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

    // ==========================================================
    // 数据载体
    // ==========================================================

    private record FieldInfo(String javaType, String fieldName, String comment) {
    }

    private record EntityTable(String source, Map<String, FieldInfo> columns) {
    }
}
