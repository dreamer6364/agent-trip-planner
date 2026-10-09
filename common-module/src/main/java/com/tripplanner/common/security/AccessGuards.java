package com.tripplanner.common.security;

import com.tripplanner.common.exception.BizException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

/**
 * 资源可见性判定的统一口径
 *
 * <p>ISSUE-009 的根因不是"某个接口忘了写 if"，而是**每个 Service 各写一遍属主校验**，
 * 于是 `TripService.getTrip` 判了"本人或公开"，`TripVersionService.getVersionHistory`
 * 却完全不判 —— 只要有一处漏写就是越权。这里把口径收敛成两个静态方法，
 * 让所有资源读写入口调用同一份实现。</p>
 *
 * <p>口径（与 {@code TripService#getTripById} 对齐）：</p>
 * <ul>
 *     <li>userId 为空（匿名）→ 一律拒绝。网关要求 {@code /api/**} 携带 JWT，
 *         公开行程走 {@code /api/trips/public} 与分享链接，不接受匿名资源访问；</li>
 *     <li>属主 → 放行；</li>
 *     <li>非属主：读操作要求资源已公开；写操作（含改写、删除、分享）无论是否公开都拒绝 ——
 *         公开只意味着可读，不意味着可写。</li>
 * </ul>
 *
 * @author TripForge Team
 * @since 1.38.9
 */
@Slf4j
public final class AccessGuards {

    private AccessGuards() {
    }

    /**
     * 读操作准入：本人，或资源已公开
     *
     * @param resourceType 资源类型名，用于异常文案（如 "行程"）
     * @param resourceId   资源 ID，用于告警日志
     * @param ownerId      资源属主 ID
     * @param isPublic     资源是否已公开
     * @param userId       当前操作者 ID
     */
    public static void requireReadable(String resourceType, String resourceId,
                                       String ownerId, boolean isPublic, String userId) {
        requireLogin(resourceType, resourceId, ownerId, userId);
        if (userId.equals(ownerId) || isPublic) {
            return;
        }
        log.warn("越权读取被拒绝: {}={}, owner={}, requester={}", resourceType, resourceId, ownerId, userId);
        throw BizException.forbidden("无权访问该" + resourceType);
    }

    /**
     * 写操作准入：必须本人（公开资源也不可被他人改写）
     */
    public static void requireOwnership(String resourceType, String resourceId, String ownerId, String userId) {
        requireLogin(resourceType, resourceId, ownerId, userId);
        if (userId.equals(ownerId)) {
            return;
        }
        log.warn("越权改写被拒绝: {}={}, owner={}, requester={}", resourceType, resourceId, ownerId, userId);
        throw BizException.forbidden("无权修改该" + resourceType);
    }

    private static void requireLogin(String resourceType, String resourceId, String ownerId, String userId) {
        if (!StringUtils.hasText(userId)) {
            log.warn("匿名访问被拒绝: {}={}, owner={}", resourceType, resourceId, ownerId);
            throw BizException.forbidden("该操作需要登录");
        }
    }
}
