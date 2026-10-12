package com.tripplanner.worker.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.common.messaging.NonRetryableMessageException;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.worker.service.GeocodeClient;
import com.tripplanner.worker.service.InputParsingClient;
import com.tripplanner.worker.service.ItinerarySanitizer;
import com.tripplanner.worker.service.PlanningIdempotencyService;
import com.tripplanner.worker.service.PlanningOrchestrator;
import com.tripplanner.worker.service.ProgressPublisher;
import com.tripplanner.worker.service.ResultPersistService;
import com.tripplanner.worker.solver.HeuristicSolver;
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
 * ISSUE-029：不可重试的失败不再 {@code ack.acknowledge()} 后消失，而是抛给容器进死信队列。
 *
 * <p>修复前的 {@code catch} 分支：可重试 → 原样抛出（<b>无限</b>重投，毒丸消息堵死分区）；
 * 其余 → {@code ack.acknowledge()}，消息彻底消失，既无告警也无留痕。
 * 现在两条路都改成"抛给容器错误处理器"：可重试的退避重投最多 N 次，不可重试的直接进
 * {@code planning.jobs.DLT}。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PlanningJobConsumerDlqTest {

    @Mock
    private PlanningOrchestrator orchestrator;
    @Mock
    private GeocodeClient geocodeClient;
    @Mock
    private InputParsingClient inputParsingClient;
    @Mock
    private ResultPersistService persistService;
    @Mock
    private ProgressPublisher progressPublisher;
    @Mock
    private HeuristicSolver heuristicSolver;
    @Mock
    private IncrementalReplanner replanner;
    @Mock
    private Acknowledgment ack;
    @Mock
    private PlanningIdempotencyService idempotency;

    private PlanningJobConsumer consumer;

    private static final String INPUT_JSON = """
            {"rawInput":"北京三日游","timeStart":"","timeEnd":"","transportMode":"mixed"}
            """;

    @BeforeEach
    void setUp() {
        consumer = new PlanningJobConsumer(
                orchestrator, geocodeClient, inputParsingClient, persistService, progressPublisher,
                heuristicSolver, replanner, new ItinerarySanitizer(),
                new ObjectMapper(), new JsonUtils(new ObjectMapper()), idempotency);
        given(idempotency.tryClaim(anyString()))
                .willReturn(new PlanningIdempotencyService.Claim(PlanningIdempotencyService.Status.ACQUIRED, "tok", null));
    }

    private static Map<String, Object> job() {
        return Map.of("taskId", "T1", "tripId", "TR1", "versionId", "V1", "userId", "U1", "input", INPUT_JSON);
    }

    @Test
    @DisplayName("不可重试的失败：不 ack、原样抛出（修复前 ack 后消息消失）")
    void nonRetryableFailureIsRethrownInsteadOfAcked() {
        given(inputParsingClient.parseInput(anyString(), anyString(), anyString(), anyString()))
                .willThrow(new NonRetryableMessageException("输入非法：rawInput 缺失"));

        assertThatThrownBy(() -> consumer.handlePlanningJob(job(), ack))
                .isInstanceOf(NonRetryableMessageException.class);

        verify(ack, never()).acknowledge();
        // 失败事件带上 retryable=false，前端不再显示"系统将自动重试"
        verify(progressPublisher).publishFailedEvent(eq("T1"), eq("TR1"), eq("V1"), eq("U1"), anyString(), eq(false));
        verify(idempotency).release(eq("T1"), anyString());
    }

    @Test
    @DisplayName("普通（未标记）失败同样不 ack：修复前这类会被静默丢弃")
    void genericFailureIsRethrownInsteadOfAcked() {
        given(inputParsingClient.parseInput(anyString(), anyString(), anyString(), anyString()))
                .willThrow(new IllegalStateException("规划结果景点城市归属校验失败"));

        assertThatThrownBy(() -> consumer.handlePlanningJob(job(), ack))
                .isInstanceOf(IllegalStateException.class);

        verify(ack, never()).acknowledge();
        // 未标记 = 可重试，退避重投（有上限），用尽后由容器转死信
        verify(progressPublisher).publishFailedEvent(eq("T1"), eq("TR1"), eq("V1"), eq("U1"), anyString(), eq(true));
    }

    @Test
    @DisplayName("消息体为 null（反序列化失败）：一步进死信，连幂等租约都不申请")
    void nullPayloadGoesStraightToDlq() {
        assertThatThrownBy(() -> consumer.handlePlanningJob(null, ack))
                .isInstanceOf(NonRetryableMessageException.class)
                .hasMessageContaining("planning.jobs");

        verify(ack, never()).acknowledge();
        verify(idempotency, never()).tryClaim(anyString());
    }

    @Test
    @DisplayName("消息体为空 Map 同样进死信，不做无意义的处理")
    void emptyPayloadGoesStraightToDlq() {
        assertThatThrownBy(() -> consumer.handlePlanningJob(Map.of(), ack))
                .isInstanceOf(NonRetryableMessageException.class);

        verify(ack, never()).acknowledge();
        verify(persistService, never()).persistResult(anyString(), anyString(), anyString(), any(), any());
    }
}
