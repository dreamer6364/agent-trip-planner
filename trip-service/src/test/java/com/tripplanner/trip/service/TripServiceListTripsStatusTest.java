package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.AuthUserClient;
import com.tripplanner.trip.client.PlanServiceClient;
import com.tripplanner.trip.dto.response.TripListResponse;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.event.TripEventPublisher;
import com.tripplanner.trip.repository.ActivityRepository;
import com.tripplanner.trip.repository.TripRepository;
import com.tripplanner.trip.repository.TripVersionRepository;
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ISSUE-021（1.38.21）：listTrips 的 total 与分页必须由 SQL 侧决定。
 *
 * <p>修复前的表现：
 * <ol>
 *   <li>先 {@code LIMIT offset,size} 取一页，再在内存里按 status 过滤 —— 本页可能只剩一两条；</li>
 *   <li>{@code total} 被改写成"本页过滤后条数"，既不是全量也不是该状态的总数，
 *       {@code totalPages} 随之算错，后续页的目标状态行程永久不可达。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripServiceListTripsStatusTest {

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
    }

    private Trip trip(String id, String status) {
        Trip trip = new Trip();
        trip.setId(id);
        trip.setUserId("u1");
        trip.setTitle("行程" + id);
        trip.setStatus(status);
        trip.setViewCount(0);
        return trip;
    }

    @Test
    @DisplayName("列表 - status=completed - 过滤下沉 SQL，返回项不被内存再过滤")
    void listTrips_withStatus_shouldNotFilterInMemory() {
        // SQL 已经过滤过，这里刻意返回两种状态：内存若再过滤一次，draft 会被静默丢掉
        when(tripRepository.searchTrips(eq("u1"), isNull(), eq("completed"), anyInt(), anyInt()))
                .thenReturn(List.of(trip("t1", "completed"), trip("t2", "draft")));
        when(tripRepository.countTrips(eq("u1"), isNull(), eq("completed"))).thenReturn(42L);

        TripListResponse resp = service.listTrips("u1", 1, 20, null, "completed");

        assertEquals(2, resp.getItems().size(), "SQL 结果不应再被内存过滤");
        assertEquals(42L, resp.getTotal(), "total 必须来自 countTrips，而不是本页条数");
        assertEquals(3, resp.getTotalPages());
        verify(tripRepository).searchTrips("u1", null, "completed", 0, 20);
    }

    @Test
    @DisplayName("列表 - status=all - 不附加过滤条件（传 null 给 SQL）")
    void listTrips_statusAll_shouldPassNullToSql() {
        when(tripRepository.searchTrips(eq("u1"), isNull(), isNull(), anyInt(), anyInt()))
                .thenReturn(List.of(trip("t1", "draft")));
        when(tripRepository.countTrips(eq("u1"), isNull(), isNull())).thenReturn(1L);

        TripListResponse resp = service.listTrips("u1", 1, 20, null, "ALL");

        assertEquals(1, resp.getItems().size());
        assertEquals(1L, resp.getTotal());
        verify(tripRepository).searchTrips("u1", null, null, 0, 20);
    }

    @Test
    @DisplayName("列表 - status 为空白 - 视为不过滤")
    void listTrips_blankStatus_shouldPassNullToSql() {
        when(tripRepository.searchTrips(eq("u1"), isNull(), isNull(), anyInt(), anyInt()))
                .thenReturn(List.of());
        when(tripRepository.countTrips(eq("u1"), isNull(), isNull())).thenReturn(0L);

        service.listTrips("u1", 1, 20, null, "   ");

        verify(tripRepository).searchTrips("u1", null, null, 0, 20);
    }

    @Test
    @DisplayName("列表 - status 带空格 - 去空白后下传")
    void listTrips_paddedStatus_shouldTrim() {
        when(tripRepository.searchTrips(eq("u1"), isNull(), eq("draft"), anyInt(), anyInt()))
                .thenReturn(List.of(trip("t1", "draft")));
        when(tripRepository.countTrips(eq("u1"), isNull(), eq("draft"))).thenReturn(1L);

        service.listTrips("u1", 1, 20, null, " draft ");

        verify(tripRepository).searchTrips("u1", null, "draft", 0, 20);
    }

    @Test
    @DisplayName("列表 - keyword 与 status 同时存在 - 两者都下传到 SQL 并参与 total")
    void listTrips_keywordWithStatus_shouldPushBothDown() {
        when(tripRepository.searchTrips(eq("u1"), eq("杭州"), eq("completed"), anyInt(), anyInt()))
                .thenReturn(List.of(trip("t1", "completed")));
        when(tripRepository.countTrips(eq("u1"), eq("杭州"), eq("completed"))).thenReturn(7L);

        TripListResponse resp = service.listTrips("u1", 2, 5, "  杭州  ", "completed");

        assertEquals(7L, resp.getTotal());
        assertEquals(2, resp.getTotalPages());
        verify(tripRepository).searchTrips("u1", "杭州", "completed", 5, 5);
    }

    @Test
    @DisplayName("列表 - 不带任何过滤 - keyword 传 null 而非空串")
    void listTrips_noKeyword_shouldPassNullKeyword() {
        when(tripRepository.searchTrips(eq("u1"), isNull(), isNull(), anyInt(), anyInt()))
                .thenReturn(List.of());
        when(tripRepository.countTrips(eq("u1"), isNull(), isNull())).thenReturn(0L);

        TripListResponse resp = service.listTrips("u1", 1, 10, "  ", null);

        assertEquals(0, resp.getItems().size());
        assertNull(null);
        verify(tripRepository).searchTrips("u1", null, null, 0, 10);
    }
}
