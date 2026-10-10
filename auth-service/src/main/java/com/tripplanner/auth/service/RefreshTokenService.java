package com.tripplanner.auth.service;

import com.tripplanner.auth.config.JwtConfig;
import com.tripplanner.auth.exception.TokenException;
import com.tripplanner.common.security.TokenBlacklistKeys;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.common.util.RequestIdUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Refresh Token 管理服务（存储于 Redis，支持多设备、可撤销）。
 *
 * <p>ISSUE-026（1.38.26）重写了刷新与撤销路径，修掉三个同源缺陷：</p>
 * <ol>
 *   <li><b>不轮换</b>：{@code /api/auth/refresh} 原样回传同一个 refresh token，它既不变也
 *       不会失效 —— 截获者可在 30 天里无限换新 access token，且合法用户与攻击者共用同一张
 *       token，服务端看不出任何异常。现在每次刷新都作废旧 token、签发新 token。</li>
 *   <li><b>无重放检测</b>：旧 token 用过后只留一个"墓碑"（{@code auth:refresh:consumed:*}），
 *       二次使用即判定泄露，直接吊销该用户<b>全部</b>设备会话 —— 合法客户端只持有最新一张，
 *       会撞上墓碑的只可能是拿着过期副本的人。</li>
 *   <li><b>反查靠 {@code keys()} 全表扫描</b>：{@code findUserIdByToken} 每次刷新都要
 *       {@code KEYS refresh_token:*:device} 遍历全部用户。现在维护
 *       {@code auth:refresh:idx:{token} → userId|deviceId} 反向索引，一次 GET 定位。</li>
 * </ol>
 *
 * <p>TTL 与键名口径统一取自 {@link TokenBlacklistKeys}。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RefreshTokenService {

    private final RedisTemplate<String, Object> redisTemplate;
    private final JwtConfig jwtConfig;
    private final JsonUtils jsonUtils;

    private static final String TOKEN_PREFIX = "refresh_token:";
    private static final String DEVICE_PREFIX = "device:";

    /** 反向索引值的分隔符；deviceId 允许包含该字符，解析时按 limit=2 拆 */
    private static final String INDEX_SEPARATOR = "|";

    /**
     * 创建 Refresh Token
     */
    public String createRefreshToken(String userId, String deviceId) {
        String token = UUID.randomUUID().toString().replace("-", "");
        String key = buildKey(userId, deviceId);

        RefreshTokenData data = new RefreshTokenData(
                token,
                userId,
                deviceId,
                RequestIdUtils.getRequestId(),
                System.currentTimeMillis()
        );

        long ttlDays = jwtConfig.getRefreshTokenExpiryDays();
        redisTemplate.opsForValue().set(key, jsonUtils.toJson(data), ttlDays, TimeUnit.DAYS);
        // ISSUE-026：token →（userId, deviceId）反向索引，刷新时一次 GET 就能定位，
        // 不再 KEYS 全表扫描；TTL 与令牌本体一致，过期即自动消失
        redisTemplate.opsForValue().set(
                TokenBlacklistKeys.refreshIndexKey(token),
                indexValue(userId, deviceId),
                ttlDays,
                TimeUnit.DAYS);
        // 新签发的 token 不应存在"已消费"墓碑（UUID 碰撞概率可忽略，这里只是保险）
        redisTemplate.delete(TokenBlacklistKeys.refreshConsumedKey(token));

        // 维护用户的设备列表
        addDeviceToUser(userId, deviceId);

        log.debug("创建 Refresh Token: userId={}, deviceId={}", userId, deviceId);
        return token;
    }

    /**
     * 轮换 Refresh Token：作废旧 token、签发新 token（ISSUE-026）。
     *
     * <p>旧 token 一旦轮换出去就写入墓碑；若之后有人（截获者）再拿它来刷新，
     * 走 {@link #handleReplay} —— 判定为泄露并吊销该用户全部会话。
     * 这是 OIDC 生态的标准做法（refresh token reuse detection）：
     * 合法客户端只会持有最新那一张，撞上墓碑的只能是拿着过期副本的人。</p>
     *
     * @param token    客户端带来的 refresh token
     * @param deviceId 设备标识（可为 null，此时以索引中记录的为准）
     * @throws TokenException token 无效 / 已吊销；疑似重放时抛
     *                        {@link TokenException#refreshTokenReplayDetected()}
     */
    public RotationResult rotate(String token, String deviceId) {
        if (token == null || token.isBlank()) {
            throw TokenException.refreshTokenRevoked();
        }

        Object indexed = redisTemplate.opsForValue().get(TokenBlacklistKeys.refreshIndexKey(token));
        if (indexed != null) {
            String[] parts = String.valueOf(indexed).split("\\" + INDEX_SEPARATOR, 2);
            if (parts.length != 2) {
                log.warn("Refresh Token 索引格式异常，按无效处理");
                throw TokenException.refreshTokenRevoked();
            }
            String userId = parts[0];
            String storedDevice = parts[1];

            // 设备不一致：换设备拿着别的设备的 token 来刷新，按无效处理
            if (deviceId != null && !safeDevice(deviceId).equals(storedDevice)) {
                log.warn("Refresh Token 与设备不匹配: userId={}, storedDevice={}", userId, storedDevice);
                throw TokenException.refreshTokenRevoked();
            }

            // 与本体交叉校验，避免索引与数据不一致时凭索引就放行
            RefreshTokenData data = getRefreshTokenData(buildKey(userId, storedDevice));
            if (data == null || !token.equals(data.token())) {
                throw TokenException.refreshTokenRevoked();
            }

            consume(userId, storedDevice, token);
            String newToken = createRefreshToken(userId, storedDevice);
            log.debug("轮换 Refresh Token: userId={}, deviceId={}", userId, storedDevice);
            return new RotationResult(userId, newToken, storedDevice);
        }

        // 索引不在但墓碑在 —— 这张 token 被用过一次了，是重放
        Object consumed = redisTemplate.opsForValue().get(TokenBlacklistKeys.refreshConsumedKey(token));
        if (consumed != null) {
            return handleReplay(String.valueOf(consumed), token);
        }

        throw TokenException.refreshTokenRevoked();
    }

    /**
     * 撤销 Refresh Token（登出）
     *
     * <p>撤销同样写墓碑：登出后如果还有人拿这张 token 来刷新，会命中重放分支，
     * 进而吊销该用户全部会话 —— 用户已经明确表示"我要下线"，任何残留使用都该被当作异常。</p>
     */
    public void revokeRefreshToken(String token, String deviceId) {
        if (token == null || token.isBlank()) {
            return;
        }
        Object indexed = redisTemplate.opsForValue().get(TokenBlacklistKeys.refreshIndexKey(token));
        if (indexed != null) {
            String[] parts = String.valueOf(indexed).split("\\" + INDEX_SEPARATOR, 2);
            if (parts.length == 2) {
                consume(parts[0], parts[1], token);
                log.debug("撤销 Refresh Token: userId={}, deviceId={}", parts[0], parts[1]);
                return;
            }
        }
        // 兼容历史上"只有本体没有索引"的存量数据：按设备定位后删除
        String userId = legacyFindUserIdByToken(token, deviceId);
        if (userId != null) {
            String key = buildKey(userId, deviceId);
            redisTemplate.delete(key);
            redisTemplate.delete(TokenBlacklistKeys.refreshIndexKey(token));
            removeDeviceFromUser(userId, deviceId);
            log.debug("撤销 Refresh Token（存量数据）: userId={}, deviceId={}", userId, deviceId);
        }
    }

    /**
     * 撤销用户所有设备的 Token（修改密码、安全登出、重放检测时调用）
     *
     * <p>遍历设备集合逐个删除，同时清掉每张 token 的反向索引；比原来的
     * {@code KEYS refresh_token:{userId}:*} 安全（生产环境 KEYS 会阻塞单线程 Redis）。</p>
     */
    public void revokeAllUserTokens(String userId) {
        Set<Object> devices = redisTemplate.opsForSet().members(DEVICE_PREFIX + userId);
        if (devices != null) {
            for (Object device : devices) {
                String safe = String.valueOf(device);
                String key = TOKEN_PREFIX + userId + ":" + safe;
                RefreshTokenData data = getRefreshTokenData(key);
                if (data != null) {
                    redisTemplate.delete(TokenBlacklistKeys.refreshIndexKey(data.token()));
                }
                redisTemplate.delete(key);
            }
        }
        redisTemplate.delete(DEVICE_PREFIX + userId);
        log.info("撤销用户所有 Refresh Token: userId={}", userId);
    }

    /**
     * 延长 Token 有效期 (rememberMe)
     */
    public void extendTokenExpiry(String userId, String deviceId, int extraDays) {
        String key = buildKey(userId, deviceId);
        RefreshTokenData data = getRefreshTokenData(key);
        if (data != null) {
            long ttlDays = jwtConfig.getRefreshTokenExpiryDays() + extraDays;
            redisTemplate.expire(key, ttlDays, TimeUnit.DAYS);
            // 索引必须与本体同寿，否则会出现"本体还在、索引先没"导致无法刷新的假失效
            redisTemplate.expire(TokenBlacklistKeys.refreshIndexKey(data.token()), ttlDays, TimeUnit.DAYS);
        }
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 重放处理：吊销该用户全部会话并抛错。
     *
     * <p>这里不做"宽容一次"：既然已经出现同一张 token 被两个主体使用，
     * 最合理的假设就是它泄露了，继续让旧会话活着只会扩大损失面。</p>
     */
    private RotationResult handleReplay(String userId, String token) {
        log.warn("检测到 Refresh Token 重放，吊销该用户全部会话: userId={}", userId);
        revokeAllUserTokens(userId);
        throw TokenException.refreshTokenReplayDetected();
    }

    /**
     * 消费掉一张 token：删本体、删索引、留墓碑。
     *
     * <p>墓碑 TTL 与令牌有效期一致：重放检测窗口必须覆盖整张 token 的寿命，
     * 否则 30 天有效期的后半个月就成了"随便重放"的盲区。</p>
     */
    private void consume(String userId, String deviceId, String token) {
        redisTemplate.delete(buildKey(userId, deviceId));
        redisTemplate.delete(TokenBlacklistKeys.refreshIndexKey(token));
        redisTemplate.opsForValue().set(
                TokenBlacklistKeys.refreshConsumedKey(token),
                userId,
                jwtConfig.getRefreshTokenExpiryDays(),
                TimeUnit.DAYS);
        removeDeviceFromUser(userId, deviceId);
    }

    private String legacyFindUserIdByToken(String token, String deviceId) {
        String pattern = TOKEN_PREFIX + "*:" + safeDevice(deviceId);
        var keys = redisTemplate.keys(pattern);
        if (keys != null) {
            for (String key : keys) {
                RefreshTokenData data = getRefreshTokenData(key);
                if (data != null && token.equals(data.token())) {
                    return data.userId();
                }
            }
        }
        return null;
    }

    private String buildKey(String userId, String deviceId) {
        return TOKEN_PREFIX + userId + ":" + safeDevice(deviceId);
    }

    private String indexValue(String userId, String deviceId) {
        return userId + INDEX_SEPARATOR + safeDevice(deviceId);
    }

    private void addDeviceToUser(String userId, String deviceId) {
        String key = DEVICE_PREFIX + userId;
        redisTemplate.opsForSet().add(key, safeDevice(deviceId));
        redisTemplate.expire(key, jwtConfig.getRefreshTokenExpiryDays(), TimeUnit.DAYS);
    }

    private void removeDeviceFromUser(String userId, String deviceId) {
        String key = DEVICE_PREFIX + userId;
        redisTemplate.opsForSet().remove(key, safeDevice(deviceId));
    }

    private RefreshTokenData getRefreshTokenData(String key) {
        Object raw = redisTemplate.opsForValue().get(key);
        if (raw == null) {
            return null;
        }
        if (raw instanceof RefreshTokenData rtd) {
            return rtd;
        }
        String json = raw instanceof String s ? s : jsonUtils.toJson(raw);
        return jsonUtils.fromJson(json, RefreshTokenData.class);
    }

    private static String safeDevice(String deviceId) {
        return deviceId != null && !deviceId.isBlank() ? deviceId : "default";
    }

    /**
     * 轮换结果：用户 ID + 新签发的 refresh token（旧的那张当场作废）
     */
    public record RotationResult(
            String userId,
            String refreshToken,
            String deviceId
    ) {}

    /**
     * Refresh Token 数据结构
     */
    public record RefreshTokenData(
            String token,
            String userId,
            String deviceId,
            String requestId,
            long createdAt
    ) {}
}
