package com.tripplanner.trip.service;

import com.tripplanner.common.exception.BizException;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.entity.Trip;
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
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-022（1.38.22）：版本历史接口同样走 PageGuard，size 有上界、offset 不溢出。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripVersionServicePageGuardTest {

    private static final String USER = "iss022-user";
    private static final String TRIP = "iss022-trip";

    @Mock
    private TripVersionRepository versionRepository;
    @Mock
    private TripRepository tripRepository;
    @Mock
    private ActivityRepository activityRepository;
    @Mock
    private TripEventPublisher eventPublisher;
    @Mock
    private SloganService sloganService;

    private TripVersionService service;

    @BeforeEach
    void setUp() {
        Trip trip = new Trip();
        trip.setId(TRIP);
        trip.setUserId(USER);
        trip.setIsPublic(false);
        trip.setStatus("completed");
        given(tripRepository.selectById(TRIP)).willReturn(trip);
        given(versionRepository.findByTripId(anyString(), anyInt(), anyInt())).willReturn(List.of());

        JsonUtils jsonUtils = new JsonUtils(new com.fasterxml.jackson.databind.ObjectMapper());
        service = new TripVersionService(versionRepository, tripRepository, activityRepository,
                eventPublisher, sloganService, jsonUtils);
    }

    @Test
    @DisplayName("版本历史 - size 超限 - 收敛到上限")
    void getVersionHistory_hugeSize_shouldBeClamped() {
        service.getVersionHistory(USER, TRIP, 1, 100_000);

        verify(versionRepository).findByTripId(TRIP, 0, PageGuard.MAX_PAGE_SIZE);
    }

    @Test
    @DisplayName("版本历史 - size=Integer.MAX_VALUE&page=3 - offset 为正数而非溢出负值")
    void getVersionHistory_maxIntPage_shouldNotOverflow() {
        service.getVersionHistory(USER, TRIP, 3, Integer.MAX_VALUE);

        verify(versionRepository).findByTripId(TRIP, PageGuard.MAX_PAGE_SIZE * 2, PageGuard.MAX_PAGE_SIZE);
    }

    @Test
    @DisplayName("版本历史 - offset 超上限 - 400")
    void getVersionHistory_offsetBeyondLimit_shouldReturn400() {
        BizException ex = assertThrows(BizException.class,
                () -> service.getVersionHistory(USER, TRIP, 2_000_000, 100));

        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    @DisplayName("版本历史 - 正常分页参数原样透出")
    void getVersionHistory_normalPaging_shouldPreserve() {
        service.getVersionHistory(USER, TRIP, 3, 10);

        verify(versionRepository).findByTripId(eq(TRIP), eq(20), eq(10));
    }
}
