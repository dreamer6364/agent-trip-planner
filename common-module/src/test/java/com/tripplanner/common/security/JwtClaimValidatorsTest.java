package com.tripplanner.common.security;

import com.nimbusds.jose.jwk.RSAKey;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JWT 声明校验器单元测试（ISSUE-025）。
 *
 * <p>用真实 RSA 密钥对签发真令牌，再用挂了 {@link JwtClaimValidators#strict} 的解码器解码 ——
 * 覆盖 issuer / audience / exp 三个此前完全未校验的维度。</p>
 */
class JwtClaimValidatorsTest {

    private static final String ISSUER = "trip-planner";
    private static final String AUDIENCE = "trip-planner-api";

    private final KeyPair keyPair = generateKeyPair();

    private JwtDecoder strictDecoder() {
        return strictDecoder(ISSUER, AUDIENCE);
    }

    private JwtDecoder strictDecoder(String issuer, String audience) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey((RSAPublicKey) keyPair.getPublic()).build();
        decoder.setJwtValidator(JwtClaimValidators.strict(issuer, audience));
        return decoder;
    }

    private String token(String issuer, List<String> audience, Instant expiresAt) {
        return token(issuer, audience, expiresAt, Instant.now());
    }

    private String token(String issuer, List<String> audience, Instant expiresAt, Instant issuedAt) {
        org.springframework.security.oauth2.jwt.JwtClaimsSet.Builder builder =
                org.springframework.security.oauth2.jwt.JwtClaimsSet.builder()
                        .issuedAt(issuedAt)
                        .subject("user-1")
                        .claim("roles", List.of("USER"));
        if (expiresAt != null) {
            builder.expiresAt(expiresAt);
        }
        if (issuer != null) {
            builder.issuer(issuer);
        }
        if (audience != null) {
            builder.audience(audience);
        }
        JwtEncoder encoder = new NimbusJwtEncoder(
                new com.nimbusds.jose.jwk.source.ImmutableJWKSet<>(
                        new com.nimbusds.jose.jwk.JWKSet(
                                new RSAKey.Builder((RSAPublicKey) keyPair.getPublic())
                                        .privateKey((RSAPrivateKey) keyPair.getPrivate())
                                        .build())));
        return encoder.encode(JwtEncoderParameters.from(builder.build())).getTokenValue();
    }

    private String validToken() {
        return token(ISSUER, List.of(AUDIENCE), Instant.now().plus(10, ChronoUnit.MINUTES));
    }

    @Test
    @DisplayName("自家签发的令牌（iss/aud/exp 齐全）应正常通过")
    void validToken_shouldBeAccepted() {
        Jwt jwt = strictDecoder().decode(validToken());

        // 注意：iss 是自由字符串，jwt.getIssuer() 会按 URL 解析（"trip-planner" 不是合法 URL），
        // 因此断言与校验都走原始 claims，别用 getIssuer()
        assertEquals(ISSUER, jwt.getClaims().get("iss"));
        assertEquals(List.of(AUDIENCE), jwt.getAudience());
        assertNotNull(jwt.getExpiresAt(), "exp 必须存在");
    }

    @Test
    @DisplayName("ISSUE-025 核心：签发者不同的令牌必须被拒（跨环境 / 第三方互认）")
    void foreignIssuer_shouldBeRejected() {
        String foreign = token("trip-planner-test-env", List.of(AUDIENCE),
                Instant.now().plus(10, ChronoUnit.MINUTES));

        JwtValidationException ex = assertThrows(JwtValidationException.class,
                () -> strictDecoder().decode(foreign),
                "另一套签发者用同一把公钥签的令牌必须被拒 —— 这正是 ISSUE-025 的漏洞本体");

        assertTrue(ex.getMessage().contains("iss"),
                "错误信息应指向 iss 不匹配，实际：" + ex.getMessage());
    }

    @Test
    @DisplayName("缺少 iss 声明的令牌必须被拒")
    void missingIssuer_shouldBeRejected() {
        String noIssuer = token(null, List.of(AUDIENCE), Instant.now().plus(10, ChronoUnit.MINUTES));

        assertThrows(JwtValidationException.class, () -> strictDecoder().decode(noIssuer));
    }

    @Test
    @DisplayName("audience 不匹配的令牌必须被拒")
    void wrongAudience_shouldBeRejected() {
        String wrongAud = token(ISSUER, List.of("some-other-api"),
                Instant.now().plus(10, ChronoUnit.MINUTES));

        JwtValidationException ex = assertThrows(JwtValidationException.class,
                () -> strictDecoder().decode(wrongAud));

        assertTrue(ex.getMessage().contains("aud"),
                "错误信息应指向 aud 不匹配，实际：" + ex.getMessage());
    }

    @Test
    @DisplayName("完全不带 aud 声明的令牌必须被拒（签发端漏写 aud 时应当立刻暴露）")
    void missingAudience_shouldBeRejected() {
        String noAud = token(ISSUER, null, Instant.now().plus(10, ChronoUnit.MINUTES));

        assertThrows(JwtValidationException.class, () -> strictDecoder().decode(noAud));
    }

    @Test
    @DisplayName("ISSUE-002 回归：缺少 exp 的令牌必须被拒（没有 exp 等于永久有效）")
    void missingExpiry_shouldBeRejected() {
        String noExp = token(ISSUER, List.of(AUDIENCE), null);

        JwtValidationException ex = assertThrows(JwtValidationException.class,
                () -> strictDecoder().decode(noExp));

        assertTrue(ex.getMessage().contains("exp"),
                "错误信息应指向 exp 缺失，实际：" + ex.getMessage());
    }

    @Test
    @DisplayName("已过期令牌必须被拒")
    void expiredToken_shouldBeRejected() {
        String expired = token(ISSUER, List.of(AUDIENCE),
                Instant.now().minus(5, ChronoUnit.MINUTES), Instant.now().minus(15, ChronoUnit.MINUTES));

        assertThrows(JwtValidationException.class, () -> strictDecoder().decode(expired));
    }

    @Test
    @DisplayName("audience 为多值时，只要包含期望受众即通过")
    void multiAudience_containingExpected_shouldBeAccepted() {
        String multi = token(ISSUER, List.of("some-app", AUDIENCE),
                Instant.now().plus(10, ChronoUnit.MINUTES));

        Jwt jwt = strictDecoder().decode(multi);
        assertTrue(jwt.getAudience().contains(AUDIENCE));
    }

    @Test
    @DisplayName("issuer 传 null / 空白时退化为默认值，不会退化成不校验")
    void blankIssuer_shouldFallBackToDefault() {
        String foreignWithoutFallback = token("evil", List.of(AUDIENCE),
                Instant.now().plus(10, ChronoUnit.MINUTES));

        // strict(null, ...) 应退化为 DEFAULT_ISSUER，而不是"谁来都放行"
        assertThrows(JwtValidationException.class,
                () -> strictDecoder(null, null).decode(foreignWithoutFallback));
        // 默认值口径下的合法令牌应通过
        assertNotNull(strictDecoder(null, null).decode(validToken()));
    }

    @Test
    @DisplayName("默认常量与 gateway / auth-service 的 yml 兜底值一致")
    void defaultConstants_shouldMatchConfigDefaults() {
        assertEquals("trip-planner", JwtClaimValidators.DEFAULT_ISSUER);
        assertEquals("trip-planner-api", JwtClaimValidators.DEFAULT_AUDIENCE);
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
