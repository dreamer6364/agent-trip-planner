package com.tripplanner.common.security;

import java.util.Optional;

/**
 * 资源属主查询 SPI
 *
 * <p>业务服务实现并注册为 Spring Bean 后，{@code @RequirePermission} 的资源级校验才具备取数能力。
 * 未注册任何实现时，资源级校验一律拒绝（fail-closed），绝不因"查不到提供者"而放行。</p>
 *
 * <pre>
 * &#064;Component
 * public class TripAccessProvider implements ResourceAccessProvider {
 *     public String resourceType() { return "trip"; }              // 对应权限串 trip:read 的前缀
 *     public Optional&lt;ResourceAccess&gt; findAccess(String id) { ... } // 查不到返回 empty
 * }
 * </pre>
 *
 * @author TripForge Team
 * @since 1.38.6
 */
public interface ResourceAccessProvider {

    /**
     * 支持的资源类型，取自权限串 {@code resource:action} 的前缀，如 {@code "trip"}
     */
    String resourceType();

    /**
     * 查询资源的可访问性
     *
     * @param resourceId 资源 ID
     * @return 资源存在时返回快照；不存在或 ID 非法时返回 {@link Optional#empty()}
     */
    Optional<ResourceAccess> findAccess(String resourceId);
}
