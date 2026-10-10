package com.tripplanner.common.security;

import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import java.security.interfaces.RSAPublicKey;
import java.util.List;

/**
 * JWT <b>声明</b>（claim）校验器集合 —— JWT 验签之外的第二道闸。
 *
 * <p>ISSUE-025（1.38.25）：此前各服务一律用 {@code NimbusJwtDecoder.withPublicKey(k).build()}
 * 的默认校验器，而默认校验器只装了 {@link org.springframework.security.oauth2.jwt.JwtTimestampValidator}
 * （exp / nbf）。签发端确实写了 {@code iss}，但接收端从来不验 ——
 * 只要持有同一把 RSA 公钥，任何组件签的令牌都能被互认：
 * 跨环境令牌混用（测试环境签发 → 生产环境接受）、将来引入第三方签发者也无法隔离。</p>
 *
 * <p>需要注意：iss / aud 校验<b>解决不了</b>"两个环境共用同一把 key 且 iss 也配成同一个"的情况。
 * 真正的跨环境隔离要靠各环境独立的密钥 + 独立的 issuer（见 {@code JWT_ISSUER} 配置项说明），
 * 以及后续的 kid / JWKS 密钥轮换（已记为技术债）。本类提供的是"同 key 下区分签发者意图"的能力。</p>
 */
public final class JwtClaimValidators {

    /** 签发者默认值 —— 仅用于本地开发，各环境必须显式配置不同的 {@code jwt.issuer} */
    public static final String DEFAULT_ISSUER = "trip-planner";

    /** 受众默认值 —— 标识"这张令牌是签给本系统 API 的" */
    public static final String DEFAULT_AUDIENCE = "trip-planner-api";

    private static final OAuth2Error INVALID_ISSUER =
            new OAuth2Error("invalid_token", "issuer 不匹配", null);
    private static final OAuth2Error INVALID_AUDIENCE =
            new OAuth2Error("invalid_token", "audience 不匹配", null);
    private static final OAuth2Error MISSING_EXPIRY =
            new OAuth2Error("invalid_token", "缺少 exp 声明", null);

    private JwtClaimValidators() {
    }

    /**
     * 强校验组合：默认时间戳校验 + issuer 校验 + exp 必填 + audience 校验。
     *
     * <p>四条都是必需项，任何一条不满足即拒绝（fail-closed）。</p>
     *
     * @param issuer   期望的签发者；null / 空白时退化为 {@link #DEFAULT_ISSUER}
     * @param audience 期望的受众；null / 空白时退化为 {@link #DEFAULT_AUDIENCE}
     * @return 可直接 {@code decoder.setJwtValidator(...)} 的校验器
     */
    public static OAuth2TokenValidator<Jwt> strict(String issuer, String audience) {
        return new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(normalize(issuer, DEFAULT_ISSUER)),
                expiryRequired(),
                audienceContains(normalize(audience, DEFAULT_AUDIENCE))
        );
    }

    /**
     * 一步构建"强校验 RSA JwtDecoder"：验签 + {@link #strict(String, String)} 声明校验。
     *
     * <p>把装配方式也收口到这里，各服务就只剩"从哪儿拿公钥"的差异，
     * 不会出现某个服务漏调 {@code setJwtValidator} 的情况。</p>
     */
    public static NimbusJwtDecoder strictDecoder(RSAPublicKey publicKey, String issuer, String audience) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(publicKey).build();
        decoder.setJwtValidator(strict(issuer, audience));
        return decoder;
    }

    /**
     * 强制要求 {@code exp} 声明（ISSUE-002）。
     *
     * <p>{@link JwtValidators#createDefault()} 只在该声明<b>存在</b>时才校验是否过期，
     * 缺失即视为通过 —— 一张没有 exp 的令牌等于永久有效，必须显式拒绝。</p>
     */
    public static OAuth2TokenValidator<Jwt> expiryRequired() {
        return jwt -> jwt.getExpiresAt() == null
                ? OAuth2TokenValidatorResult.failure(MISSING_EXPIRY)
                : OAuth2TokenValidatorResult.success();
    }

    /**
     * 要求 {@code aud} 声明包含指定受众。
     *
     * <p>不自建 {@code iss} 校验器而直接用 {@link JwtValidators#createDefaultWithIssuer(String)}：
     * 后者是 Spring 官方实现，语义（含 {@code iss} 缺失 / 为 null 时的处理）与生态保持一致。</p>
     */
    public static OAuth2TokenValidator<Jwt> audienceContains(String audience) {
        String expected = normalize(audience, DEFAULT_AUDIENCE);
        return jwt -> {
            List<String> actual = jwt.getAudience();
            if (actual != null && actual.contains(expected)) {
                return OAuth2TokenValidatorResult.success();
            }
            OAuth2Error error = new OAuth2Error(
                    INVALID_AUDIENCE.getErrorCode(),
                    INVALID_AUDIENCE.getDescription()
                            + "：期望包含 " + expected + "，实际为 " + actual,
                    null);
            return OAuth2TokenValidatorResult.failure(error);
        };
    }

    /** iss 不匹配时的标准错误对象，便于各服务拼自己的错误响应 */
    public static OAuth2Error invalidIssuerError() {
        return INVALID_ISSUER;
    }

    private static String normalize(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return value.trim();
    }
}
