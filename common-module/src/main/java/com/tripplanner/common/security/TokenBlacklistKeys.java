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
     * 用户级「令牌代次」键前缀（ISSUE-028）。
     *
     * <p>jti 黑名单只能吊销<b>已知</b>的令牌：登出时那张就在手上，改密时却无从得知
     * 攻击者手里那张的 jti —— 服务端只签发过，没记过。于是改密码这个"最后的补救手段"
     * 对已泄露的 access token 完全无效，它能一直用到自然过期。</p>
     *
     * <p>补法是在用户维度放一个单调递增的代次号：签发时代次写进令牌，校验时和 Redis 里的
     * 当前代次比对，落后即失效。改密 / 「退出所有设备」只需自增一次，该用户在所有设备上
     * 已签发的令牌立即全部作废，不需要知道任何一张 jti。</p>
     */
    public static final String USER_TOKEN_VERSION_PREFIX = "auth:user:token-ver:";

    /** 令牌里承载代次的声明名 */
    public static final String TOKEN_VERSION_CLAIM = "tver";

    /** 代次初始值：Redis 里没有记录（新用户 / 键过期）时视为第 0 代 */
    public static final long INITIAL_TOKEN_VERSION = 0L;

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

    /** 用户 → 令牌代次键 */
    public static String userTokenVersionKey(String userId) {
        return USER_TOKEN_VERSION_PREFIX + userId;
    }

    /**
     * 取令牌里的代次号；缺声明 / 类型不对一律按初始代次处理。
     *
     * <p>签发端一定写 {@code tver}，因此"读不到"只有两种来源：本系统升级前签发的旧令牌，
     * 或压根不是本系统签的。按 0 处理意味着「只要该用户改过密码，这批旧令牌立即作废」，
     * 正是升级时想要的效果。</p>
     */
    public static long versionOf(Jwt jwt) {
        if (jwt == null) {
            return INITIAL_TOKEN_VERSION;
        }
        Object raw = jwt.getClaim(TOKEN_VERSION_CLAIM);
        if (raw instanceof Number n) {
            return n.longValue();
        }
        if (raw instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return INITIAL_TOKEN_VERSION;
            }
        }
        return INITIAL_TOKEN_VERSION;
    }

    /**
     * 令牌代次是否已落后于当前代次（改过密码 / 触发过"退出所有设备"）。
     *
     * <p>只判"落后"不判"超前"：Redis 里的代次号被误删时值会回到 0，若把超前也判为失效，
     * 一次数据丢失就会让全体用户永久登不进 —— 那是把可用性事故升级成安全事故。
     * 落后才失效，超前（数据回退）最多退回"改密前"的状态，与 fail-open 口径一致。</p>
     */
    public static boolean isStale(long tokenVersion, long currentVersion) {
        return tokenVersion < currentVersion;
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
