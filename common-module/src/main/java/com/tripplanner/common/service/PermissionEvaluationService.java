package com.tripplanner.common.service;

import com.tripplanner.common.security.JwtAuthenticationToken;
import com.tripplanner.common.security.ResourceAccess;
import com.tripplanner.common.security.ResourceAccessProvider;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 资源级权限评估服务
 * 支持 trip:read, trip:write, trip:delete, trip:share
 * 供所有微服务共用
 *
 * <p>ISSUE-006 之前本类是"纸糊的权限体系"：角色权限集一命中就直接 {@code return true}，
 * 资源级分支永远走不到；而即便走到，{@code checkResourcePermission} 也是 {@code return true}、
 * {@code isAdmin} 恒 {@code false}。结果是任何登录用户对任何资源都拥有删除/分享权限，
 * ADMIN 角色则永不生效。</p>
 *
 * <p>现在改为三段式判定，且全程 fail-closed：</p>
 * <ol>
 *     <li>角色权限：动作必须在角色权限集内（管理员含 {@code admin:*} 通配）；</li>
 *     <li>管理员：角色权限通过后直接放行，无需资源级校验；</li>
 *     <li>资源级：declared 了 resourceId 就必须查属主；属主匹配才放行，
 *         非属主仅允许"已公开资源 + 读动作"，查不到资源/查不到提供者一律拒绝。</li>
 * </ol>
 *
 * @author TripForge Team
 * @since 1.0.0
 */
@Slf4j
@Service
public class PermissionEvaluationService {

    /** 网关通过 X-User-Roles 透传、由 {@code GatewayHeaderAuthFilter} 加前缀后得到的角色权限 */
    public static final String ADMIN_AUTHORITY = "ROLE_ADMIN";

    // 角色权限映射
    private static final Set<String> ADMIN_PERMISSIONS = Set.of(
            "trip:read", "trip:write", "trip:delete", "trip:share",
            "user:read", "user:write", "user:delete",
            "admin:*"
    );

    /**
     * 普通用户权限基线
     *
     * <p>这里保留 trip:delete / trip:share 是刻意的：删除与分享自己的行程是正常功能，
     * 真正的问题从来不是"角色能不能做"，而是"是不是在做自己的资源"。
     * 旧实现的缺陷在于角色命中后立即放行、资源级校验被短路，
     * 现在这两项只有在资源属主匹配时才会真正生效。</p>
     */
    private static final Set<String> USER_PERMISSIONS = Set.of(
            "trip:read", "trip:write", "trip:delete", "trip:share"
    );

    /** 允许对公开资源执行的只读动作 */
    private static final Set<String> READ_ACTIONS = Set.of("read", "get", "view", "export");

    /** 按资源类型索引的属主查询器 */
    private final Map<String, ResourceAccessProvider> providers;

    /**
     * 无参构造：不注册任何属主查询器（单元测试或无业务资源的场景，如 auth-service）。
     * 此时资源级校验一律拒绝，不会退化成放行。
     */
    public PermissionEvaluationService() {
        this(List.of());
    }

    /**
     * Spring 装配入口
     *
     * <p>用 {@link ObjectProvider} 而不是 {@code List<ResourceAccessProvider>}：
     * 后者在"一个实现都没有"时会被判定为依赖不满足而直接抛异常，
     * 导致 auth-service / plan-service 这类没有业务资源的服务无法启动。
     * 这里取不到实现就是空集合，资源级校验随即进入 fail-closed。</p>
     */
    @Autowired
    public PermissionEvaluationService(ObjectProvider<ResourceAccessProvider> providerProvider) {
        this(providerProvider == null ? List.of() : providerProvider.orderedStream().toList());
    }

    private PermissionEvaluationService(List<ResourceAccessProvider> providers) {
        Map<String, ResourceAccessProvider> index = new HashMap<>();
        if (providers == null) {
            providers = List.of();
        }
        for (ResourceAccessProvider provider : providers) {
            index.put(provider.resourceType(), provider);
        }
        this.providers = index;
        if (this.providers.isEmpty()) {
            log.warn("未注册任何 ResourceAccessProvider：@RequirePermission 的资源级校验将一律拒绝（fail-closed）");
        } else {
            log.info("资源权限属主查询器已注册: {}", this.providers.keySet());
        }
    }

    /**
     * 判断用户是否有权限（角色信息从当前 SecurityContext 推断）
     *
     * @param userId     用户 ID
     * @param resourceId 资源 ID (可为 null，表示仅做角色级校验)
     * @param permission 权限字符串，如 "trip:write"
     * @return 是否有权限
     */
    public boolean hasPermission(String userId, String resourceId, String permission) {
        return hasPermission(userId, isAdmin(userId), resourceId, permission);
    }

