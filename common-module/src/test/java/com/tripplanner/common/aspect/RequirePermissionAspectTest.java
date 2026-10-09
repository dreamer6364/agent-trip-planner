package com.tripplanner.common.aspect;

import com.tripplanner.common.annotation.RequirePermission;
import com.tripplanner.common.security.JwtAuthenticationToken;
import com.tripplanner.common.security.ResourceAccess;
import com.tripplanner.common.security.ResourceAccessProvider;
import com.tripplanner.common.service.PermissionEvaluationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code @RequirePermission} 切面的真实拦截验证（ISSUE-006 回归锁）
 *
 * <p>修复前全仓库没有任何切面消费该注解，这里用真实 AOP 代理把
 * 注解解析 → SpEL 取 resourceId → 权限评估 → 放行/拒绝 整条链路跑通，
 * 而不是只测切面类的内部方法。</p>
 */
class RequirePermissionAspectTest {

    private static final String OWNER = "u-owner";
    private static final String OTHER = "u-other";
    private static final String TRIP = "trip-1";

    private DemoController proxy;

    @BeforeEach
    void setUp() {
        ResourceAccessProvider provider = mock(ResourceAccessProvider.class);
        when(provider.resourceType()).thenReturn("trip");
        when(provider.findAccess(TRIP)).thenReturn(Optional.of(ResourceAccess.of(OWNER, false)));

        PermissionEvaluationService evaluationService = new PermissionEvaluationService(provider);
        AspectJProxyFactory factory = new AspectJProxyFactory(new DemoController());
        factory.addAspect(new RequirePermissionAspect(evaluationService));
        proxy = factory.getProxy();
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private JwtAuthenticationToken user(String userId) {
        return new JwtAuthenticationToken(userId, "", "", List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    @Test
    @DisplayName("TC-01 属主访问带 resourceId 的接口 → 放行并正常执行")
    void owner_shouldProceed() {
        assertThat(proxy.detail(user(OWNER), TRIP)).isEqualTo("detail:" + TRIP);
    }

    @Test
    @DisplayName("TC-02 非属主访问他人资源 → 抛 AccessDeniedException（旧实现完全不拦截）")
    void nonOwner_shouldBeDenied() {
        assertThatThrownBy(() -> proxy.detail(user(OTHER), TRIP))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("trip:read");
    }

    @Test
    @DisplayName("TC-03 匿名请求（无身份参数、SecurityContext 为空）→ 拒绝")
    void anonymous_shouldBeDenied() {
        assertThatThrownBy(() -> proxy.detail(null, TRIP))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("登录");
    }

    @Test
    @DisplayName("TC-04 未声明 resourceId 的注解只做角色级校验 → 放行")
    void roleLevelOnly_shouldProceed() {
        assertThat(proxy.create(user(OWNER))).isEqualTo("created");
    }

    @Test
    @DisplayName("TC-05 resourceId 表达式解析不出值 → 拒绝（fail-closed，而不是跳过校验）")
    void unresolvableResourceId_shouldBeDenied() {
        assertThatThrownBy(() -> proxy.brokenResourceId(user(OWNER)))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("资源标识解析失败");
    }

    @Test
    @DisplayName("TC-06 无注解方法不受影响")
    void unannotatedMethod_shouldNotBeIntercepted() {
        assertThat(proxy.open(OTHER)).isEqualTo("open");
    }

    @Test
    @DisplayName("TC-07 嵌套表达式 #request.tripId 能正确解析")
    void nestedExpression_shouldBeResolved() {
        assertThat(proxy.nested(user(OWNER), new DemoRequest(TRIP))).isEqualTo("nested:" + TRIP);

        assertThatThrownBy(() -> proxy.nested(user(OTHER), new DemoRequest(TRIP)))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    @DisplayName("TC-08 身份来自 SecurityContext 时同样生效（不依赖方法参数）")
    void securityContextIdentity_shouldBeUsed() {
        SecurityContextHolder.getContext().setAuthentication(user(OWNER));

        assertThat(proxy.detail(null, TRIP)).isEqualTo("detail:" + TRIP);

        SecurityContextHolder.getContext().setAuthentication(user(OTHER));
        assertThatThrownBy(() -> proxy.detail(null, TRIP))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    @DisplayName("TC-09 类级 @RequirePermission 对所有方法生效")
    void typeLevelAnnotation_shouldBeEnforced() {
        ResourceAccessProvider provider = mock(ResourceAccessProvider.class);
        when(provider.resourceType()).thenReturn("trip");
        when(provider.findAccess(TRIP)).thenReturn(Optional.of(ResourceAccess.of(OWNER, false)));
        AspectJProxyFactory factory = new AspectJProxyFactory(new TypeAnnotatedController());
        factory.addAspect(new RequirePermissionAspect(new PermissionEvaluationService(provider)));
        TypeAnnotatedController typeProxy = factory.getProxy();

        assertThat(typeProxy.detail(user(OWNER), TRIP)).isEqualTo("detail:" + TRIP);
        assertThatThrownBy(() -> typeProxy.detail(user(OTHER), TRIP))
                .isInstanceOf(AccessDeniedException.class);
    }

    // ---------- 被测目标 ----------

    public static class DemoController {

        @RequirePermission(value = "trip:read", resourceId = "#id")
        public String detail(JwtAuthenticationToken auth, String id) {
            return "detail:" + id;
        }

        @RequirePermission("trip:write")
        public String create(JwtAuthenticationToken auth) {
            return "created";
        }

        @RequirePermission(value = "trip:read", resourceId = "#request.tripId")
        public String nested(JwtAuthenticationToken auth, DemoRequest request) {
            return "nested:" + request.tripId();
        }

        @RequirePermission(value = "trip:read", resourceId = "#notExist")
        public String brokenResourceId(JwtAuthenticationToken auth) {
            return "should-not-reach";
        }

        public String open(String who) {
            return "open";
        }
    }

    @RequirePermission(value = "trip:read", resourceId = "#id")
    public static class TypeAnnotatedController {

        public String detail(JwtAuthenticationToken auth, String id) {
            return "detail:" + id;
        }
    }

    public record DemoRequest(String tripId) {
    }
}
