package com.tripplanner.plan.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ISSUE-013 / ISSUE-012：init-sql 脚本必须真的建出实体需要的列
 *
 * <p>这两个 issue 的根因都一样 —— init-sql 从未被真正执行过，脚本与实体各自演化：
 * planning_tasks 缺 updated_at / retry_count / version（ISSUE-013），
 * 04 迁移又与 01 重复建列（ISSUE-012）。这里把"脚本里必须有这些列"固化成测试，
 * 避免以后再出现"实体加了字段、建表脚本忘了加"的静默漂移。</p>
 */
class InitSqlPlanningTasksColumnsTest {

    private static final Path SCHEMA = Path.of("..", "init-sql", "01_schema.sql");
    private static final Path MIGRATION = Path.of("..", "init-sql", "04_migration_20260926.sql");

    private static String read(Path path) {
        assertThat(Files.exists(path))
                .as("找不到 init-sql 脚本（工作目录应为 plan-service 模块根目录）：%s", path.toAbsolutePath())
                .isTrue();
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取失败: " + path, e);
        }
    }

    /** 截取 CREATE TABLE `xxx` ( ... ) 的字段区 */
    private static String tableBlock(String sql, String table) {
        Matcher m = Pattern.compile(
                        "CREATE TABLE(?: IF NOT EXISTS)?\\s+`" + table + "`\\s*\\((.*?)\\n\\)\\s",
                        Pattern.DOTALL)
                .matcher(sql);
        assertThat(m.find()).as("脚本中没有 `%s` 的建表语句", table).isTrue();
        // 去掉 -- 注释行：说明性注释里会提到关键字，不能拿来做断言
        return m.group(1).lines()
                .filter(line -> !line.trim().startsWith("--"))
                .reduce("", (a, b) -> a + "\n" + b);
    }

    @Test
    @DisplayName("01_schema.sql 的 planning_tasks 必须含 updated_at / retry_count / version")
    void schemaShouldContainTaskColumns() {
        String block = tableBlock(read(SCHEMA), "planning_tasks");

        assertThat(block).contains("`updated_at`").contains("ON UPDATE CURRENT_TIMESTAMP(6)");
        assertThat(block).contains("`retry_count`");
        assertThat(block).contains("`version`");
    }

    @Test
    @DisplayName("04 迁移要能给存量库补这三列，且必须是幂等写法（ISSUE-012 的 ERROR 1060 不能重现）")
    void migrationShouldAddTaskColumnsIdempotently() {
        String sql = read(MIGRATION);

        // 幂等守卫：不能出现裸的 ALTER ... ADD COLUMN
        assertThat(sql).doesNotMatch("(?s).*\\n\\s*ALTER TABLE\\s+`[^`]+`\\s+ADD COLUMN.*");
        assertThat(sql).contains("tp_add_column_if_absent");

        assertThat(sql).contains("'planning_tasks', 'updated_at'");
        assertThat(sql).contains("'planning_tasks', 'retry_count'");
        assertThat(sql).contains("'planning_tasks', 'version'");
    }

    @Test
    @DisplayName("建表语句里不能给可空列建 SPATIAL INDEX（MySQL 8.0 要求 NOT NULL，见 ISSUE-012 的 ERROR 1252）")
    void schemaShouldNotPutSpatialIndexOnNullableColumn() {
        String block = tableBlock(read(SCHEMA), "activities");

        // 列本身必须在，但类型要与实体口径一致：Activity.poiLocation 是 String，
        // 内容是「lat,lng」。曾经这里写成 POINT SRID 4326（ISSUE-037 的漂移），
        // 于是字符串写 GEOMETRY 列被 MySQL 拒绝、读回来是实体解析不了的二进制。
        assertThat(block).contains("`poi_location` VARCHAR(100)");
        assertThat(block).doesNotContain("`poi_location` POINT");
        assertThat(block).doesNotContain("SPATIAL INDEX");    // 可空列上不能有空间索引
    }
}
