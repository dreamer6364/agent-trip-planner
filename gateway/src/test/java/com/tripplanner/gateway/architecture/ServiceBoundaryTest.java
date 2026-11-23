package com.tripplanner.gateway.architecture;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.nio.file.Paths;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * 微服务边界守卫（P2-13）。
 *
 * <p>放在 gateway 模块是因为它在 Reactor 中最后执行测试，此时其它模块的
 * target/classes 已经编译完成，ArchUnit 可以直接导入字节码做依赖校验。</p>
 */
class ServiceBoundaryTest {

    private static JavaClasses classesOf(String module) {
        Path dir = Paths.get("..", module, "target", "classes");
        if (!java.nio.file.Files.isDirectory(dir)) {
            throw new AssertionError("未找到模块编译产物：" + dir.toAbsolutePath());
        }
        return new ClassFileImporter().importPath(dir);
    }

    @Test
    @DisplayName("trip-service 不得依赖 plan-service")
    void tripService_shouldNotDependOnPlanService() {
        noClasses().that().resideInAPackage("com.tripplanner.trip..")
                .should().dependOnClassesThat().resideInAPackage("com.tripplanner.plan..")
                .check(classesOf("trip-service"));
    }

    @Test
    @DisplayName("plan-service 不得直接依赖 trip-service")
    void planService_shouldNotDependOnTripService() {
        noClasses().that().resideInAPackage("com.tripplanner.plan..")
                .should().dependOnClassesThat().resideInAPackage("com.tripplanner.trip..")
                .check(classesOf("plan-service"));
    }

    @Test
    @DisplayName("gateway 不得依赖任何业务服务内部包")
    void gateway_shouldNotDependOnBusinessServices() {
        JavaClasses gateway = classesOf("gateway");
        for (String pkg : new String[]{"com.tripplanner.trip..", "com.tripplanner.plan..",
                "com.tripplanner.auth..", "com.tripplanner.notification..",
                "com.tripplanner.worker.."}) {
            noClasses().that().resideInAPackage("com.tripplanner.gateway..")
                    .should().dependOnClassesThat().resideInAPackage(pkg)
                    .check(gateway);
        }
    }

    @Test
    @DisplayName("notification-service 与 planning-worker 不得反向依赖业务服务")
    void workers_shouldNotDependOnBusinessServices() {
        noClasses().that().resideInAPackage("com.tripplanner.notification..")
                .should().dependOnClassesThat().resideInAPackage("com.tripplanner.plan..")
                .andShould().dependOnClassesThat().resideInAPackage("com.tripplanner.trip..")
                .check(classesOf("notification-service"));

        noClasses().that().resideInAPackage("com.tripplanner.worker..")
                .should().dependOnClassesThat().resideInAPackage("com.tripplanner.plan..")
                .andShould().dependOnClassesThat().resideInAPackage("com.tripplanner.trip..")
                .check(classesOf("planning-worker"));
    }
}
