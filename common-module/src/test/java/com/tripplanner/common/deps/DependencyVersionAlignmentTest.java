package com.tripplanner.common.deps;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootVersion;
import org.springframework.core.SpringVersion;
import org.springframework.security.core.SpringSecurityCoreVersion;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.CodeSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 依赖大版本线对齐闸门（ISSUE-039）
 *
 * <p>缺陷本体：父 POM 一边导入 {@code spring-boot-dependencies:3.1.5} BOM，一边用
 * {@code <spring-boot-starter-data-redis.version>3.2.5}、{@code <spring-boot-starter-test.version>3.2.5}、
 * {@code <spring-kafka.version>3.1.2}、{@code <spring-security.version>6.2.4} 四个属性把
 * 单个构件"提拔"到另一个 Boot 大版本线。结果是同一个应用里同时存在 Spring Framework 6.0.13 与 6.1.x、
 * Spring Security 6.1 与 6.2.4 —— 编译期毫发无损，运行期才以 {@code NoSuchMethodError} /
 * {@code NoClassDefFoundError} 的形式随机爆炸；且 3.1.x 已停止开源支持，后续 CVE 无处可修。</p>
 *
 * <p>本测试做两层校验：</p>
 * <ol>
 *   <li><b>静态层</b>：解析父 POM 与全部模块 POM，禁止任何绕过 BOM 的版本覆盖，
 *       并校验 Boot / Cloud 两条 release train 成对；</li>
 *   <li><b>运行层</b>：读取当前 classpath 上真实生效的 {@code SpringBootVersion} /
 *       {@code SpringVersion} / {@code SpringSecurityCoreVersion}，确认三者落在同一个大版本线。</li>
 * </ol>
 */
class DependencyVersionAlignmentTest {

    /** 仓库根：含 <artifactId>trip-planner-parent</artifactId> 的目录 */
    private static final Path ROOT = locateRepoRoot();

    /** 不再被开源支持的最低门槛：3.1.x / 3.2.x / 3.3.x / 3.4.x 均已 EOL */
    private static final String MIN_SUPPORTED_BOOT = "3.5.0";

    /**
     * Boot ↔ Spring Cloud release train 对应关系（Spring 官方兼容矩阵）。
     * key = Boot 的 major.minor，value = 允许的 Cloud train 年份。
     */
    private static final Map<String, String> BOOT_TO_CLOUD_TRAIN = Map.of(
            "3.2", "2023",
            "3.3", "2023",
            "3.4", "2024",
            "3.5", "2025");

    /** Boot 的 major.minor → 该线对应的 Spring Framework 6.x 次版本 */
    private static final Map<String, String> BOOT_TO_FRAMEWORK_MINOR = Map.of(
            "3.2", "1",
            "3.3", "1",
            "3.4", "2",
            "3.5", "2");

    /** Boot 的 major.minor → 该线对应的 Spring Security 6.x 次版本 */
    private static final Map<String, String> BOOT_TO_SECURITY_MINOR = Map.of(
            "3.2", "2",
            "3.3", "3",
            "3.4", "4",
            "3.5", "5");

    /** 凡是 Spring 官方 BOM 已经管辖的 groupId，业务 POM 里一律不得再写 <version> */
    private static final List<String> BOM_MANAGED_GROUP_PREFIXES = List.of(
            "org.springframework.boot",
            "org.springframework.cloud",
            "org.springframework.security",
            "org.springframework.kafka");

    /** 形如 <spring-xxx.version> 的属性：除两条 BOM 自身的版本外，一律视为"越过 BOM 单独指定版本" */
    private static final Pattern SPRING_VERSION_PROPERTY = Pattern.compile("<(spring-[A-Za-z0-9._-]*)\\.version>");

    /**
     * 白名单：只有 spring-boot-dependencies 与 spring-cloud-dependencies 两条 BOM 的版本可以写在
     * 属性里；其余任何 <spring-*.version> 都是把某个构件单独"提拔"到别的版本线。
     */
    private static final List<String> ALLOWED_SPRING_VERSION_PROPERTIES =
            List.of("spring-boot.version", "spring-cloud.version");

