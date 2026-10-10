package com.tripplanner.trip.repository;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ISSUE-021（1.38.21）：列表查询的 status / keyword 条件必须在 SQL 里生效。
 *
 * <p>不做数据库操作，只对 {@code TripRepository} 的动态 SQL 取 BoundSql：
 * 取到什么样的 SQL，真实执行就是什么样的过滤范围 —— 这是"过滤下沉"最直接的证据。
 */
class TripRepositoryStatusFilterSqlTest {

    private static final String SEARCH_ID = "com.tripplanner.trip.repository.TripRepository.searchTrips";
    private static final String COUNT_ID = "com.tripplanner.trip.repository.TripRepository.countTrips";

    private static MybatisConfiguration configuration;

    @BeforeAll
    static void setUp() {
        configuration = new MybatisConfiguration();
        configuration.addMapper(TripRepository.class);
    }

    private static Map<String, Object> params(String status, String keyword) {
        Map<String, Object> params = new HashMap<>();
        params.put("userId", "u1");
        params.put("status", status);
        params.put("keyword", keyword);
        params.put("offset", 0);
        params.put("size", 20);
        return params;
    }

    private static String renderedSql(String statementId, Map<String, Object> params) {
        MappedStatement statement = configuration.getMappedStatement(statementId);
        BoundSql boundSql = statement.getBoundSql(params);
        return boundSql.getSql().replaceAll("\\s+", " ").trim();
    }

    @Test
    @DisplayName("searchTrips - status 有值 - SQL 里带上 status 等值条件且仍带 LIMIT")
    void searchTrips_withStatus_shouldPushDownStatusFilter() {
        String sql = renderedSql(SEARCH_ID, params("completed", null));

        assertTrue(sql.contains("AND status = ?"), sql);
        assertTrue(sql.contains("LIMIT ?"), sql);
        assertFalse(sql.contains("title LIKE"), sql);
    }

    @Test
    @DisplayName("searchTrips - status 为空 - 不附加 status 条件")
    void searchTrips_withoutStatus_shouldSkipStatusPredicate() {
        String sql = renderedSql(SEARCH_ID, params(null, null));

        assertFalse(sql.contains("AND status = ?"), sql);
    }

    @Test
    @DisplayName("searchTrips - keyword 与 status 同时存在 - 两个谓词都要进 SQL")
    void searchTrips_withKeywordAndStatus_shouldCombinePredicates() {
        String sql = renderedSql(SEARCH_ID, params("completed", "杭州"));

        assertTrue(sql.contains("AND status = ?"), sql);
        assertTrue(sql.contains("title LIKE"), sql);
        assertTrue(sql.contains("raw_input LIKE"), sql);
    }

    @Test
    @DisplayName("countTrips - 与 searchTrips 的过滤范围一致（items 与 total 同源）")
    void countTrips_shouldApplySameFiltersWithoutLimit() {
        String sql = renderedSql(COUNT_ID, params("completed", "杭州"));

        assertTrue(sql.startsWith("SELECT COUNT(1)"), sql);
        assertTrue(sql.contains("AND status = ?"), sql);
        assertTrue(sql.contains("title LIKE"), sql);
        assertFalse(sql.contains("LIMIT"), sql);
    }

    @Test
    @DisplayName("countTrips - 无过滤 - 只有属主与非删除条件")
    void countTrips_withoutFilters_shouldCountAll() {
        String sql = renderedSql(COUNT_ID, params(null, null));

        assertFalse(sql.contains("AND status = ?"), sql);
        assertFalse(sql.contains("title LIKE"), sql);
        assertTrue(sql.contains("user_id = ?"), sql);
        assertTrue(sql.contains("'deleted', 'archived'"), sql);
        assertEquals(1, sql.chars().filter(c -> c == '?').count(), "无 keyword/status 时应只剩 user_id 一个参数");
    }
}
