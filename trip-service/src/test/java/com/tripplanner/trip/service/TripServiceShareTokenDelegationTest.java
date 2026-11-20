package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.common.exception.BizException;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.AuthUserClient;
import com.tripplanner.trip.client.PlanServiceClient;
import com.tripplanner.trip.dto.response.TripResponse;
import com.tripplanner.trip.entity.Trip;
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

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-019：分享访问入口必须真的过一遍 {@link TripShareService#validateShareAccess}。
 *
 * <p>修复前 {@code TripService#getByShareToken} 直接查库、只校验 isPublic 就返回完整行程，
 * 而 {@code validateShareAccess} 全仓没有任何调用点 —— 过期与密码两边的实现都在，就是没人走。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripServiceShareTokenDelegationTest {

    private static final String TOKEN = "share-token-019-b";
    private static final String TRIP_ID = "T-019-B";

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
    @Mock
    private TripShareService tripShareService;

    private TripService service;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper();
        service = new TripService(tripRepository, versionRepository, activityRepository,
                versionService, eventPublisher, new JsonUtils(mapper), mapper,
                inlinePlanner, planServiceClient, authUserClient, tripShareService);
    }

    @Test
    @DisplayName("TC-01 分享密码原样传到校验服务（修复前根本没有密码入口）")
    void shouldForwardPasswordToShareValidator() {
        given(tripShareService.validateShareAccess(TOKEN, "pwd")).willReturn(trip(0));

        service.getByShareToken(TOKEN, "pwd");

        verify(tripShareService).validateShareAccess(TOKEN, "pwd");
    }

    @Test
    @DisplayName("TC-02 校验通过后才累加浏览量")
    void viewCountOnlyIncrementedWhenAccessGranted() {
        given(tripShareService.validateShareAccess(TOKEN, null)).willReturn(trip(4));

        service.getByShareToken(TOKEN, null);

        ArgumentCaptor<Trip> captor = ArgumentCaptor.forClass(Trip.class);
        verify(tripRepository).updateById(captor.capture());
        assertThat(captor.getValue().getViewCount()).isEqualTo(5);
    }

    @Test
    @DisplayName("TC-03 校验失败（过期/密码错误）：异常原样抛出且不累加浏览量")
    void validationFailure_shouldPropagateAndSkipViewCount() {
        given(tripShareService.validateShareAccess(TOKEN, null))
                .willThrow(BizException.notFound("分享链接已过期"));

        assertThatThrownBy(() -> service.getByShareToken(TOKEN, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已过期");

        verify(tripRepository, never()).updateById(org.mockito.ArgumentMatchers.any(Trip.class));
    }

    @Test
    @DisplayName("TC-04 浏览量为空（老数据）时不 NPE，从 0 起算")
    void nullViewCount_shouldNotBlowUp() {
        given(tripShareService.validateShareAccess(TOKEN, null)).willReturn(trip(null));

        service.getByShareToken(TOKEN, null);

        ArgumentCaptor<Trip> captor = ArgumentCaptor.forClass(Trip.class);
        verify(tripRepository).updateById(captor.capture());
        assertThat(captor.getValue().getViewCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("TC-05 不再自行绕过删库判断 —— 访问路径不做第二次查库")
    void shouldNotQueryTripRepositoryDirectly() {
        given(tripShareService.validateShareAccess(TOKEN, null)).willReturn(trip(0));

        service.getByShareToken(TOKEN, null);

        verify(tripRepository, never()).findByShareToken(eq(TOKEN));
    }

    @Test
    @DisplayName("TC-06 分享响应剥离 shareConfig，密码哈希不出现在 preferences")
    @SuppressWarnings("unchecked")
    void shareResponse_shouldStripShareConfig() {
        Trip shared = trip(0);
        shared.setPreferences("{\"interests\":[\"美食\"],"
                + "\"shareConfig\":{\"password\":\"$2a$10$secret\",\"allowExport\":false}}");
        given(tripShareService.validateShareAccess(TOKEN, null)).willReturn(shared);

        TripResponse response = service.getByShareToken(TOKEN, null);
        Map<String, Object> prefs = (Map<String, Object>) response.getPreferences();

        assertThat(prefs).containsKey("interests");
        assertThat(prefs).doesNotContainKey("shareConfig");
        assertThat(prefs.toString()).doesNotContain("secret");
    }

    @Test
    @DisplayName("TC-07 旧数据 isPublic=true 但有密码：按 ID 访问也不能绕过密码")
    void getTrip_legacyPublicPasswordShare_shouldForbidNonOwner() {
        Trip shared = trip(0);
        shared.setPreferences("{\"shareConfig\":{\"password\":\"$2a$10$secret\"}}");
        given(tripRepository.selectById(TRIP_ID)).willReturn(shared);
        given(tripShareService.isPasswordProtected(shared)).willReturn(true);

        assertThatThrownBy(() -> service.getTrip("other-user", TRIP_ID))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无权访问");

        verify(tripRepository, never()).updateById(org.mockito.ArgumentMatchers.any(Trip.class));
    }

    private static Trip trip(Integer viewCount) {
        Trip trip = new Trip();
        trip.setId(TRIP_ID);
        trip.setUserId("owner");
        trip.setTitle("分享行程");
        trip.setIsPublic(true);
        trip.setShareToken(TOKEN);
        trip.setStatus("completed");
        trip.setViewCount(viewCount);
        return trip;
    }
}
