package com.tripplanner.notification.repository;

import org.apache.ibatis.annotations.Update;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 通知仓储 SQL 契约测试
 *
 * <p>ISSUE-031 的缺陷本体就是一条 SQL 文本：{@code UPDATE notifications SET `read` = ? WHERE id IN (...)}，
 * 没有 {@code user_id} 条件，于是“登录态校验通过”就等于“可以改任何人的通知”。
 * 本机没有可用的内存数据库（H2 不在本地仓库且构建离线），因此这里直接对 SQL 文本做断言 ——
 * 它守住的正是缺陷所在的那一行，而且顺带约束以后新增的 UPDATE 不能绕过同一条规则。</p>
 */
class NotificationRepositorySqlContractTest {

    @Test
    @DisplayName("所有 UPDATE 语句都必须带 user_id 属主条件")
    void everyUpdateIsScopedToOwner() {
        List<Method> updates = Arrays.stream(NotificationRepository.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(Update.class))
                .toList();

        assertThat(updates).as("仓储至少应有一条 UPDATE").isNotEmpty();

        for (Method m : updates) {
            String sql = String.join("\n", m.getAnnotation(Update.class).value());
            assertThat(sql)
                    .as("%s() 的 UPDATE 必须限定属主", m.getName())
                    .contains("user_id = #{userId}");
        }
    }

    @Test
    @DisplayName("updateReadByIds 首参即 userId：新增调用点漏传会编译不过，而不是静默失去属主条件")
    void updateReadByIdsTakesUserIdFirst() throws Exception {
        Method m = NotificationRepository.class.getMethod(
                "updateReadByIds", String.class, List.class, boolean.class);

        assertThat(m.getParameterTypes()[0]).isEqualTo(String.class);
    }
}
