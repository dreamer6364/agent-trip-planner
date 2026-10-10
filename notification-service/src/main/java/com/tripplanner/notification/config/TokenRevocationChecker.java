package com.tripplanner.notification.config;

import com.tripplanner.common.security.TokenBlacklistKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

/**
 * Access Token 吊销名单查询（ISSUE-026，WebSocket 通道）。
 *
 * <p>握手阶段验签只能证明令牌"曾经合法"。用户点登出之后那张令牌在密码学上依然有效，
 * 所以每次握手都要再查一次名单，否则 HTTP 侧封了、WS 侧照样能收推送。</p>
 *
 * <p>键名与 TTL 口径取自 {@link TokenBlacklistKeys}，与 auth-service 写入的完全同一批键。</p>
 *
 * <h3>失败策略：fail-open</h3>
 * <p>与 gateway 保持一致：Redis 抖动时放行并打 ERROR。名单失效只是回到修复前的状态，
 * 而把 WS 全线拒掉是新的可用性事故。</p>
 */
@Slf4j
@Component
public class TokenRevocationChecker {

    private final RedisTemplate<String, String> redis;

    public TokenRevocationChecker(
            @Qualifier(TokenBlacklistRedisConfig.BLACKLIST_REDIS_TEMPLATE) RedisTemplate<String, String> redis
    ) {
        this.redis = redis;
    }

    /**
     * @param jwt 已验签通过的令牌
     * @return true 表示令牌已被主人吊销（登出 / 改密 / 会话全部下线）
     */
    public boolean isRevoked(Jwt jwt) {
        String jti = TokenBlacklistKeys.jtiOf(jwt);
        if (jti == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(redis.hasKey(TokenBlacklistKeys.jtiKey(jti)));
        } catch (Exception e) {
            log.error("查询 access token 吊销名单失败，本次按未吊销放行（fail-open）: jti={}", jti, e);
            return false;
        }
    }
}
