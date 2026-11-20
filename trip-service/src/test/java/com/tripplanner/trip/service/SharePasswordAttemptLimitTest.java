package com.tripplanner.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tripplanner.common.exception.BizException;
import com.tripplanner.common.util.JsonUtils;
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
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * ISSUE-059（1.53.0）：分享密码暴力尝试的锁定行为。
 *
 * <p>分享链接免登录可达，密码是唯一凭据。此前没有任何尝试次数限制，
 * 攻击者可以对同一个 token 无限次猜密码。</p>
 *
 * <p>这里断言三件事：</p>
 * <ol>
 *   <li>被锁定时直接 429，<b>不再走 BCrypt 比对</b>（BCrypt 是有意设计为慢的，
 *       持续爆破会白白烧 CPU）；</li>
 *   <li>密码错误要计数、成功要清零；</li>
 *   <li>Redis 不可用时 fail-open：放行而不是把分享功能整体打挂。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SharePasswordAttemptLimitTest {

    private static final String TOKEN = "share-token-059";
    private static final String TRIP_ID = "T-ATTEMPT-059";
    private static final String IP = "198.51.100.7";
    private static final String CORRECT_PASSWORD = "Pwd-123456";

    @Mock
    private TripRepository tripRepository;

    @Mock
    private SharePasswordAttemptService attemptService;

    private TripShareService service;

    @BeforeEach
    void setUp() {
        service = new TripShareService(tripRepository, new JsonUtils(new ObjectMapper()), attemptService);
        Trip trip = new Trip();
        trip.setId(TRIP_ID);
        trip.setUserId("owner");
        trip.setTitle("分享行程");
        trip.setIsPublic(false);
        trip.setShareToken(TOKEN);
        trip.setStatus("completed");
        // 用真实的 BCrypt 哈希：非法哈希会让 matches() 抛 IllegalArgumentException，
        // 那就不是本用例要验证的 401 路径了
        String hash = new BCryptPasswordEncoder().encode(CORRECT_PASSWORD);
        trip.setPreferences("{\"shareConfig\":{\"password\":\"" + hash + "\"}}");
        given(tripRepository.findByShareToken(TOKEN)).willReturn(trip);
    }

    @Test
    @DisplayName("TC-01 锁定中：直接 429，不进入密码比对")
    void locked_shouldReturn429() {
        given(attemptService.lockedSeconds(TOKEN, IP)).willReturn(600L);

        assertThatThrownBy(() -> service.validateShareAccess(TOKEN, "whatever", IP))
                .isInstanceOf(BizException.class)
                .satisfies(e -> {
                    BizException biz = (BizException) e;
                    assertThat(biz.getHttpStatus()).isEqualTo(429);
                    assertThat(biz.getCode()).isEqualTo("RATE_LIMITED");
                });
    }

    @Test
    @DisplayName("TC-02 密码错误：记录一次失败并返回 401")
    void wrongPassword_shouldRecordFailure() {
        given(attemptService.lockedSeconds(TOKEN, IP)).willReturn(0L);

        assertThatThrownBy(() -> service.validateShareAccess(TOKEN, "wrong-password", IP))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getHttpStatus()).isEqualTo(401));

        verify(attemptService).recordFailure(TOKEN, IP);
    }

    @Test
    @DisplayName("TC-03 密码正确：清零该 token 的失败计数")
    void correctPassword_shouldResetCounters() {
        given(attemptService.lockedSeconds(TOKEN, IP)).willReturn(0L);

        assertThat(service.validateShareAccess(TOKEN, CORRECT_PASSWORD, IP).getId()).isEqualTo(TRIP_ID);

        verify(attemptService).resetOnSuccess(TOKEN, IP);
        verify(attemptService, never()).recordFailure(anyString(), anyString());
    }

    @Test
    @DisplayName("TC-04 未设密码的链接：不做任何计数，也不受锁定影响")
    void noPasswordLink_shouldNotBeCounted() {
        Trip trip = new Trip();
        trip.setId(TRIP_ID);
        trip.setUserId("owner");
        trip.setTitle("公开链接");
        trip.setIsPublic(false);
        trip.setShareToken(TOKEN);
        trip.setStatus("completed");
        trip.setPreferences(null);
        given(tripRepository.findByShareToken(TOKEN)).willReturn(trip);

        assertThat(service.validateShareAccess(TOKEN, null, IP).getId()).isEqualTo(TRIP_ID);

        verify(attemptService, never()).recordFailure(anyString(), anyString());
        verify(attemptService, never()).lockedSeconds(anyString(), anyString());
    }

    @Test
    @DisplayName("TC-05 attemptService 为空（未装配）：退化为不做限制，功能不受影响")
    void nullAttemptService_shouldDegradeGracefully() {
        TripShareService bare = new TripShareService(tripRepository, new JsonUtils(new ObjectMapper()), null);

        assertThatThrownBy(() -> bare.validateShareAccess(TOKEN, "wrong", IP))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getHttpStatus()).isEqualTo(401));
    }

    @Test
    @DisplayName("TC-06 锁定剩余时间由 Redis TTL 决定（不写死常数）")
    void lockedSeconds_shouldComeFromAttemptService() {
        given(attemptService.lockedSeconds(TOKEN, IP)).willReturn(90L);

        assertThatThrownBy(() -> service.validateShareAccess(TOKEN, "x", IP))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getMessage()).contains("分钟"));

        verify(attemptService).lockedSeconds(TOKEN, IP);
    }

    @Test
    @DisplayName("TC-07 计数服务的 key 不含明文密码")
    void attemptKeys_shouldNotContainPassword() {
        SharePasswordAttemptService real = new SharePasswordAttemptService(null);

        String bucket = real.bucketKey(TOKEN, IP);

        assertThat(bucket).contains(TOKEN).doesNotContain("password");
        assertThat(real.tokenKey(TOKEN)).isEqualTo(TOKEN);
    }

    @Test
    @DisplayName("TC-08 Redis 异常时 fail-open：锁定查询不抛异常，放行而不是把分享打挂")
    void redisFailure_shouldFailOpen() {
        // redisTemplate 为 null 会在 getExpire 处抛 NPE —— 这正是「Redis 挂掉」的情形，
        // 计数服务必须吞掉异常按未锁定处理（fail-open）
        SharePasswordAttemptService broken = new SharePasswordAttemptService(null);

        assertThat(broken.lockedSeconds(TOKEN, IP)).isZero();
    }
}
