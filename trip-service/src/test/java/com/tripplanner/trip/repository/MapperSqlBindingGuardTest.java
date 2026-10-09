package com.tripplanner.trip.repository;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import org.apache.ibatis.annotations.Mapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ISSUE-018 的回归闸门：MyBatis 是懒解析的，Mapper 里「写了方法却没有 SQL 绑定」在启动期
 * 完全静默，只在第一次被调用时抛 {@code BindingException: Invalid bound statement}。
 * 本测试在当前 module 的 repository 包里注册全部 @Mapper 接口，逐个方法断言语句已注入。
 *
 * <p>当年 ActivityRepository.insertBatch / deleteByVersionId 就是这样两个空壳方法，
 * 直到有人调用 fork 接口才爆 500。</p>
 */
class MapperSqlBindingGuardTest {

    private static final String PACKAGE = "com/tripplanner/trip/repository";
    private static final String PACKAGE_PREFIX = "com.tripplanner.trip.repository.";

    @Test
    @DisplayName("repository 包下所有 Mapper 方法都必须绑定 SQL（含 BaseMapper 继承方法之外的自定义方法）")
    void everyMapperMethodIsBound() throws Exception {
        MybatisConfiguration configuration = new MybatisConfiguration();
        List<Class<?>> mappers = discoverMappers();
        assertThat(mappers).as("至少要扫描到 repository 下的 Mapper").isNotEmpty();
        mappers.forEach(configuration::addMapper);

        List<String> unbound = new ArrayList<>();
        for (Class<?> mapper : mappers) {
            for (var method : mapper.getDeclaredMethods()) {
                if (method.isDefault()) {
                    continue;
                }
                String id = mapper.getName() + "." + method.getName();
                if (!configuration.hasStatement(id)) {
                    unbound.add(id);
                }
            }
        }

        assertThat(unbound)
                .as("未绑定 SQL 的 Mapper 方法（调用时必抛 Invalid bound statement）：%s", unbound)
                .isEmpty();
    }

    private List<Class<?>> discoverMappers() throws Exception {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        List<Class<?>> result = new ArrayList<>();
        for (URL url : Collections.list(loader.getResources(PACKAGE))) {
            File dir = new File(url.getFile());
            if (!dir.isDirectory()) {
                continue;
            }
            for (String name : Objects.requireNonNull(dir.list((d, n) -> n.endsWith(".class") && !n.contains("$")))) {
                Class<?> candidate = Class.forName(PACKAGE_PREFIX + name.substring(0, name.length() - ".class".length()));
                if (candidate.isInterface() && candidate.isAnnotationPresent(Mapper.class)) {
                    result.add(candidate);
                }
            }
        }
        return result;
    }
}
