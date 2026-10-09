package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.common.exception.BizException;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.dto.request.ShareTripRequest;
import com.tripplanner.trip.dto.response.ShareResponse;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.repository.TripRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

/**
 * ISSUE-019：分享链接的过期时间与访问密码从未生效。
 *
 * <p>修复前 {@code validateShareAccess} 全仓无调用点，真正的访问入口
 * {@code TripService#getByShareToken} 只校验 isPublic；而 {@code getExpiresAt}
 * 在 preferences 为 null 时必 NPE、异常又被 {@code catch (Exception ignored)} 吞掉，
 * 表现就是过期时间永远读不到。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripShareServiceAccessPolicyTest {

    private static final String TRIP_ID = "T-SHARE-019";
    private static final String TOKEN = "share-token-019";

    @Mock
    private TripRepository tripRepository;

    private TripShareService service;

    @BeforeEach
    void setUp() {
        service = new TripShareService(tripRepository, new JsonUtils(new ObjectMapper()));
    }

    @Test
    @DisplayName("TC-01 未过期且无密码：放行（回归基线，别把正常分享也挡了）")
    void openShare_shouldPass() {
        given(tripRepository.findByShareToken(TOKEN)).willReturn(trip(true, prefs(null, null)));

        assertThat(service.validateShareAccess(TOKEN, null).getId()).isEqualTo(TRIP_ID);
    }

    @Test
    @DisplayName("TC-02 已过期：404（修复前只要 isPublic 就放行）")
    void expiredShare_shouldBeNotFound() {
        String expired = LocalDateTime.now().minusDays(1).format(DateTimeFormatter.ISO_DATE_TIME);
        given(tripRepository.findByShareToken(TOKEN)).willReturn(trip(true, prefs(expired, null)));

        assertThatThrownBy(() -> service.validateShareAccess(TOKEN, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已过期")
                .extracting(e -> ((BizException) e).getHttpStatus())
                .isEqualTo(404);
    }

    @Test
    @DisplayName("TC-03 未过期：未来时间点放行")
    void notYetExpired_shouldPass() {
        String future = LocalDateTime.now().plusDays(6).format(DateTimeFormatter.ISO_DATE_TIME);
        given(tripRepository.findByShareToken(TOKEN)).willReturn(trip(true, prefs(future, null)));

        assertThatCode(() -> service.validateShareAccess(TOKEN, null)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("TC-04 preferences 为 null：不再因内部 NPE 走漏/崩溃，按『无分享配置』放行")
    void nullPreferences_shouldNotBlowUp() {
        Trip t = trip(true, null);
        given(tripRepository.findByShareToken(TOKEN)).willReturn(t);

        assertThat(service.validateShareAccess(TOKEN, null).getId()).isEqualTo(TRIP_ID);
    }

    @Test
    @DisplayName("TC-05 过期时间格式异常：fail-closed 按已过期处理（已有漏洞是『过期从不生效』）")
    void malformedExpiresAt_shouldBeClosed() {
        given(tripRepository.findByShareToken(TOKEN)).willReturn(trip(true, prefs("yesterday", null)));

        assertThatThrownBy(() -> service.validateShareAccess(TOKEN, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已过期");
    }

    @Test
    @DisplayName("TC-06 设了密码却不提供：401（不是 404，也不是放行）")
    void missingPassword_shouldBeUnauthorized() {
        given(tripRepository.findByShareToken(TOKEN)).willReturn(trip(true, prefs(null, "secret")));

        assertThatThrownBy(() -> service.validateShareAccess(TOKEN, null))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getHttpStatus())
                .isEqualTo(401);
    }

    @Test
    @DisplayName("TC-07 密码错误（含前缀相同的情况）：401")
    void wrongPassword_shouldBeUnauthorized() {
        given(tripRepository.findByShareToken(TOKEN)).willReturn(trip(true, prefs(null, "secret")));

        assertThatThrownBy(() -> service.validateShareAccess(TOKEN, "wrong"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getHttpStatus())
                .isEqualTo(401);
        assertThatThrownBy(() -> service.validateShareAccess(TOKEN, "sec"))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("TC-08 密码正确：放行（含中文密码）")
    void correctPassword_shouldPass() {
        given(tripRepository.findByShareToken(TOKEN)).willReturn(trip(true, prefs(null, "1234")));

        assertThat(service.validateShareAccess(TOKEN, "1234").getId()).isEqualTo(TRIP_ID);

        Trip cn = trip(true, prefs(null, "旅行密码"));
        given(tripRepository.findByShareToken(TOKEN)).willReturn(cn);
        assertThat(service.validateShareAccess(TOKEN, "旅行密码").getId()).isEqualTo(TRIP_ID);
    }

    @Test
    @DisplayName("TC-09 已软删除 / 归档的行程：不再可通过分享链接访问")
    void deletedTrip_shouldBeNotFound() {
        Trip t = trip(true, prefs(null, null));
        t.setStatus("deleted");
        given(tripRepository.findByShareToken(TOKEN)).willReturn(t);

        assertThatThrownBy(() -> service.validateShareAccess(TOKEN, null))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getHttpStatus())
                .isEqualTo(404);
    }

    @Test
    @DisplayName("TC-10 未公开 / token 不存在：404")
    void notPublicOrMissing_shouldBeNotFound() {
        given(tripRepository.findByShareToken(TOKEN)).willReturn(null);
        assertThatThrownBy(() -> service.validateShareAccess(TOKEN, null))
                .isInstanceOf(BizException.class);

        given(tripRepository.findByShareToken(TOKEN)).willReturn(trip(false, prefs(null, null)));
        assertThatThrownBy(() -> service.validateShareAccess(TOKEN, null))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("TC-11 已过期的链接即使密码正确也不放行（过期判定先于密码）")
    void expiredBeforePasswordCheck() {
        String expired = LocalDateTime.now().minusMinutes(1).format(DateTimeFormatter.ISO_DATE_TIME);
        given(tripRepository.findByShareToken(TOKEN)).willReturn(trip(true, prefs(expired, "secret")));

        assertThatThrownBy(() -> service.validateShareAccess(TOKEN, "secret"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已过期");
    }

    @Test
    @DisplayName("TC-12 createShare：过期时间以 ISO 字符串落盘，且拒绝非正的 expireDays")
    void createShare_persistsIsoExpiry() {
        Trip trip = trip(false, null);
        given(tripRepository.selectById(TRIP_ID)).willReturn(trip);

        ShareTripRequest request = new ShareTripRequest();
        request.setExpireDays(7);
        request.setPassword("pwd");
        ShareResponse response = service.createShare("owner", TRIP_ID, request);

        assertThat(trip.getShareToken()).isNotBlank();
        Map<String, Object> cfg = shareConfig(trip.getPreferences());
        String expiresAt = (String) cfg.get("expiresAt");
        assertThat(expiresAt).isNotBlank();
        assertThat(LocalDateTime.parse(expiresAt)).isAfter(LocalDateTime.now().plusDays(6));
        assertThat(cfg.get("password")).isEqualTo("pwd");
        assertThat(response.getExpiresAt()).isEqualTo(expiresAt);

        request.setExpireDays(0);
        assertThatThrownBy(() -> service.createShare("owner", TRIP_ID, request))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("TC-13 getShareInfo：preferences 为 null 时不再靠吞异常兜底")
    void getShareInfo_withNullPreferences() {
        given(tripRepository.selectById(TRIP_ID)).willReturn(trip(true, null));

        ShareResponse info = service.getShareInfo("owner", TRIP_ID);

        assertThat(info.getExpiresAt()).isNull();
        assertThat(info.getShareToken()).isEqualTo(TOKEN);
    }

    private static Trip trip(boolean isPublic, String preferences) {
        Trip trip = new Trip();
        trip.setId(TRIP_ID);
        trip.setUserId("owner");
        trip.setTitle("分享行程");
        trip.setIsPublic(isPublic);
        trip.setShareToken(TOKEN);
        trip.setStatus("completed");
        trip.setViewCount(0);
        trip.setPreferences(preferences);
        return trip;
    }

    /** 构造 preferences JSON；expire / password 为 null 时按现状不落 key */
    private static String prefs(String expiresAt, String password) {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("allowExport", true);
        if (expiresAt != null) {
            cfg.put("expiresAt", expiresAt);
        }
        if (password != null) {
            cfg.put("password", password);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("shareConfig", cfg);
        return new JsonUtils(new ObjectMapper()).toJson(root);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> shareConfig(String preferences) {
        Map<String, Object> root = new JsonUtils(new ObjectMapper()).fromJson(preferences, Map.class);
        return (Map<String, Object>) root.get("shareConfig");
    }
}
