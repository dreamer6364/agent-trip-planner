package com.tripplanner.worker.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.common.messaging.NonRetryableMessageException;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.worker.service.GeocodeClient;
import com.tripplanner.worker.service.PlanningIdempotencyService;
import com.tripplanner.worker.service.PlanningOrchestrator;
import com.tripplanner.worker.service.ProgressPublisher;
import com.tripplanner.worker.service.ResultPersistService;
import com.tripplanner.worker.solver.IncrementalReplanner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.kafka.support.Acknowledgment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-029：重规划消费端的 {@code isRetryable} 默认值是 <b>false</b>
 * （{@code msg != null && (msg.contains("timeout") || msg.contains("connection"))}）——
 * 也就是说，凡是异常消息里没写这几个关键字的失败，一律 {@code ack.acknowledge()} 丢弃。
 * 现在统一抛给容器：可重试的退避重投，不可重试的进 {@code planning.replan.jobs.DLT}。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ReplanJobConsumerDlqTest {

    @Mock
    private PlanningOrchestrator orchestrator;
    @Mock
    private GeocodeClient geocodeClient;
    @Mock
    private ResultPersistService persistService;
    @Mock
    private ProgressPublisher progressPublisher;
    @Mock
    private IncrementalReplanner incrementalReplanner;
    @Mock
    private Acknowledgment ack;
    @Mock
    private PlanningIdempotencyService idempotency;

    private ReplanJobConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new ReplanJobConsumer(orchestrator, geocodeClient, persistService, progressPublisher,
                incrementalReplanner, new JsonUtils(new ObjectMapper()), idempotency);
        given(idempotency.tryClaim(anyString()))
                .willReturn(new PlanningIdempotencyService.Claim(PlanningIdempotencyService.Status.ACQUIRED, "tok", null));
    }

    private static Map<String, Object> job() {
        return Map.of("taskId", "T1", "tripId", "TR1", "versionId", "V2", "userId", "U1",
                "baseVersionId", "V1", "feedback", "不去故宫");
    }

    @Test
    @DisplayName("不可重试的失败：不 ack、原样抛出（修复前 ack 后消息消失）")
    void nonRetryableFailureIsRethrownInsteadOfAcked() {
        given(orchestrator.loadBaseProblem(anyString(), anyString()))
                .willThrow(new NonRetryableMessageException("基础版本不存在，无法重规划"));

        assertThatThrownBy(() -> consumer.handleReplanJob(job(), ack))
                .isInstanceOf(NonRetryableMessageException.class);

        verify(ack, never()).acknowledge();
        verify(progressPublisher).publishFailedEvent(
                eq("REPLAN_FAILED"), eq("T1"), eq("TR1"), eq("V2"), eq("U1"), anyString(), eq(false));
        verify(idempotency).release(eq("T1"), anyString());
    }

    @Test
    @DisplayName("异常消息不含 timeout/connection：修复前一律 ack 丢弃，现在按可重试抛回容器")
    void failureWithoutNetworkKeywordIsRethrownInsteadOfAcked() {
        // 修复前的 isRetryable：msg != null && (contains timeout || connection) → false → ack 丢弃
        given(orchestrator.loadBaseProblem(anyString(), anyString()))
                .willThrow(new IllegalStateException("增量求解失败: 无可行解"));

        assertThatThrownBy(() -> consumer.handleReplanJob(job(), ack))
                .isInstanceOf(IllegalStateException.class);

        verify(ack, never()).acknowledge();
        verify(progressPublisher).publishFailedEvent(
                eq("REPLAN_FAILED"), eq("T1"), eq("TR1"), eq("V2"), eq("U1"), anyString(), eq(true));
    }

    @Test
    @DisplayName("消息体为 null（反序列化失败）：一步进死信，不申请幂等租约")
    void nullPayloadGoesStraightToDlq() {
        assertThatThrownBy(() -> consumer.handleReplanJob(null, ack))
                .isInstanceOf(NonRetryableMessageException.class)
                .hasMessageContaining("planning.replan.jobs");

        verify(ack, never()).acknowledge();
        verify(idempotency, never()).tryClaim(anyString());
    }
}