    private static final Pattern DEPENDENCY_BLOCK =
            Pattern.compile("<dependency>\\s*(.*?)\\s*</dependency>", Pattern.DOTALL);

    private static final Pattern GROUP_ID =
            Pattern.compile("<groupId>\\s*([^<]+?)\\s*</groupId>", Pattern.DOTALL);

    private static final Pattern ARTIFACT_ID =
            Pattern.compile("<artifactId>\\s*([^<]+?)\\s*</artifactId>", Pattern.DOTALL);

    private static final Pattern VERSION =
            Pattern.compile("<version>\\s*([^<]+?)\\s*</version>", Pattern.DOTALL);

    private static final Pattern SCOPE =
            Pattern.compile("<scope>\\s*([^<]+?)\\s*</scope>", Pattern.DOTALL);

    private static final Pattern TYPE =
            Pattern.compile("<type>\\s*([^<]+?)\\s*</type>", Pattern.DOTALL);

    private static final Pattern PROPERTY =
            Pattern.compile("<([A-Za-z0-9._-]+)>\\s*([^<]*?)\\s*</\\1>");

    private static final Pattern MODULE =
            Pattern.compile("<module>\\s*([^<]+?)\\s*</module>");

    // ==========================================================
    // 闸门 1：不得再用属性把单个 Spring 构件"提拔"到别的版本线
    // ==========================================================

    @Test
    @DisplayName("父 POM 不得出现 spring-boot-starter-* / spring-kafka / spring-security 等 BOM 覆盖属性")
    void parentPomMustNotOverrideBomManagedVersions() {
        String parent = read(ROOT.resolve("pom.xml"));
        Matcher m = SPRING_VERSION_PROPERTY.matcher(parent);
        List<String> offenders = new ArrayList<>();
        while (m.find()) {
            if (!ALLOWED_SPRING_VERSION_PROPERTIES.contains(m.group(1) + ".version")) {
                offenders.add(m.group(1) + ".version");
            }
        }
        assertThat(offenders)
                .as("这些属性会越过 spring-boot-dependencies BOM 单独指定版本，"
                        + "必然造成同一应用内混装两个 Boot 大版本线（ISSUE-039）")
                .isEmpty();
    }

    // ==========================================================
    // 闸门 2：父 POM 的 dependencyManagement 不得给 Spring 官方构件写死版本
    // ==========================================================

    @Test
    @DisplayName("父 POM dependencyManagement 里的 Spring 官方构件必须交给 BOM（import BOM 除外）")
    void parentDependencyManagementMustNotPinSpringArtifacts() {
        List<String> offenders = new ArrayList<>();
        for (Map<String, String> dep : dependenciesOf(read(ROOT.resolve("pom.xml")))) {
            String groupId = dep.get("groupId");
            String scope = dep.getOrDefault("scope", "");
            String type = dep.getOrDefault("type", "jar");
            if ("import".equals(scope) && "pom".equals(type)) {
                continue; // BOM import 必须带版本
            }
            if (isBomManagedGroup(groupId) && dep.containsKey("version")) {
                offenders.add(groupId + ":" + dep.get("artifactId") + ":" + dep.get("version"));
            }
        }
        assertThat(offenders)
                .as("这些构件已由 spring-boot-dependencies / spring-cloud-dependencies BOM 管辖，"
                        + "在 dependencyManagement 里再写版本就是制造版本线混装")
                .isEmpty();
    }

    // ==========================================================
    // 闸门 3：Boot 必须还在支持期内
    // ==========================================================

    @Test
    @DisplayName("Spring Boot 必须停留在仍受支持的版本线上（>= " + MIN_SUPPORTED_BOOT + "）")
    void bootMustBeOnSupportedLine() {
        String boot = parentProperty("spring-boot.version");
        assertThat(boot).isNotNull();
        assertThat(compareVersion(boot, MIN_SUPPORTED_BOOT))
                .as("Spring Boot %s 已停止开源支持，安全补丁不再回流（当前 %s）", boot, boot)
                .isGreaterThanOrEqualTo(0);
    }

    // ==========================================================
    // 闸门 4：Boot 与 Spring Cloud 两条 release train 必须成对
    // ==========================================================

