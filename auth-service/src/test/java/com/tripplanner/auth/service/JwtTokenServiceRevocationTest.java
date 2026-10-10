package com.tripplanner.auth.service;

import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.tripplanner.auth.config.JwtConfig;
import com.tripplanner.auth.security.UserPrincipal;
import com.tripplanner.common.security.JwtClaimValidators;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 登出后 access token 必须失效（ISSUE-026 的核心断言）。
 *
 * <p>修复前：{@code validateToken} 只验签 + 看 exp。用户登出只是删了 refresh token，
 * 那张还能活 15 分钟的 access token 在所有接收端都被判定为有效 ——
 * 于是"登出"形同虚设，截获者可以继续用满剩余寿命。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class JwtTokenServiceRevocationTest {

    private static final String ISSUER = "trip-planner";
    private static final String AUDIENCE = "trip-planner-api";

    @Mock
    private RefreshTokenService refreshTokenService;

    @Mock
    private TokenBlacklistService tokenBlacklistService;

    @Mock
    private UserTokenVersionService userTokenVersionService;

    private JwtTokenService service;

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();
        RSAPublicKey publicKey = (RSAPublicKey) keyPair.getPublic();

        JwtConfig jwtConfig = new JwtConfig();
        ReflectionTestUtils.setField(jwtConfig, "accessTokenExpiryMinutes", 15);
        ReflectionTestUtils.setField(jwtConfig, "issuer", ISSUER);
        ReflectionTestUtils.setField(jwtConfig, "audience", AUDIENCE);

        RSAKey rsaKey = new RSAKey.Builder(publicKey).privateKey((RSAPrivateKey) keyPair.getPrivate()).build();
        JwtEncoder encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new com.nimbusds.jose.jwk.JWKSet(rsaKey)));
        JwtDecoder decoder = JwtClaimValidators.strictDecoder(publicKey, ISSUER, AUDIENCE);

        service = new JwtTokenService(encoder, jwtConfig, refreshTokenService, decoder, tokenBlacklistService,
                userTokenVersionService);
    }

    private String issue() {
        return service.generateAccessToken(
                new UserPrincipal("u-1", "u1@example.com", "hash", "测试用户", "active", List.of("USER")));
    }

    @Test
    @DisplayName("未吊销的令牌照常通过（不能矫枉过正把正常流量挡了）")
    void validateToken_notRevoked_passes() {
        when(tokenBlacklistService.isRevoked(anyString())).thenReturn(false);

        assertThat(service.validateToken(issue())).isTrue();
    }

    @Test
    @DisplayName("ISSUE-026 核心：吊销之后，签名与有效期都没问题的令牌也必须判为无效")
    void validateToken_revoked_fails() {
        String token = issue();
        when(tokenBlacklistService.isRevoked(anyString())).thenReturn(true);

        assertThat(service.validateToken(token))
                .as("登出后的 access token 仍是合法签名、仍在有效期内 —— 只有查名单才能拦住它")
                .isFalse();
        verify(tokenBlacklistService).isRevoked(anyString());
    }

    @Test
    @DisplayName("吊销用的是令牌里的 jti，不是令牌串本身")
    void revokeAccessToken_usesJti() {
        String token = issue();

        service.revokeAccessToken(token);

        ArgumentCaptor<Jwt> captor = ArgumentCaptor.forClass(Jwt.class);
        verify(tokenBlacklistService).revoke(captor.capture());
        assertThat((Object) captor.getValue().getClaim("jti")).isNotNull();
        assertThat(captor.getValue().getSubject()).isEqualTo("u-1");
    }

    @Test
    @DisplayName("空白 / null 令牌不触发吊销")
    void revokeAccessToken_blank_skips() {
        assertThat(service.revokeAccessToken(null)).isNull();
        assertThat(service.revokeAccessToken("   ")).isNull();
        verifyNoInteractions(tokenBlacklistService);
    }

    @Test
    @DisplayName("坏令牌（无法解析）吊销时静默跳过，不让登出接口失败")
    void revokeAccessToken_malformed_skips() {
        assertThat(service.revokeAccessToken("not-a-jwt")).isNull();
        verifyNoInteractions(tokenBlacklistService);
    }

    @Test
    @DisplayName("吊销名单抛异常时 validateToken 返回 false（fail-closed），绝不带着错误放行")
    void validateToken_blacklistError_failsClosed() {
        when(tokenBlacklistService.isRevoked(anyString())).thenThrow(new IllegalStateException("boom"));

        assertThat(service.validateToken(issue())).isFalse();
    }

    @Test
    @DisplayName("改密路径：撤销该用户全部设备的 refresh token")
    void revokeAllRefreshTokens_delegatesToService() {
        service.revokeAllRefreshTokens("u-1");

        verify(refreshTokenService).revokeAllUserTokens("u-1");
    }

    @Test
    @DisplayName("轮换：签发新 access token 的同时换发新 refresh token")
    void rotateTokens_returnsFreshPair() {
        when(refreshTokenService.rotate(any(), any()))
                .thenReturn(new RefreshTokenService.RotationResult("u-1", "new-refresh", "device-A"));

        JwtTokenService.TokenPair pair = service.rotateTokens("old-refresh", "device-A");

        assertThat(pair.refreshToken()).isEqualTo("new-refresh");
        assertThat(pair.accessToken()).isNotBlank();
        assertThat(service.validateToken(pair.accessToken())).isTrue();
    }
}
