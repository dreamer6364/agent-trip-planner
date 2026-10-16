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
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 「用户勾选的必去景点必须传到规划链路」守卫（v1.40.2）。
 *
 * <p><b>背景</b>：{@code TripService.createTrip} 有两条链路 —— LLM 路径（plan-service）与
 * 内联回退（{@link InlinePlanningService}）。修复前两条链路都拿不到用户勾选：
 * <ul>
 *   <li>LLM 路径只把 LLM 自己从自由文本里解析出的 {@code places} 发出去，而澄清弹窗把勾选
 *       合成的自由文本「想去：故宫博物院、颐和园」极易被 LLM 漏抽；</li>
 *   <li>内联回退干脆不接收用户选择，只从写死的静态表里取。</li>
 * </ul>
 * 于是用户点了名、行程里却没有 —— 即「要求景点丢失」。
 *
 * <p>这里用 ArgumentCaptor 抓真实下发的载荷，断言硬约束确实到了链路尽头，
 * 而不是断言「代码里写了这么一行」。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripServiceMustPlacesPropagationTest {

    private InlinePlanningService inlinePlanner;
    private PlanServiceClient planServiceClient;
    private TripService service;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        TripRepository tripRepository = Mockito.mock(TripRepository.class);
        TripVersionRepository versionRepository = Mockito.mock(TripVersionRepository.class);
        ActivityRepository activityRepository = Mockito.mock(ActivityRepository.class);
        TripVersionService versionService = Mockito.mock(TripVersionService.class);
        TripEventPublisher eventPublisher = Mockito.mock(TripEventPublisher.class);
        inlinePlanner = Mockito.mock(InlinePlanningService.class);
        planServiceClient = Mockito.mock(PlanServiceClient.class);
        AuthUserClient authUserClient = Mockito.mock(AuthUserClient.class);

        service = new TripService(tripRepository, versionRepository, activityRepository,
                versionService, eventPublisher, new JsonUtils(mapper), mapper,
                inlinePlanner, planServiceClient, authUserClient, null);

        TripVersion initial = new TripVersion();
        initial.setId("v1");
        initial.setStatus("draft");
        when(versionService.createInitialVersion(anyString(), any())).thenReturn(initial);
    }

    @Test
    @DisplayName("TC-01 LLM 路径：用户勾选的必去并入下发 plan-service 的 places（即便 LLM 没解析到）")
    @SuppressWarnings("unchecked")
    void llmPath_mergesUserMustPlacesIntoItineraryRequest() {
        // LLM 只解析出一个推荐项，完全没认出用户点名的两个景点
        when(planServiceClient.parseInput(anyString(), anyMap())).thenReturn(ApiResponse.success(Map.of(
                "city", "北京",
                "places", List.of(Map.of("name", "王府井", "priority", "recommended", "type", "shopping")),
                "meals", List.of())));
        when(planServiceClient.planItinerary(anyString(), anyMap())).thenReturn(ApiResponse.success(Map.of(
                "success", true,
                "activities", List.of(Map.of("name", "王府井", "day", 1, "type", "shopping")))));

        CreateTripRequest req = baseRequest();
        req.setPlaces(List.of(must("故宫博物院"), must("颐和园")));

        service.createTrip("u-1", req);

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(planServiceClient).planItinerary(anyString(), captor.capture());
        List<Map<String, Object>> sent =
                (List<Map<String, Object>>) captor.getValue().get("places");

        assertTrue(containsMust(sent, "故宫博物院"),
                "用户点名的必去没进规划请求，等于没让用户选；实际下发 " + sent);
        assertTrue(containsMust(sent, "颐和园"),
                "用户点名的必去没进规划请求，等于没让用户选；实际下发 " + sent);
        // LLM 自己的解析结果也要保留，不能被覆盖掉
        assertTrue(sent.stream().anyMatch(p -> "王府井".equals(String.valueOf(p.get("name")))),
                "LLM 已解析的景点被冲掉了；实际下发 " + sent);
    }

    @Test
    @DisplayName("TC-02 内联回退路径：用户勾选的必去原样传给 InlinePlanningService")
    void inlineFallbackPath_passesUserPlacesToInlinePlanner() {
        when(planServiceClient.parseInput(anyString(), anyMap()))
                .thenThrow(new RuntimeException("plan-service 500"));
        when(inlinePlanner.planTrip(any(Trip.class), anyList())).thenReturn(Map.of(
                "activities", List.of(Map.of("poi_name", "故宫博物院", "day", 1)),
                "routes", List.of(),
                "stats", Map.of()));

        CreateTripRequest req = baseRequest();
        req.setPlaces(List.of(must("故宫博物院"), must("八达岭长城")));

        service.createTrip("u-1", req);

        ArgumentCaptor<List<CreateTripRequest.PlaceInput>> captor = ArgumentCaptor.forClass(List.class);
        verify(inlinePlanner).planTrip(any(Trip.class), captor.capture());
        List<CreateTripRequest.PlaceInput> passed = captor.getValue();

        assertEquals(2, passed.size(),
                "内联回退没有收到用户勾选的景点（修复前这里恒为空，必去必然丢失）");
        assertTrue(passed.stream().anyMatch(p -> "故宫博物院".equals(p.getName())),
                "必去未传给内联规划器；实际 " + namesOf(passed));
        assertTrue(passed.stream().anyMatch(p -> "八达岭长城".equals(p.getName())),
                "必去未传给内联规划器；实际 " + namesOf(passed));
    }

    // ==================== 工具 ====================

    private static boolean containsMust(List<Map<String, Object>> places, String name) {
        return places.stream().anyMatch(p ->
                name.equals(String.valueOf(p.get("name")))
                        && "must".equals(String.valueOf(p.get("priority"))));
    }

    private static List<String> namesOf(List<CreateTripRequest.PlaceInput> places) {
        return places.stream().map(CreateTripRequest.PlaceInput::getName).toList();
    }

    private static CreateTripRequest.PlaceInput must(String name) {
        CreateTripRequest.PlaceInput p = new CreateTripRequest.PlaceInput();
        p.setName(name);
        p.setPriority("must");
        p.setType("scenic");
        return p;
    }

    private static CreateTripRequest baseRequest() {
        CreateTripRequest request = new CreateTripRequest();
        request.setTitle("北京三日");
        request.setRawInput("北京三日游，想看历史文化");
        request.setTimeStart(LocalDateTime.of(2026, 10, 10, 9, 0));
        request.setTimeEnd(LocalDateTime.of(2026, 10, 12, 18, 0));
        request.setTransportMode("transit");
        request.setPace("moderate");
        return request;
    }
}
