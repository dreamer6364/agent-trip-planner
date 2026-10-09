package com.tripplanner.common.security;

/**
 * 资源可访问性快照
 *
 * <p>由各业务服务通过 {@link ResourceAccessProvider} 按资源 ID 查出后交给
 * {@link com.tripplanner.common.service.PermissionEvaluationService} 做属主判定。
 * common-module 本身不认识任何业务表，只认识这个抽象，
 * 从而避免"资源级校验恒放行"这类把安全判定写在通用模块里却无从取数的问题（ISSUE-006）。</p>
 *
 * @author TripForge Team
 * @since 1.38.6
 */
public final class ResourceAccess {

    private final String ownerId;
    private final boolean publicReadable;

    private ResourceAccess(String ownerId, boolean publicReadable) {
        this.ownerId = ownerId;
        this.publicReadable = publicReadable;
    }

    /**
     * @param ownerId        属主用户 ID
     * @param publicReadable 是否公开可读（公开行程允许任何人只读访问，写/删/分享仍限属主）
     */
    public static ResourceAccess of(String ownerId, boolean publicReadable) {
        return new ResourceAccess(ownerId, publicReadable);
    }

    /** 属主判定；ownerId 为空时一律不判定为属主（fail-closed） */
    public boolean isOwner(String userId) {
        return ownerId != null && !ownerId.isBlank() && ownerId.equals(userId);
    }

    /**
     * 非属主时是否允许只读访问
     *
     * <p>仅当资源被显式标记为公开时为真，且调用方还会再校验动作本身是读动作。</p>
     */
    public boolean isPublicReadable() {
        return publicReadable;
    }

    public String getOwnerId() {
        return ownerId;
    }
}
