package com.tripplanner.worker.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.tripplanner.worker.solver.model.ActivityVar;
import com.tripplanner.worker.solver.model.TravelMatrix;
import com.tripplanner.worker.util.ActivityIds;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.kafka.support.Acknowledgment;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * ISSUE-016：Kafka 重投不得再产出一份新的行程版本
 *
 * <p>修复前：消费者 {@code MANUAL_IMMEDIATE}，落库后、ack 前崩溃即重投；
 * 全链路没有 taskId 去重，也没有稳定的活动 ID —— 重投一次就多一个内容相同、
 * ID 全异的版本，用户看到一堆重复行程版本。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PlanningJobConsumerIdempotencyTest {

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
    private PlanningIdempotencyService idempotency;
    @Mock
    private Acknowledgment ack;

    private PlanningJobConsumer consumer;

    private static final String INPUT_JSON = """
            {"rawInput":"北京三日游","timeStart":"2026-05-01T09:00:00","timeEnd":"","transportMode":"mixed"}
            """;

    @BeforeEach
    void setUp() {
        consumer = new PlanningJobConsumer(
                orchestrator, geocodeClient, inputParsingClient, persistService, progressPublisher,
                heuristicSolver, replanner, new ItinerarySanitizer(),
                new ObjectMapper(), new JsonUtils(new ObjectMapper()), idempotency);

        given(inputParsingClient.parseInput(anyString(), anyString(), anyString(), anyString()))
                .willReturn(Map.of(
                        "city", "北京",
                        "places", List.of(Map.of("name", "故宫", "type", "scenic", "priority", "must")),
                        "meals", List.of()));
        given(geocodeClient.batchGeocode(any(), anyString())).willAnswer(inv -> inv.getArgument(0));
        given(geocodeClient.getDistanceMatrix(any(), anyString()))
                .willReturn(TravelMatrix.builder().size(1).build());
        given(inputParsingClient.planItinerary(any()))
                .willReturn(Map.of("success", true, "activities", List.of(
                        Map.of("day", 1, "name", "故宫", "type", "visit",
                               "startTime", "09:30", "endTime", "11:30", "durationMin", 120))));
        given(persistService.persistResult(anyString(), anyString(), anyString(), any(), any()))
                .willReturn("V2");
    }

    private static Map<String, Object> job() {
        return Map.of("taskId", "T1", "tripId", "TR1", "versionId", "V1", "userId", "U1", "input", INPUT_JSON);
    }

    private static PlanningIdempotencyService.Claim claim(PlanningIdempotencyService.Status status, String versionId) {
        return new PlanningIdempotencyService.Claim(status, "tok", versionId);
    }

    @Test
    @DisplayName("重复投递（已完成）：直接 ack 跳过，绝不再次落库")
    void shouldSkipDuplicateDelivery() {
        given(idempotency.tryClaim("T1")).willReturn(claim(PlanningIdempotencyService.Status.DUPLICATE, "V2"));

        consumer.handlePlanningJob(job(), ack);

        verify(persistService, never()).persistResult(anyString(), anyString(), anyString(), any(), any());
        verify(ack).acknowledge();
        // 完成事件也不该再发一次，否则前端会收到两次"规划完成"
        verify(progressPublisher, never()).publishCompletedEvent(anyString(), anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("另一个消费者正在处理：ack 跳过，不重复落库")
    void shouldSkipInFlightDelivery() {
        given(idempotency.tryClaim("T1")).willReturn(claim(PlanningIdempotencyService.Status.IN_FLIGHT, null));

        consumer.handlePlanningJob(job(), ack);

        verify(persistService, never()).persistResult(anyString(), anyString(), anyString(), any(), any());
        verify(ack).acknowledge();
    }

    @Test
    @DisplayName("重复投递被跳过时连 LLM 都不该调用（省一次昂贵请求）")
    void shouldNotCallLlmWhenDuplicate() {
        given(idempotency.tryClaim("T1")).willReturn(claim(PlanningIdempotencyService.Status.DUPLICATE, "V2"));

        consumer.handlePlanningJob(job(), ack);

        verifyNoInteractions(inputParsingClient, geocodeClient, orchestrator);
    }

    @Test
    @DisplayName("活动 ID 内容寻址：同一行程同一活动两次转换得到同一批 ID，不同行程不撞 ID")
    void shouldGenerateDeterministicActivityIds() {
        given(idempotency.tryClaim("T1")).willReturn(claim(PlanningIdempotencyService.Status.ACQUIRED, null));

        List<Map<String, Object>> llmActivities = List.of(
                Map.of("day", 1, "name", "故宫", "type", "visit", "startTime", "09:30", "endTime", "11:30", "durationMin", 120));

        List<ActivityVar> first = consumer.convertLlmActivities(llmActivities, List.of(),
                java.time.LocalDateTime.of(2026, 5, 1, 9, 0), "TR1");
        List<ActivityVar> second = consumer.convertLlmActivities(llmActivities, List.of(),
                java.time.LocalDateTime.of(2026, 5, 1, 9, 0), "TR1");

        assertThat(first).hasSize(1);
        assertThat(first.get(0).getId())
                .isEqualTo(second.get(0).getId())
                .isEqualTo(ActivityIds.deterministic("TR1", 1, 30, "故宫"))
                .hasSize(32);

        List<ActivityVar> otherTrip = consumer.convertLlmActivities(llmActivities, List.of(),
                java.time.LocalDateTime.of(2026, 5, 1, 9, 0), "TR2");
        assertThat(otherTrip.get(0).getId()).isNotEqualTo(first.get(0).getId());
    }

    @Test
    @DisplayName("补出来的餐次 ID 同样是内容寻址的（sanitizer 生成的午餐/晚餐）")
    void shouldGenerateDeterministicMealIds() {
        ItinerarySanitizer sanitizer = new ItinerarySanitizer();
        List<Map<String, Object>> llmActivities = List.of(
                Map.of("day", 1, "name", "故宫", "type", "visit", "startTime", "09:30", "endTime", "11:30", "durationMin", 120));

        List<ActivityVar> once = sanitizer.sanitize("TR1", llmActivities,
                List.of(ActivityVar.builder().id("x").seq(0).name("故宫").type("visit")
                        .earliestMin(30).latestMin(150).minDurationMin(60).preferredDurationMin(120)
                        .maxDurationMin(180).build()), 540);
        List<ActivityVar> twice = sanitizer.sanitize("TR1", llmActivities,
                List.of(ActivityVar.builder().id("x").seq(0).name("故宫").type("visit")
                        .earliestMin(30).latestMin(150).minDurationMin(60).preferredDurationMin(120)
                        .maxDurationMin(180).build()), 540);

        assertThat(once).extracting(ActivityVar::getId).isEqualTo(twice.stream().map(ActivityVar::getId).toList());
        // 餐次 ID 稳定可复算
        assertThat(once).extracting(ActivityVar::getName).contains("午餐", "晚餐");
        assertThat(once).filteredOn(a -> "meal".equals(a.getType()))
                .allSatisfy(a -> assertThat(a.getId()).hasSize(32).isNotBlank());
    }
}
