package com.tripplanner.gateway.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.health.HealthContributor;
import org.springframework.boot.actuate.health.HealthContributorRegistry;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.reactive.server.WebTestClientBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ISSUE-058 守卫：{@link ActuatorSecurityTest} 不得再依赖"出 JVM"的东西。
 *
 * <p>那个类验证的是 actuator 的权限语义，但原实现让请求真的去探 Redis、真的往下游转发，
 * 而 {@code WebTestClient} 默认只给 5 秒，于是全仓负载一高就红 —— 连续两次全仓失败的
 * 都是它。本守卫做三件事：</p>
 * <ol>
 *   <li>把那个类声明的属性（反射读取，不写第二份）套到真实上下文上，断言 health 端点里
 *       只剩本地组件，没有 Redis / 磁盘 / SSL / 服务发现；</li>
 *   <li>断言那两条逃逸路径各自都有对应的开关（future 若新增外部指示器，第 1 条会先红）；</li>
 *   <li>断言"去掉真实依赖"没有把被测语义一起删掉：替身组件与显式超时都还在，
 *       且超时确实比 WebTestClient 默认的 5 秒宽。</li>
 * </ol>
 *
 * <p>全部用反射读取，是为了让 {@code git checkout HEAD -- ActuatorSecurityTest.java} 之后
 * 本类仍能编译 —— 否则只能得到"编译失败"，列不出变红的清单。</p>
 */
@SpringBootTest
@AutoConfigureWebTestClient
@DisplayName("ISSUE-058 守卫：actuator 用例与外部依赖解耦")
class ActuatorHealthIsolationTest {

    /** 会去探真实依赖的指示器：本上下文里一个都不许有 */
    private static final Set<String> EXTERNAL_INDICATORS = Set.of(
            "redis", "diskSpace", "ssl", "ping", "refreshScope",
            "discoveryComposite", "reactiveDiscoveryClients");

    /** 必须存在的两条"截断外溢"开关 */
    private static final List<String> REQUIRED_PROPERTY_KEYS = List.of(
            "management.health.defaults.enabled",
            "spring.cloud.gateway.httpclient.connect-timeout");

    /** WebTestClient 的默认超时，@AutoConfigureWebTestClient 只管注入不管放宽 */
    private static final Duration WEB_TEST_CLIENT_DEFAULT_TIMEOUT = Duration.ofSeconds(5);

    @Autowired
    private WebTestClient client;

    @Autowired
    private HealthContributorRegistry registry;

    @DynamicPropertySource
    static void inheritIsolation(DynamicPropertyRegistry target) {
        for (String declared : declaredProperties()) {
            int at = declared.indexOf('=');
            if (at < 0) {
                continue;
            }
            String key = declared.substring(0, at);
            String value = declared.substring(at + 1);
            target.add(key, () -> value);
        }
    }

    @Test
    @DisplayName("TC-01 隔离生效：health 注册表里不得出现任何会探真实依赖的指示器")
    void healthRegistryHasNoExternalIndicator() {
        List<String> names = new ArrayList<>();
        registry.forEach(entry -> names.add(entry.getName()));

        assertThat(names)
                .as("health 端点又在探测真实依赖了 —— 这些指示器会让 /actuator/health "
                        + "等连接超时才返回，5 秒的 WebTestClient 默认超时下必然偶发失败")
                .doesNotContainAnyElementsOf(EXTERNAL_INDICATORS);
    }

    @Test
    @DisplayName("TC-02 两条逃逸路径都有对应开关：health 探测 + 下游转发，缺一条就会漏一条")
    void bothEscapePathsAreDeclared() {
        List<String> keys = Arrays.stream(declaredProperties())
                .map(declared -> declared.substring(0, Math.max(declared.indexOf('='), 0)))
                .collect(Collectors.toList());

        assertThat(keys)
                .as("ActuatorSecurityTest 必须显式截断这两条会跑出 JVM 的路径")
                .containsAll(REQUIRED_PROPERTY_KEYS);
        assertThat(keys.stream().filter(k -> k.startsWith("management.health.")).count())
                .as("health 指示器开关不能为空：只关掉一半等于没关")
                .isPositive();
    }

    @Test
    @DisplayName("TC-03 去掉真实依赖后被测语义还在：替身组件 + 比默认 5 秒更宽的显式超时")
    void permissionSemanticsSurviveIsolation() {
        Class<?> nested = nestedTestConfiguration();

        assertThat(declaredBeanReturnTypes(nested))
                .as("替身 health 组件被删了 —— 关掉真实指示器后，when_authorized 就再也测不出东西")
                .anyMatch(type -> HealthContributor.class.isAssignableFrom(type));
        assertThat(declaredBeanReturnTypes(nested))
                .as("显式放宽超时的 Builder 定制器被删了：测试又只能吃 5 秒默认值")
                .anyMatch(WebTestClientBuilderCustomizer.class::isAssignableFrom);

        Field timeout = fieldOrNull("RESPONSE_TIMEOUT");
        assertThat(timeout)
                .as("RESPONSE_TIMEOUT 常量不见了（显式超时是防御性措施，不能悄悄退回默认值）")
                .isNotNull();
        assertThat(durationOf(timeout))
                .as("显式超时必须比 WebTestClient 默认的 5 秒宽，否则等于没放宽")
                .isGreaterThan(WEB_TEST_CLIENT_DEFAULT_TIMEOUT);
    }

    @Test
    @DisplayName("TC-04 隔离之后 health 端点必须快速返回，且匿名响应里不得带组件明细")
    void healthRespondsLocallyAndHidesDetails() {
        long started = System.nanoTime();
        EntityExchangeResult<byte[]> result = client.get().uri("/actuator/health").exchange()
                .expectBody().returnResult();
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(elapsedMs)
                .as("health 请求耗时 %d ms：又在等外部依赖的连接超时了", elapsedMs)
                .isLessThan(2000L);

        String body = new String(result.getResponseBodyContent(), StandardCharsets.UTF_8);
        assertThat(body).doesNotContain("components");
    }

    // ---------- 反射读取 ActuatorSecurityTest 的声明 ----------

    private static String[] declaredProperties() {
        SpringBootTest annotation = ActuatorSecurityTest.class.getAnnotation(SpringBootTest.class);
        return annotation == null ? new String[0] : annotation.properties();
    }

    private static Class<?> nestedTestConfiguration() {
        return Arrays.stream(ActuatorSecurityTest.class.getDeclaredClasses())
                .filter(type -> type.isAnnotationPresent(TestConfiguration.class))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "ActuatorSecurityTest 里没有 @TestConfiguration 内嵌类：替身组件与显式超时都靠它"));
    }

    private static List<Class<?>> declaredBeanReturnTypes(Class<?> nested) {
        List<Class<?>> types = new ArrayList<>();
        for (Method method : nested.getDeclaredMethods()) {
            if (method.isAnnotationPresent(Bean.class)) {
                types.add(method.getReturnType());
            }
        }
        return types;
    }

    private static Field fieldOrNull(String name) {
        try {
            return ActuatorSecurityTest.class.getDeclaredField(name);
        } catch (NoSuchFieldException absent) {
            return null;
        }
    }

    private static Duration durationOf(Field field) {
        try {
            return (Duration) field.get(null);
        } catch (IllegalAccessException unreachable) {
            throw new AssertionError("读不到 " + field.getName() + "：" + unreachable.getMessage());
        }
    }
}
