package com.tripplanner.worker.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.worker.dto.SolverResult;
import com.tripplanner.worker.exception.LlmPlanningException;
import com.tripplanner.worker.service.GeocodeClient;
import com.tripplanner.worker.service.InputParsingClient;
import com.tripplanner.worker.service.ItinerarySanitizer;
import com.tripplanner.worker.service.PlanningIdempotencyService;
import com.tripplanner.worker.service.PlanningOrchestrator;
import com.tripplanner.worker.service.ProgressPublisher;
import com.tripplanner.worker.service.ResultPersistService;
import com.tripplanner.worker.solver.HeuristicSolver;
import com.tripplanner.worker.solver.IncrementalReplanner;
import com.tripplanner.worker.solver.model.ActivityVar;
import com.tripplanner.worker.solver.model.TravelMatrix;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.kafka.support.Acknowledgment;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-014：LLM 规划结果不可用时不得再落库空行程
 *
 * <p>修复前的表现：{@code InputParsingClient.planItinerary} 超时/异常返回
 * {@code {success:false, activities:[]}}，消费侧不看 success 直接
 * {@code persistResult} + {@code 发布 COMPLETED 100%} —— 用户看到"规划完成"却是空白行程。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PlanningJobConsumerLlmFailureTest {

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

        // 默认首次投递（领取成功）
        given(idempotency.tryClaim(anyString())).willReturn(claim(PlanningIdempotencyService.Status.ACQUIRED, null));
        given(inputParsingClient.parseInput(anyString(), anyString(), anyString(), anyString()))
                .willReturn(Map.of(
                        "city", "北京",
                        "places", List.of(Map.of("name", "故宫", "type", "scenic", "priority", "must")),
                        "meals", List.of()));
        given(geocodeClient.batchGeocode(any(), anyString()))
                .willAnswer(inv -> inv.getArgument(0));
        given(geocodeClient.getDistanceMatrix(any(), anyString()))
                .willReturn(TravelMatrix.builder().size(1).build());
        given(persistService.persistResult(anyString(), anyString(), anyString(), any(), any()))
                .willReturn("V2");
    }

    private static PlanningIdempotencyService.Claim claim(PlanningIdempotencyService.Status status, String versionId) {
        return new PlanningIdempotencyService.Claim(status, "tok", versionId);
    }

    private static Map<String, Object> job() {
        return Map.of("taskId", "T1", "tripId", "TR1", "versionId", "V1", "userId", "U1", "input", INPUT_JSON);
    }

    private static ActivityVar fallbackActivity() {
        return ActivityVar.builder()
                .id("a1").seq(0).name("故宫").type("visit").priority("must")
                .earliestMin(9 * 60).latestMin(11 * 60)
                .minDurationMin(60).preferredDurationMin(120).maxDurationMin(180)
                .build();
    }

    @Test
    @DisplayName("LLM 返回 success=false：降级启发式求解并落库，而不是落空行程")
    void shouldFallbackToHeuristicWhenLlmFails() {
        given(inputParsingClient.planItinerary(any()))
                .willReturn(Map.of("success", false, "activities", List.of()));
        given(orchestrator.solveWithHeuristic(any()))
                .willReturn(SolverResult.success(List.of(fallbackActivity()), List.of(), Map.of(), 10L));

        consumer.handlePlanningJob(job(), ack);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ActivityVar>> captor = ArgumentCaptor.forClass(List.class);
        verify(persistService).persistResult(eq("TR1"), eq("V1"), eq("T1"), captor.capture(), any());
        // 降级产物同样过一遍 sanitize：保留景点，并补上缺失的午/晚餐
        assertThat(captor.getValue()).extracting(ActivityVar::getName).contains("故宫", "午餐", "晚餐");

        verify(progressPublisher).publishProgress("T1", "TR1", "U1", 75, "FALLBACK_SOLVE", "AI 结果不可用，改用启发式求解");
        verify(progressPublisher).publishProgress("T1", "TR1", "U1", 100, "COMPLETED", "规划完成");
        verify(ack).acknowledge();
        // ISSUE-016：成功后写入完成标记，重投时据此跳过
        verify(idempotency).markDone("T1", "V2");
    }

    @Test
    @DisplayName("LLM 与启发式都无结果：不落库、发布 FAILED，且按可重试不 ack（交给 Kafka 重投）")
    void shouldFailInsteadOfPersistingEmptyItinerary() {
        given(inputParsingClient.planItinerary(any()))
                .willReturn(Map.of("success", false, "activities", List.of()));
        given(orchestrator.solveWithHeuristic(any()))
                .willReturn(SolverResult.failure("无可行解"));

        assertThatThrownBy(() -> consumer.handlePlanningJob(job(), ack))
                .isInstanceOf(LlmPlanningException.class)
                .satisfies(e -> assertThat(((LlmPlanningException) e).isRetryable()).isTrue());

        verify(persistService, never()).persistResult(anyString(), anyString(), anyString(), any(), any());
        verify(progressPublisher).publishFailedEvent(eq("T1"), eq("TR1"), eq("V1"), eq("U1"), anyString(), eq(true));
        verify(ack, never()).acknowledge();
        // ISSUE-016：失败必须释放租约，否则 Kafka 重投会被自己的 RUNNING 标记挡掉
        verify(idempotency).release(eq("T1"), anyString());
    }

    @Test
    @DisplayName("LLM 成功但活动被 21:00 约束全部剔除时，同样走降级而不是落空行程")
    void shouldFallbackWhenSanitizedResultIsEmpty() {
        // 22:30 才开始的活动会被 ItinerarySanitizer 剔除 -> 结果为空 -> 降级
        given(inputParsingClient.planItinerary(any()))
                .willReturn(Map.of("success", true, "activities", List.of(
                        Map.of("day", 1, "name", "酒吧街", "type", "visit",
                               "startTime", "22:30", "endTime", "23:59", "durationMin", 90))));
        given(orchestrator.solveWithHeuristic(any()))
                .willReturn(SolverResult.success(List.of(fallbackActivity()), List.of(), Map.of(), 10L));

        consumer.handlePlanningJob(job(), ack);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ActivityVar>> captor = ArgumentCaptor.forClass(List.class);
        verify(persistService).persistResult(eq("TR1"), eq("V1"), eq("T1"), captor.capture(), any());
        assertThat(captor.getValue()).isNotEmpty();
        assertThat(captor.getValue()).noneMatch(a -> "酒吧街".equals(a.getName()));
    }
}
