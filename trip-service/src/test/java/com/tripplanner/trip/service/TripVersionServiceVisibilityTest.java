package com.tripplanner.trip.service;

import com.tripplanner.common.exception.BizException;
import com.tripplanner.common.util.JsonUtils;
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
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

/**
 * ISSUE-009：版本历史 / 版本详情接口无属主校验，可读取他人行程全部版本内容
 *
 * <p>修复前 `getVersionHistory(tripId, page, size)` 与 `getVersionByNum(tripId, versionNum)`
 * 入参只有 tripId，SQL 也只带 trip_id，而 {@code TripService.getTrip} 明明做了"本人或公开"
 * 校验 —— 版本接口完全绕过它。只要知道 tripId 就能拿到 activities / routes / stats 全量 JSON。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripVersionServiceVisibilityTest {

    private static final String OWNER = "iss009-owner";
    private static final String OTHER = "iss009-other";
    private static final String PRIVATE_TRIP = "T-PRIVATE";
    private static final String PUBLIC_TRIP = "T-PUBLIC";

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
        JsonUtils jsonUtils = new JsonUtils(new com.fasterxml.jackson.databind.ObjectMapper());
        service = new TripVersionService(versionRepository, tripRepository, activityRepository,
                eventPublisher, sloganService, jsonUtils);
        given(tripRepository.selectById(PRIVATE_TRIP)).willReturn(trip(PRIVATE_TRIP, OWNER, false));
        given(tripRepository.selectById(PUBLIC_TRIP)).willReturn(trip(PUBLIC_TRIP, OWNER, true));
        given(versionRepository.findByTripId(PRIVATE_TRIP, 0, 20)).willReturn(List.of(version(1)));
        given(versionRepository.findByTripId(PUBLIC_TRIP, 0, 20)).willReturn(List.of(version(1)));
        given(versionRepository.findByTripIdAndVersionNum(PRIVATE_TRIP, 1)).willReturn(version(1));
        given(versionRepository.findByTripIdAndVersionNum(PUBLIC_TRIP, 1)).willReturn(version(1));
    }

    private static Trip trip(String id, String userId, boolean isPublic) {
        Trip trip = new Trip();
        trip.setId(id);
        trip.setUserId(userId);
        trip.setIsPublic(isPublic);
        return trip;
    }

    private static TripVersion version(int num) {
        TripVersion v = new TripVersion();
        v.setId("V" + num);
        v.setVersionNum(num);
        v.setActivities("[]");
        return v;
    }

    @Test
    @DisplayName("TC-01 属主读自己的版本历史：放行")
    void getVersionHistory_owner_shouldPass() {
        assertThat(service.getVersionHistory(OWNER, PRIVATE_TRIP, 1, 20)).hasSize(1);
    }

    @Test
    @DisplayName("TC-02 他人读私有行程版本历史：拒绝（修复前返回全量版本 JSON）")
    void getVersionHistory_otherPrivateTrip_shouldBeForbidden() {
        assertThatThrownBy(() -> service.getVersionHistory(OTHER, PRIVATE_TRIP, 1, 20))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无权访问");
    }

    @Test
    @DisplayName("TC-03 他人读公开行程版本历史：放行（与 TripService#getTripById 口径一致）")
    void getVersionHistory_otherPublicTrip_shouldPass() {
        assertThat(service.getVersionHistory(OTHER, PUBLIC_TRIP, 1, 20)).hasSize(1);
    }

    @Test
    @DisplayName("TC-04 他人读私有行程版本详情：拒绝")
    void getVersionByNum_otherPrivateTrip_shouldBeForbidden() {
        assertThatThrownBy(() -> service.getVersionByNum(OTHER, PRIVATE_TRIP, 1))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无权访问");
    }

    @Test
    @DisplayName("TC-05 属主读版本详情：放行")
    void getVersionByNum_owner_shouldPass() {
        assertThat(service.getVersionByNum(OWNER, PRIVATE_TRIP, 1).getVersionNum()).isEqualTo(1);
    }

    @Test
    @DisplayName("TC-06 匿名读版本历史 / 版本详情：一律拒绝")
    void anonymous_shouldBeDenied() {
        assertThatThrownBy(() -> service.getVersionHistory(null, PRIVATE_TRIP, 1, 20))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> service.getVersionByNum(null, PUBLIC_TRIP, 1))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("TC-07 行程不存在：404 而非 403")
    void missingTrip_shouldBeNotFound() {
        assertThatThrownBy(() -> service.getVersionHistory(OWNER, "NOT-EXIST", 1, 20))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不存在");
    }
}
