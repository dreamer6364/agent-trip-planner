package com.tripplanner.auth.service;

import com.tripplanner.auth.exception.AuthException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 登录失败计数 / 退避 / 账号临时锁定（ISSUE-024, 1.38.24）。
 *
 * <p>此前 {@link UserService#authenticate} 只做「查邮箱 + BCrypt 比对」，
 * 全仓库检索 {@code lock|attempt|fail.count|brute} 无任何鉴权侧实现 ——
 * 攻击者可以对任意邮箱无限次提交密码而不产生任何阻断信号（叠加 ISSUE-005 时连 IP 限流都没有）。</p>
 *
 * <p>两级计数，都放在 Redis：</p>
 * <ol>
 *   <li><b>邮箱 + 来源 IP</b>（{@code auth:login:fail:{email}|{ip}}）：阈值 5 次 / 15 分钟窗口，
 *       达到阈值锁定该「邮箱+IP」15 分钟。把 IP 放进 key，是为了避免
 *       "攻击者用任意 IP 就能把受害者的账号反复锁死"这种二次DoS。</li>
 *   <li><b>仅邮箱</b>（{@code auth:login:dfail:{email}}）：跨 IP 聚合计数，阈值放宽到
 *       20 次 / 30 分钟窗口（{@code distributed-max-attempts}），超过则锁定账号本身，
 *       堵住"换 IP 轮换爆破"绕过第 1 级的方式。</li>
 * </ol>
 *
 * <p>Redis 不可用时的取舍：<b>fail-open</b>（放行登录、只记 ERROR 日志）。
 * 计数是防御增益而非唯一凭据 —— 一次 Redis 抖动就把全站登录打挂的代价远大于短暂失去计数能力；
 * 网关侧的 {@code auth-service} 令牌桶（ISSUE-005 修复后已挂到 {@code /api/auth/**}）
 * 仍是第一道闸。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LoginAttemptService {

    static final String FAIL_KEY_PREFIX = "auth:login:fail:";
    static final String LOCK_KEY_PREFIX = "auth:login:lock:";
    static final String DISTRIBUTED_FAIL_KEY_PREFIX = "auth:login:dfail:";
    static final String DISTRIBUTED_LOCK_KEY_PREFIX = "auth:login:dlock:";

    private final StringRedisTemplate redisTemplate;

    /** 同一邮箱+IP 允许的连续失败次数 */
    @Value("${auth.login.max-attempts:5}")
    private int maxAttempts = 5;

    /** 达到阈值后锁定时长（分钟） */
    @Value("${auth.login.lock-minutes:15}")
    private long lockMinutes = 15L;

    /** 失败计数窗口（分钟）：窗口内没有再失败，计数自然过期清零 */
    @Value("${auth.login.attempt-window-minutes:15}")
    private long attemptWindowMinutes = 15L;

    /** 同一邮箱跨 IP 聚合允许的失败次数（防换 IP 轮换爆破） */
    @Value("${auth.login.distributed-max-attempts:20}")
    private int distributedMaxAttempts = 20;

    /** 跨 IP 聚合计数窗口（分钟） */
    @Value("${auth.login.distributed-window-minutes:30}")
    private long distributedWindowMinutes = 30L;

    /**
     * 登录前置校验：任意一个维度处于锁定中就直接失败，
     * <b>绝不走到查库 / BCrypt 比对</b>（BCrypt 是有意设计为慢的，被拿来持续攻击会白白烧 CPU）。
     *
     * @throws AuthException 429 TOO_MANY_ATTEMPTS，details 带 {@code retryAfterSeconds}
     */
    public void assertNotLocked(String email, String clientIp) {
        long wait = lockedFor(LOCK_KEY_PREFIX, bucketKey(email, clientIp));
        if (wait > 0) {
            log.warn("登录被拒：邮箱+IP 处于锁定状态，剩余 {} 秒: email={}, ip={}", wait, maskEmail(email), clientIp);
            throw AuthException.tooManyAttempts(wait);
        }
        long distributedWait = lockedFor(DISTRIBUTED_LOCK_KEY_PREFIX, accountKey(email));
        if (distributedWait > 0) {
            log.warn("登录被拒：账号跨 IP 失败过多已锁定，剩余 {} 秒: email={}", distributedWait, maskEmail(email));
            throw AuthException.tooManyAttempts(distributedWait);
        }
    }

    /**
     * 记录一次登录失败，返回本次之后的计数状态供审计日志使用。
     *
     * @return 计数结果（是否已触发锁定、当前已失败次数、剩余可尝试次数）
     */
    public FailureResult recordFailure(String email, String clientIp) {
        boolean ipLocked = false;
        boolean accountLocked = false;
        long attempts = 0;
        long distributedAttempts = 0;
        try {
            attempts = increment(FAIL_KEY_PREFIX + bucketKey(email, clientIp), attemptWindowMinutes);
            distributedAttempts = increment(DISTRIBUTED_FAIL_KEY_PREFIX + accountKey(email), distributedWindowMinutes);

            if (attempts >= maxAttempts) {
                lock(LOCK_KEY_PREFIX + bucketKey(email, clientIp), lockMinutes);
                redisTemplate.delete(FAIL_KEY_PREFIX + bucketKey(email, clientIp));
                ipLocked = true;
            }
            if (distributedAttempts >= distributedMaxAttempts) {
                lock(DISTRIBUTED_LOCK_KEY_PREFIX + accountKey(email), lockMinutes);
                redisTemplate.delete(DISTRIBUTED_FAIL_KEY_PREFIX + accountKey(email));
                accountLocked = true;
            }
            log.warn("登录失败审计: email={}, ip={}, 本组合失败={}/{}, 跨IP失败={}/{}, 锁定={}",
                    maskEmail(email), clientIp, attempts, maxAttempts,
                    distributedAttempts, distributedMaxAttempts, ipLocked || accountLocked);
        } catch (Exception e) {
            // fail-open：Redis 不可用时退化为"不计数"，但要留下告警
            log.error("登录失败计数写入失败，本次不做锁定（fail-open）: email={}, error={}",
                    maskEmail(email), e.getMessage());
        }
        return new FailureResult(attempts, distributedAttempts, ipLocked, accountLocked,
                Math.max(0, maxAttempts - attempts), remaining(lockMinutes));
    }

    /** 登录成功：清零该邮箱在本 IP 与跨 IP 两个维度的失败计数 */
    public void resetOnSuccess(String email, String clientIp) {
        try {
            redisTemplate.delete(FAIL_KEY_PREFIX + bucketKey(email, clientIp));
            redisTemplate.delete(LOCK_KEY_PREFIX + bucketKey(email, clientIp));
            redisTemplate.delete(DISTRIBUTED_FAIL_KEY_PREFIX + accountKey(email));
            redisTemplate.delete(DISTRIBUTED_LOCK_KEY_PREFIX + accountKey(email));
        } catch (Exception e) {
            log.error("清除登录失败计数失败（不影响本次登录）: email={}, error={}", maskEmail(email), e.getMessage());
        }
    }

    /** 「邮箱 + IP」维度：{@code email|ip}，邮箱已归一化 */
    public String bucketKey(String email, String clientIp) {
        return accountKey(email) + "|" + (clientIp == null || clientIp.isBlank() ? "unknown" : clientIp.trim());
    }

    /** 仅邮箱维度 */
    public String accountKey(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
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
     * <p>没有锁定 = 返回负数，调用方据此判断即可。必须把 {@code null} 与所有负值统一收敛：
     * Spring Data Redis 对"键不存在"在不同版本上返回 {@code null} / {@code -2}，
     * 对"键无过期时间"返回 {@code -1} —— 任何一种都<b>不能</b>被解释成"还剩 1/-2 秒锁定期"。
     *
     * @return 剩余秒数（>0 表示仍在锁定中），未锁定返回 -1
     */
    private long lockedFor(String prefix, String identity) {
        try {
            Long ttl = redisTemplate.getExpire(prefix + identity);
            return (ttl == null || ttl < 0) ? -1L : ttl;
        } catch (Exception e) {
            log.error("读取登录锁定状态失败，按未锁定处理（fail-open）: identity={}, error={}", identity, e.getMessage());
            return -1L;
        }
    }

    private long remaining(long minutes) {
        return minutes * 60L;
    }

    /** 审计日志里的邮箱脱敏：{@code alice@example.com} → {@code a***e@example.com} */
    static String maskEmail(String email) {
        String value = email == null ? "" : email.trim();
        int at = value.indexOf('@');
        if (at <= 0) {
            return "***";
        }
        String local = value.substring(0, at);
        String head = local.substring(0, 1);
        String tail = local.length() > 1 ? local.substring(local.length() - 1) : "";
        return head + "***" + tail + value.substring(at);
    }

    /**
     * 一次失败之后的计数快照（供审计使用）。
     *
     * @param retryAfterSeconds 已锁定时需要等待的秒数；未锁定为 0
     */
    public record FailureResult(long attempts,
                                long distributedAttempts,
                                boolean locked,
                                boolean accountLocked,
                                long remainingAttempts,
                                long retryAfterSeconds) {
    }
}
