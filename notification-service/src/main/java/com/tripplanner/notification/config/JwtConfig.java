package com.tripplanner.notification.config;

import com.tripplanner.common.security.JwtClaimValidators;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.security.oauth2.jwt.JwtDecoder;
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
 * {@link JwtDecoder}（RSA 验签 + 时间戳 + 强制 exp + <b>iss / aud 校验</b>），
 * 由 {@link JwtHandshakeInterceptor} 使用。</p>
 *
 * <p>ISSUE-025 之前只 {@code JwtValidators.createDefault()}，签发端写的 {@code iss} 从不校验；
 * 现在改为 {@link JwtClaimValidators#strict(String, String)}，与 auth-service、gateway 共用同一份口径。</p>
 *
 * <p>通知服务只校验令牌、不签发令牌，因此此处不加载私钥。</p>
 */
@Configuration
public class JwtConfig {

    @Value("${jwt.public-key:classpath:keys/public_key.pem}")
    private Resource publicKeyResource;

    @Value("${jwt.issuer:trip-planner}")
    private String issuer;

    @Value("${jwt.audience:trip-planner-api}")
    private String audience;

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
     * 强校验 JwtDecoder（ISSUE-003 + ISSUE-025）：RSA 验签 + 默认时间戳校验（保留 60s clock skew）
     * + 强制 exp（缺失即拒绝，fail-closed）+ issuer / audience 校验。
     */
    @Bean
    public JwtDecoder jwtDecoder(RSAPublicKey publicKey) {
        return createStrictDecoder(publicKey, issuer, audience);
    }

    /**
     * 构建强校验 RSA JwtDecoder，供 {@link #jwtDecoder(RSAPublicKey)} 与单元测试共用。
     *
     * <p>校验口径集中在 {@link JwtClaimValidators#strict(String, String)} ——
     * 避免三个服务各自复制一份、将来改一半漏一半。</p>
     *
     * @param publicKey RSA 公钥
     * @param issuer    期望签发者
     * @param audience  期望受众（必须与 auth-service 签发时写入的 aud 一致）
     */
    public static NimbusJwtDecoder createStrictDecoder(RSAPublicKey publicKey, String issuer, String audience) {
        return JwtClaimValidators.strictDecoder(publicKey, issuer, audience);
    }

    private String readKeyFromResource(Resource resource) throws Exception {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(resource.getInputStream(), StandardCharsets.UTF_8))) {
            return reader.lines().collect(Collectors.joining("\n"));
        }
    }
}