    @Test
    @DisplayName("Spring Boot 与 Spring Cloud release train 必须成对（3.5.x ↔ 2025.x）")
    void bootAndCloudTrainsMustPairUp() {
        String boot = parentProperty("spring-boot.version");
        String cloud = parentProperty("spring-cloud.version");
        assertThat(boot).isNotNull();
        assertThat(cloud).isNotNull();

        String bootLine = majorMinor(boot);
        String expectedTrain = BOOT_TO_CLOUD_TRAIN.get(bootLine);
        assertThat(expectedTrain)
                .as("未知 Boot 版本线 %s，需先确认官方兼容矩阵再升级", boot)
                .isNotNull();
        assertThat(cloud.startsWith(expectedTrain + "."))
                .as("Boot %s 应配 Spring Cloud %s.x，实际配的是 %s", boot, expectedTrain, cloud)
                .isTrue();
    }

    // ==========================================================
    // 闸门 5：各业务模块不得自行指定 Spring 官方构件版本
    // ==========================================================

    @Test
    @DisplayName("各模块 POM 不得给 spring-boot-* / spring-cloud-* / spring-security-* / spring-kafka 写死版本")
    void modulePomsMustNotPinSpringArtifacts() {
        List<String> offenders = new ArrayList<>();
        for (String module : modules()) {
            Path pom = ROOT.resolve(module).resolve("pom.xml");
            assertThat(Files.exists(pom)).as("模块 %s 缺少 pom.xml", module).isTrue();
            for (Map<String, String> dep : dependenciesOf(read(pom))) {
                if (isBomManagedGroup(dep.get("groupId")) && dep.containsKey("version")) {
                    offenders.add(module + " → " + dep.get("groupId") + ":" + dep.get("artifactId")
                            + ":" + dep.get("version"));
                }
            }
        }
        assertThat(offenders).isEmpty();
    }

    // ==========================================================
    // 闸门 6：spring-boot-maven-plugin 必须显式对齐 Boot 版本
    // ==========================================================

    @Test
    @DisplayName("spring-boot-maven-plugin 必须显式对齐 Boot 版本（否则 Maven 按 LATEST 解析到别的线）")
    void springBootMavenPluginMustBePinned() {
        String parent = read(ROOT.resolve("pom.xml"));
        int idx = parent.indexOf("<artifactId>spring-boot-maven-plugin</artifactId>");
        assertThat(idx)
                .as("pluginManagement 里没有 spring-boot-maven-plugin：不写版本时 Maven 会按 LATEST 解析，"
                        + "极易解析到与运行期不同源的 Boot 4.x 插件")
                .isGreaterThan(-1);
        // 在该 artifactId 之后就近找 <version>，且必须在同一个 <plugin> 块内
        int pluginStart = parent.lastIndexOf("<plugin>", idx);
        int pluginEnd = parent.indexOf("</plugin>", idx);
        String pluginBlock = parent.substring(Math.max(pluginStart, 0), pluginEnd > 0 ? pluginEnd : parent.length());
        Matcher v = VERSION.matcher(pluginBlock);
        assertThat(v.find()).as("spring-boot-maven-plugin 未声明版本").isTrue();
        assertThat(v.group(1))
                .as("spring-boot-maven-plugin 版本必须跟随 ${spring-boot.version}，实际为 %s", v.group(1))
                .isEqualTo("${spring-boot.version}");
    }

    // ==========================================================
    // 闸门 7：springdoc 版本必须集中在父 POM（它跨 Boot 版本线差异很大）
    // ==========================================================

    @Test
    @DisplayName("springdoc 版本必须统一引用父 POM 的 ${springdoc.version}，不得各模块各写一份")
    void springdocVersionMustBeCentralized() {
        List<String> offenders = new ArrayList<>();
        for (String module : modules()) {
            String pom = read(ROOT.resolve(module).resolve("pom.xml"));
            Matcher a = ARTIFACT_ID.matcher(pom);
            while (a.find()) {
                if (!a.group(1).startsWith("springdoc-openapi-starter-")) {
                    continue;
                }
                int blockEnd = pom.indexOf("</dependency>", a.end());
                int blockStart = pom.lastIndexOf("<dependency>", a.end());
                String block = pom.substring(Math.max(blockStart, 0), blockEnd < 0 ? pom.length() : blockEnd);
                Matcher v = VERSION.matcher(block);
                if (v.find() && !"${springdoc.version}".equals(v.group(1))) {
                    offenders.add(module + " → " + a.group(1) + ":" + v.group(1));
                }
            }
        }
        assertThat(offenders)
                .as("springdoc 对 Boot 版本线极敏感，分散写死会在大版本升级后静默失效")
                .isEmpty();
    }

