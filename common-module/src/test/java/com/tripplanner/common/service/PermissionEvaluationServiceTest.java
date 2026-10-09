package com.tripplanner.common.service;

import com.tripplanner.common.security.JwtAuthenticationToken;
import com.tripplanner.common.security.ResourceAccess;
import com.tripplanner.common.security.ResourceAccessProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 权限评估服务的真实判定（ISSUE-006 回归锁）
 *
 * <p>修复前：角色权限集一命中就 return true，资源级分支永远走不到；
 * checkResourcePermission 恒 true、isAdmin 恒 false —— 任何用户都能删/分享他人行程。</p>
 */
class PermissionEvaluationServiceTest {

    private static final String OWNER = "u-owner";
    private static final String OTHER = "u-other";
    private static final String TRIP = "trip-1";

    private ResourceAccessProvider provider;
    private PermissionEvaluationService service;

    @BeforeEach
    void setUp() {
        provider = mock(ResourceAccessProvider.class);
        when(provider.resourceType()).thenReturn("trip");
        service = new PermissionEvaluationService(provider);
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private void givenTrip(String ownerId, boolean publicReadable) {
        when(provider.findAccess(TRIP)).thenReturn(Optional.of(ResourceAccess.of(ownerId, publicReadable)));
    }

    private void givenTripMissing() {
        when(provider.findAccess(TRIP)).thenReturn(Optional.empty());
    }

    private JwtAuthenticationToken user(String userId) {
        return new JwtAuthenticationToken(userId, "", "", List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    private JwtAuthenticationToken admin(String userId) {
        return new JwtAuthenticationToken(userId, "", "", List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
    }

    @Test
    @DisplayName("TC-01 属主对自己的行程可读可写可删可分享")
    void owner_shouldPassAllActions() {
        givenTrip(OWNER, false);

        assertThat(service.hasPermission(user(OWNER), TRIP, "trip:read")).isTrue();
        assertThat(service.hasPermission(user(OWNER), TRIP, "trip:write")).isTrue();
        assertThat(service.hasPermission(user(OWNER), TRIP, "trip:delete")).isTrue();
        assertThat(service.hasPermission(user(OWNER), TRIP, "trip:share")).isTrue();
    }

    @Test
    @DisplayName("TC-02 非属主读取他人私有行程 → 拒绝")
    void nonOwner_privateTrip_read_shouldBeDenied() {
        givenTrip(OWNER, false);

        assertThat(service.hasPermission(user(OTHER), TRIP, "trip:read")).isFalse();
    }

    @Test
    @DisplayName("TC-03 非属主删除/分享/写入他人行程 → 拒绝（ISSUE-006 核心：旧实现恒放行）")
    void nonOwner_shouldBeDeniedForDestructiveActions() {
        givenTrip(OWNER, false);

        assertThat(service.hasPermission(user(OTHER), TRIP, "trip:delete")).isFalse();
        assertThat(service.hasPermission(user(OTHER), TRIP, "trip:share")).isFalse();
        assertThat(service.hasPermission(user(OTHER), TRIP, "trip:write")).isFalse();
    }

    @Test
    @DisplayName("TC-04 公开行程允许非属主只读")
    void nonOwner_publicTrip_read_shouldBeAllowed() {
        givenTrip(OWNER, true);

        assertThat(service.hasPermission(user(OTHER), TRIP, "trip:read")).isTrue();
    }

    @Test
    @DisplayName("TC-05 公开行程仍禁止非属主写入/删除/分享")
    void nonOwner_publicTrip_writeOrDelete_shouldBeDenied() {
        givenTrip(OWNER, true);

        assertThat(service.hasPermission(user(OTHER), TRIP, "trip:write")).isFalse();
        assertThat(service.hasPermission(user(OTHER), TRIP, "trip:delete")).isFalse();
        assertThat(service.hasPermission(user(OTHER), TRIP, "trip:share")).isFalse();
    }

    @Test
    @DisplayName("TC-06 管理员可访问任意资源（无需属主查询器，也不受属主限制）")
    void admin_shouldBypassResourceCheck() {
        givenTrip(OWNER, false);
        PermissionEvaluationService withoutProvider = new PermissionEvaluationService();

        assertThat(service.hasPermission(admin("u-admin"), TRIP, "trip:delete")).isTrue();
        assertThat(withoutProvider.hasPermission(admin("u-admin"), TRIP, "trip:delete")).isTrue();
    }

    @Test
    @DisplayName("TC-07 资源不存在 → 拒绝（不因查不到而放行）")
    void missingResource_shouldBeDenied() {
        givenTripMissing();

        assertThat(service.hasPermission(user(OWNER), TRIP, "trip:read")).isFalse();
    }

    @Test
    @DisplayName("TC-08 资源类型未注册属主查询器 → 拒绝（fail-closed）")
    void unregisteredResourceType_shouldBeDenied() {
        when(provider.findAccess(anyString())).thenReturn(Optional.of(ResourceAccess.of(OWNER, false)));

        // 权限前缀是 trip，但查询器注册的是别的类型
        ResourceAccessProvider other = mock(ResourceAccessProvider.class);
        when(other.resourceType()).thenReturn("plan");
        PermissionEvaluationService svc = new PermissionEvaluationService(other);

        assertThat(svc.hasPermission(user(OWNER), TRIP, "trip:read")).isFalse();
        assertThat(svc.registeredResourceTypes()).containsExactly("plan");
    }

    @Test
    @DisplayName("TC-09 角色权限集不含的动作 → 拒绝（普通用户不能 user:delete）")
    void actionOutsideRolePermissions_shouldBeDenied() {
        givenTrip(OWNER, false);

        assertThat(service.hasPermission(user(OWNER), "user-1", "user:delete")).isFalse();
    }

    @Test
    @DisplayName("TC-10 管理员命中 admin:* 通配权限")
    void admin_shouldMatchWildcardPermission() {
        assertThat(service.hasPermission(admin("u-admin"), "user-1", "user:delete")).isTrue();
    }

    @Test
    @DisplayName("TC-11 未声明 resourceId 时只做角色级校验（如创建行程）")
    void noResourceId_shouldDoRoleCheckOnly() {
        assertThat(service.hasPermission(user(OWNER), null, "trip:write")).isTrue();
        assertThat(service.hasPermission(user(OWNER), "", "trip:write")).isTrue();
        assertThat(service.hasPermission(user(OWNER), null, "user:delete")).isFalse();
    }

    @Test
    @DisplayName("TC-12 匿名 / 空身份 → 拒绝")
    void anonymousOrBlankUser_shouldBeDenied() {
        givenTrip(OWNER, true);

        assertThat(service.hasPermission((JwtAuthenticationToken) null, TRIP, "trip:read")).isFalse();
        assertThat(service.hasPermission(new JwtAuthenticationToken("", "", "", List.of()), TRIP, "trip:read")).isFalse();
    }

    @Test
    @DisplayName("TC-13 属主查询器抛异常 → 拒绝，且异常不外泄")
    void providerFailure_shouldBeDenied() {
        when(provider.findAccess(TRIP)).thenThrow(new IllegalStateException("DB down"));

        assertThat(service.hasPermission(user(OWNER), TRIP, "trip:read")).isFalse();
    }

    @Test
    @DisplayName("TC-14 isAdmin 取自认证对象的 ROLE_ADMIN（回归锁：旧实现恒 false）")
    void isAdmin_shouldReadAuthoritiesFromSecurityContext() {
        SecurityContextHolder.getContext().setAuthentication(user(OWNER));
        assertThat(service.isAdmin(OWNER)).isFalse();

        SecurityContextHolder.getContext().setAuthentication(admin("u-admin"));
        assertThat(service.isAdmin("u-admin")).isTrue();

        SecurityContextHolder.getContext().setAuthentication(
                new AnonymousAuthenticationToken("key", "anonymousUser", List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));
        assertThat(service.isAdmin("anonymousUser")).isFalse();
    }

    @Test
    @DisplayName("TC-15 匿名认证对象（非 JwtAuthenticationToken）读取私有行程 → 拒绝")
    void anonymousAuthentication_shouldBeDenied() {
        givenTrip(OWNER, false);
        AnonymousAuthenticationToken anonymous =
                new AnonymousAuthenticationToken("key", "anonymousUser", List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS")));

        assertThat(service.hasPermission(anonymous, TRIP, "trip:read")).isFalse();
    }

    @Test
    @DisplayName("TC-17 无任何 ResourceAccessProvider 时上下文仍能启动，且资源级校验 fail-closed")
    void contextWithoutProviders_shouldStartAndFailClosed() {
        // 回归锁：List<ResourceAccessProvider> 注入在空集合时会判定依赖不满足而抛异常，
        // 会让 auth-service / plan-service 这类没有业务资源的服务起不来
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(PermissionEvaluationService.class);
            context.refresh();

            PermissionEvaluationService svc = context.getBean(PermissionEvaluationService.class);
            assertThat(svc.registeredResourceTypes()).isEmpty();
            assertThat(svc.hasPermission(user(OWNER), TRIP, "trip:read")).isFalse();
            assertThat(svc.hasPermission(user(OWNER), null, "trip:write")).isTrue();
        }
    }

    @Test
    @DisplayName("TC-16 公开行程对任何身份只读开放（与 /api/trips/public、分享链接口径一致）")
    void publicTrip_shouldBeReadableByAnyone() {
        givenTrip(OWNER, true);
        AnonymousAuthenticationToken anonymous =
                new AnonymousAuthenticationToken("key", "anonymousUser", List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS")));

        assertThat(service.hasPermission(anonymous, TRIP, "trip:read")).isTrue();
        assertThat(service.hasPermission(anonymous, TRIP, "trip:write")).isFalse();
    }
}
