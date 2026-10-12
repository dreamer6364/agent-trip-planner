package com.tripplanner.trip.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.common.messaging.PlanningTaskKeys;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.dto.request.CreateVersionRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-030：下发的规划任务必须携带归属用户 userId。
 *
 * <p>取证（修复前）：{@code PlanningJob} 只有 taskId / tripId / versionId / input，
 * 没有 userId —— planning-worker 无从得知该把进度推给谁，
 * {@code planning.events} 与 Redis 进度消息里也就永远不会有 userId，
 * notification-service 的推送分支 100% 被 {@code userId == null} 拦掉。</p>
 *
 * <p>userId 只有这里确定地知道：行程归属校验刚做完，手里就是当前操作者。</p>
 */
@ExtendWith(MockitoExtension.class)
class TripEventPublisherUserIdTest {

    @Mock
    private KafkaTemplate<String, Object> kafkaTemplate;

    private TripEventPublisher publisher;

    @org.junit.jupiter.api.BeforeEach
    void setUp() {
        publisher = new TripEventPublisher(kafkaTemplate, new JsonUtils(new ObjectMapper()));
    }

    private static CreateVersionRequest request() {
        CreateVersionRequest request = new CreateVersionRequest();
        request.setFeedback("不去故宫，多安排博物馆");
        request.setBaseVersionId("V1");
        return request;
    }

    @SuppressWarnings("unchecked")
    private TripEventPublisher.PlanningJob capturedJob() {
        ArgumentCaptor<Object> job = ArgumentCaptor.forClass(Object.class);
        verify(kafkaTemplate, timeout(3000)).send(eq("planning.replan.jobs"), eq("TR1"), job.capture());
        return (TripEventPublisher.PlanningJob) job.getValue();
    }

    @Test
    @DisplayName("重规划任务携带 userId（修复前完全没有这个字段）")
    void replanTaskCarriesUserId() {
        publisher.publishReplanTask("U1", "TR1", "V2", request());

        TripEventPublisher.PlanningJob job = capturedJob();
        assertThat(job.getUserId()).isEqualTo("U1");
        assertThat(job.getTripId()).isEqualTo("TR1");
        assertThat(job.getVersionId()).isEqualTo("V2");
        assertThat(job.getTaskType()).isEqualTo("replan");
    }

    @Test
    @DisplayName("新建规划任务同样携带 userId")
    void planningTaskCarriesUserId() {
        publisher.publishPlanningTask("U1", "TR1", "V1", null);

        ArgumentCaptor<Object> job = ArgumentCaptor.forClass(Object.class);
        verify(kafkaTemplate, timeout(3000)).send(eq("planning.jobs"), eq("TR1"), job.capture());

        assertThat(((TripEventPublisher.PlanningJob) job.getValue()).getUserId()).isEqualTo("U1");
    }

    @Test
    @DisplayName("字段名与 PlanningTaskKeys.USER_ID_FIELD 一致：下游按同一个名字读")
    void usesSharedFieldName() {
        assertThat(PlanningTaskKeys.USER_ID_FIELD).isEqualTo("userId");
        publisher.publishReplanTask("U1", "TR1", "V2", request());

        TripEventPublisher.PlanningJob job = capturedJob();
        // 序列化成 Map 后字段名必须是 userId（Kafka JsonSerializer 走 getter）
        Map<String, Object> asMap = new ObjectMapper()
                .findAndRegisterModules()
                .convertValue(job, Map.class);
        assertThat(asMap.get(PlanningTaskKeys.USER_ID_FIELD)).isEqualTo("U1");
    }

    @Test
    @DisplayName("userId 为 null 时不得抛异常（老消息兼容）")
    void nullUserIdIsTolerated() {
        publisher.publishReplanTask(null, "TR1", "V2", request());

        assertThat(capturedJob().getUserId()).isNull();
    }
}
