package com.tripplanner.trip.repository;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.tripplanner.trip.entity.Activity;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ISSUE-018：ActivityRepository.insertBatch / deleteByVersionId 曾经既无 @Insert/@Delete 注解、
 * 项目里也没有任何 mapper XML（resources 下只有 application.yml）。MyBatis 是懒解析的，
 * 启动期完全正常，只有真正调用时才抛 {@code BindingException: Invalid bound statement} ——
 * 于是 POST /api/trips/{id}/versions/{n}/fork 必现 500、分支功能整体不可用。
 *
 * <p>本测试不连数据库，纯粹验证「这两个方法在 MyBatis 里真的有语句绑定」，
 * 也就是把当年的失效模式钉死成回归用例。</p>
 */
class ActivityRepositorySqlBindingTest {

    private static final String NS = "com.tripplanner.trip.repository.ActivityRepository.";

    private MybatisConfiguration configuration() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.addMapper(ActivityRepository.class);
        return configuration;
    }

    private static Activity activity(String id, String versionId, int seq, String name) {
        Activity a = new Activity();
        a.setId(id);
        a.setVersionId(versionId);
        a.setSeq(seq);
        a.setPoiName(name);
        a.setPoiCategory("attraction");
        a.setPoiLocation(null);
        a.setPoiAddress("北京东城区");
        a.setActivityType("visit");
        a.setPriority("must");
        a.setTimeWindowStart(LocalDateTime.of(2026, 5, 1, 9, 0));
        a.setTimeWindowEnd(LocalDateTime.of(2026, 5, 1, 18, 0));
        a.setScheduledStart(LocalDateTime.of(2026, 5, 1, 10, 0));
        a.setScheduledEnd(LocalDateTime.of(2026, 5, 1, 12, 0));
        a.setDurationMin(120);
        a.setMinDuration(60);
        a.setMaxDuration(180);
        a.setStatus("scheduled");
        a.setTransportMode("transit");
        a.setTravelDurationMin(30);
        a.setNotes("备注");
        a.setSlogan("打卡" + name);
        return a;
    }

    @Test
    @DisplayName("批量插入语句已绑定：一条 INSERT INTO activities，N 行值组")
    void insertBatchIsBound() {
        MybatisConfiguration configuration = configuration();

        assertThat(configuration.hasStatement(NS + "insertBatch"))
                .as("insertBatch 必须绑定 SQL，否则 fork 调用时会抛 Invalid bound statement")
                .isTrue();

        List<Activity> list = new ArrayList<>();
        list.add(activity("A1", "V1", 1, "故宫"));
        list.add(activity("A2", "V1", 2, "天坛"));
        list.add(activity("A3", "V1", 3, "颐和园"));

        MappedStatement ms = configuration.getMappedStatement(NS + "insertBatch");
        BoundSql boundSql = ms.getBoundSql(Collections.singletonMap("list", list));
        String sql = boundSql.getSql();

        assertThat(sql).contains("INSERT INTO activities").contains("VALUES");
        assertThat(countValueGroups(sql)).as("3 个活动应生成 3 组值").isEqualTo(3);
        assertThat(boundSql.getParameterMappings()).hasSize(22 * 3);
        // created_at 不在插入列里，交给列的默认值 CURRENT_TIMESTAMP(6)
        assertThat(sql).doesNotContain("created_at");
    }

    @Test
    @DisplayName("按版本删除语句已绑定")
    void deleteByVersionIdIsBound() {
        MybatisConfiguration configuration = configuration();

        assertThat(configuration.hasStatement(NS + "deleteByVersionId"))
                .as("deleteByVersionId 必须绑定 SQL")
                .isTrue();

        MappedStatement ms = configuration.getMappedStatement(NS + "deleteByVersionId");
        BoundSql boundSql = ms.getBoundSql(Collections.singletonMap("versionId", "V1"));
        assertThat(boundSql.getSql()).contains("DELETE FROM activities").contains("version_id");
        assertThat(boundSql.getParameterMappings()).hasSize(1);
    }

    @Test
    @DisplayName("单参数不用 ParamMap 包裹时同样能解析（@Param 名优先）")
    void insertBatchAcceptsBareMap() {
        MybatisConfiguration configuration = configuration();
        MappedStatement ms = configuration.getMappedStatement(NS + "insertBatch");

        Map<String, Object> params = Map.of("list", List.of(activity("B1", "V1", 1, "景山")));
        assertThat(ms.getBoundSql(params).getParameterMappings()).hasSize(22);
    }

    private static int countValueGroups(String sql) {
        // 形如 ( ?, ?, ... ) 的值组：统计以 "( ?" 开头的片段
        int count = 0;
        for (int i = 0; i < sql.length(); i++) {
            if (sql.charAt(i) == '(' && sql.indexOf("?," , i) >= 0
                    && sql.substring(i + 1).stripLeading().startsWith("?")) {
                count++;
            }
        }
        return count;
    }

}
