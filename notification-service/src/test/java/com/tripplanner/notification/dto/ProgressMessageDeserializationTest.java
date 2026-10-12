package com.tripplanner.notification.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ISSUE-030：进度消息必须能被 Jackson 反序列化。
 *
 * <p>取证（修复前）：{@code ProgressMessage} 只有 {@code @Data @Builder}，
 * Lombok 不会生成无参构造器，Jackson 抛出
 * {@code InvalidDefinitionException: no Creators, like default constructor, exist}。
 * 监听器里这一句被 catch 吞掉，表现为"收到消息、什么都不推、日志只有一行 error" ——
 * 是推送链路上最隐蔽的一处断点。</p>
 */
class ProgressMessageDeserializationTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @DisplayName("顶层 userId 能被反序列化（修复前整条反序列化就失败）")
    void deserializesUserId() throws Exception {
        ProgressMessage msg = mapper.readValue("""
                {"taskId":"T1","tripId":"TR1","userId":"U1","percent":40,"stage":"LLM_PLAN","message":"AI生成完整行程"}
                """, ProgressMessage.class);

        assertThat(msg.getUserId()).isEqualTo("U1");
        assertThat(msg.getTaskId()).isEqualTo("T1");
        assertThat(msg.getPercent()).isEqualTo(40);
    }

    @Test
    @DisplayName("缺字段也能反序列化：null 字段不得让整条消息报废")
    void toleratesMissingFields() throws Exception {
        ProgressMessage msg = mapper.readValue("{\"taskId\":\"T1\"}", ProgressMessage.class);

        assertThat(msg.getTaskId()).isEqualTo("T1");
        assertThat(msg.getUserId()).isNull();
        assertThat(msg.getPercent()).isNull();
    }

    @Test
    @DisplayName("data 子 Map 保留（老格式 userId 兜底路径依赖它）")
    void keepsDataMap() throws Exception {
        ProgressMessage msg = mapper.readValue("""
                {"taskId":"T1","data":{"userId":"U1"}}
                """, ProgressMessage.class);

        assertThat(msg.getData()).containsEntry("userId", "U1");
    }
}
