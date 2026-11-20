package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.common.exception.BizException;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.dto.request.ShareTripRequest;
import com.tripplanner.trip.dto.response.ShareResponse;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.repository.TripRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * ISSUE-059（1.53.0）：分享密码强度策略。
 *
 * <p>分享链接是免登录可达的（{@code /api/trips/shared/**} permitAll），
 * 密码强度是这条链路上唯一的凭据闸门。此前 {@code createShare} 只判断密码非空，
 * {@code "pwd"} 这种 3 位密码照样能建链接。</p>
 *
 * <p>规则：≥8 位、至少一个字母 + 一个数字、UTF-8 ≤ 72 字节（BCrypt 的哈希上限）、
 * 不在常见弱口令表里。<b>只作用于新建分享</b> —— 存量链接里的弱密码仍可正常访问，
 * 改规则不应把已经发出去的链接作废。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SharePasswordPolicyTest {

    private static final String TRIP_ID = "T-PWD-059";

    @Mock
    private TripRepository tripRepository;

    @Mock
    private SharePasswordAttemptService attemptService;

    private TripShareService service() {
        return new TripShareService(tripRepository, new JsonUtils(new ObjectMapper()), attemptService);
    }

    private ShareTripRequest request(String password) {
        ShareTripRequest request = new ShareTripRequest();
        request.setPassword(password);
        return request;
    }

    private void givenTrip() {
        Trip trip = new Trip();
        trip.setId(TRIP_ID);
        trip.setUserId("owner");
        trip.setTitle("分享行程");
        trip.setIsPublic(false);
        trip.setStatus("completed");
        trip.setViewCount(0);
        given(tripRepository.selectById(TRIP_ID)).willReturn(trip);
    }

    // ---------- 强度规则 ----------

    @Test
    @DisplayName("TC-01 弱密码（3 位 / 纯数字 / 纯字母）一律拒绝，且不落库")
    void weakPasswords_shouldBeRejected() {
        givenTrip();
        TripShareService service = service();

        for (String weak : new String[]{"pwd", "12345678", "abcdefgh", "pass", "1234567"}) {
            assertThatThrownBy(() -> service.createShare("owner", TRIP_ID, request(weak)))
                    .isInstanceOf(BizException.class)
                    .satisfies(e -> assertThat(((BizException) e).getHttpStatus()).isEqualTo(400));
        }
        // 弱密码在建链接之前就被挡下，不会生成 token
        verify(tripRepository, org.mockito.Mockito.never()).updateById(org.mockito.ArgumentMatchers.any(Trip.class));
    }

    @Test
    @DisplayName("TC-02 常见弱口令（字典词）被拒绝")
    void commonWeakPasswords_shouldBeRejected() {
        givenTrip();
        TripShareService service = service();

        assertThatThrownBy(() -> service.createShare("owner", TRIP_ID, request("password1")))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getHttpStatus()).isEqualTo(400));
        assertThatThrownBy(() -> service.createShare("owner", TRIP_ID, request("123456789")))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("TC-03 满足强度规则的密码可以正常建链接")
    void strongPassword_shouldBeAccepted() {
        givenTrip();
        TripShareService service = service();

        ShareResponse response = service.createShare("owner", TRIP_ID, request("Pwd-123456"));

        assertThat(response.getShareToken()).isNotBlank();
        assertThat(response.getIsPublic()).isFalse();
    }

    @Test
    @DisplayName("TC-04 超长密码被拒绝（BCrypt 只取前 72 字节，超出部分等于没设）")
    void overlongPassword_shouldBeRejected() {
        givenTrip();
        TripShareService service = service();

        // 24 个中文字 + 1 个数字 = 73 字节 > 72
        String over72 = "旅".repeat(24) + "1";
        assertThat(over72.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isGreaterThan(72);
        assertThatThrownBy(() -> service.createShare("owner", TRIP_ID, request(over72)))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getHttpStatus()).isEqualTo(400));

        // 恰好 72 字节（23 个中文字 + 3 个数字）应当放行
        String exactly72 = "旅".repeat(23) + "123";
        assertThat(exactly72.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isEqualTo(72);
        assertThatCode(() -> service.createShare("owner", TRIP_ID, request(exactly72)))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("TC-05 不设密码的公开分享不受强度策略影响")
    void noPassword_shouldStillWork() {
        givenTrip();
        TripShareService service = service();

        ShareTripRequest request = new ShareTripRequest();
        request.setIsPublic(true);
        ShareResponse response = service.createShare("owner", TRIP_ID, request);

        assertThat(response.getIsPublic()).isTrue();
        verify(attemptService, org.mockito.Mockito.never())
                .recordFailure(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
    }

    // ---------- 存量弱密码不被作废 ----------

    @Test
    @DisplayName("TC-06 存量弱密码链接仍可访问（策略只作用于新建，不作废已发链接）")
    void legacyWeakPassword_shouldStillBeAccessible() {
        Trip trip = new Trip();
        trip.setId(TRIP_ID);
        trip.setUserId("owner");
        trip.setTitle("老链接");
        trip.setIsPublic(false);
        trip.setShareToken("legacy-token");
        trip.setStatus("completed");
        trip.setPreferences("{\"shareConfig\":{\"password\":\"legacy\"}}");
        given(tripRepository.findByShareToken("legacy-token")).willReturn(trip);

        assertThat(service().validateShareAccess("legacy-token", "legacy").getId()).isEqualTo(TRIP_ID);
    }
}
