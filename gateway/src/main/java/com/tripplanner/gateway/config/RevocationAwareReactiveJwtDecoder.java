package com.tripplanner.gateway.config;

import com.tripplanner.common.security.TokenBlacklistKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import reactor.core.publisher.Mono;

/**
 * 会查"吊销名单"的 JWT 解码器（ISSUE-026）。
 *
 * <p>验签 / iss / aud / exp 都只能证明"这张令牌曾经合法"，证明不了"它现在还有效"。
 * 用户点登出之后，那张 15 分钟有效期的 access token 在密码学上依然无懈可击 ——
 * 想让它提前失效，接收端就必须在解码之后补一次名单查询。</p>
 *
 * <p>用<b>装饰</b>而不是改 Nimbus 内部：验签逻辑保持原样，吊销判断是独立一层，
 * 出问题（比如 Redis 抖动）时可以整体摘掉而不影响正常鉴权。</p>
 *
 * <h3>失败策略：fail-open</h3>
 * <p>名单是安全增益而非凭据本身：一次 Redis 抖动让全站已登录用户集体 401，
 * 是新的可用性事故；而名单失效只是回到修复前的状态。因此查询异常时放行并打 ERROR。</p>
 */
@Slf4j
public class RevocationAwareReactiveJwtDecoder implements ReactiveJwtDecoder {

    private final ReactiveJwtDecoder delegate;
    private final ReactiveRedisTemplate<String, String> blacklist;

    public RevocationAwareReactiveJwtDecoder(
            ReactiveJwtDecoder delegate,
            ReactiveRedisTemplate<String, String> blacklist
    ) {
        this.delegate = delegate;
        this.blacklist = blacklist;
    }

    @Override
    public Mono<Jwt> decode(String token) throws JwtException {
        return delegate.decode(token)
                .flatMap(this::rejectIfRevoked)
                .flatMap(this::rejectIfStaleGeneration);
    }

    private Mono<Jwt> rejectIfRevoked(Jwt jwt) {
        String jti = TokenBlacklistKeys.jtiOf(jwt);
        if (jti == null) {
            // 没有 jti 的令牌不是本系统签发的（签发端每次都写），
            // 交给下游的声明校验去拒绝，这里不做吊销判断
            return Mono.just(jwt);
        }
        return blacklist.hasKey(TokenBlacklistKeys.jtiKey(jti))
                .defaultIfEmpty(false)
                .onErrorResume(e -> {
                    log.error("查询 access token 吊销名单失败，本次按未吊销放行（fail-open）: jti={}", jti, e);
                    return Mono.just(false);
                })
                .flatMap(revoked -> Boolean.TRUE.equals(revoked)
                        // 必须是 BadJwtException：JwtReactiveAuthenticationManager 只把
                        // BadJwtException 映射成 401，其他 JwtException 会变成 500
                        ? Mono.<Jwt>error(new BadJwtException("令牌已被吊销（用户已登出或修改密码）"))
                        : Mono.just(jwt));
    }

    /**
     * ISSUE-028：jti 名单只覆盖"已知"的令牌。改密码时用户手上那张会被吊销，
     * 可攻击者在别处那张早已签发的令牌，服务端连它的 jti 都不知道 —— 只能靠用户级
     * 代次号整批作废：令牌里的代次落后于当前代次，即说明它是改密 / 退出所有设备之前签的。
     */
    private Mono<Jwt> rejectIfStaleGeneration(Jwt jwt) {
        String userId = jwt.getSubject();
        if (userId == null || userId.isBlank()) {
            return Mono.just(jwt);
        }
        return blacklist.opsForValue().get(TokenBlacklistKeys.userTokenVersionKey(userId))
                .defaultIfEmpty("")
                .onErrorResume(e -> {
                    log.error("查询用户令牌代次失败，本次按未变更放行（fail-open）: userId={}", userId, e);
                    return Mono.just("");
                })
                .map(raw -> parseVersion(raw))
                .flatMap(current -> TokenBlacklistKeys.isStale(TokenBlacklistKeys.versionOf(jwt), current)
                        // 同 rejectIfRevoked：BadJwtException 才会被映射成 401 而不是 500
                        ? Mono.<Jwt>error(new BadJwtException("令牌代次已落后（用户已修改密码或退出所有设备）"))
                        : Mono.just(jwt));
    }

    private static long parseVersion(String raw) {
        if (raw == null || raw.isBlank()) {
            return TokenBlacklistKeys.INITIAL_TOKEN_VERSION;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            log.warn("用户令牌代次不是数字，按初始代次处理: raw={}", raw);
            return TokenBlacklistKeys.INITIAL_TOKEN_VERSION;
        }
    }
}