    // ==========================================================
    // 闸门 8：运行期真实生效的版本必须同属一个大版本线
    // ==========================================================

    @Test
    @DisplayName("classpath 上真实生效的 Boot / Framework / Security 必须同属一个大版本线")
    void runtimeVersionsMustShareOneReleaseTrain() {
        String boot = SpringBootVersion.getVersion();
        String framework = SpringVersion.getVersion();
        String security = SpringSecurityCoreVersion.getVersion();

        assertThat(compareVersion(boot, MIN_SUPPORTED_BOOT))
                .as("运行期 Spring Boot 版本 %s 低于支持门槛 %s", boot, MIN_SUPPORTED_BOOT)
                .isGreaterThanOrEqualTo(0);

        String bootLine = majorMinor(boot);
        assertThat(framework.startsWith("6." + BOOT_TO_FRAMEWORK_MINOR.getOrDefault(bootLine, "?") + "."))
                .as("Boot %s 应搭配 Spring Framework 6.%s.x，实际是 %s",
                        boot, BOOT_TO_FRAMEWORK_MINOR.get(bootLine), framework)
                .isTrue();
        assertThat(security.startsWith("6." + BOOT_TO_SECURITY_MINOR.getOrDefault(bootLine, "?") + "."))
                .as("Boot %s 应搭配 Spring Security 6.%s.x，实际是 %s",
                        boot, BOOT_TO_SECURITY_MINOR.get(bootLine), security)
                .isTrue();
    }

    // ==========================================================
    // 闸门 9：显式 pin 的 Nimbus 必须与 Spring Security 传递依赖一致
    // ==========================================================

    @Test
    @DisplayName("显式 pin 的 nimbus-jose-jwt 必须与 spring-security-oauth2-jose 传递依赖的版本一致")
    void pinnedNimbusMustMatchSpringSecurityTransitive() {
        String pinned = parentProperty("nimbus-jose-jwt.version");
        assertThat(pinned).as("父 POM 未 pin nimbus-jose-jwt 版本").isNotNull();

        String transitive = nimbusVersionDeclaredBySpringSecurityOauth2Jose();
        assertThat(transitive)
                .as("未能从 spring-security-oauth2-jose 的 pom 中读到 nimbus-jose-jwt 版本")
                .isNotNull();
        assertThat(pinned)
                .as("父 POM pin 了 nimbus-jose-jwt %s，但 spring-security-oauth2-jose 依赖的是 %s；"
                                + "两者不一致时 JWK 解析会在运行期以 NoSuchMethodError 形式炸裂",
                        pinned, transitive)
                .isEqualTo(transitive);
    }

    // ==========================================================
    // 工具方法
    // ==========================================================

    /** 从仓库里 spring-security-oauth2-jose 的发布 pom 中读它声明的 nimbus 版本 */
    private static String nimbusVersionDeclaredBySpringSecurityOauth2Jose() {
        Path pom = pomOfArtifactContaining("org.springframework.security.oauth2.jwt.NimbusJwtDecoder");
        assertThat(pom)
                .as("未能定位 classpath 上 spring-security-oauth2-jose 的发布 pom（jar 旁边应有一份 .pom）")
                .isNotNull();
        String text = read(pom);
        int idx = text.indexOf("<artifactId>nimbus-jose-jwt</artifactId>");
        if (idx < 0) {
            return null;
        }
        int end = text.indexOf("</dependency>", idx);
        String block = text.substring(idx, end < 0 ? text.length() : end);
        Matcher v = VERSION.matcher(block);
        return v.find() ? v.group(1) : null;
    }

