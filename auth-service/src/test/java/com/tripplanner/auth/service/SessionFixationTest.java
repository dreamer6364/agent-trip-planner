package com.tripplanner.auth.service;

import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.tripplanner.auth.config.JwtConfig;
import com.tripplanner.auth.security.UserPrincipal;
import com.tripplanner.common.security.JwtClaimValidators;
import com.tripplanner.common.security.TokenBlacklistKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * ISSUE-028：改密码必须让该用户<b>所有设备</b>的会话立即失效。
 *
 * <p>修复前：改密路径撤销了 refresh token、把当前这张 access token 记进 jti 名单，
 * 但攻击者在别的设备上那张早就签发好的令牌，服务端连它的 jti 都不知道，
 * 它能一路用到自然过期 —— 会话被固化住了，改密码作为补救手段等于失效。</p>
 *
 * <p>修复后：令牌里带上用户级「代次」，改密时自增一次，代次落后的整批令牌全部作废。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SessionFixationTest {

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

        service = new JwtTokenService(encoder, jwtConfig, refreshTokenService, decoder,
                tokenBlacklistService, userTokenVersionService);
    }

    private String issue() {
        return service.generateAccessToken(
                new UserPrincipal("u-1", "u1@example.com", "hash", "测试用户", "active", List.of("USER")));
    }

    @Test
    @DisplayName("签发时把该用户当前代次写进令牌 —— 否则事后无从判断它是改密前还是改密后签的")
    void issue_writesCurrentVersionIntoToken() {
        when(userTokenVersionService.current("u-1")).thenReturn(4L);

        Object tver = service.decodeToken(issue()).getClaim(TokenBlacklistKeys.TOKEN_VERSION_CLAIM);

        assertThat(tver).isNotNull();
        assertThat(((Number) tver).longValue()).isEqualTo(4L);
    }

    @Test
    @DisplayName("ISSUE-028 核心：改密之后，其它设备上那张「不知道 jti」的令牌也必须失效")
    void otherDeviceAccessTokenDiesAfterPasswordChange() {
        String victimToken = issue();
        String attackerToken = issue();
        String victimJti = service.decodeToken(victimToken).getClaim("jti");

        // 复刻 AuthController.updatePassword 现在的全部动作
        when(tokenBlacklistService.isRevoked(anyString()))
                .thenAnswer(inv -> victimJti.equals(inv.getArgument(0, String.class)));
        service.revokeAllRefreshTokens("u-1");
        service.revokeAccessToken(victimToken);
        service.bumpUserTokenVersion("u-1");

        // 代次已自增到 1，两张令牌都是代次 0 签的
        when(userTokenVersionService.current("u-1")).thenReturn(1L);
        when(userTokenVersionService.isStale(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> TokenBlacklistKeys.isStale(
                        TokenBlacklistKeys.versionOf(inv.getArgument(0)), 1L));

        assertThat(service.validateToken(victimToken)).isFalse().as("改密这台自己的令牌已被吊销（ISSUE-026）");
        assertThat(service.validateToken(attackerToken)).isFalse().as("其它设备的令牌随代次自增一起作废（ISSUE-028）");
    }

    @Test
    @DisplayName("改密之后新签发的令牌照常可用（不能把改密的人自己锁在门外）")
    void tokenIssuedAfterPasswordChangeStillWorks() {
        when(userTokenVersionService.current("u-1")).thenReturn(1L);
        when(userTokenVersionService.isStale(org.mockito.ArgumentMatchers.any())).thenReturn(false);

        String fresh = issue();

        assertThat(service.validateToken(fresh)).isTrue();
    }

    @Test
    @DisplayName("从未改过密码的用户：代次一致，令牌照常有效")
    void tokenOfUserWithoutPasswordChangeIsValid() {
        when(userTokenVersionService.current("u-1")).thenReturn(0L);
        when(userTokenVersionService.isStale(org.mockito.ArgumentMatchers.any())).thenReturn(false);

        assertThat(service.validateToken(issue())).isTrue();
    }
}
