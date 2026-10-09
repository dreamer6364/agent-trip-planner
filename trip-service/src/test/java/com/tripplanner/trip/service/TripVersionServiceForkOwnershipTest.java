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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

/**
 * ISSUE-008：forkFromVersion 缺属主校验，任意用户可复制他人私有行程全部内容
 *
 * <p>修复前只校验 trip 与 version 是否存在，新行程会完整拷贝
 * rawInput / parsedInput / activities / routes / stats，落到调用者名下。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripVersionServiceForkOwnershipTest {

    private static final String OWNER = "iss008-owner";
    private static final String OTHER = "iss008-other";
    private static final String PRIVATE_TRIP = "T-PRIVATE";
    private static final String PUBLIC_TRIP = "T-PUBLIC";
    private static final String OWN_VERSION = "V-OWN";
    private static final String FOREIGN_VERSION = "V-FOREIGN";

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
        given(versionRepository.findById(OWN_VERSION)).willReturn(version(OWN_VERSION, PRIVATE_TRIP, 1));
        given(versionRepository.findById(FOREIGN_VERSION)).willReturn(version(FOREIGN_VERSION, "T-SOMEONE-ELSE", 5));
        given(activityRepository.findByVersionId(anyString())).willReturn(java.util.List.of());
    }

    private static Trip trip(String id, String userId, boolean isPublic) {
        Trip trip = new Trip();
        trip.setId(id);
        trip.setUserId(userId);
        trip.setIsPublic(isPublic);
        trip.setTitle("原始行程");
        trip.setRawInput("原始需求描述");
        return trip;
    }

    private static TripVersion version(String id, String tripId, int num) {
        TripVersion version = new TripVersion();
        version.setId(id);
        version.setTripId(tripId);
        version.setVersionNum(num);
        version.setActivities("[]");
        version.setRoutes("[]");
        version.setStats("{}");
        return version;
    }

    @Test
    @DisplayName("TC-01 属主分支自己的私有行程：放行，新行程归属本人且继承内容")
    void fork_ownerPrivateTrip_shouldSucceed() {
        Trip forked = service.forkFromVersion(OWNER, PRIVATE_TRIP, OWN_VERSION, null);

        assertThat(forked.getUserId()).isEqualTo(OWNER);
        assertThat(forked.getRawInput()).isEqualTo("原始需求描述");
    }

    @Test
    @DisplayName("TC-02 他人分支私有行程：拒绝（修复前可完整复制到自己名下）")
    void fork_otherUserPrivateTrip_shouldBeForbidden() {
        assertThatThrownBy(() -> service.forkFromVersion(OTHER, PRIVATE_TRIP, OWN_VERSION, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无权访问");
    }

    @Test
    @DisplayName("TC-03 他人分支公开行程：允许（与 TripService#getTripById 公开只读口径一致）")
    void fork_otherUserPublicTrip_shouldBeAllowed() {
        TripVersion publicVersion = version("V-PUBLIC", PUBLIC_TRIP, 1);
        given(versionRepository.findById("V-PUBLIC")).willReturn(publicVersion);

        Trip forked = service.forkFromVersion(OTHER, PUBLIC_TRIP, "V-PUBLIC", null);

        assertThat(forked.getUserId()).isEqualTo(OTHER);
    }

    @Test
    @DisplayName("TC-04 版本不属于该行程：拒绝（否则可用自己的 tripId 套取任意版本内容）")
    void fork_foreignVersion_shouldBeRejected() {
        assertThatThrownBy(() -> service.forkFromVersion(OWNER, PRIVATE_TRIP, FOREIGN_VERSION, null))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("TC-05 匿名（userId 为空）：拒绝")
    void fork_anonymous_shouldBeForbidden() {
        assertThatThrownBy(() -> service.forkFromVersion(null, PUBLIC_TRIP, OWN_VERSION, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无权访问");
    }

    @Test
    @DisplayName("TC-06 行程不存在：404")
    void fork_missingTrip_shouldBeNotFound() {
        assertThatThrownBy(() -> service.forkFromVersion(OWNER, "NOT-EXIST", OWN_VERSION, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不存在");
    }
}
