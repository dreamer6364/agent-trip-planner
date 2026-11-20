package com.tripplanner.trip.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

/**
 * 分享密码暴力尝试计数（ISSUE-059, 1.53.0）。
 *
 * <p>分享链接免登录可达（{@code /api/trips/shared/**} permitAll），密码是这条链路上
 * 唯一的凭据。此前没有任何尝试次数限制，攻击者可以对同一个 token 无限次猜密码 ——
 * 即便密码本身强度足够，BCrypt 的慢速特性只把每次尝试的成本抬高，没有把总次数封顶。</p>
 *
 * <p>这里做两级计数（与 auth-service 的 {@code LoginAttemptService} 同一思路）：</p>
 * <ol>
 *   <li><b>token + IP</b>（{@code trip:share:pwd:fail:{token}|{ip}}）：阈值
 *       {@value #DEFAULT_MAX_ATTEMPTS} 次 / {@value #DEFAULT_WINDOW_MINUTES} 分钟窗口，
 *       达到阈值锁定该「token+IP」组合 {@value #DEFAULT_LOCK_MINUTES} 分钟。
 *       把 IP 放进 key 是为了避免「攻击者换 IP 就能把受害者账号反复锁死」这种二次 DoS；</li>
 *   <li><b>仅 token</b>（{@code trip:share:pwd:dfail:{token}}）：跨 IP 聚合计数，
 *       阈值 {@value #DEFAULT_DISTRIBUTED_MAX_ATTEMPTS} 次 / {@value #DEFAULT_DISTRIBUTED_WINDOW_MINUTES} 分钟，
 *       堵住「换 IP 轮换爆破」绕过第 1 级的方式。</li>
 * </ol>
 *
 * <p>Redis 不可用时的取舍：<b>fail-open</b>（放行、只记 ERROR 日志）。
 * 计数是防御增益而非唯一凭据 —— 一次 Redis 抖动就把全站分享打挂的代价，
 * 大于短暂失去计数能力；网关侧的令牌桶仍是第一道闸。</p>
 *
 * <p>IP 的可信度：网关（ISSUE-056）已经把客户端伪造的 {@code X-Forwarded-For} /
 * {@code X-Real-IP} 剥掉，并写入自己认定的 {@code X-Client-IP}；
 * 直连本服务时（绕过网关）拿不到该头，回落 {@code remoteAddr}。
 * 本类只把 IP 用于<b>分桶</b>，不做鉴权决策，因此伪造头至多让计数挪桶。</p>
 *
 * @author TripForge Team
 * @since 1.53.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SharePasswordAttemptService {

    static final String FAIL_KEY_PREFIX = "trip:share:pwd:fail:";
    static final String LOCK_KEY_PREFIX = "trip:share:pwd:lock:";
    static final String DF_FAIL_KEY_PREFIX = "trip:share:pwd:dfail:";
    static final String DF_LOCK_KEY_PREFIX = "trip:share:pwd:dlock:";

    private final StringRedisTemplate redisTemplate;

    /** 同一 token+IP 允许的连续失败次数 */
    @Value("${share.password.max-attempts:5}")
    private int maxAttempts = DEFAULT_MAX_ATTEMPTS;

    /** 达到阈值后锁定时长（分钟） */
    @Value("${share.password.lock-minutes:15}")
    private long lockMinutes = DEFAULT_LOCK_MINUTES;

    /** 失败计数窗口（分钟）：窗口内没有再失败，计数自然过期清零 */
    @Value("${share.password.attempt-window-minutes:15}")
    private long attemptWindowMinutes = DEFAULT_WINDOW_MINUTES;

    /** 同一 token 跨 IP 聚合允许的失败次数（防换 IP 轮换爆破） */
    @Value("${share.password.distributed-max-attempts:20}")
    private int distributedMaxAttempts = DEFAULT_DISTRIBUTED_MAX_ATTEMPTS;

    /** 跨 IP 聚合计数窗口（分钟） */
    @Value("${share.password.distributed-window-minutes:30}")
    private long distributedWindowMinutes = DEFAULT_DISTRIBUTED_WINDOW_MINUTES;

    public static final int DEFAULT_MAX_ATTEMPTS = 5;
    public static final long DEFAULT_LOCK_MINUTES = 15L;
    public static final long DEFAULT_WINDOW_MINUTES = 15L;
    public static final int DEFAULT_DISTRIBUTED_MAX_ATTEMPTS = 20;
    public static final long DEFAULT_DISTRIBUTED_WINDOW_MINUTES = 30L;

    /**
     * 校验当前是否处于锁定中。
     *
     * <p>调用点必须在 BCrypt 比对<b>之前</b>：BCrypt 是有意设计为慢的，
     * 被拿来持续攻击会白白烧 CPU。</p>
     *
     * @return 剩余锁定秒数；未锁定返回 {@code 0}
     */
    public long lockedSeconds(String token, String clientIp) {
        long wait = lockedFor(LOCK_KEY_PREFIX, bucketKey(token, clientIp));
        if (wait > 0) {
            return wait;
        }
        return lockedFor(DF_LOCK_KEY_PREFIX, tokenKey(token));
    }

    /**
     * 记录一次密码失败，必要时触发锁定。
     */
    public void recordFailure(String token, String clientIp) {
        try {
            long attempts = increment(FAIL_KEY_PREFIX + bucketKey(token, clientIp), attemptWindowMinutes);
            long distributed = increment(DF_FAIL_KEY_PREFIX + tokenKey(token), distributedWindowMinutes);

            if (attempts >= maxAttempts) {
                lock(LOCK_KEY_PREFIX + bucketKey(token, clientIp), lockMinutes);
                redisTemplate.delete(FAIL_KEY_PREFIX + bucketKey(token, clientIp));
            }
            if (distributed >= distributedMaxAttempts) {
                lock(DF_LOCK_KEY_PREFIX + tokenKey(token), lockMinutes);
                redisTemplate.delete(DF_FAIL_KEY_PREFIX + tokenKey(token));
            }
            log.warn("分享密码失败审计: token={}, ip={}, 本组合失败={}/{}, 跨IP失败={}/{}",
                    maskToken(token), clientIp, attempts, maxAttempts,
                    distributed, distributedMaxAttempts);
        } catch (Exception e) {
            // fail-open：Redis 不可用时退化为「不计数」，但要留下告警
            log.error("分享密码失败计数写入失败，本次不做锁定（fail-open）: token={}, error={}",
                    maskToken(token), e.getMessage());
        }
    }

    /**
     * 密码正确：清零该 token 的失败计数。
     */
    public void resetOnSuccess(String token, String clientIp) {
        try {
            redisTemplate.delete(FAIL_KEY_PREFIX + bucketKey(token, clientIp));
            redisTemplate.delete(LOCK_KEY_PREFIX + bucketKey(token, clientIp));
            redisTemplate.delete(DF_FAIL_KEY_PREFIX + tokenKey(token));
            redisTemplate.delete(DF_LOCK_KEY_PREFIX + tokenKey(token));
        } catch (Exception e) {
            log.error("清除分享密码失败计数失败（不影响本次访问）: token={}, error={}",
                    maskToken(token), e.getMessage());
        }
    }

    /** 「token + IP」维度 */
    public String bucketKey(String token, String clientIp) {
        return tokenKey(token) + "|" + (clientIp == null || clientIp.isBlank() ? "unknown" : clientIp.trim());
    }

    /** 仅 token 维度 */
    public String tokenKey(String token) {
        return token == null ? "" : token.trim();
    }

    private long increment(String key, long windowMinutes) {
        Long value = redisTemplate.opsForValue().increment(key);
        if (value != null && value == 1L) {
            redisTemplate.expire(key, windowMinutes, TimeUnit.MINUTES);
        }
        return value == null ? 0L : value;
    }

    private void lock(String key, long minutes) {
        redisTemplate.opsForValue().set(key, String.valueOf(System.currentTimeMillis()), minutes, TimeUnit.MINUTES);
    }

    /**
     * 读取某个 key 还剩多少秒过期。
     *
     * <p>必须把 {@code null} 与所有负值统一收敛：Spring Data Redis 对「键不存在」
     * 在不同版本上返回 {@code null} / {@code -2}，对「键无过期时间」返回 {@code -1} ——
     * 任何一种都<b>不能</b>被解释成「还剩 1/-2 秒锁定期」。</p>
     */
    private long lockedFor(String prefix, String identity) {
        try {
            Long ttl = redisTemplate.getExpire(prefix + identity);
            return (ttl == null || ttl < 0) ? 0L : ttl;
        } catch (Exception e) {
            log.error("读取分享密码锁定状态失败，按未锁定处理（fail-open）: identity={}, error={}",
                    identity, e.getMessage());
            return 0L;
        }
    }

    /** 审计日志里的 token 脱敏：只保留头尾各 4 位 */
    static String maskToken(String token) {
        if (token == null || token.length() <= 8) {
            return "***";
        }
        return token.substring(0, 4) + "***" + token.substring(token.length() - 4);
    }
}
