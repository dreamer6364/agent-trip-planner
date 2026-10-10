package com.tripplanner.auth.service;

import com.tripplanner.auth.config.TokenBlacklistRedisConfig;
import com.tripplanner.common.security.TokenBlacklistKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

/**
 * 用户级「令牌代次」（ISSUE-028）。
 *
 * <p>jti 吊销名单只能作废<b>已知</b>的那张令牌：登出时令牌就在请求里，改密时却无从得知
 * 攻击者手里那张的 jti —— 服务端只负责签发，从没记录过。于是"改密码"这个最后的补救
 * 手段对已泄露的 access token 完全无效：它能一路用到自然过期，会话被固化住了。</p>
 *
 * <p>补法是在用户维度放一个单调递增的代次号：签发时写进令牌，校验时与 Redis 里的当前
 * 代次比对，落后即失效。改密 /「退出所有设备」只要自增一次，该用户所有设备上已签发的
 * 令牌立即全部作废 —— 不需要知道任何一张 jti。</p>
 *
 * <h3>失败策略</h3>
 * <ul>
 *   <li><b>读取</b> fail-open：Redis 抖动时返回初始代次（0），宁可短暂放过，也不让一次
 *       抖动变成全站 401。异常按 ERROR 记录。</li>
 *   <li><b>自增</b> fail-closed：改密 / 退出所有设备是用户明确要求"把别人踢下线"的操作，
 *       悄悄失败等于承诺没兑现，因此直接抛出，让调用方看到错误。</li>
 * </ul>
 */
@Slf4j
@Service
public class UserTokenVersionService {

    private final RedisTemplate<String, String> redis;

    public UserTokenVersionService(
            @Qualifier(TokenBlacklistRedisConfig.BLACKLIST_REDIS_TEMPLATE) RedisTemplate<String, String> redis
    ) {
        this.redis = redis;
    }

    /**
     * 该用户当前的令牌代次。
     *
     * @return 当前代次；Redis 中没有记录（新用户）或不可用时返回 {@link TokenBlacklistKeys#INITIAL_TOKEN_VERSION}
     */
    public long current(String userId) {
        if (userId == null || userId.isBlank()) {
            return TokenBlacklistKeys.INITIAL_TOKEN_VERSION;
        }
        try {
            String raw = redis.opsForValue().get(TokenBlacklistKeys.userTokenVersionKey(userId));
            if (raw == null || raw.isBlank()) {
                return TokenBlacklistKeys.INITIAL_TOKEN_VERSION;
            }
            return Long.parseLong(raw.trim());
        } catch (Exception e) {
            log.error("读取用户令牌代次失败，本次按初始代次放行（fail-open）: userId={}", userId, e);
            return TokenBlacklistKeys.INITIAL_TOKEN_VERSION;
        }
    }

    /**
     * 这张令牌的代次是否已落后于该用户的当前代次（即改密 / 退出所有设备之后签发的旧令牌）。
     *
     * @param jwt 已验签通过的令牌
     */
    public boolean isStale(Jwt jwt) {
        if (jwt == null) {
            return false;
        }
        return TokenBlacklistKeys.isStale(TokenBlacklistKeys.versionOf(jwt), current(jwt.getSubject()));
    }

    /**
     * 自增代次：该用户此前签发的全部 access token 立即失效。
     *
     * <p>不设 TTL —— 代次是长期状态，不是"临时吊销标记"。用户改过一次密码之后
     * 永远不该让改密前的令牌重新可用，一旦键过期回到 0，旧令牌就会复活。</p>
     *
     * @return 自增后的新代次
     * @throws IllegalStateException Redis 不可用时抛出：改密却没能踢掉其它会话必须暴露出来
     */
    public long bump(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId 不能为空");
        }
        try {
            Long next = redis.opsForValue().increment(TokenBlacklistKeys.userTokenVersionKey(userId));
            long version = next == null ? TokenBlacklistKeys.INITIAL_TOKEN_VERSION : next;
            log.info("用户令牌代次已自增: userId={}, version={}", userId, version);
            return version;
        } catch (Exception e) {
            log.error("自增用户令牌代次失败，改密后其它设备会话仍可能存活: userId={}", userId, e);
            throw new IllegalStateException("令牌代次更新失败", e);
        }
    }
}
