package com.tripplanner.notification.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.stream.Collectors;

/**
 * JWT 公钥与验签器配置（用于 WebSocket 握手鉴权）
 *
 * <p>ISSUE-003：握手拦截器此前自行 base64 解析 payload 且不验签，任何人都可以自造 JWT 冒充任意用户。
 * 这里与 auth-service 的 JwtConfig 同口径接入 auth-service 签发的 RSA 公钥，提供强校验
 * {@link JwtDecoder}（RSA 验签 + 默认时间戳校验 + 强制 exp），由 {@link JwtHandshakeInterceptor} 使用。</p>
 *
 * <p>通知服务只校验令牌、不签发令牌，因此此处不加载私钥。</p>
 */
@Configuration
public class JwtConfig {

    @Value("${jwt.public-key:classpath:keys/public_key.pem}")
    private Resource publicKeyResource;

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
     * 强校验 JwtDecoder（ISSUE-003）：RSA 签名验证 + 默认时间戳校验（保留 60s clock skew）
     * + 强制要求 exp 声明（缺失即拒绝，fail-closed）。
     */
    @Bean
    public JwtDecoder jwtDecoder(RSAPublicKey publicKey) {
        return createStrictDecoder(publicKey);
    }

    /**
     * 构建强校验 RSA JwtDecoder，供 {@link #jwtDecoder(RSAPublicKey)} 与单元测试共用。
     */
    public static NimbusJwtDecoder createStrictDecoder(RSAPublicKey publicKey) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(publicKey).build();
        OAuth2TokenValidator<Jwt> defaults = JwtValidators.createDefault();
        OAuth2TokenValidator<Jwt> expRequired = jwt -> jwt.getExpiresAt() == null
                ? OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "缺少 exp 声明", null))
                : OAuth2TokenValidatorResult.success();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(defaults, expRequired));
        return decoder;
    }

    private String readKeyFromResource(Resource resource) throws Exception {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(resource.getInputStream(), StandardCharsets.UTF_8))) {
            return reader.lines().collect(Collectors.joining("\n"));
        }
    }
}
