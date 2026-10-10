package com.tripplanner.auth.service;

import com.tripplanner.auth.config.JwtConfig;
import com.tripplanner.auth.security.JwtAuthenticationToken;
import com.tripplanner.auth.security.UserPrincipal;
import com.tripplanner.common.security.TokenBlacklistKeys;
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
    private final TokenBlacklistService tokenBlacklistService;
    private final UserTokenVersionService userTokenVersionService;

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
        // ISSUE-028：把该用户当前的"令牌代次"写进令牌。改密 / 退出所有设备时只需自增一次，
        // 这批令牌就会因为代次落后而全部作废 —— 不需要知道任何一张 jti，
        // 而 jti 名单恰好做不到这一点（改密时不知道攻击者手里那张是谁）
        long version = userTokenVersionService.current(user.userId());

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
                .claim(TokenBlacklistKeys.TOKEN_VERSION_CLAIM, version)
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
            if (jwt.getExpiresAt() == null || !jwt.getExpiresAt().isAfter(Instant.now())) {
                return false;
            }
            // ISSUE-026：签名与有效期都过了，还要确认这张令牌没有被主人主动吊销（登出 / 改密）。
            // 无状态 JWT 想提前失效只能查名单，这一步不能省 —— 否则"登出"只是个安慰按钮
            if (tokenBlacklistService.isRevoked(TokenBlacklistKeys.jtiOf(jwt))) {
                return false;
            }
            // ISSUE-028：还要确认令牌的"代次"没落后于用户当前代次。jti 名单只管得住已知的那张，
            // 改密时服务端根本不知道攻击者手里那张是谁 —— 只有代次能把整批旧令牌一次性作废
            return !userTokenVersionService.isStale(jwt);
        } catch (Exception e) {
            log.debug("Token 校验失败: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 吊销一张 access token（登出 / 改密 / 风控）。
     *
     * <p>ISSUE-026：令牌本身无法改写，只能把它的 jti 记进吊销名单，
     * 名单 TTL 取令牌剩余有效期（见 {@link TokenBlacklistKeys#ttlFor}），到期自动消失。</p>
     *
     * @param token 原始 access token 串（不含 {@code Bearer } 前缀）
     * @return 被吊销的 jti；令牌无效 / 已过期 / 无 jti 时返回 null
     */
    public String revokeAccessToken(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        try {
            return tokenBlacklistService.revoke(decodeToken(token));
        } catch (Exception e) {
            // 令牌本身就是坏的（过期 / 签名不对）：没必要吊销，也没必要让登出失败
            log.debug("吊销 access token 跳过（令牌无法解析）: {}", e.getMessage());
            return null;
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
     * 用 Refresh Token 换取新的一对令牌（轮换，不是续期）。
     *
     * <p>ISSUE-026：旧实现 {@code refreshAccessToken} 原样把同一个 refresh token 回传给客户端，
     * 它既不会失效也不会变化 —— 谁截获到就能在 30 天里无限换新 access token，且合法用户
     * 和攻击者共用同一张 token，服务端毫无察觉。现在每次刷新都作废旧 token、签发新 token
     * （{@link RefreshTokenService#rotate}），旧 token 一旦被二次使用即判定重放并吊销整个家族。</p>
     *
     * @throws com.tripplanner.auth.exception.TokenException refresh token 无效 / 已吊销 / 疑似重放
     */
    public TokenPair rotateTokens(String refreshToken, String deviceId) {
        RefreshTokenService.RotationResult rotated = refreshTokenService.rotate(refreshToken, deviceId);
        UserPrincipal principal = new UserPrincipal(
                rotated.userId(),
                null,
                null,
                null,
                "active",
                List.of("USER")
        );
        String accessToken = generateAccessToken(principal);
        return new TokenPair(accessToken, rotated.refreshToken(), jwtConfig.getAccessTokenExpiryMinutes() * 60);
    }

    /**
     * 撤销某个设备的 Refresh Token (登出)
     */
    public void revokeRefreshToken(String refreshToken, String deviceId) {
        refreshTokenService.revokeRefreshToken(refreshToken, deviceId);
    }

    /**
     * 撤销该用户<b>所有设备</b>的 Refresh Token（改密、风控、用户主动"退出所有设备"）。
     *
     * <p>ISSUE-026：AuthController 改密路径原先调 {@code revokeRefreshToken("", null)}，
     * 空串匹配不到任何 token，属于挂了很久的假实现 —— 改完密码所有设备照旧在线。</p>
     */
    public void revokeAllRefreshTokens(String userId) {
        refreshTokenService.revokeAllUserTokens(userId);
    }

    /**
     * 让该用户<b>所有设备已签发</b>的 access token 立即失效（改密 / 风控 / 退出所有设备）。
     *
     * <p>ISSUE-028：jti 名单只能吊销"已知"的令牌，改密时服务端并不知道攻击者手里那张
     * 是谁。这里自增用户代次：所有代次落后的令牌在 auth / gateway / notification 三处
     * 都会被判为失效，与它们在谁手上、还有多久过期无关。</p>
     *
     * @return 自增后的代次
     * @throws IllegalStateException 代次写入失败（Redis 不可用）时抛出，
     *                               让"改密却没踢掉其它会话"这件事暴露出来而不是静默发生
     */
    public long bumpUserTokenVersion(String userId) {
        return userTokenVersionService.bump(userId);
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