    /**
     * 判断认证主体是否有权限
     *
     * <p>管理员身份直接取自认证对象的权限集合（网关透传的 {@code ROLE_ADMIN}），
     * 不再依赖任何恒返回 false 的桩实现。</p>
     */
    public boolean hasPermission(Authentication authentication, String resourceId, String permission) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return false;
        }
        String userId = resolveUserId(authentication);
        if (!StringUtils.hasText(userId)) {
            return false;
        }
        return hasPermission(userId, hasAdminAuthority(authentication), resourceId, permission);
    }

    /**
     * 权限判定主流程
     *
     * @param userId     用户 ID
     * @param isAdmin    是否管理员
     * @param resourceId 资源 ID，为空表示仅角色级校验
     * @param permission 权限字符串
     */
    public boolean hasPermission(String userId, boolean isAdmin, String resourceId, String permission) {
        if (!StringUtils.hasText(userId) || !StringUtils.hasText(permission)) {
            return false;
        }

        // 1. 角色权限检查（含 admin:* 通配）
        Set<String> permissions = isAdmin ? ADMIN_PERMISSIONS : USER_PERMISSIONS;
        if (!matches(permissions, permission)) {
            log.debug("角色权限不足: userId={}, isAdmin={}, permission={}", userId, isAdmin, permission);
            return false;
        }

        // 2. 管理员免资源级校验
        if (isAdmin) {
            return true;
        }

        // 3. 未声明资源 ID 时，角色级放行即为通过（如"创建行程"这类无主资源动作）
        if (!StringUtils.hasText(resourceId)) {
            return true;
        }

        // 4. 资源级校验：属主匹配 / 公开只读
        return checkResourcePermission(userId, resourceId, permission);
    }

    /**
     * 资源级权限检查
     *
     * <p>查不到属主查询器、查不到资源、属主不匹配 —— 三种情况一律拒绝，不存在"暂时放行"分支。</p>
     */
    boolean checkResourcePermission(String userId, String resourceId, String permission) {
        String type = resourceTypeOf(permission);
        ResourceAccessProvider provider = providers.get(type);
        if (provider == null) {
            log.warn("资源类型无属主查询器，拒绝: type={}, resourceId={}, permission={}", type, resourceId, permission);
            return false;
        }

        ResourceAccess access;
        try {
            access = provider.findAccess(resourceId).orElse(null);
        } catch (Exception e) {
            log.error("查询资源属主失败，按拒绝处理: type={}, resourceId={}", type, resourceId, e);
            return false;
        }
        if (access == null) {
            log.info("资源不存在，拒绝: type={}, resourceId={}, permission={}", type, resourceId, permission);
            return false;
        }

        if (access.isOwner(userId)) {
            return true;
        }
        if (access.isPublicReadable() && isReadAction(permission)) {
            log.debug("公开资源只读放行: userId={}, resourceId={}, permission={}", userId, resourceId, permission);
            return true;
        }

        log.info("资源属主不匹配，拒绝: userId={}, resourceId={}, permission={}", userId, resourceId, permission);
        return false;
    }

    /**
     * 管理员判定：以认证对象中的 {@code ROLE_ADMIN} 为准
     *
     * <p>网关从 JWT 的 roles 声明取出角色写入 X-User-Roles，
     * {@code GatewayHeaderAuthFilter} 加 {@code ROLE_} 前缀后放入权限集合，
     * 因此这里读到的就是真实角色，不再是硬编码的 false。</p>
     */
    boolean isAdmin(String userId) {
        return hasAdminAuthority(SecurityContextHolder.getContext().getAuthentication());
    }

    private boolean hasAdminAuthority(Authentication authentication) {
        if (authentication == null || authentication.getAuthorities() == null) {
            return false;
        }
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            if (ADMIN_AUTHORITY.equals(authority.getAuthority())) {
                return true;
            }
        }
        return false;
    }

    private String resolveUserId(Authentication authentication) {
        if (authentication instanceof JwtAuthenticationToken jwt) {
            return jwt.getUserId();
        }
        Object principal = authentication.getPrincipal();
        if (principal instanceof JwtAuthenticationToken jwt) {
            return jwt.getUserId();
        }
        return authentication.getName();
    }

    /** 权限串 {@code resource:action} → 资源类型 {@code resource} */
    private String resourceTypeOf(String permission) {
        int colon = permission.indexOf(':');
        return colon > 0 ? permission.substring(0, colon) : permission;
    }

    /** 是否为只读动作 */
    private boolean isReadAction(String permission) {
        int colon = permission.indexOf(':');
        String action = colon >= 0 && colon + 1 < permission.length() ? permission.substring(colon + 1) : "";
        return READ_ACTIONS.contains(action);
    }

    /**
     * 权限匹配：精确命中，或命中 {@code prefix*} 形式的通配
     */
    private boolean matches(Set<String> granted, String permission) {
        if (granted.contains(permission)) {
            return true;
        }
        for (String p : granted) {
            if (p.endsWith("*") && permission.startsWith(p.substring(0, p.length() - 1))) {
                return true;
            }
        }
        return false;
    }

    /** 已注册的资源类型（供测试与运维自检） */
    public Set<String> registeredResourceTypes() {
        return Set.copyOf(providers.keySet());
    }

    /** 供测试/手工装配直接构造带查询器的实例 */
    public PermissionEvaluationService(ResourceAccessProvider... providers) {
        this(providers == null ? List.<ResourceAccessProvider>of() : List.of(providers));
    }
}
