package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.AuthUserClient;
import com.tripplanner.trip.client.PlanServiceClient;
import com.tripplanner.trip.dto.request.CreateTripRequest;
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
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/**
 * ISSUE-023（1.38.23）：兜底失败必须留下终态，且不再往工作目录写调试文件。
 *
 * <p>修复前：① createTrip 的 catch 分支会把异常栈写成当前工作目录下的
 * {@code agent-fallback-debug.txt}（只读文件系统必然失败并被 {@code catch(Exception ignored)}
 * 吞掉；容器里多副本互相看不到，并发写同一个文件还会互相截断）；② 终态写入自身一旦出错，
 * 类级事务会把最开始插入的 trip 行一起回滚 —— 用户点了"创建行程"，结果库里什么都不剩。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripServiceFallbackTerminalStateTest {

    private TripRepository tripRepository;
    private TripVersionRepository versionRepository;
    private TripVersionService versionService;
    private InlinePlanningService inlinePlanner;
    private PlanServiceClient planServiceClient;
    private TripService service;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        tripRepository = org.mockito.Mockito.mock(TripRepository.class);
        versionRepository = org.mockito.Mockito.mock(TripVersionRepository.class);
        ActivityRepository activityRepository = org.mockito.Mockito.mock(ActivityRepository.class);
        versionService = org.mockito.Mockito.mock(TripVersionService.class);
        TripEventPublisher eventPublisher = org.mockito.Mockito.mock(TripEventPublisher.class);
        inlinePlanner = org.mockito.Mockito.mock(InlinePlanningService.class);
        planServiceClient = org.mockito.Mockito.mock(PlanServiceClient.class);
        AuthUserClient authUserClient = org.mockito.Mockito.mock(AuthUserClient.class);

        service = new TripService(tripRepository, versionRepository, activityRepository,
                versionService, eventPublisher, new JsonUtils(mapper), mapper,
                inlinePlanner, planServiceClient, authUserClient, null);

        TripVersion initial = new TripVersion();
        initial.setId("v1");
        initial.setStatus("draft");
        when(versionService.createInitialVersion(anyString(), any())).thenReturn(initial);
    }

    @Test
    @DisplayName("LLM 与内联回退双失败：行程落到 failed，且不在工作目录产生调试文件")
    void totalFailure_marksFailed_andWritesNoLocalFile() throws Exception {
        Path debugFile = Path.of("agent-fallback-debug.txt");
        Files.deleteIfExists(debugFile);

        when(planServiceClient.parseInput(anyString(), anyMap()))
                .thenThrow(new RuntimeException("plan-service 500"));
        when(inlinePlanner.planTrip(any(Trip.class), anyList())).thenReturn(Map.of(
                "activities", List.of(), "routes", List.of(), "stats", Map.of()));

        assertDoesNotThrow(() -> service.createTrip("u-1", baseRequest()));

        assertEquals("failed", lastPersistedStatus(), "兜底也失败时必须写入终态 failed");
        assertFalse(Files.exists(debugFile),
                "不得再往工作目录写 agent-fallback-debug.txt（只读环境失败、容器多副本不可见）");
    }

    @Test
    @DisplayName("终态写入自身出错：不再把异常抛给调用方，也不回滚已提交的 trip")
    void failedStatusWriteError_isSwallowed() {
        when(planServiceClient.parseInput(anyString(), anyMap()))
                .thenThrow(new RuntimeException("plan-service 500"));
        when(inlinePlanner.planTrip(any(Trip.class), anyList())).thenReturn(Map.of(
                "activities", List.of(), "routes", List.of(), "stats", Map.of()));
        doAnswer(invocation -> {
            Trip trip = invocation.getArgument(0);
            if ("failed".equals(trip.getStatus())) {
                throw new RuntimeException("db connection down");
            }
            return 1;
        }).when(tripRepository).updateById(any(Trip.class));

        assertDoesNotThrow(() -> service.createTrip("u-1", baseRequest()),
                "终态写入失败只能记日志，不得变成 500，也不得回滚整条链路");
    }

    @Test
    @DisplayName("LLM 成功路径不受影响：行程落到 completed")
    void successPathStillCompletes() {
        when(planServiceClient.parseInput(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of(
                        "city", "杭州",
                        "places", List.of(Map.of("name", "西湖", "lat", 30.2, "lng", 120.1)),
                        "meals", List.of(Map.of("type", "lunch", "durationMin", 90)))));
        when(planServiceClient.planItinerary(anyString(), anyMap()))
                .thenReturn(ApiResponse.success(Map.of(
                        "success", true,
                        "activities", List.of(Map.of(
                                "name", "西湖", "type", "scenic",
                                "startTime", "2026-10-10T09:30:00",
                                "endTime", "2026-10-10T11:00:00")),
                        "routes", List.of(),
                        "stats", Map.of())));

        service.createTrip("u-1", baseRequest());

        assertEquals("completed", lastPersistedStatus(), "成功路径仍应落到 completed");
    }

    private String lastPersistedStatus() {
        org.mockito.ArgumentCaptor<Trip> captor = org.mockito.ArgumentCaptor.forClass(Trip.class);
        org.mockito.Mockito.verify(tripRepository, org.mockito.Mockito.atLeastOnce())
                .updateById(captor.capture());
        return captor.getValue().getStatus();
    }

    private static CreateTripRequest baseRequest() {
        CreateTripRequest request = new CreateTripRequest();
        request.setTitle("杭州周末");
        request.setRawInput("周末去杭州玩两天，看西湖");
        request.setTimeStart(LocalDateTime.of(2026, 10, 10, 9, 0));
        request.setTimeEnd(LocalDateTime.of(2026, 10, 11, 18, 0));
        request.setTransportMode("transit");
        request.setPace("moderate");
        return request;
    }
}
