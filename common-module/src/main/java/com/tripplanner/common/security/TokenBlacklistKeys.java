package com.tripplanner.common.security;

import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Duration;
import java.time.Instant;

/**
 * Access Token 吊销（黑名单）与 Refresh Token 轮换所共用的 Redis 键与 TTL 约定。
 *
 * <p>ISSUE-026（1.38.26）：access token 一经签发，在 exp 之前对所有接收端都有效 ——
 * 用户点"登出"只删了 refresh token，截获者手里的 access token 仍能全权限用满 15 分钟。
 * 无状态 JWT 想提前失效，只能让接收端每次校验时查一次"吊销名单"，
 * 而名单的键名 / TTL 口径三个服务（auth-service 签发、gateway 校验、notification WS 校验）
 * <b>必须完全一致</b>，否则会出现"这边登出、那边照收"，所以放在 common-module 里。</p>
 *
 * <h3>为什么 TTL = 令牌剩余有效期</h3>
 * <p>黑名单只需覆盖"令牌本来还能活多久"：过期之后 JWT 自身的时间戳校验就会拒绝它，
 * 再留一份名单纯属内存浪费。因此写入时按 {@code exp - now} 设置 TTL，到点自动消失，
 * 不需要任何清理任务。</p>
 */
public final class TokenBlacklistKeys {

    /** Access Token 吊销名单键前缀（按 jti 维度） */
    public static final String JTI_PREFIX = "auth:jti:blacklist:";

    /** Refresh Token 反向索引：token → userId（ISSUE-026 之前靠 {@code keys()} 全表扫描反查） */
    public static final String REFRESH_INDEX_PREFIX = "auth:refresh:idx:";

    /** Refresh Token 已消费标记：轮换后旧 token 留一个墓碑，用于重放检测 */
    public static final String REFRESH_CONSUMED_PREFIX = "auth:refresh:consumed:";

    /**
     * 时钟偏移补偿：名单至少要比令牌多活这么久。
     * 校验器（含 gateway）默认允许 60s clock skew，若名单先于令牌失效，
     * 会出现"登出后最后 1 分钟又被放行"的窗口。
     */
    public static final long CLOCK_SKEW_BUFFER_SECONDS = 120L;

    /**
     * 名单最短存活时间兜底：仅用于 exp 缺失（签发端强制 exp，理论上不会出现）的情形。
     * 正常路径的 TTL 必然 ≥ {@link #CLOCK_SKEW_BUFFER_SECONDS}，用不到这个值。
     */
    public static final long MIN_TTL_SECONDS = 60L;

    private TokenBlacklistKeys() {
    }

    /** jti → 黑名单键 */
    public static String jtiKey(String jti) {
        return JTI_PREFIX + jti;
    }

    /** refresh token → 反向索引键 */
    public static String refreshIndexKey(String refreshToken) {
        return REFRESH_INDEX_PREFIX + refreshToken;
    }

    /** refresh token → 已消费墓碑键 */
    public static String refreshConsumedKey(String refreshToken) {
        return REFRESH_CONSUMED_PREFIX + refreshToken;
    }

    /**
     * 计算黑名单条目的 TTL：令牌剩余有效期 + 时钟偏移补偿。
     *
     * @param expiresAt 令牌 exp；为 null 时（签发端强制 exp，理论上不会发生）按最短 TTL 处理
     * @param now       当前时刻
     * @return 建议 TTL；令牌已过期返回 {@link Duration#ZERO}，调用方应跳过写入
     */
    public static Duration ttlFor(Instant expiresAt, Instant now) {
        if (expiresAt == null) {
            return Duration.ofSeconds(MIN_TTL_SECONDS);
        }
        long remaining = expiresAt.getEpochSecond() - now.getEpochSecond();
        if (remaining <= 0) {
            return Duration.ZERO;
        }
        return Duration.ofSeconds(Math.max(remaining + CLOCK_SKEW_BUFFER_SECONDS, MIN_TTL_SECONDS));
    }

    /**
     * 取令牌 jti（签发端每次都写 {@code jti}，缺失说明不是本系统签的）。
     *
     * @return jti；缺失或为空白返回 null，调用方按"无需吊销"处理
     */
    public static String jtiOf(Jwt jwt) {
        if (jwt == null) {
            return null;
        }
        Object raw = jwt.getClaim("jti");
        if (!(raw instanceof String jti) || jti.isBlank()) {
            return null;
        }
        return jti;
    }
}
