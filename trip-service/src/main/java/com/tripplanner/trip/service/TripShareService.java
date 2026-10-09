package com.tripplanner.trip.service;

import com.tripplanner.common.exception.BizException;
import com.tripplanner.common.util.JsonUtils;
import com.tripplanner.trip.dto.request.ShareTripRequest;
import com.tripplanner.trip.dto.response.ShareResponse;
import com.tripplanner.trip.entity.Trip;
import com.tripplanner.trip.repository.TripRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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

        trip.setIsPublic(true);
        trip.setShareToken(shareToken);
        trip.setViewCount(0);

        // 存储分享配置 (JSON 扩展字段) — 允许 null 值，勿用 Map.of
        // ISSUE-019：expiresAt 显式序列化为 ISO 字符串，不依赖 ObjectMapper 是否注册
        // JavaTimeModule / 是否关闭 WRITE_DATES_AS_TIMESTAMPS；访问侧只认字符串格式。
        // TODO(ISSUE-019 follow-up)：密码目前明文存于 preferences，建议改用 BCrypt 存储后
        //      再用 matches() 比较 —— 当前实现只保证「比较过程」恒定时间，不保证「存储」安全。
        Map<String, Object> shareConfig = new java.util.LinkedHashMap<>();
        shareConfig.put("password", request.getPassword());
        shareConfig.put("allowExport", request.getAllowExport());
        shareConfig.put("shareTitle", request.getShareTitle());
        shareConfig.put("shareDescription", request.getShareDescription());
        shareConfig.put("expiresAt", expiresAt != null ? expiresAt.toString() : null);
        shareConfig.put("createdAt", LocalDateTime.now().toString());
        trip.setPreferences(mergeShareConfig(trip.getPreferences(), shareConfig));

        tripRepository.updateById(trip);

        String baseUrl = "https://tripplanner.example.com"; // 实际应从配置读取
        String shareUrl = baseUrl + "/shared/" + shareToken;

        log.info("生成分享链接: tripId={}, shareToken={}", tripId, shareToken);

        return ShareResponse.builder()
                .shareToken(shareToken)
                .shareUrl(shareUrl)
                .isPublic(true)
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

        trip.setIsPublic(false);
        trip.setShareToken(null);
        tripRepository.updateById(trip);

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

        if (!Boolean.TRUE.equals(trip.getIsPublic()) || trip.getShareToken() == null) {
            throw BizException.notFound("该行程未分享");
        }

        String baseUrl = "https://tripplanner.example.com";
        return ShareResponse.builder()
                .shareToken(trip.getShareToken())
                .shareUrl(baseUrl + "/shared/" + trip.getShareToken())
                .isPublic(true)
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
     *   <li>行程不存在 / 未公开 / 已软删除 → 404；</li>
     *   <li>过期时间已过（含解析失败，fail-closed）→ 404；</li>
     *   <li>设了密码而未提供或不正确 → 401（恒定时间比较）。</li>
     * </ol></p>
     *
     * @param password 访问者提供的分享密码，未设置密码的链接传 null 即可
     */
    public Trip validateShareAccess(String token, String password) {
        Trip trip = tripRepository.findByShareToken(token);
        if (trip == null || !Boolean.TRUE.equals(trip.getIsPublic()) || isDeleted(trip)) {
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
            if (password == null || !constantTimeEquals(storedPassword, password)) {
                log.info("分享链接密码校验失败: tripId={}", trip.getId());
                throw BizException.unauthorized("分享链接需要密码或密码不正确");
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

    private String mergeShareConfig(String existingPrefs, Map<String, Object> shareConfig) {
        Map<String, Object> prefs = jsonUtils.fromJson(existingPrefs, Map.class);
        if (prefs == null) {
            prefs = new java.util.LinkedHashMap<>();
        }
        prefs.put("shareConfig", shareConfig);
        return jsonUtils.toJson(prefs);
    }
}