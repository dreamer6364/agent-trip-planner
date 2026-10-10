package com.tripplanner.auth.service;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.tripplanner.auth.config.JwtConfig;
import com.tripplanner.auth.security.JwtAuthenticationToken;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * JwtTokenService 验签单元测试（ISSUE-002，TC-01 ~ TC-08）
 *
 * 不依赖 Spring 容器 / 数据库 / Docker：测试密钥对现场生成，
 * decoder 直接复用 {@link JwtConfig#jwtDecoder(RSAPublicKey)}，保证测到真实校验逻辑。
 *
 * @author TripForge Team
 * @since 1.38.2
 */
@ExtendWith(MockitoExtension.class)
class JwtTokenServiceTest {

    private static final String USER_ID = "8a7f1c2e-0000-0000-0000-000000000001";

    @Mock
    private RefreshTokenService refreshTokenService;

    /** ISSUE-026：默认未 stub 时返回 false（未吊销），正例用例不受影响 */
    @Mock
    private TokenBlacklistService tokenBlacklistService;

    @Mock
    private UserTokenVersionService userTokenVersionService;

    private JwtTokenService service;
    private RSAPrivateKey validPrivateKey;
    private RSAPrivateKey attackerPrivateKey;

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair validKeyPair = generator.generateKeyPair();
        KeyPair attackerKeyPair = generator.generateKeyPair();
        validPrivateKey = (RSAPrivateKey) validKeyPair.getPrivate();
        attackerPrivateKey = (RSAPrivateKey) attackerKeyPair.getPrivate();
        RSAPublicKey validPublicKey = (RSAPublicKey) validKeyPair.getPublic();

        JwtConfig jwtConfig = new JwtConfig();
        ReflectionTestUtils.setField(jwtConfig, "accessTokenExpiryMinutes", 15);
        ReflectionTestUtils.setField(jwtConfig, "issuer", "trip-planner");
        // ISSUE-025：接收端开始校验 aud，像个真令牌就得带上 aud
        ReflectionTestUtils.setField(jwtConfig, "audience", "trip-planner-api");

        RSAKey rsaKey = new RSAKey.Builder(validPublicKey).privateKey(validPrivateKey).build();
        JwtEncoder jwtEncoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(rsaKey)));
        JwtDecoder jwtDecoder = jwtConfig.jwtDecoder(validPublicKey);

        service = new JwtTokenService(jwtEncoder, jwtConfig, refreshTokenService, jwtDecoder, tokenBlacklistService,
                userTokenVersionService);
    }

    // ---------------------------------------------------------------- 工具

    private String sign(RSAPrivateKey privateKey, JWTClaimsSet claims) throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims);
        jwt.sign(new RSASSASigner(privateKey));
        return jwt.serialize();
    }

    private JWTClaimsSet.Builder standardClaims() {
        return new JWTClaimsSet.Builder()
                .subject(USER_ID)
                .issuer("trip-planner")
                // ISSUE-025：aud 现在是接收端强制要求，缺了按无效令牌处理
                .audience("trip-planner-api")
                .claim("email", "alice@example.com")
                .claim("name", "Alice")
                .issueTime(new Date())
                .expirationTime(new Date(System.currentTimeMillis() + 15 * 60_000L));
    }

    private String validToken() throws Exception {
        return sign(validPrivateKey, standardClaims().claim("roles", List.of("USER", "ADMIN")).build());
    }

    private static String base64Url(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }

    // ---------------------------------------------------------------- TC-01 ~ TC-08

    @Test
    @DisplayName("TC-01 正常令牌 - 验签通过且认证信息与签发一致")
    void validateToken_正常令牌_验签通过且认证信息一致() throws Exception {
        String token = validToken();

        assertThat(service.validateToken(token)).isTrue();

        JwtAuthenticationToken authentication = service.getAuthentication(token);
        assertThat(authentication.getUserId()).isEqualTo(USER_ID);
        assertThat(authentication.getEmail()).isEqualTo("alice@example.com");
        assertThat(authentication.getAuthorities())
                .extracting("authority")
                .containsExactlyInAnyOrder("ROLE_USER", "ROLE_ADMIN");
    }

    @Test
    @DisplayName("TC-02 篡改 payload（改 sub、签名不动）- 应被拒绝")
    void validateToken_篡改payload_应被拒绝() throws Exception {
        String token = validToken();
        String[] parts = token.split("\\.");
        String forgedPayload = base64Url(
                ("{\"sub\":\"" + USER_ID.replace("0001", "0002") + "\"}").getBytes(StandardCharsets.UTF_8));
        String tampered = parts[0] + "." + forgedPayload + "." + parts[2];

        assertThat(service.validateToken(tampered)).isFalse();
    }

    @Test
    @DisplayName("TC-03 alg=none + 非空签名段 - 应被拒绝")
    void validateToken_algNone_应被拒绝() {
        String header = base64Url("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payload = base64Url(("{\"sub\":\"" + USER_ID + "\",\"exp\":"
                + (System.currentTimeMillis() / 1000 + 3600) + "}").getBytes(StandardCharsets.UTF_8));
        String forged = header + "." + payload + ".forged-signature";

        assertThat(service.validateToken(forged)).isFalse();
    }

    @Test
    @DisplayName("TC-04 异私钥签发的令牌 - 应被拒绝")
    void validateToken_异私钥签发_应被拒绝() throws Exception {
        String forged = sign(attackerPrivateKey,
                standardClaims().claim("roles", List.of("ADMIN")).build());

        assertThat(service.validateToken(forged)).isFalse();
    }

    @Test
    @DisplayName("TC-05 签名正确但缺少 exp - 应被拒绝")
    void validateToken_缺少exp_应被拒绝() throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(USER_ID)
                .issuer("trip-planner")
                .claim("roles", List.of("USER"))
                .issueTime(new Date())
                .build();
        String token = sign(validPrivateKey, claims);

        assertThat(service.validateToken(token)).isFalse();
    }

    @Test
    @DisplayName("TC-06 已过期的令牌 - 应被拒绝")
    void validateToken_已过期_应被拒绝() throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(USER_ID)
                .issuer("trip-planner")
                .issueTime(new Date(System.currentTimeMillis() - 20 * 60_000L))
                .expirationTime(new Date(System.currentTimeMillis() - 10 * 60_000L))
                .build();
        String token = sign(validPrivateKey, claims);

        assertThat(service.validateToken(token)).isFalse();
    }

    @Test
    @DisplayName("TC-07 畸形输入（空串/两段/非 base64/null）- 返回 false 且不抛未捕获异常")
    void validateToken_畸形输入_返回false且不抛异常() {
        String[] malformed = {"", "a.b", "!!!not-base64!!!", "a.b.c"};

        for (String token : malformed) {
            assertThatCode(() -> assertThat(service.validateToken(token)).isFalse())
                    .as("畸形输入必须返回 false 而不抛出未捕获异常: %s", token)
                    .doesNotThrowAnyException();
        }
        assertThat(service.validateToken(null)).isFalse();
    }

    @Test
    @DisplayName("TC-08 伪造 roles=[ADMIN] - 不产生 ROLE_ADMIN（验签拒绝）")
    void getAuthentication_伪造ADMIN角色_不产生ROLE_ADMIN() throws Exception {
        String forged = sign(attackerPrivateKey,
                standardClaims().claim("roles", List.of("ADMIN")).build());

        assertThat(service.validateToken(forged)).isFalse();
        assertThatThrownBy(() -> service.getAuthentication(forged))
                .as("攻击者签发的令牌在验签阶段被拒绝，认证结果中不得出现 ROLE_ADMIN")
                .isInstanceOf(RuntimeException.class);
    }

    /**
     * 补充：JwtConfig decoder 必须是「被真实使用」的（不再为死 bean），
     * 且缺 exp / 过期 / 签名不匹配三类输入都走同一条拒绝路径。
     */
    @Test
    @DisplayName("补充 - 异常路径均被 validateToken 捕获 - 始终返回 false")
    void validateToken_各类异常输入_始终返回false() throws Exception {
        assertThat(service.validateToken("")).isFalse();
        assertThat(service.validateToken(null)).isFalse();
        assertThat(service.validateToken("not-a-jwt")).isFalse();
        assertThat(service.validateToken(sign(attackerPrivateKey,
                standardClaims().claim("roles", List.of("ADMIN")).build()))).isFalse();
        assertThatThrownBy(() -> service.decodeToken("a.b"))
                .as("decodeToken 对畸形输入应抛 JwtException，由 validateToken 捕获返回 false")
                .isInstanceOf(RuntimeException.class);
    }
}
