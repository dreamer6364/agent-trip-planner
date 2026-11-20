package com.tripplanner.trip.service;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.tripplanner.common.exception.BizException;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.dto.request.ShareTripRequest;
import com.tripplanner.trip.dto.response.ShareResponse;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.repository.TripRepository;
import com.tripplanner.trip.util.SharePasswordPolicy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

/**
 * 行程分享服务
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class TripShareService {

    private final TripRepository tripRepository;
    private final JsonUtils jsonUtils;

    /**
     * 分享密码暴力尝试计数（ISSUE-059）。可为空（单测直接 new 本类时），
     * 为空时退化为「不做尝试次数限制」，不影响功能正确性。
     */
    private final SharePasswordAttemptService attemptService;

    private final PasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    @Value("${share.base-url:http://localhost:8086}")
    private String shareBaseUrl = "http://localhost:8086";

    /**
     * 生成分享链接
     */
    public ShareResponse createShare(String userId, String tripId, ShareTripRequest request) {
        Trip trip = tripRepository.selectById(tripId);
        if (trip == null) {
            throw BizException.notFound("行程", tripId);
        }

        if (!trip.getUserId().equals(userId)) {
            throw BizException.forbidden("无权分享该行程");
        }

        // 生成分享 token
        String shareToken = generateShareToken();
        if (request.getExpireDays() != null && request.getExpireDays() <= 0) {
            throw BizException.validationError("expireDays 必须为正整数", null);
        }
        LocalDateTime expiresAt = request.getExpireDays() != null
                ? LocalDateTime.now().plusDays(request.getExpireDays())
                : null;

        // 密码保护的链接必须是私有的：公开列表/按 ID 访问不能绕过密码。
        // 未设密码时 isPublic 才由调用方决定；isPublic=false 表示「仅持链接者可访问」。
        String rawPassword = request.getPassword();
        boolean hasPassword = rawPassword != null && !rawPassword.isBlank();
        // ISSUE-059：分享链接免登录可达，密码是这条链路上唯一的凭据 ——
        // 「有啥用啥」的弱密码等于没有密码。这里按 SharePasswordPolicy 校验强度，
        // 只作用于新建分享：存量链接里已有的弱密码仍然可以正常访问。
        SharePasswordPolicy.validate(rawPassword);
        boolean publicShare = !hasPassword && !Boolean.FALSE.equals(request.getIsPublic());

        trip.setIsPublic(publicShare);
        trip.setShareToken(shareToken);
        trip.setViewCount(0);

        // 存储分享配置 (JSON 扩展字段) — 允许 null 值，勿用 Map.of
        // ISSUE-019：expiresAt 显式序列化为 ISO 字符串，不依赖 ObjectMapper 是否注册
        // JavaTimeModule / 是否关闭 WRITE_DATES_AS_TIMESTAMPS；访问侧只认字符串格式。
        // 密码只存 BCrypt 哈希，禁止把明文写进 preferences / 响应 / 导出。
        Map<String, Object> shareConfig = new java.util.LinkedHashMap<>();
        shareConfig.put("password", hasPassword ? passwordEncoder.encode(rawPassword) : null);
        shareConfig.put("allowExport", request.getAllowExport() == null ? true : request.getAllowExport());
        shareConfig.put("shareTitle", request.getShareTitle());
        shareConfig.put("shareDescription", request.getShareDescription());
        shareConfig.put("expiresAt", expiresAt != null ? expiresAt.toString() : null);
        shareConfig.put("createdAt", LocalDateTime.now().toString());
        trip.setPreferences(mergeShareConfig(trip.getPreferences(), shareConfig));

        tripRepository.updateById(trip);

        String shareUrl = buildShareUrl(shareToken);

        log.info("生成分享链接: tripId={}, shareToken={}, public={}, passwordProtected={}",
                tripId, shareToken, publicShare, hasPassword);

        return ShareResponse.builder()
                .shareToken(shareToken)
                .shareUrl(shareUrl)
                .isPublic(publicShare)
                .expiresAt(expiresAt != null ? expiresAt.toString() : null)
                .viewCount(0)
                .build();
    }

    /**
     * 撤销分享
     */
    public void revokeShare(String userId, String tripId) {
        Trip trip = tripRepository.selectById(tripId);
        if (trip == null) {
            throw BizException.notFound("行程", tripId);
        }

        if (!trip.getUserId().equals(userId)) {
            throw BizException.forbidden("无权操作该行程");
        }

        // updateById 默认跳过 null 字段，share_token 永远清不掉；这里必须显式 SET NULL，
        // 否则 findByShareToken 不再要求 is_public 后，撤销过的链接仍能访问。
        tripRepository.update(null, new UpdateWrapper<Trip>()
                .eq("id", tripId)
                .set("is_public", false)
                .set("share_token", null)
                .set("preferences", removeShareConfig(trip.getPreferences())));

        log.info("撤销分享: tripId={}", tripId);
    }

    /**
     * 获取分享信息
     */
    public ShareResponse getShareInfo(String userId, String tripId) {
        Trip trip = tripRepository.selectById(tripId);
        if (trip == null) {
            throw BizException.notFound("行程", tripId);
        }

        if (!trip.getUserId().equals(userId)) {
            throw BizException.forbidden("无权查看该行程");
        }

        if (trip.getShareToken() == null || trip.getShareToken().isBlank()) {
            throw BizException.notFound("该行程未分享");
        }

        return ShareResponse.builder()
                .shareToken(trip.getShareToken())
                .shareUrl(buildShareUrl(trip.getShareToken()))
                .isPublic(Boolean.TRUE.equals(trip.getIsPublic()) && !isPasswordProtected(trip))
                .expiresAt(getExpiresAt(trip))
                .viewCount(trip.getViewCount())
                .build();
    }

    /**
     * 验证分享访问 (公开访问时调用)
     *
     * <p>ISSUE-019：本方法此前全仓无人调用 —— 真正的分享访问入口
     * {@code TripService#getByShareToken} 只校验 {@code isPublic}，过期时间与访问密码
     * 在写入端存了、读的一面却从不校验，链接一经生成永久可访问、密码形同虚设。
     * 现在由 {@code TripService#getByShareToken} 统一走这里。</p>
     *
     * <p>判定口径：
     * <ol>
     *   <li>token 不存在 / 行程已软删除 → 404；</li>
     *   <li>过期时间已过（含解析失败，fail-closed）→ 404；</li>
     *   <li>失败次数过多（ISSUE-059）→ 429；</li>
     *   <li>设了密码而未提供或不正确 → 401（BCrypt 校验，兼容旧明文并自动升级）。</li>
     * </ol></p>
     *
     * <p>这里只认 shareToken，不要求 isPublic：isPublic 只决定「是否出现在公开列表 /
     * 是否能按 ID 访问」。密码分享必须 isPublic=false，否则按 ID 就能绕过密码。</p>
     *
     * @param password 访问者提供的分享密码，未设置密码的链接传 null 即可
     */
    public Trip validateShareAccess(String token, String password) {
        return validateShareAccess(token, password, null);
    }

    /**
     * 带客户端 IP 的分享访问校验（ISSUE-059）。
     *
     * <p>多一个 IP 维度是为了给「猜密码」计数分桶：同一 token+IP 连续失败到阈值后锁定，
     * 同时按 token 跨 IP 聚合计数，堵住换 IP 轮换爆破。</p>
     *
     * @param clientIp 访问者来源 IP（网关解析后透传），可为 null
     */
    public Trip validateShareAccess(String token, String password, String clientIp) {
        if (token == null || token.isBlank()) {
            throw BizException.notFound("分享链接无效或已过期");
        }
        Trip trip = tripRepository.findByShareToken(token);
        if (trip == null || trip.getShareToken() == null || isDeleted(trip)) {
            throw BizException.notFound("分享链接无效或已过期");
        }

        // 检查过期时间
        if (isExpired(trip)) {
            log.info("分享链接已过期: tripId={}", trip.getId());
            throw BizException.notFound("分享链接已过期");
        }

        // 检查密码
        String storedPassword = getSharePassword(trip);
        if (storedPassword != null && !storedPassword.isEmpty()) {
            // 锁定检查必须发生在 BCrypt 比对之前：BCrypt 是有意设计为慢的，
            // 被拿来持续爆破会白白烧 CPU。
            long locked = attemptService == null ? 0L : attemptService.lockedSeconds(token, clientIp);
            if (locked > 0) {
                log.warn("分享链接密码尝试被锁定: tripId={}, 剩余 {} 秒", trip.getId(), locked);
                throw BizException.rateLimited("密码尝试次数过多，请 " + Math.max(1, locked / 60) + " 分钟后再试");
            }
            if (password == null || !passwordMatches(storedPassword, password, trip)) {
                if (attemptService != null) {
                    attemptService.recordFailure(token, clientIp);
                }
                log.info("分享链接密码校验失败: tripId={}", trip.getId());
                throw BizException.unauthorized("分享链接需要密码或密码不正确");
            }
            if (attemptService != null) {
                attemptService.resetOnSuccess(token, clientIp);
            }
        }

        return trip;
    }

    /** 软删除 / 归档的行程不应再通过分享链接访问 */
    private static boolean isDeleted(Trip trip) {
        String status = trip.getStatus();
        return status != null && ("deleted".equalsIgnoreCase(status) || "archived".equalsIgnoreCase(status));
    }

    /**
     * 恒定时间字符串比较，避免通过响应时间侧信道逐字节猜密码
     * （{@code String#equals} 在首个不同字节即返回，是可测量的）。
     */
    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 校验分享密码。新数据只存 BCrypt；旧数据可能是明文，命中后原地升级为 BCrypt。
     */
    private boolean passwordMatches(String storedPassword, String rawPassword, Trip trip) {
        if (isBcryptHash(storedPassword)) {
            return passwordEncoder.matches(rawPassword, storedPassword);
        }
        boolean matched = constantTimeEquals(storedPassword, rawPassword);
        if (matched) {
            upgradeLegacyPassword(trip, rawPassword);
        }
        return matched;
    }

    private static boolean isBcryptHash(String password) {
        return password.startsWith("$2a$") || password.startsWith("$2b$") || password.startsWith("$2y$");
    }

    private void upgradeLegacyPassword(Trip trip, String rawPassword) {
        Map<String, Object> shareConfig = shareConfigOf(trip);
        if (shareConfig == null) {
            return;
        }
        shareConfig.put("password", passwordEncoder.encode(rawPassword));
        trip.setPreferences(mergeShareConfig(trip.getPreferences(), shareConfig));
        tripRepository.updateById(trip);
        log.info("分享密码已从明文升级为 BCrypt: tripId={}", trip.getId());
    }

    /**
     * 取分享配置；preferences 为 null / 非 JSON / 非对象时返回 null 而不是静默吞异常。
     *
     * <p>ISSUE-019：原来的写法 {@code prefs.get("shareConfig")} 在 preferences 为 null 时必 NPE，
     * 而 NPE 被 {@code catch (Exception ignored)} 吞掉 —— 表现就是『过期时间永远读不到』。</p>
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> shareConfigOf(Trip trip) {
        String preferences = trip.getPreferences();
        if (preferences == null || preferences.isBlank()) {
            return null;
        }
        try {
            Map<String, Object> prefs = jsonUtils.fromJson(preferences, Map.class);
            if (prefs == null) {
                return null;
            }
            Object cfg = prefs.get("shareConfig");
            return cfg instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
        } catch (Exception e) {
            log.warn("解析分享配置失败，按『无分享配置』处理: tripId={}, error={}", trip.getId(), e.getMessage());
            return null;
        }
    }

    private String rawExpiresAt(Trip trip) {
        Map<String, Object> shareConfig = shareConfigOf(trip);
        if (shareConfig == null) {
            return null;
        }
        Object raw = shareConfig.get("expiresAt");
        return raw == null ? null : String.valueOf(raw);
    }

    /**
     * 是否已过期。
     *
     * <p>expireDays 未设置（值为 null/空）表示永久有效。
     * 解析失败一律按<b>已过期</b>处理（fail-closed）：本 issue 的病灶正是『过期从不生效』，
     * 宁可误杀一批格式异常的老链接，也不能继续放行。</p>
     */
    private boolean isExpired(Trip trip) {
        String raw = rawExpiresAt(trip);
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            return LocalDateTime.parse(raw.trim()).isBefore(LocalDateTime.now());
        } catch (Exception e) {
            log.warn("分享过期时间无法解析，按已过期处理: tripId={}, raw={}, error={}",
                    trip.getId(), raw, e.getMessage());
            return true;
        }
    }

    private String getSharePassword(Trip trip) {
        Map<String, Object> shareConfig = shareConfigOf(trip);
        if (shareConfig == null) {
            return null;
        }
        Object pwd = shareConfig.get("password");
        return pwd == null ? null : String.valueOf(pwd);
    }

    /**
     * 是否设了访问密码。
     *
     * <p>用于兜住修复前创建的存量数据：旧版 createShare 把所有分享都写成
     * {@code isPublic=true}，这些带密码的行程仍会被公开列表/按 ID 读到。
     * 读写两侧都要把「有密码」视为不可公开访问，直到存量数据被回填。</p>
     */
    public boolean isPasswordProtected(Trip trip) {
        String password = getSharePassword(trip);
        return password != null && !password.isBlank();
    }

    private String generateShareToken() {
        // URL-safe base64, 32 字符
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(UUID.randomUUID().toString().getBytes())
                .substring(0, 32);
    }

    /**
     * 对外展示用的过期时间（原始字符串）。ISSUE-019：preferences 为 null 时不再靠吞异常兜底。
     */
    private String getExpiresAt(Trip trip) {
        return rawExpiresAt(trip);
    }

    private String buildShareUrl(String shareToken) {
        String base = shareBaseUrl == null || shareBaseUrl.isBlank()
                ? "http://localhost:8086"
                : shareBaseUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/s/" + shareToken;
    }

    private String mergeShareConfig(String existingPrefs, Map<String, Object> shareConfig) {
        Map<String, Object> prefs = jsonUtils.fromJson(existingPrefs, Map.class);
        if (prefs == null) {
            prefs = new java.util.LinkedHashMap<>();
        }
        prefs.put("shareConfig", shareConfig);
        return jsonUtils.toJson(prefs);
    }

    /**
     * 撤销分享时一并清掉 shareConfig，避免密码哈希/过期配置在库里长期残留。
     */
    private String removeShareConfig(String existingPrefs) {
        if (existingPrefs == null || existingPrefs.isBlank()) {
            return existingPrefs;
        }
        try {
            Map<String, Object> prefs = jsonUtils.fromJson(existingPrefs, Map.class);
            if (prefs == null) {
                return existingPrefs;
            }
            prefs.remove("shareConfig");
            return jsonUtils.toJson(prefs);
        } catch (Exception e) {
            log.warn("清理分享配置失败，保留原 preferences: error={}", e.getMessage());
            return existingPrefs;
        }
    }
}