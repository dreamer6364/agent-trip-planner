package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tripplanner.common.response.ApiResponse;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.AuthUserClient;
import com.tripplanner.trip.client.PlanServiceClient;
import com.tripplanner.trip.dto.request.CreateTripRequest;
import com.tripplanner.trip.entity.Activity;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.entity.TripVersion;
import com.tripplanner.trip.event.TripEventPublisher;
import com.tripplanner.trip.repository.ActivityRepository;
import com.tripplanner.trip.repository.TripRepository;
import com.tripplanner.trip.repository.TripVersionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ISSUE-023（1.38.23）：{@code @Transactional} 边界必须避开同步 LLM 远程调用。
 *
 * <p>TripService 原先类级 {@code @Transactional}，createTrip 在 tripRepository.insert
 * 时就拿到数据库连接，随后串行等待两次 Feign 调用（parseInput + planItinerary），
 * readTimeout 300s —— 最坏持有 connections 10 分钟。网关 10s 先熔断，但服务端事务照跑，
 * 高并发下连接池被长事务占满。</p>
 *
 * <p>这里用真实的 Spring 事务代理（{@code DataSourceTransactionManager} +
 * {@code TransactionSynchronizationManager}）检测：远程调用执行时是否存在活动事务。
 * 修复前这里会记到 {@code true}。</p>
 */
class TripServiceTransactionBoundaryTest {

    /** 各观测点记录"调用发生那一刻是否存在活动事务" */
    private static final Map<String, Boolean> TX_STATE = new ConcurrentHashMap<>();

    private AnnotationConfigApplicationContext ctx;

    @BeforeEach
    void setUp() {
        TX_STATE.clear();
        ctx = new AnnotationConfigApplicationContext(BoundaryConfig.class);
    }

    @AfterEach
    void tearDown() {
        if (ctx != null) {
            ctx.close();
        }
    }

    @Test
    @DisplayName("createTrip：两次同步 LLM 调用均不得发生在事务之内")
    void createTrip_llmCallsRunOutsideTransaction() {
        TripService service = ctx.getBean(TripService.class);

        service.createTrip("u-1", baseRequest());

        assertEquals(Boolean.FALSE, TX_STATE.get("parseInput"),
                "parseInput 执行时存在活动事务 —— 数据库连接会被远程调用白白占用");
        assertEquals(Boolean.FALSE, TX_STATE.get("planItinerary"),
                "planItinerary 执行时存在活动事务 —— 数据库连接会被远程调用白白占用");
    }

    @Test
    @DisplayName("triggerPlanning：重新规划的两次 LLM 调用同样不得在事务内")
    void triggerPlanning_llmCallsRunOutsideTransaction() {
        TripRepository tripRepository = ctx.getBean(TripRepository.class);
        TripVersionRepository versionRepository = ctx.getBean(TripVersionRepository.class);
        Trip trip = new Trip();
        trip.setId("t-1");
        trip.setUserId("u-1");
        trip.setTitle("杭州周末");
        trip.setRawInput("周末去杭州玩两天");
        trip.setParsedInput("{}");
        trip.setTimeStart(LocalDateTime.of(2026, 10, 10, 9, 0));
        trip.setTimeEnd(LocalDateTime.of(2026, 10, 11, 18, 0));
        trip.setPace("moderate");
        trip.setStatus("planning");
        when(tripRepository.selectById("t-1")).thenReturn(trip);
        when(versionRepository.findLatestByTripId("t-1")).thenReturn(null);

        TripService service = ctx.getBean(TripService.class);
        service.triggerPlanning("u-1", "t-1", null, false);

        assertEquals(Boolean.FALSE, TX_STATE.get("parseInput"),
                "重新规划的 parseInput 执行时存在活动事务");
        assertEquals(Boolean.FALSE, TX_STATE.get("planItinerary"),
                "重新规划的 planItinerary 执行时存在活动事务");
    }

    @Test
    @DisplayName("回归护栏：纯本地写操作（saveActivities）仍在事务内")
    void saveActivities_keepsTransaction() {
        TripRepository tripRepository = ctx.getBean(TripRepository.class);
        Trip trip = new Trip();
        trip.setId("t-2");
        trip.setUserId("u-1");
        trip.setStatus("completed");
        when(tripRepository.selectById("t-2")).thenReturn(trip);
        when(ctx.getBean(TripVersionRepository.class).findLatestByTripId("t-2")).thenReturn(null);

        TripService service = ctx.getBean(TripService.class);
        service.saveActivities("u-1", "t-2", Map.of("activities", List.of(
                Map.of("seq", 1, "poiName", "西湖", "activityType", "scenic",
                        "priority", "recommended", "durationMin", 60, "transportMode", "transit"))));

        assertEquals(Boolean.TRUE, TX_STATE.get("activityInsert"),
                "saveActivities 的多条 INSERT 必须仍在同一事务里原子提交");
    }

    @Test
    @DisplayName("注解层面：类级 @Transactional 必须移除，且两个含 LLM 调用的方法不得再标")
    void annotations_areNarrowedDown() throws Exception {
        assertNull(TripService.class.getAnnotation(Transactional.class),
                "TripService 不得再使用类级 @Transactional");

        Method createTrip = TripService.class.getMethod("createTrip", String.class, CreateTripRequest.class);
        assertNull(createTrip.getAnnotation(Transactional.class),
                "createTrip 内含两次同步 LLM 调用，不得标注 @Transactional");

        Method triggerPlanning = TripService.class.getMethod(
                "triggerPlanning", String.class, String.class, String.class, boolean.class);
        assertNull(triggerPlanning.getAnnotation(Transactional.class),
                "triggerPlanning 内含两次同步 LLM 调用，不得标注 @Transactional");

        Method saveActivities = TripService.class.getMethod(
                "saveActivities", String.class, String.class, Map.class);
        assertNotNull(saveActivities.getAnnotation(Transactional.class),
                "saveActivities 是纯本地多语句写操作，必须保留 @Transactional");
    }