    /** 给定类所在 jar 在同目录下对应的 .pom（Maven 本地/远程仓库的标准布局） */
    private static Path pomOfArtifactContaining(String className) {
        try {
            Class<?> clazz = Class.forName(className);
            CodeSource source = clazz.getProtectionDomain().getCodeSource();
            if (source == null || source.getLocation() == null) {
                return null;
            }
            Path jar = Paths.get(source.getLocation().toURI());
            if (!jar.getFileName().toString().endsWith(".jar")) {
                return null;
            }
            Path pom = jar.resolveSibling(jar.getFileName().toString().replaceFirst("\\.jar$", ".pom"));
            return Files.isRegularFile(pom) ? pom : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String parentProperty(String name) {
        String parent = read(ROOT.resolve("pom.xml"));
        int propsStart = parent.indexOf("<properties>");
        int propsEnd = parent.indexOf("</properties>", propsStart);
        assertThat(propsStart).as("父 POM 缺少 <properties>").isGreaterThan(-1);
        String props = parent.substring(propsStart, propsEnd);
        Matcher m = PROPERTY.matcher(props);
        while (m.find()) {
            if (m.group(1).equals(name)) {
                return m.group(2);
            }
        }
        return null;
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

    /** 解析 pom 文本里所有 <dependency> 块（属性按出现顺序保留） */
    private static List<Map<String, String>> dependenciesOf(String pom) {
        List<Map<String, String>> deps = new ArrayList<>();
        Matcher m = DEPENDENCY_BLOCK.matcher(pom);
        while (m.find()) {
            String block = m.group(1);
            Map<String, String> dep = new LinkedHashMap<>();
            Matcher g = GROUP_ID.matcher(block);
            if (g.find()) {
                dep.put("groupId", g.group(1));
            }
            Matcher a = ARTIFACT_ID.matcher(block);
            if (a.find()) {
                dep.put("artifactId", a.group(1));
            }
            Matcher v = VERSION.matcher(block);
            if (v.find()) {
                dep.put("version", v.group(1));
            }
            Matcher s = SCOPE.matcher(block);
            if (s.find()) {
                dep.put("scope", s.group(1));
            }
            Matcher t = TYPE.matcher(block);
            if (t.find()) {
                dep.put("type", t.group(1));
            }
            deps.add(dep);
        }
        return deps;
    }

    private static boolean isBomManagedGroup(String groupId) {
        if (groupId == null) {
            return false;
        }
        for (String prefix : BOM_MANAGED_GROUP_PREFIXES) {
            if (groupId.equals(prefix) || groupId.startsWith(prefix + ".")) {
                return true;
            }
        }
        return false;
    }

    private static String majorMinor(String version) {
        String[] parts = version.split("\\.");
        return parts.length >= 2 ? parts[0] + "." + parts[1] : version;
    }

    /** 纯数字逐段比较，忽略 -SNAPSHOT / -M1 等限定符；a>=b 返回 >=0 */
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
            return stripComments(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("读取 " + file + " 失败", e);
        }
    }

    /** 去掉 XML 注释：父 POM 里被注释掉的 <module>geo-service</module> 不该被当成有效模块 */
    private static String stripComments(String xml) {
        return xml.replaceAll("(?s)<!--.*?-->", "");
    }

    private static Path locateRepoRoot() {
        Path cursor = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        for (int i = 0; i < 8 && cursor != null; i++) {
            Path pom = cursor.resolve("pom.xml");
            if (Files.isRegularFile(pom)) {
                try {
                    String text = Files.readString(pom, StandardCharsets.UTF_8);
                    // 模块 pom 的 <parent> 里也会出现 trip-planner-parent，必须同时是 packaging=pom
                    if (text.contains("<artifactId>trip-planner-parent</artifactId>")
                            && text.contains("<packaging>pom</packaging>")) {
                        return cursor;
                    }
                } catch (IOException ignored) {
                    // 继续向上找
                }
            }
            cursor = cursor.getParent();
        }
        throw new IllegalStateException("未能定位仓库根：任何父目录的 pom.xml 都不是 trip-planner-parent"
                + "（user.dir=" + System.getProperty("user.dir") + "）");
    }
}
