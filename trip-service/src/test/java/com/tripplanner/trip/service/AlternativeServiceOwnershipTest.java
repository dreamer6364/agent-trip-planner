package com.tripplanner.trip.service;

import com.tripplanner.common.exception.BizException;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.client.PlanMapClient;
import com.tripplanner.trip.dto.request.GetAlternativesRequest;
import com.tripplanner.trip.dto.request.ReplaceActivityRequest;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.entity.TripVersion;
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
 * ISSUE-007：换景点 / 备选景点接口的属主校验
 *
 * <p>修复前这两个接口只查"行程是否存在"，任何拿到 tripId 的登录用户都能读取他人行程的活动明细，
 * 或改写活动并插入新版本把 current_version_id 指向自己造的版本。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AlternativeServiceOwnershipTest {

    private static final String OWNER = "iss007-owner";
    private static final String OTHER = "iss007-other";
    private static final String PRIVATE_TRIP = "T-PRIVATE";
    private static final String PUBLIC_TRIP = "T-PUBLIC";

    @Mock
    private TripRepository tripRepository;
    @Mock
    private TripVersionRepository versionRepository;
    @Mock
    private ActivityRepository activityRepository;
    private JsonUtils jsonUtils;
    @Mock
    private SloganService sloganService;
    @Mock
    private PlanMapClient planMapClient;

    private AlternativeService service;

    @BeforeEach
    void setUp() {
        jsonUtils = new JsonUtils(new com.fasterxml.jackson.databind.ObjectMapper());
        service = new AlternativeService(tripRepository, versionRepository, activityRepository,
                jsonUtils, sloganService, planMapClient);
        given(tripRepository.selectById(PRIVATE_TRIP)).willReturn(trip(PRIVATE_TRIP, OWNER, false));
        given(tripRepository.selectById(PUBLIC_TRIP)).willReturn(trip(PUBLIC_TRIP, OWNER, true));
    }

    private static Trip trip(String id, String userId, boolean isPublic) {
        Trip trip = new Trip();
        trip.setId(id);
        trip.setUserId(userId);
        trip.setIsPublic(isPublic);
        trip.setCurrentVersionId("V-" + id);
        return trip;
    }

    private static GetAlternativesRequest readRequest(String tripId) {
        GetAlternativesRequest request = new GetAlternativesRequest();
        request.setTripId(tripId);
        request.setActivityName("西湖");
        request.setCity("杭州");
        return request;
    }

    private static ReplaceActivityRequest writeRequest(String tripId) {
        ReplaceActivityRequest request = new ReplaceActivityRequest();
        request.setTripId(tripId);
        request.setActivityId("A1");
        request.setActivityName("西湖");
        request.setAlternativeName("灵隐寺");
        return request;
    }

    @Test
    @DisplayName("TC-01 属主读取自己的私有行程：不拦截，进入备选项计算")
    void getAlternatives_owner_shouldProceed() {
        givenCurrentVersionEmptyActivities();

        assertThat(service.getAlternatives(readRequest(PRIVATE_TRIP), OWNER)).isNotNull();
    }

    @Test
    @DisplayName("TC-02 他人读取私有行程：拒绝（修复前返回 200 泄露活动明细）")
    void getAlternatives_otherUserPrivateTrip_shouldBeForbidden() {
        assertThatThrownBy(() -> service.getAlternatives(readRequest(PRIVATE_TRIP), OTHER))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无权访问");
    }

    @Test
    @DisplayName("TC-03 他人读取公开行程：允许只读（与 TripService#getTripById 口径一致）")
    void getAlternatives_otherUserPublicTrip_shouldBeAllowed() {
        givenCurrentVersionEmptyActivities();

        assertThat(service.getAlternatives(readRequest(PUBLIC_TRIP), OTHER)).isNotNull();
    }

    @Test
    @DisplayName("TC-04 他人改写私有行程：拒绝（修复前可插入新版本并劫持 current_version_id）")
    void replaceActivity_otherUserPrivateTrip_shouldBeForbidden() {
        assertThatThrownBy(() -> service.replaceActivity(writeRequest(PRIVATE_TRIP), OTHER))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无权修改");
    }

    @Test
    @DisplayName("TC-05 他人改写公开行程：同样拒绝（公开仅意味着可读，不意味着可写）")
    void replaceActivity_otherUserPublicTrip_shouldBeForbidden() {
        assertThatThrownBy(() -> service.replaceActivity(writeRequest(PUBLIC_TRIP), OTHER))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("无权修改");
    }

    @Test
    @DisplayName("TC-06 属主改写自己的行程：不拦截，进入替换流程")
    void replaceActivity_owner_shouldProceed() {
        givenCurrentVersionEmptyActivities();

        // 版本 JSON 中没有该活动，属主校验通过后应在"找不到活动"处抛 notFound，
        // 这正是"鉴权已放行、进入业务逻辑"的证据
        assertThatThrownBy(() -> service.replaceActivity(writeRequest(PRIVATE_TRIP), OWNER))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("活动");
    }

    @Test
    @DisplayName("TC-07 匿名（userId 为空）：读取与改写一律拒绝")
    void anonymous_shouldBeDenied() {
        assertThatThrownBy(() -> service.getAlternatives(readRequest(PUBLIC_TRIP), null))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> service.replaceActivity(writeRequest(PUBLIC_TRIP), null))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("TC-08 行程不存在：404 而非 403（不泄露资源是否存在以外的信息）")
    void missingTrip_shouldBeNotFound() {
        given(tripRepository.selectById("NOT-EXIST")).willReturn(null);

        assertThatThrownBy(() -> service.getAlternatives(readRequest("NOT-EXIST"), OWNER))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不存在");
    }

    @Test
    @DisplayName("TC-09 新版本号取 max(当前版本, 库中最新的版本) + 1，避免回退/并发撞号")
    void nextVersionNum_shouldUseMaxOfCurrentAndLatest() {
        TripVersion current = version(3);
        TripVersion latest = version(7);

        assertThat(service.nextVersionNum(current, latest)).isEqualTo(8);
        assertThat(service.nextVersionNum(latest, current)).isEqualTo(8);
        assertThat(service.nextVersionNum(current, null)).isEqualTo(4);
        assertThat(service.nextVersionNum(null, null)).isEqualTo(1);
    }

    private static TripVersion version(int num) {
        TripVersion v = new TripVersion();
        v.setVersionNum(num);
        return v;
    }

    private void givenCurrentVersionEmptyActivities() {
        TripVersion version = new TripVersion();
        version.setId("V-" + PRIVATE_TRIP);
        version.setVersionNum(1);
        version.setActivities("[]");
        version.setRoutes("[]");
        version.setStats("{}");
        given(versionRepository.findById(anyString())).willReturn(version);
        given(versionRepository.findLatestByTripId(anyString())).willReturn(version);
    }
}