    @Test
    @DisplayName("列表查询不再包事务：enrichAuthorNames 的远程调用也不得占用连接")
    void listTrips_doesNotWrapAuthFeignCallInTransaction() {
        TripRepository tripRepository = ctx.getBean(TripRepository.class);
        Trip trip = new Trip();
        trip.setId("t-3");
        trip.setUserId("u-1");
        trip.setTitle("杭州周末");
        trip.setStatus("completed");
        when(tripRepository.searchTrips(any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(List.of(trip));
        when(tripRepository.countTrips(any(), any(), any())).thenReturn(1L);

        TripService service = ctx.getBean(TripService.class);
        service.listTrips("u-1", 1, 10, null, null);

        assertEquals(Boolean.FALSE, TX_STATE.get("authorNameLookup"),
                "列表查询不得在事务里等待 auth-service 远程调用");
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

    /**
     * 最小 Spring 容器：只为了拿到真实的 @Transactional 代理。
     * 事务管理器只负责把 TransactionSynchronizationManager 标记为"事务活跃"，
     * 不做任何真实的连接操作，因此不需要数据源。
     */
    @Configuration
    @EnableTransactionManagement
    static class BoundaryConfig {

        @Bean
        PlatformTransactionManager transactionManager() {
            return new AbstractPlatformTransactionManager() {
                @Override
                protected Object doGetTransaction() {
                    return new Object();
                }

                @Override
                protected void doBegin(Object transaction, org.springframework.transaction.TransactionDefinition definition) {
                    // no-op：只关心事务边界
                }

                @Override
                protected void doCommit(DefaultTransactionStatus status) {
                    // no-op
                }

                @Override
                protected void doRollback(DefaultTransactionStatus status) {
                    // no-op
                }
            };
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper()
                    .registerModule(new JavaTimeModule())
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        }

        @Bean
        JsonUtils jsonUtils(ObjectMapper objectMapper) {
            return new JsonUtils(objectMapper);
        }

        @Bean
        TripRepository tripRepository() {
            return mock(TripRepository.class);
        }

        @Bean
        TripVersionRepository versionRepository() {
            return mock(TripVersionRepository.class);
        }

        @Bean
        ActivityRepository activityRepository() {
            ActivityRepository repository = mock(ActivityRepository.class);
            doAnswer(invocation -> {
                TX_STATE.put("activityInsert", TransactionSynchronizationManager.isActualTransactionActive());
                return 1;
            }).when(repository).insert(any(Activity.class));
            return repository;
        }

        @Bean
        TripVersionService versionService() {
            TripVersionService service = mock(TripVersionService.class);
            TripVersion initial = new TripVersion();
            initial.setId("v-1");
            initial.setStatus("draft");
            when(service.createInitialVersion(anyString(), any())).thenReturn(initial);
            return service;
        }

        @Bean
        TripEventPublisher eventPublisher() {
            return mock(TripEventPublisher.class);
        }

        @Bean
        InlinePlanningService inlinePlanner() {
            return mock(InlinePlanningService.class);
        }

        @Bean
        PlanServiceClient planServiceClient() {
            PlanServiceClient client = mock(PlanServiceClient.class);
            when(client.parseInput(anyString(), anyMap())).thenAnswer(invocation -> {
                TX_STATE.put("parseInput", TransactionSynchronizationManager.isActualTransactionActive());
                return ApiResponse.success(Map.of(
                        "city", "杭州",
                        "places", List.of(Map.of("name", "西湖", "lat", 30.2, "lng", 120.1)),
                        "meals", List.of(Map.of("type", "lunch", "durationMin", 90))));
            });
            when(client.planItinerary(anyString(), anyMap())).thenAnswer(invocation -> {
                TX_STATE.put("planItinerary", TransactionSynchronizationManager.isActualTransactionActive());
                return ApiResponse.success(Map.of(
                        "success", true,
                        "activities", List.of(Map.of(
                                "name", "西湖", "type", "scenic",
                                "startTime", "2026-10-10T09:30:00",
                                "endTime", "2026-10-10T11:00:00")),
                        "routes", List.of(),
                        "stats", Map.of()));
            });
            return client;
        }

        @Bean
        AuthUserClient authUserClient() {
            AuthUserClient client = mock(AuthUserClient.class);
            when(client.getUserNames(any())).thenAnswer(invocation -> {
                TX_STATE.put("authorNameLookup", TransactionSynchronizationManager.isActualTransactionActive());
                return ApiResponse.success(Map.of());
            });
            return client;
        }

        @Bean
        TripShareService tripShareService() {
            return mock(TripShareService.class);
        }

        @Bean
        TripService tripService(TripRepository tripRepository,
                                TripVersionRepository versionRepository,
                                ActivityRepository activityRepository,
                                TripVersionService versionService,
                                TripEventPublisher eventPublisher,
                                JsonUtils jsonUtils,
                                ObjectMapper objectMapper,
                                InlinePlanningService inlinePlanner,
                                PlanServiceClient planServiceClient,
                                AuthUserClient authUserClient,
                                TripShareService tripShareService) {
            return new TripService(tripRepository, versionRepository, activityRepository,
                    versionService, eventPublisher, jsonUtils, objectMapper,
                    inlinePlanner, planServiceClient, authUserClient, tripShareService);
        }
    }
}
