package com.tripplanner.common.aspect;

import com.tripplanner.common.annotation.RequirePermission;
import com.tripplanner.common.security.JwtAuthenticationToken;
import com.tripplanner.common.service.PermissionEvaluationService;
import com.tripplanner.common.util.SpelUtils;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.Signature;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.aop.support.AopUtils;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/**
 * {@code @RequirePermission} 的消费切面
 *
 * <p>ISSUE-006 的根因：全仓库没有任何切面消费这个注解，
 * 它只是"看起来有鉴权"的装饰——注解里的 resourceId SpEL 从未解析，任何登录用户都能访问他人资源。
 * 本切面把它接上真实的权限评估，并且全程 fail-closed：</p>
 * <ul>
 *     <li>取不到 {@link JwtAuthenticationToken}（匿名 / 身份头不可信）→ 拒绝；</li>
 *     <li>声明了 resourceId 但 SpEL 解析不出值 → 拒绝，而不是"跳过资源校验"；</li>
 *     <li>权限评估不通过 → 拒绝，抛 {@link AccessDeniedException}，由全局异常处理器转 403。</li>
 * </ul>
 *
 * <p>注册方式：位于 {@code com.tripplanner.common} 包，各服务 {@code scanBasePackages = "com.tripplanner"}
 * 会自动装载，trip-service / plan-service / auth-service / notification-service 一视同仁。</p>
 *
 * @author TripForge Team
 * @since 1.38.6
 */
@Slf4j
@Aspect
@Component
public class RequirePermissionAspect {

    private static final ParameterNameDiscoverer PARAMETER_NAME_DISCOVERER = new DefaultParameterNameDiscoverer();

    private final PermissionEvaluationService permissionService;

    public RequirePermissionAspect(PermissionEvaluationService permissionService) {
        this.permissionService = permissionService;
    }

    /**
     * 方法级注解：{@code @RequirePermission("trip:read")}
     */
    @Around("@annotation(requirePermission)")
    public Object enforceMethodLevel(ProceedingJoinPoint joinPoint, RequirePermission requirePermission) throws Throwable {
        return enforce(joinPoint, requirePermission);
    }

    /**
     * 类级注解：{@code @RequirePermission} 标在类上时，对该类所有方法生效
     *
     * <p>方法自身也标了注解时交给 {@link #enforceMethodLevel} 处理，避免重复校验。</p>
     */
    @Around("@within(requirePermission)")
    public Object enforceTypeLevel(ProceedingJoinPoint joinPoint, RequirePermission requirePermission) throws Throwable {
        Method method = currentMethod(joinPoint);
        if (method != null && AnnotatedElementUtils.hasAnnotation(method, RequirePermission.class)) {
            return joinPoint.proceed();
        }
        return enforce(joinPoint, requirePermission);
    }

    private Object enforce(ProceedingJoinPoint joinPoint, RequirePermission requirePermission) throws Throwable {
        String permission = requirePermission.value();

        JwtAuthenticationToken authentication = resolveAuthentication(joinPoint.getArgs());
        if (authentication == null) {
            log.warn("拒绝匿名访问: method={}, permission={}", joinPoint.getSignature().toShortString(), permission);
            throw new AccessDeniedException("该操作需要登录");
        }

        String resourceId = resolveResourceId(joinPoint, requirePermission);
        if (StringUtils.hasText(requirePermission.resourceId()) && resourceId == null) {
            log.warn("resourceId 解析失败，按拒绝处理: method={}, expression={}",
                    joinPoint.getSignature().toShortString(), requirePermission.resourceId());
            throw new AccessDeniedException("资源标识解析失败，无法校验访问权限");
        }

        if (!permissionService.hasPermission(authentication, resourceId, permission)) {
            log.info("权限校验不通过: userId={}, permission={}, resourceId={}, method={}",
                    authentication.getUserId(), permission, resourceId, joinPoint.getSignature().toShortString());
            throw new AccessDeniedException("无权执行 " + permission + " 操作");
        }

        return joinPoint.proceed();
    }

    /**
     * 优先取 SecurityContext 中的身份，其次取方法参数里的 {@link JwtAuthenticationToken}
     * （控制器普遍用 {@code @AuthenticationPrincipal} 注入，异步/单元测试场景下也能取到）。
     */
    private JwtAuthenticationToken resolveAuthentication(Object[] args) {
        Authentication contextAuth = SecurityContextHolder.getContext().getAuthentication();
        if (contextAuth instanceof JwtAuthenticationToken token && token.isAuthenticated()) {
            return token;
        }
        if (args != null) {
            for (Object arg : args) {
                if (arg instanceof JwtAuthenticationToken token && token.isAuthenticated()) {
                    return token;
                }
            }
        }
        return null;
    }

    /**
     * 解析 resourceId 表达式，如 {@code #id}、{@code #request.tripId}
     *
     * @return 解析结果；解析不出值时返回 null（由调用方按 fail-closed 拒绝）
     */
    private String resolveResourceId(ProceedingJoinPoint joinPoint, RequirePermission requirePermission) {
        String expression = requirePermission.resourceId();
        if (!StringUtils.hasText(expression)) {
            return null;
        }

        Method method = currentMethod(joinPoint);
        Object[] args = joinPoint.getArgs();
        String[] names = parameterNames(joinPoint, method);

        Map<String, Object> variables = new HashMap<>();
        if (names != null) {
            for (int i = 0; i < names.length && i < args.length; i++) {
                variables.put(names[i], args[i]);
            }
        }

        try {
            Object value = SpelUtils.parse(expression, null, variables);
            return value == null ? null : value.toString();
        } catch (Exception e) {
            log.warn("resourceId SpEL 解析异常: expression={}, method={}", expression, method, e);
            return null;
        }
    }

    private String[] parameterNames(ProceedingJoinPoint joinPoint, Method method) {
        if (method != null) {
            String[] discovered = PARAMETER_NAME_DISCOVERER.getParameterNames(method);
            if (discovered != null) {
                return discovered;
            }
        }
        Signature signature = joinPoint.getSignature();
        return signature instanceof MethodSignature methodSignature ? methodSignature.getParameterNames() : null;
    }

    /**
     * 取目标类的真实方法：CGLIB 代理下 {@code MethodSignature#getMethod()} 可能指向代理类，
     * 参数名元数据会取不到，这里回退到目标类的最具体方法。
     */
    private Method currentMethod(ProceedingJoinPoint joinPoint) {
        Signature signature = joinPoint.getSignature();
        if (!(signature instanceof MethodSignature methodSignature)) {
            return null;
        }
        Object target = joinPoint.getTarget();
        return target != null
                ? AopUtils.getMostSpecificMethod(methodSignature.getMethod(), target.getClass())
                : methodSignature.getMethod();
    }
}
