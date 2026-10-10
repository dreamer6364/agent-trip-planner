package com.tripplanner.auth.controller;

import com.tripplanner.auth.config.JwtConfig;
import com.tripplanner.auth.dto.request.UpdatePasswordRequest;
import com.tripplanner.auth.security.JwtAuthenticationToken;
import com.tripplanner.auth.service.JwtTokenService;
import com.tripplanner.auth.service.UserService;
import com.tripplanner.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.ResponseEntity;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 登出 / 改密必须让当前 access token 立即失效（ISSUE-026）。
 *
 * <p>修复前 {@code logout} 只认 {@code X-Refresh-Token}，从不碰 access token；
 * 改密路径则是一句 {@code revokeRefreshToken("", null)} 的 TODO —— 空串匹配不到任何 token，
 * 两个"下线"入口实际上都没让会话下线。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AuthControllerLogoutTest {

    @Mock
    private UserService userService;

    @Mock
    private JwtTokenService jwtTokenService;

    @Mock
    private JwtConfig jwtConfig;

    @Mock
    private HttpServletRequest request;

    private AuthController controller() {
        return new AuthController(userService, jwtTokenService, jwtConfig);
    }

    private void withHeaders(String authorization, String refreshToken) {
        when(request.getHeader("Authorization")).thenReturn(authorization);
        when(request.getHeader("X-Refresh-Token")).thenReturn(refreshToken);
        when(request.getHeader("X-Device-Id")).thenReturn("device-A");
    }

    @Test
    @DisplayName("登出：吊销当前 access token + 撤销 refresh token")
    void logout_revokesAccessTokenAndRefreshToken() {
        withHeaders("Bearer access-token-xxx", "refresh-token-xxx");
        JwtAuthenticationToken auth = new JwtAuthenticationToken("u-1", "u1@example.com", "用户",
                List.of());

        ResponseEntity<ApiResponse<Void>> response = controller().logout(auth, request);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(jwtTokenService).revokeAccessToken("access-token-xxx");
        verify(jwtTokenService).revokeRefreshToken("refresh-token-xxx", "device-A");
    }

    @Test
    @DisplayName("登出：即使没带 refresh token，access token 也一定要吊销")
    void logout_withoutRefreshToken_stillRevokesAccessToken() {
        withHeaders("Bearer access-token-xxx", null);

        controller().logout(null, request);

        verify(jwtTokenService).revokeAccessToken("access-token-xxx");
        verify(jwtTokenService, never()).revokeRefreshToken(anyString(), any());
    }

    @Test
    @DisplayName("登出：Authorization 不是 Bearer 时不误伤（跳过吊销，接口仍返回成功）")
    void logout_nonBearerHeader_skipsRevocation() {
        withHeaders("Basic dXNlcjpwYXNz", "refresh-token-xxx");

        controller().logout(null, request);

        verify(jwtTokenService, never()).revokeAccessToken(anyString());
    }

    @Test
    @DisplayName("改密：撤销该用户全部设备的 refresh token（不再是一句 TODO 的空串调用）")
    void updatePassword_revokesAllDevices() {
        withHeaders("Bearer access-token-xxx", null);
        UpdatePasswordRequest body = new UpdatePasswordRequest();
        body.setCurrentPassword("Old@12345");
        body.setNewPassword("New@12345");
        body.setConfirmNewPassword("New@12345");
        JwtAuthenticationToken auth = new JwtAuthenticationToken("u-1", "u1@example.com", "用户", List.of());

        controller().updatePassword(auth, body, request);

        verify(userService).updatePassword(anyString(), any());
        verify(jwtTokenService).revokeAllRefreshTokens("u-1");
        verify(jwtTokenService, never()).revokeRefreshToken(anyString(), any());
        verify(jwtTokenService).revokeAccessToken("access-token-xxx");
        // ISSUE-028：上面两步只管得住"已知"的令牌。攻击者在别的设备上那张早已签发好的
        // access token，服务端连它的 jti 都不知道 —— 必须自增用户代次把整批旧令牌作废
        verify(jwtTokenService).bumpUserTokenVersion("u-1");
    }

    @Test
    @DisplayName("改密：代次自增失败要抛出去，不能「密码改了、别人还在里面」却报成功")
    void updatePassword_versionBumpFailure_isNotSilentlySwallowed() {
        withHeaders("Bearer access-token-xxx", null);
        UpdatePasswordRequest body = new UpdatePasswordRequest();
        body.setCurrentPassword("Old@12345");
        body.setNewPassword("New@12345");
        body.setConfirmNewPassword("New@12345");
        JwtAuthenticationToken auth = new JwtAuthenticationToken("u-1", "u1@example.com", "用户", List.of());
        when(jwtTokenService.bumpUserTokenVersion("u-1"))
                .thenThrow(new IllegalStateException("令牌代次更新失败"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller().updatePassword(auth, body, request))
                .isInstanceOf(IllegalStateException.class);
    }
}
