package com.tripplanner.auth.service;

import com.tripplanner.auth.config.JwtConfig;
import com.tripplanner.auth.security.JwtAuthenticationToken;
import com.tripplanner.auth.security.UserPrincipal;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * JWT Token 生成/解析/校验服务
 *
 * 校验一律经由 {@link JwtDecoder}（RSA 验签 + 时间戳校验 + 强制 exp），
 * 不再手写 base64 解析 payload（ISSUE-002）。
 *
 * @author TripForge Team
 * @since 1.38.2
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class JwtTokenService {

    private final JwtEncoder jwtEncoder;
    private final JwtConfig jwtConfig;
    private final RefreshTokenService refreshTokenService;
    private final JwtDecoder jwtDecoder;

    /**
     * 生成 Access Token + Refresh Token
     */
    public TokenPair generateTokens(UserPrincipal user, String deviceId) {
        String accessToken = generateAccessToken(user);
        String refreshToken = refreshTokenService.createRefreshToken(user.userId(), deviceId);

        return new TokenPair(accessToken, refreshToken, jwtConfig.getAccessTokenExpiryMinutes() * 60);
    }

    /**
     * 生成 Access Token (JWT)
     */
    public String generateAccessToken(UserPrincipal user) {
        Instant now = Instant.now();
        Instant expiry = now.plus(jwtConfig.getAccessTokenExpiryMinutes(), ChronoUnit.MINUTES);

        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(jwtConfig.getIssuer())
                // ISSUE-025：接收端现在校验 aud，签发端必须同步写入，
                // 否则自家签发的令牌会被自家网关以 "audience 不匹配" 全部拒绝
                .audience(List.of(jwtConfig.getAudience()))
                .issuedAt(now)
                .expiresAt(expiry)
                .subject(user.userId())
                .claim("email", user.email() != null ? user.email() : "")
                .claim("name", user.name() != null ? user.name() : "")
                .claim("roles", user.roles() != null ? user.roles() : List.of())
                .claim("jti", UUID.randomUUID().toString())
                .build();

        return jwtEncoder.encode(JwtEncoderParameters.from(claims)).getTokenValue();
    }

    /**
     * 校验 Token（验签 + 时间戳 + exp 必填，任何异常一律 false，fail-closed）
     *
     * @param token 待校验令牌
     * @return 有效返回 true；签名不匹配 / 已过期 / 缺少 exp / 格式畸形 / 令牌为 null 均返回 false
     */
    public boolean validateToken(String token) {
        try {
            Jwt jwt = decodeToken(token);
            // Nimbus 已做验签与 exp/nbf 校验（validator 要求 exp 必填），此处再做一次过期兜底
            return jwt.getExpiresAt() != null && jwt.getExpiresAt().isAfter(Instant.now());
        } catch (Exception e) {
            log.debug("Token 校验失败: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 验签并解码 Token（签名不匹配 / alg=none / 缺 exp / 过期 / 畸形输入均抛 JwtException）
     */
    public Jwt decodeToken(String token) {
        return jwtDecoder.decode(token);
    }

    /**
     * 验签通过后按 claims 构建认证对象
     *
     * @throws org.springframework.security.oauth2.jwt.JwtException 验签失败时抛出，不会产生认证结果
     */
    public JwtAuthenticationToken getAuthentication(String token) {
        Jwt jwt = jwtDecoder.decode(token);
        String userId = jwt.getSubject();
        String email = stringClaim(jwt, "email");
        String name = stringClaim(jwt, "name");
        List<String> roles = rolesClaim(jwt);
        UserPrincipal principal = new UserPrincipal(userId, email, null, name, "active", roles);
        return new JwtAuthenticationToken(userId, email, name, principal.getAuthorities());
    }

    private String stringClaim(Jwt jwt, String claim) {
        Object value = jwt.getClaim(claim);
        return value instanceof String s ? s : null;
    }

    private List<String> rolesClaim(Jwt jwt) {
        Object value = jwt.getClaim("roles");
        if (value instanceof List<?> list) {
            return list.stream()
                    .filter(String.class::isInstance)
                    .map(String.class::cast)
                    .collect(Collectors.toList());
        }
        return List.of();
    }

    /**
     * 刷新 Access Token
     */
    public String refreshAccessToken(String refreshToken, String deviceId) {
        String userId = refreshTokenService.validateAndGetUserId(refreshToken, deviceId);
        UserPrincipal principal = new UserPrincipal(
                userId,
                null,
                null,
                null,
                "active",
                List.of("USER")
        );
        return generateAccessToken(principal);
    }

    /**
     * 撤销 Refresh Token (登出)
     */
    public void revokeRefreshToken(String refreshToken, String deviceId) {
        refreshTokenService.revokeRefreshToken(refreshToken, deviceId);
    }

    /**
     * Token 对
     */
    public record TokenPair(
            String accessToken,
            String refreshToken,
            int expiresIn
    ) {}
}
