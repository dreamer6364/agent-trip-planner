package com.tripplanner.auth.config;

import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import com.tripplanner.common.security.JwtClaimValidators;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.KeyFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.stream.Collectors;

/**
 * JWT 配置
 * RS256 非对称加密
 * 从文件读取密钥 (避免多行环境变量问题)
 */
@Configuration
public class JwtConfig {

    @Value("${jwt.private-key-path:classpath:keys/private_key.pem}")
    private Resource privateKeyResource;

    @Value("${jwt.public-key-path:classpath:keys/public_key.pem}")
    private Resource publicKeyResource;

    @Value("${jwt.access-token-expiry-minutes:15}")
    private int accessTokenExpiryMinutes;

    @Value("${jwt.refresh-token-expiry-days:30}")
    private int refreshTokenExpiryDays;

    @Value("${jwt.issuer:trip-planner}")
    private String issuer;

    /**
     * 令牌受众（ISSUE-025）。
     *
     * <p>各接收端（auth-service 自身 / notification-service / gateway）的 JwtDecoder 现在都会校验
     * {@code aud}，<b>签发端必须同步写入该声明</b>，否则接收端会把自家签的令牌全部拒掉。
     * 默认值与 {@code JwtClaimValidators#DEFAULT_AUDIENCE} 保持一致。</p>
     *
     * <p>跨环境隔离提示：若两个环境共用同一把 RSA key 且 iss / aud 也配成一样，
     * 令牌仍能互认。生产环境请务必配置独立的 {@code jwt.issuer} 与密钥。</p>
     */
    @Value("${jwt.audience:trip-planner-api}")
    private String audience;

    public int getAccessTokenExpiryMinutes() {
        return accessTokenExpiryMinutes;
    }

    public int getRefreshTokenExpiryDays() {
        return refreshTokenExpiryDays;
    }

    public String getIssuer() {
        return issuer;
    }

    public String getAudience() {
        return audience;
    }

    @Bean
    public RSAPrivateKey rsaPrivateKey() throws Exception {
        String privateKeyPem = readKeyFromResource(privateKeyResource);
        String privateKeyContent = privateKeyPem
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s", "");
        byte[] decoded = Base64.getDecoder().decode(privateKeyContent);
        PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(decoded);
        return (RSAPrivateKey) KeyFactory.getInstance("RSA").generatePrivate(spec);
    }

    @Bean
    public RSAPublicKey rsaPublicKey() throws Exception {
        String publicKeyPem = readKeyFromResource(publicKeyResource);
        String publicKeyContent = publicKeyPem
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s", "");
        byte[] decoded = Base64.getDecoder().decode(publicKeyContent);
        X509EncodedKeySpec spec = new X509EncodedKeySpec(decoded);
        return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(spec);
    }

    /**
     * 强校验 JwtDecoder（ISSUE-002 + ISSUE-025）：RSA 验签 + 默认时间戳校验（保留 60s clock skew）
     * + 强制 exp（缺失即拒绝，fail-closed）+ <b>issuer 与 audience 校验</b>。
     *
     * <p>ISSUE-025 之前这里只 {@code JwtValidators.createDefault()}，签发端写的 {@code iss} 从不校验 ——
     * 持有同一把公钥的其他组件签的令牌都能被互认。现在四个维度一并校验，
     * 与 notification-service、gateway 共用 {@link JwtClaimValidators} 的同一份口径。</p>
     */
    @Bean
    public JwtDecoder jwtDecoder(RSAPublicKey publicKey) {
        return JwtClaimValidators.strictDecoder(publicKey, issuer, audience);
    }

    @Bean
    public JwtEncoder jwtEncoder(RSAPrivateKey privateKey, RSAPublicKey publicKey) {
        RSAKey rsaKey = new RSAKey.Builder(publicKey).privateKey(privateKey).build();
        JWKSource<SecurityContext> jwkSource = new ImmutableJWKSet<>(new com.nimbusds.jose.jwk.JWKSet(rsaKey));
        return new NimbusJwtEncoder(jwkSource);
    }

    private String readKeyFromResource(Resource resource) throws Exception {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(resource.getInputStream(), StandardCharsets.UTF_8))) {
            return reader.lines().collect(Collectors.joining("\n"));
        }
    }
}