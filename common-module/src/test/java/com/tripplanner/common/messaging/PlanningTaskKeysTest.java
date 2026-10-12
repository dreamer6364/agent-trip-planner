package com.tripplanner.common.messaging;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("规划任务归属用户：Redis 键与消息字段口径（ISSUE-030）")
class PlanningTaskKeysTest {

    @Test
    @DisplayName("taskId → 映射键")
    void taskUserKey() {
        assertThat(PlanningTaskKeys.taskUserKey("T1")).isEqualTo("planning:task:T1:userId");
    }

    @Test
    @DisplayName("频道名固定为 planning:progress:channel：发布端与订阅端必须字面一致")
    void progressChannelIsStable() {
        assertThat(PlanningTaskKeys.PROGRESS_CHANNEL).isEqualTo("planning:progress:channel");
    }

    @Test
    @DisplayName("从消息体取 userId：缺失 / 空白 / null 一律返回 null")
    void userIdOfMissingValues() {
        assertThat(PlanningTaskKeys.userIdOf(null)).isNull();
        assertThat(PlanningTaskKeys.userIdOf(Map.of())).isNull();
        assertThat(PlanningTaskKeys.userIdOf(Map.of("userId", ""))).isNull();
        assertThat(PlanningTaskKeys.userIdOf(Map.of("userId", "   "))).isNull();
    }

    @Test
    @DisplayName("从消息体取 userId：字符串与数值型都认（反序列化成 Map 后 ID 可能是 Number）")
    void userIdOfAcceptsStringAndNumber() {
        assertThat(PlanningTaskKeys.userIdOf(Map.of("userId", "U1"))).isEqualTo("U1");
        assertThat(PlanningTaskKeys.userIdOf(Map.of("userId", 42))).isEqualTo("42");
        assertThat(PlanningTaskKeys.userIdOf(Map.of("userId", " U1 "))).isEqualTo("U1");
    }

    @Test
    @DisplayName("映射 TTL 与进度键一致（2 小时）：任务结束后无人再看")
    void ttlIsTwoHours() {
        assertThat(PlanningTaskKeys.TASK_USER_TTL_HOURS).isEqualTo(2L);
    }
}
