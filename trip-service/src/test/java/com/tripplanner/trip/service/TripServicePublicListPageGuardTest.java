package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tripplanner.common.exception.BizException;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.AuthUserClient;
import com.tripplanner.trip.client.PlanServiceClient;
import com.tripplanner.trip.event.TripEventPublisher;
import com.tripplanner.trip.repository.ActivityRepository;
import com.tripplanner.trip.repository.TripRepository;
import com.tripplanner.trip.repository.TripVersionRepository;
import com.tripplanner.trip.util.PageGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ISSUE-022（1.38.22）：列表接口的 size / offset 边界必须真正作用到 SQL 参数上。
 *
 * <p>{@code /api/trips/public} 是 permitAll，免登录即可打；修复前 size 无上界，
 * 一次请求就能把整表拉进内存。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripServicePublicListPageGuardTest {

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
        when(versionRepository.findById(anyString())).thenReturn(null);
        when(tripRepository.findPublicTrips(anyInt(), anyInt())).thenReturn(List.of());
        when(tripRepository.countPublicTrips()).thenReturn(0L);
        when(tripRepository.searchTrips(anyString(), isNull(), isNull(), anyInt(), anyInt())).thenReturn(List.of());
        when(tripRepository.countTrips(anyString(), isNull(), isNull())).thenReturn(0L);
    }

    @Test
    @DisplayName("公开列表 - size=100000 - 传给 SQL 的 size 被收敛到上限")
    void listPublicTrips_hugeSize_shouldBeClamped() {
        service.listPublicTrips(1, 100_000, null);

        verify(tripRepository).findPublicTrips(0, PageGuard.MAX_PAGE_SIZE);
    }

    @Test
    @DisplayName("公开列表 - size=Integer.MAX_VALUE&page=3 - offset 为正数而非溢出负值")
    void listPublicTrips_maxIntPage_shouldNotOverflow() {
        // 修复前：(3-1) * 2147483647 在 int 里绕回 -2 → LIMIT -2 → SQL 语法错误 500
        service.listPublicTrips(3, Integer.MAX_VALUE, null);

        verify(tripRepository).findPublicTrips(PageGuard.MAX_PAGE_SIZE * 2, PageGuard.MAX_PAGE_SIZE);
    }

    @Test
    @DisplayName("公开列表 - page 超出 offset 上限 - 返回 400")
    void listPublicTrips_offsetBeyondLimit_shouldReturn400() {
        BizException ex = assertThrows(BizException.class,
                () -> service.listPublicTrips(2_000_000, 100, null));

        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    @DisplayName("公开列表 - keyword 搜索同样受 size 约束")
    void listPublicTrips_keyword_shouldClampSize() {
        when(tripRepository.searchPublicTrips(eq("杭州"), anyInt(), anyInt())).thenReturn(List.of());
        when(tripRepository.countPublicTripsByKeyword("杭州")).thenReturn(0L);

        service.listPublicTrips(1, 5000, "杭州");

        verify(tripRepository).searchPublicTrips("杭州", 0, PageGuard.MAX_PAGE_SIZE);
    }

    @Test
    @DisplayName("我的列表 - size 超限同样收敛")
    void listTrips_hugeSize_shouldBeClamped() {
        service.listTrips("u1", 1, 999_999, null, null);

        verify(tripRepository).searchTrips("u1", null, null, 0, PageGuard.MAX_PAGE_SIZE);
    }
}
