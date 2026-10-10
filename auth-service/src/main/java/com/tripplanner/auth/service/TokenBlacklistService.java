package com.tripplanner.auth.service;

import com.tripplanner.auth.config.TokenBlacklistRedisConfig;
import com.tripplanner.common.security.TokenBlacklistKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

/**
 * Access Token 吊销名单（登出 / 改密后让尚未过期的 JWT 立即失效）。
 *
 * <p>ISSUE-026（1.38.26）：JWT 是无状态的，签发之后在 exp 之前对所有接收端都成立。
 * 此前 {@code /api/auth/logout} 只删了 refresh token，用户点完"登出"，
 * 截获者手里的 access token 仍能以该用户身份调满 15 分钟。
 * 想让无状态令牌提前失效，唯一办法是让接收端每次校验都查一次吊销名单。</p>
 *
 * <h3>失败策略：fail-open（放行）并留 ERROR 日志</h3>
 * <p>名单是"安全增益"而不是凭据本身：一次 Redis 抖动如果让全站已登录用户全部 401，
 * 代价远大于短暂失去吊销能力；更何况名单的 TTL 只覆盖令牌原本的剩余寿命，
 * 最坏情况就是回到修复前的状态。因此查询异常时返回"未吊销"，同时打 ERROR 让运维看见。</p>
 *
 * <p>键名与 TTL 口径统一取自 {@link TokenBlacklistKeys}，gateway 与 notification-service
 * 读的是同一批键 —— 三处必须落在同一个 Redis database，见
 * {@link TokenBlacklistRedisConfig}。</p>
 */
@Slf4j
@Service
public class TokenBlacklistService {

    private final RedisTemplate<String, String> redis;

    public TokenBlacklistService(
            @Qualifier(TokenBlacklistRedisConfig.BLACKLIST_REDIS_TEMPLATE) RedisTemplate<String, String> redis
    ) {
        this.redis = redis;
    }

    /**
     * 吊销一张 access token（按 jti 维度）。
     *
     * @param jwt 已验签通过的令牌；无 jti 时静默跳过（非本系统签发，本就不会被接受）
     * @return 实际写入名单的 jti；令牌已过期或缺少 jti 时返回 null（无需占用名单空间）
     */
    public String revoke(Jwt jwt) {
        String jti = TokenBlacklistKeys.jtiOf(jwt);
        if (jti == null) {
            return null;
        }
        return revoke(jti, jwt.getExpiresAt());
    }

    /**
     * 吊销指定 jti，直到令牌自然过期为止。
     *
     * @return 写入成功返回 jti；令牌已过期（{@code exp <= now}）或 Redis 不可用时返回 null
     */
    public String revoke(String jti, Instant expiresAt) {
        if (jti == null || jti.isBlank()) {
            return null;
        }
        Duration ttl = TokenBlacklistKeys.ttlFor(expiresAt, Instant.now());
        if (ttl.isZero() || ttl.isNegative()) {
            // 令牌自己已经过期了，再写名单只是白占内存
            return null;
        }
        try {
            redis.opsForValue().set(
                    TokenBlacklistKeys.jtiKey(jti),
                    String.valueOf(expiresAt != null ? expiresAt.getEpochSecond() : 0),
                    ttl.getSeconds(),
                    TimeUnit.SECONDS);
            return jti;
        } catch (Exception e) {
            // 吊销失败必须让调用方知道（登出接口要能返回错误），不能静默当成功
            log.error("吊销 access token 失败，登出后令牌仍可用: jti={}", jti, e);
            throw new IllegalStateException("令牌吊销失败", e);
        }
    }

    /**
     * 判断 jti 是否已被吊销。
     *
     * <p>Redis 不可用时 fail-open（返回 false）：宁可短暂放过，也不要把 Redis 故障
     * 放大成全站 401 —— 名单失效只是回到修复前的状态，而全站 401 是新的可用性事故。
     * 异常按 ERROR 记录，供监控告警。</p>
     */
    public boolean isRevoked(String jti) {
        if (jti == null || jti.isBlank()) {
            return false;
        }
        try {
            Boolean hit = redis.hasKey(TokenBlacklistKeys.jtiKey(jti));
            return Boolean.TRUE.equals(hit);
        } catch (Exception e) {
            log.error("查询 access token 吊销名单失败，本次按未吊销放行（fail-open）: jti={}", jti, e);
            return false;
        }
    }
}
