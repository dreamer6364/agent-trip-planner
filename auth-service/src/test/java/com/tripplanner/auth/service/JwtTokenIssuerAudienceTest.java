package com.tripplanner.auth.service;

import com.tripplanner.auth.config.JwtConfig;
import com.tripplanner.auth.security.UserPrincipal;
import com.tripplanner.common.security.JwtClaimValidators;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * JWT 签发 ⇄ 接收端校验的闭环测试（ISSUE-025）。
 *
 * <p>重点不是"签发写没写 iss"（它本来就写了），而是<b>接收端有没有验</b>：
 * 一条飘 uat 环境的令牌、或第三方用同一把公钥签的令牌，能不能在本服务被解码成功。
 * 这里直接调用 {@link JwtConfig#jwtDecoder(RSAPublicKey)} —— 也就是线上真正生效的那个 bean 方法。</p>
 */
class JwtTokenIssuerAudienceTest {

    private static final String ISSUER = "trip-planner";
    private static final String AUDIENCE = "trip-planner-api";

    private final KeyPair keyPair = generateKeyPair();

    private final JwtEncoder encoder = new NimbusJwtEncoder(
            new ImmutableJWKSet<>(new com.nimbusds.jose.jwk.JWKSet(
                    new RSAKey.Builder((RSAPublicKey) keyPair.getPublic())
                            .privateKey((RSAPrivateKey) keyPair.getPrivate())
                            .build())));

    private final RefreshTokenService refreshTokenService = mock(RefreshTokenService.class);

    /** ISSUE-026：签发路径用不到吊销名单，传一个默认返回"未吊销"的 mock */
    private final TokenBlacklistService tokenBlacklistService = mock(TokenBlacklistService.class);

    private final UserTokenVersionService userTokenVersionService = mock(UserTokenVersionService.class);

    /** 构造指定 issuer / audience 的 JwtConfig（字段缺失时静默跳过，兼容修复前后两个版本） */
    private JwtConfig configFor(String issuer, String audience) {
        JwtConfig config = new JwtConfig();
        setIfPresent(config, "issuer", issuer);
        setIfPresent(config, "audience", audience);
        setIfPresent(config, "accessTokenExpiryMinutes", 15);
        return config;
    }

    private void setIfPresent(Object target, String field, Object value) {
        boolean exists = Arrays.stream(target.getClass().getDeclaredFields())
                .anyMatch(f -> f.getName().equals(field));
        if (exists) {
            ReflectionTestUtils.setField(target, field, value);
        }
    }

    private String issueToken(JwtConfig config) {
        JwtDecoder selfDecoder = JwtClaimValidators.strictDecoder(
                (RSAPublicKey) keyPair.getPublic(), ISSUER, AUDIENCE);
        JwtTokenService service = new JwtTokenService(encoder, config, refreshTokenService, selfDecoder,
                tokenBlacklistService, userTokenVersionService);
        UserPrincipal user = new UserPrincipal("u-1", "u1@example.com", "hash", "测试用户", "active", List.of("USER"));
        return service.generateAccessToken(user);
    }

    @Test
    @DisplayName("自家签发的令牌必须同时带上 iss 与 aud")
    void generatedToken_shouldCarryIssuerAndAudience() {
        String token = issueToken(configFor(ISSUER, AUDIENCE));
        Jwt jwt = JwtClaimValidators.strictDecoder(
                (RSAPublicKey) keyPair.getPublic(), ISSUER, AUDIENCE).decode(token);

        assertEquals(ISSUER, jwt.getClaims().get("iss"));
        assertNotNull(jwt.getAudience(), "ISSUE-025：签发端必须写入 aud");
        assertEquals(List.of(AUDIENCE), jwt.getAudience());
    }

    @Test
    @DisplayName("ISSUE-025：另一个签发者（同公钥）签的令牌，接收端必须拒绝")
    void foreignIssuerToken_mustBeRejectedByOwnDecoder() {
        String foreignToken = issueToken(configFor("trip-planner-uat", AUDIENCE));

        JwtDecoder ownDecoder = configFor(ISSUER, AUDIENCE).jwtDecoder((RSAPublicKey) keyPair.getPublic());

        assertThrows(JwtValidationException.class, () -> ownDecoder.decode(foreignToken),
                "uat 环境签发的令牌不得被生产环境的解码器接受 —— 这正是 ISSUE-025 的漏洞本体");
    }

    @Test
    @DisplayName("ISSUE-025：audience 不符的令牌必须被拒")
    void wrongAudienceToken_mustBeRejectedByOwnDecoder() {
        String otherAud = issueToken(configFor(ISSUER, "some-other-api"));

        JwtDecoder ownDecoder = configFor(ISSUER, AUDIENCE).jwtDecoder((RSAPublicKey) keyPair.getPublic());

        assertThrows(JwtValidationException.class, () -> ownDecoder.decode(otherAud));
    }

    @Test
    @DisplayName("自家签发的令牌必须能通过自家解码器（不能矫枉过正把正常流量挡了）")
    void ownToken_mustBeAcceptedByOwnDecoder() {
        String token = issueToken(configFor(ISSUER, AUDIENCE));

        JwtDecoder ownDecoder = configFor(ISSUER, AUDIENCE).jwtDecoder((RSAPublicKey) keyPair.getPublic());

        Jwt jwt = ownDecoder.decode(token);
        assertEquals("u-1", jwt.getSubject());
    }

    private static KeyPair generateKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException("无法生成 RSA 密钥对", e);
        }
    }
}
