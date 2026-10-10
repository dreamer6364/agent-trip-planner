package com.tripplanner.gateway.config;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import reactor.core.publisher.Mono;
import org.springframework.test.util.ReflectionTestUtils;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 网关 JWT 解码器接线测试（ISSUE-025）。
 *
 * <p>直接调用 {@link SecurityConfig#jwtDecoder()} —— 也就是线上真正装配 JWT 解码器的那个 bean 方法，
 * 而不是另写一份"理想实现"。公钥用临时 RSA 密钥对注入，不依赖仓库里的 {@code keys/public_key.pem}。</p>
 */
class SecurityConfigJwtValidatorTest {

    private static final String ISSUER = "trip-planner";
    private static final String AUDIENCE = "trip-planner-api";

    private final KeyPair keyPair = generateKeyPair();

    private SecurityConfig securityConfig() {
        SecurityConfig config = new SecurityConfig();
        setIfPresent(config, "publicKeyPem",
                Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded()));
        setIfPresent(config, "jwtIssuer", ISSUER);
        setIfPresent(config, "jwtAudience", AUDIENCE);
        return config;
    }

    /**
     * ISSUE-026：网关解码器现在要查一次吊销名单，这里给一个"名单里什么都没有"的 Redis mock，
     * 保证 iss / aud 用例测的仍是声明校验本身。
     */
    @SuppressWarnings("unchecked")
    private ReactiveRedisTemplate<String, String> emptyBlacklist() {
        ReactiveRedisTemplate<String, String> redis = mock(ReactiveRedisTemplate.class);
        when(redis.hasKey(anyString())).thenReturn(Mono.just(false));
        // ISSUE-028：解码器还会查用户令牌代次，mock 不补这根桩会 NPE。
        // 返回空 = 第 0 代，测试令牌没有代次声明也算第 0 代，因此不会因代次被拒
        ReactiveValueOperations<String, String> valueOps = mock(ReactiveValueOperations.class);
        when(valueOps.get(anyString())).thenReturn(Mono.empty());
        when(redis.opsForValue()).thenReturn(valueOps);
        return redis;
    }

    private void setIfPresent(Object target, String field, Object value) {
        boolean exists = Arrays.stream(target.getClass().getDeclaredFields())
                .anyMatch(f -> f.getName().equals(field));
        if (exists) {
            ReflectionTestUtils.setField(target, field, value);
        }
    }

    private String token(String issuer, String audience) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .audience(audience)
                .subject("u-1")
                .issueTime(Date.from(Instant.now()))
                .expirationTime(Date.from(Instant.now().plusSeconds(600)))
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).build(), claims);
        jwt.sign(new RSASSASigner((RSAPrivateKey) keyPair.getPrivate()));
        return jwt.serialize();
    }

    @Test
    @DisplayName("自家签发（iss/aud 匹配）的令牌应被网关正常解码")
    void ownToken_shouldBeAccepted() throws Exception {
        var jwt = securityConfig().jwtDecoder(emptyBlacklist()).decode(token(ISSUER, AUDIENCE)).block();

        assertNotNull(jwt, "合法令牌不得被网关拒绝");
        assertEquals("u-1", jwt.getSubject());
        assertEquals(ISSUER, jwt.getClaims().get("iss"));
    }

    @Test
    @DisplayName("ISSUE-025：另一套签发者（同一公钥）签的令牌必须被网关拒绝")
    void foreignIssuerToken_mustBeRejectedByGateway() throws Exception {
        String foreign = token("trip-planner-uat", AUDIENCE);

        var decoder = securityConfig().jwtDecoder(emptyBlacklist());

        assertThrows(JwtValidationException.class, () -> decoder.decode(foreign).block(),
                "测试环境签发的令牌不得被生产网关接受 —— 这正是 ISSUE-025 的漏洞本体");
    }

    @Test
    @DisplayName("ISSUE-025：受众不符的令牌必须被网关拒绝")
    void wrongAudienceToken_mustBeRejectedByGateway() throws Exception {
        String wrongAud = token(ISSUER, "some-other-api");

        var decoder = securityConfig().jwtDecoder(emptyBlacklist());

        assertThrows(JwtValidationException.class, () -> decoder.decode(wrongAud).block());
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
