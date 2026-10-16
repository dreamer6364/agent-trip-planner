package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.AuthUserClient;
import com.tripplanner.trip.client.PlanServiceClient;
import com.tripplanner.trip.dto.request.CreateTripRequest;
import com.tripplanner.trip.dto.response.TripResponse;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.entity.TripVersion;
import com.tripplanner.trip.event.TripEventPublisher;
import com.tripplanner.trip.repository.ActivityRepository;
import com.tripplanner.trip.repository.TripRepository;
import com.tripplanner.trip.repository.TripVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ISSUE-020（1.38.20）：规划彻底失败时空行程不得被标记为 completed。
 *
 * <p>修复前的表现：plan-service 的 {@code ApiResponse.success(result)} 把内层
 * {@code result.success=false} 覆盖掉，外层恒为 true；trip-service 只看外层，
 * 于是"没有任何活动"的结果照样 updateVersionResult(..., "completed") 并置 status=completed，
 * 用户看到"规划完成"的空行程。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripServiceEmptyItineraryTest {

    @Mock
    private TripRepository tripRepository;
    @Mock
    private TripVersionRepository versionRepository;
    @Mock
    private ActivityRepository activityRepository;
    @Mock
    private TripVersionService versionService;
    @Mock
    private TripEventPublisher eventPublisher;
    @Mock
    private InlinePlanningService inlinePlanner;
    @Mock
    private PlanServiceClient planServiceClient;
    @Mock
    private AuthUserClient authUserClient;

    private TripService service;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        service = new TripService(
                tripRepository, versionRepository, activityRepository,
                versionService, eventPublisher,
                new JsonUtils(mapper), mapper,
                inlinePlanner, planServiceClient, authUserClient, null);

        TripVersion initial = new TripVersion();
        initial.setId("v1");
        initial.setStatus("draft");
        when(versionService.createInitialVersion(anyString(), any())).thenReturn(initial);
        when(versionRepository.findById("v1")).thenReturn(null);

        // 解析成功：一个地点 + 三餐配置
        when(planServiceClient.parseInput(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of(
                        "city", "杭州",
                        "places", List.of(Map.of("name", "西湖", "lat", 30.2, "lng", 120.1)),
                        "meals", List.of(Map.of("type", "lunch", "durationMin", 90)))));
    }

    private CreateTripRequest baseRequest() {
        CreateTripRequest request = new CreateTripRequest();
        request.setTitle("杭州周末");
        request.setRawInput("周末去杭州玩两天，看西湖");
        request.setTimeStart(LocalDateTime.of(2026, 10, 10, 9, 0));
        request.setTimeEnd(LocalDateTime.of(2026, 10, 11, 18, 0));
        request.setTransportMode("transit");
        request.setPace("moderate");
        return request;
    }

    /** 内联回退也拿不到任何活动 */
    private void stubInlinePlannerReturnsNothing() {
        when(inlinePlanner.planTrip(any(Trip.class), anyList())).thenReturn(Map.of(
                "activities", List.of(),
                "routes", List.of(),
                "stats", Map.of()));
    }

    private String finalStatus() {
        ArgumentCaptor<Trip> captor = ArgumentCaptor.forClass(Trip.class);
        verify(tripRepository, org.mockito.Mockito.atLeastOnce()).updateById(captor.capture());
        return captor.getValue().getStatus();
    }

    @Test
    @DisplayName("创建行程 - LLM 返回 success=false 且内联回退为空 - 应标记 failed 且不写 completed 版本")
    void createTrip_llmFailedAndInlineEmpty_shouldMarkFailed() {
        // 模拟 plan-service 外层恒 success=true（ISSUE-020 修复前的信封），内层明确失败
        when(planServiceClient.planItinerary(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of(
                        "success", false,
                        "activities", List.of(),
                        "fallback", true)));
        stubInlinePlannerReturnsNothing();

        TripResponse resp = service.createTrip("u1", baseRequest());

        assertEquals("failed", finalStatus());
        assertEquals("failed", resp.getStatus());
        // 空行程不得以 completed 落版本
        verify(versionService, never()).updateVersionResult(
                anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("创建行程 - 外层 success=true 但 activities 为空 - 应标记 failed")
    void createTrip_emptyActivities_shouldMarkFailed() {
        when(planServiceClient.planItinerary(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of(
                        "success", true,
                        "activities", List.of())));
        stubInlinePlannerReturnsNothing();

        service.createTrip("u1", baseRequest());

        assertEquals("failed", finalStatus());
        verify(versionService, never()).updateVersionResult(
                anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("创建行程 - activities 缺失字段 - 应标记 failed 而不是 NPE 后被兜成 completed")
    void createTrip_missingActivitiesKey_shouldMarkFailed() {
        when(planServiceClient.planItinerary(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of("success", true)));
        stubInlinePlannerReturnsNothing();

        service.createTrip("u1", baseRequest());

        assertEquals("failed", finalStatus());
    }

    @Test
    @DisplayName("创建行程 - 规划正常且有活动 - 仍标记 completed（回归）")
    void createTrip_withActivities_stillCompleted() {
        when(planServiceClient.planItinerary(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of(
                        "success", true,
                        "activities", List.of(Map.of(
                                "name", "西湖",
                                "type", "visit",
                                "startTime", "09:00",
                                "endTime", "11:00",
                                "durationMin", 120,
                                "day", 1)))));

        TripResponse resp = service.createTrip("u1", baseRequest());

        assertEquals("completed", finalStatus());
        assertEquals("completed", resp.getStatus());
        verify(versionService).updateVersionResult(
                anyString(), anyString(), anyString(), anyString(), anyString(), anyString(),
                org.mockito.ArgumentMatchers.eq("completed"));
        assertTrue(true);
    }
}
