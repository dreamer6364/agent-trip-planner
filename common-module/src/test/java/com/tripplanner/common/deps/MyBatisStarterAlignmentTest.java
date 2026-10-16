package com.tripplanner.common.deps;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import org.springframework.core.SpringVersion;
import org.springframework.boot.SpringBootVersion;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MyBatis 与 Spring Framework 版本线对齐闸门（ISSUE-059）
 *
 * <p>缺陷本体：ISSUE-039 把 Boot 3.1.5 → 3.5.16 时只对齐了 Spring 三件套
 * （Framework / Security / Kafka），漏掉了 MyBatis 这条线 —— 依赖仍然是
 * {@code mybatis-plus-boot-starter}。这个构件名<b>不带 {@code spring-boot3} 前缀，
 * 是 Spring Boot 2 线的产物</b>，它传递依赖 {@code mybatis-spring 2.1.2}。</p>
 *
 * <p>后果不是编译期报错，而是<b>只有打包后的 jar 能复现</b>的上下文刷新崩溃：</p>
 *
 * <pre>
 * BeanDefinitionStoreException: Invalid bean definition with name 'userPreferenceRepository'
 *   ... Invalid value type for attribute 'factoryBeanObjectType': java.lang.String
 * </pre>
 *
 * <p>Spring Framework 6.2 起 {@code AbstractAutowireCapableBeanFactory#getTypeForFactoryBean}
 * 对 {@code factoryBeanObjectType} 只接受 {@code Class} / {@code ResolvableType}，
 * 而 mybatis-spring 3.0.4 之前的 {@code ClassPathMapperScanner} 写进去的是接口名的 String。
 * 单测跑不到这条路径（不加载完整 Web 上下文），于是"全仓绿 + 起不来"长期共存。</p>
 *
 * <p>本测试做三层校验：构件名（父 POM 与各模块 POM）、版本集中管理、
 * 以及<b>运行期真实生效的 mybatis-spring 版本是否满足 Spring Framework 大版本的要求</b>。
 * 第三层是关键：它把"Boot 升级"与"MyBatis 要不要跟着动"绑成一条因果，
 * 下次再升 Framework 大版本时会自己红，而不是等到打包后启动才发现。</p>
 */
class MyBatisStarterAlignmentTest {

    /** 仓库根：含 <artifactId>trip-planner-parent</artifactId> 的目录 */
    private static final Path ROOT = locateRepoRoot();

    private static final String MYBATIS_PLUS_GROUP = "com.baomidou";

    /** Boot 2 线的构件名：传递依赖 mybatis-spring 2.1.x，在 Spring 6.2 下必崩 */
    private static final String BOOT2_STARTER = "mybatis-plus-boot-starter";

    /** Boot 3 线必须用的构件名 */
    private static final String BOOT3_STARTER = "mybatis-plus-spring-boot3-starter";

    /** Spring Framework 6.2 起要求 mybatis-spring >= 3.0.4 */
    private static final String FRAMEWORK_LINE_62 = "6.2";
    private static final String MIN_MYBATIS_SPRING_FOR_62 = "3.0.4";

    private static final Pattern MODULE = Pattern.compile("<module>\\s*([^<]+?)\\s*</module>");
    private static final Pattern PROPERTY = Pattern.compile("<([A-Za-z0-9._-]+)>\\s*([^<]*?)\\s*</\\1>");
    private static final Pattern DEPENDENCY_BLOCK =
            Pattern.compile("<dependency>\\s*(.*?)\\s*</dependency>", Pattern.DOTALL);
    private static final Pattern GROUP_ID = Pattern.compile("<groupId>\\s*([^<]+?)\\s*</groupId>", Pattern.DOTALL);
    private static final Pattern ARTIFACT_ID = Pattern.compile("<artifactId>\\s*([^<]+?)\\s*</artifactId>", Pattern.DOTALL);
    private static final Pattern VERSION = Pattern.compile("<version>\\s*([^<]+?)\\s*</version>", Pattern.DOTALL);

    // ==========================================================
    // 闸门 1：父 POM 的 MyBatis-Plus 构件必须是 Boot 3 专用名
    // ==========================================================

    @Test
    @DisplayName("父 POM 的 MyBatis-Plus 依赖必须是 " + BOOT3_STARTER + "（不得再用 Boot 2 线的 " + BOOT2_STARTER + "）")
    void parentPomMustUseBoot3Starter() {
        String parent = read(ROOT.resolve("pom.xml"));

        // 只在 <artifactId> 标签上匹配：解释"为什么不能用它"的 XML 注释里同样会出现这个名字
        assertThat(countArtifactTag(parent, BOOT2_STARTER))
                .as("父 POM 里出现了 %s —— 它是 Spring Boot 2 线的产物，会带进 mybatis-spring 2.1.x，"
                        + "在 Boot 3.5 / Framework 6.2 下让上下文刷新直接抛 BeanDefinitionStoreException（ISSUE-059）",
                        BOOT2_STARTER)
                .isZero();

        assertThat(countArtifactTag(parent, BOOT3_STARTER))
                .as("父 POM 的 dependencyManagement 必须声明 %s，否则各模块解析不到正确构件", BOOT3_STARTER)
                .isGreaterThanOrEqualTo(1);
    }

    // ==========================================================
    // 闸门 2：各业务模块不得再引用 Boot 2 线构件
    // ==========================================================

    @Test
    @DisplayName("各模块 POM 不得引用 Boot 2 线的 " + BOOT2_STARTER)
    void modulePomsMustNotUseBoot2Starter() {
        List<String> offenders = new ArrayList<>();
        for (String module : modules()) {
            Path pom = ROOT.resolve(module).resolve("pom.xml");
            assertThat(Files.exists(pom)).as("模块 %s 缺少 pom.xml", module).isTrue();
            String text = read(pom);
            if (countArtifactTag(text, BOOT2_STARTER) > 0) {
                offenders.add(module);
            }
        }
        assertThat(offenders)
                .as("这些模块仍在引用 Boot 2 线的 mybatis-plus-boot-starter；"
                        + "编译期没有任何提示，只有打成 jar 启动时才炸（ISSUE-059）")
                .isEmpty();
    }

    // ==========================================================
    // 闸门 3：MyBatis-Plus 版本只允许在父 POM 里集中声明
    // ==========================================================

    @Test
    @DisplayName("模块 POM 不得给 MyBatis-Plus 写死字面版本（只允许引用父 POM 的属性）")
    void modulePomsMustNotPinMybatisPlusVersion() {
        List<String> offenders = new ArrayList<>();
        for (String module : modules()) {
            String pom = read(ROOT.resolve(module).resolve("pom.xml"));
            for (String[] dep : dependenciesOf(pom)) {
                String version = dep[2];
                // 允许 ${mybatis-plus.version} 这类属性引用（common-module 以 optional 方式依赖，
                // 需要显式写版本）；禁止的是写死的字面版本 —— 那才是"升级时漏掉某个模块"的成因
                if (MYBATIS_PLUS_GROUP.equals(dep[0]) && version != null && !version.startsWith("${")) {
                    offenders.add(module + " → " + dep[1] + ":" + version);
                }
            }
        }
        assertThat(offenders)
                .as("写死字面版本时，大版本升级必然漏掉某一个模块 —— 本次缺陷正是这么来的")
                .isEmpty();
    }

    // ==========================================================
    // 闸门 4：运行期真实生效的 mybatis-spring 必须满足 Framework 大版本的要求
    // ==========================================================

    @Test
    @DisplayName("运行期 mybatis-spring 必须满足当前 Spring Framework 的要求（6.2 → >= "
            + MIN_MYBATIS_SPRING_FOR_62 + "）")
    void runtimeMybatisSpringMustMatchFrameworkLine() {
        String framework = SpringVersion.getVersion();
        String mybatisSpring = mybatisSpringVersion();

        assertThat(framework).as("读不到 Spring Framework 版本").isNotNull();
        assertThat(mybatisSpring)
                .as("classpath 上没有 mybatis-spring —— 依赖声明可能被改成了别的构件名")
                .isNotNull();

        if (framework.startsWith(FRAMEWORK_LINE_62 + ".")) {
            assertThat(compareVersion(mybatisSpring, MIN_MYBATIS_SPRING_FOR_62))
                    .as("Spring Framework %s 要求 mybatis-spring >= %s，但 classpath 上是 %s。"
                            + "旧版会把 factoryBeanObjectType 写成 String，"
                            + "上下文刷新时抛 BeanDefinitionStoreException（ISSUE-059）",
                            framework, MIN_MYBATIS_SPRING_FOR_62, mybatisSpring)
                    .isGreaterThanOrEqualTo(0);
        }
    }

    // ==========================================================
    // 闸门 5：BOM 管辖的构件，模块 POM 里不得再写死字面版本
    // ==========================================================

    @Test
    @DisplayName("模块 POM 不得给 spring-boot-dependencies BOM 管辖的构件写死字面版本")
    void modulePomsMustNotPinBomManagedArtifactsLiterally() {
        Set<String> managed = bomManagedArtifacts();
        Assumptions.assumeTrue(!managed.isEmpty(),
                "本地仓库里没有 spring-boot-dependencies 的发布 pom，跳过本闸门（不误报）");

        List<String> offenders = new ArrayList<>();
        for (String module : modules()) {
            String pom = read(ROOT.resolve(module).resolve("pom.xml"));
            for (String[] dep : dependenciesOf(pom)) {
                String version = dep[2];
                if (version == null || version.startsWith("${")) {
                    continue;   // 引用属性是允许的写法
                }
                if (managed.contains(dep[1])) {
                    offenders.add(module + " → " + dep[0] + ":" + dep[1] + ":" + version);
                }
            }
        }
        assertThat(offenders)
                .as("这些构件由 spring-boot-dependencies BOM 管辖，写死版本等于把自己从 BOM 保护里摘出来；"
                        + "失效方式往往不是版本冲突报错，而是运行时缺一个类（ISSUE-059 里 httpclient5 "
                        + "写死 5.3.1，Boot 3.5 要的 TlsSocketStrategy 是 5.4 才引入的）")
                .isEmpty();
    }

    // ==========================================================
    // 工具方法
    // ==========================================================

    /**
     * 本地仓库里 spring-boot-dependencies 的 pom 所声明的构件名集合。
     * 读不到（离线仓库、自定义 localRepository）时返回空集，由调用方跳过 ——
     * 守卫宁可少跑一次，也不要在陌生环境里制造假红。
     */
    private static Set<String> bomManagedArtifacts() {
        String version = SpringBootVersion.getVersion();
        if (version == null) {
            return Set.of();
        }
        Path pom = Paths.get(System.getProperty("user.home"), ".m2", "repository",
                "org", "springframework", "boot", "spring-boot-dependencies", version,
                "spring-boot-dependencies-" + version + ".pom");
        if (!Files.isRegularFile(pom)) {
            return Set.of();
        }
        Set<String> ids = new HashSet<>();
        Matcher m = ARTIFACT_ID.matcher(read(pom));
        while (m.find()) {
            ids.add(m.group(1));
        }
        return ids;
    }

    /**
     * 只数 &lt;artifactId&gt;xxx&lt;/artifactId&gt; 标签，不数裸文本 ——
     * 解释"为什么不能用 Boot 2 构件"的注释里必然会写出那个名字。
     */
    private static int countArtifactTag(String pom, String artifactId) {
        Matcher m = Pattern.compile("<artifactId>\\s*" + Pattern.quote(artifactId) + "\\s*</artifactId>").matcher(pom);
        int n = 0;
        while (m.find()) {
            n++;
        }
        return n;
    }

    /** 从 classpath 上真实的 mybatis-spring jar 文件名里取版本（不读 pom，避免解析与生效不一致） */
    private static String mybatisSpringVersion() {
        try {
            Class<?> clazz = Class.forName("org.mybatis.spring.SqlSessionFactoryBean");
            CodeSource source = clazz.getProtectionDomain().getCodeSource();
            if (source == null) {
                return null;
            }
            URI location = source.getLocation().toURI();
            String jarName = Paths.get(location).getFileName().toString();
            Matcher m = Pattern.compile("mybatis-spring-(.+?)(?:\\.jar)?$").matcher(jarName);
            return m.find() ? m.group(1) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 解析 pom 里所有 <dependency>，返回 [groupId, artifactId, version(可空)] */
    private static List<String[]> dependenciesOf(String pom) {
        List<String[]> deps = new ArrayList<>();
        Matcher m = DEPENDENCY_BLOCK.matcher(pom);
        while (m.find()) {
            String block = m.group(1);
            Matcher g = GROUP_ID.matcher(block);
            String groupId = g.find() ? g.group(1) : null;
            Matcher a = ARTIFACT_ID.matcher(block);
            String artifactId = a.find() ? a.group(1) : null;
            Matcher v = VERSION.matcher(block);
            String version = v.find() ? v.group(1) : null;
            deps.add(new String[]{groupId, artifactId, version});
        }
        return deps;
    }

    private static List<String> modules() {
        String parent = read(ROOT.resolve("pom.xml"));
        List<String> result = new ArrayList<>();
        Matcher m = MODULE.matcher(parent);
        while (m.find()) {
            result.add(m.group(1));
        }
        assertThat(result).isNotEmpty();
        return result;
    }

    /** 纯数字逐段比较，忽略 -SNAPSHOT / .RELEASE 等限定符；a >= b 返回 >= 0 */
    private static int compareVersion(String a, String b) {
        String[] left = a.split("[.\\-+]");
        String[] right = b.split("[.\\-+]");
        int len = Math.max(left.length, right.length);
        for (int i = 0; i < len; i++) {
            int lv = i < left.length ? parseOrZero(left[i]) : 0;
            int rv = i < right.length ? parseOrZero(right[i]) : 0;
            if (lv != rv) {
                return lv - rv;
            }
        }
        return 0;
    }

    private static int parseOrZero(String s) {
        try {
            return Integer.parseInt(s.trim().toLowerCase(Locale.ROOT).replaceAll("[^0-9]", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8).replaceAll("(?s)<!--.*?-->", "");
        } catch (Exception e) {
            throw new IllegalStateException("读取 " + file + " 失败", e);
        }
    }

    private static Path locateRepoRoot() {
        Path cursor = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        for (int i = 0; i < 8 && cursor != null; i++) {
            Path pom = cursor.resolve("pom.xml");
            if (Files.isRegularFile(pom)) {
                try {
                    String text = Files.readString(pom, StandardCharsets.UTF_8);
                    if (text.contains("<artifactId>trip-planner-parent</artifactId>")
                            && text.contains("<packaging>pom</packaging>")) {
                        return cursor;
                    }
                } catch (Exception ignored) {
                    // 继续向上找
                }
            }
            cursor = cursor.getParent();
        }
        throw new IllegalStateException("未能定位仓库根：任何父目录的 pom.xml 都不是 trip-planner-parent"
                + "（user.dir=" + System.getProperty("user.dir") + "）");
    }
}
