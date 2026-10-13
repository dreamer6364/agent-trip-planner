package com.tripplanner.common.deploy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * docker-compose 部署安全闸门（ISSUE-038）
 *
 * <p>缺陷本体：compose 里 {@code ports} 不写 IP 即绑定 {@code 0.0.0.0}（所有网卡）。
 * 开发机一旦接入局域网/公网，MySQL / Redis / Kafka 就是裸奔的 —— Redis 还没有
 * {@code --requirepass}，无口令可任意读写，写 RDB 即可提权；jaeger 显式
 * {@code user: root}；vector 挂载 {@code /var/run/docker.sock}，而拿到 docker.sock
 * 约等于拿到宿主机 root；MySQL 健康检查把 root 口令明文写进了容器命令行
 * （{@code ps} / {@code docker inspect} 都能读到）。</p>
 *
 * <p>本测试在**不需要 Docker 守护进程**的前提下解析 {@code docker-compose.yml} 并逐条断言，
 * 让这类"只有上线后才会被发现"的部署缺陷在 CI 里就变红。</p>
 */
class DockerComposeSecurityTest {

    /** 允许的端口映射形态：只监听回环（IPv4 或 IPv6） */
    private static final Pattern LOOPBACK_PORT =
            Pattern.compile("^(?:127\\.0\\.0\\.1|::1):(\\d{1,5}):(\\d{1,5})$");

    private static final List<String> SERVICE_MODULES = List.of(
            "auth-service", "trip-service", "plan-service",
            "notification-service", "planning-worker", "gateway");

    // ==========================================================
    // 闸门 1：端口只监听回环
    // ==========================================================

    @Test
    @DisplayName("所有对外端口必须只监听回环（127.0.0.1 或 ::1），不得绑定 0.0.0.0")
    void allPublishedPortsMustBindLoopback() {
        List<String> offenders = new ArrayList<>();
        services().forEach((name, def) -> {
            List<?> ports = listOf(def, "ports");
            for (Object raw : ports) {
                String spec;
                if (raw instanceof String s) {
                    spec = s;
                } else if (raw instanceof Map<?, ?> m) {
                    Object hostIp = m.get("host_ip");
                    if (hostIp == null) {
                        // 长语法不写 host_ip 同样是绑定 0.0.0.0
                        offenders.add(name + " -> " + raw);
                        continue;
                    }
                    spec = hostIp + ":" + m.get("published") + ":" + m.get("target");
                } else {
                    offenders.add(name + " -> " + raw);
                    continue;
                }
                if (!LOOPBACK_PORT.matcher(spec).matches()) {
                    offenders.add(name + " -> " + spec);
                }
            }
        });
        assertThat(offenders)
                .as("以下端口映射未绑定回环地址（局域网可达）：%s", offenders)
                .isEmpty();
    }

    // ==========================================================
    // 闸门 2：Redis 必须有口令
    // ==========================================================

    @Test
    @DisplayName("redis 启动命令必须带 --requirepass，不能无口令暴露")
    void redisMustRequirePassword() {
        Map<String, Object> redis = service("redis");
        assertThat(redis).as("compose 里应有 redis 服务").isNotNull();
        String command = stringify(redis.get("command"));
        assertThat(command)
                .as("redis 必须启用 --requirepass（否则局域网内可无口令直连）")
                .contains("--requirepass");
    }

    @Test
    @DisplayName("redis 口令必须从环境变量注入，不能硬编码在命令里")
    void redisPasswordMustComeFromEnvironment() {
        Map<String, Object> redis = service("redis");

        Object env = redis.get("environment");
        assertThat(env)
                .as("redis 需要通过 environment 注入 REDIS_PASSWORD")
                .isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> environment = (Map<String, Object>) env;
        String password = String.valueOf(environment.get("REDIS_PASSWORD"));
        assertThat(password)
                .as("REDIS_PASSWORD 必须引用 .env 变量，不能直接写死明文")
                .contains("${REDIS_PASSWORD");

        // 命令里只能出现被转义的 $$REDIS_PASSWORD（由容器内 sh 展开），
        // 否则 Compose 会就地替换，明文口令就落进 docker inspect 的 Cmd 字段
        String command = stringify(redis.get("command"));
        assertThat(command).as("命令里应保留占位符以便容器内展开").contains("$$REDIS_PASSWORD");
        // 反向守卫：若有人把 $$ 改回 $，Compose 会在本机就地替换，明文口令落进 Cmd 字段
        assertThat(command)
                .as("命令里出现了未转义的单一 $REDIS_PASSWORD，Compose 会把明文口令烧进镜像配置")
                .doesNotContain("\"$REDIS_PASSWORD");
    }

    // ==========================================================
    // 闸门 3：不得以 root 运行
    // ==========================================================

    @Test
    @DisplayName("不得有服务显式声明 user: root")
    void noServiceMayRunAsRoot() {
        List<String> offenders = new ArrayList<>();
        services().forEach((name, def) -> {
            Object user = def.get("user");
            if (user == null) {
                return;
            }
            String value = String.valueOf(user).trim();
            if (value.equals("root") || value.startsWith("root:") || value.startsWith("0:")) {
                offenders.add(name + " -> user=" + value);
            }
        });
        assertThat(offenders).as("以下服务仍以 root 运行：%s", offenders).isEmpty();
    }

    // ==========================================================
    // 闸门 4：docker.sock 必须门控
    // ==========================================================

    @Test
    @DisplayName("挂载 docker.sock 的服务必须被 profile 门控，默认不启动")
    void dockerSocketMountsMustBeProfileGated() {
        List<String> offenders = new ArrayList<>();
        services().forEach((name, def) -> {
            boolean hasSocket = listOf(def, "volumes").stream()
                    .map(String::valueOf)
                    .anyMatch(v -> v.contains("/var/run/docker.sock"));
            if (!hasSocket) {
                return;
            }
            Object profiles = def.get("profiles");
            boolean gated = profiles instanceof List<?> list && !list.isEmpty();
            if (!gated) {
                offenders.add(name);
            }
        });
        assertThat(offenders)
                .as("以下服务挂载了 docker.sock（≈ 宿主机 root）却没有 profile 门控：%s", offenders)
                .isEmpty();
    }

    // ==========================================================
    // 闸门 5：健康检查不得泄露口令
    // ==========================================================

    @Test
    @DisplayName("健康检查命令行里不得出现明文口令（-p${...} / -a${...} / --password）")
    void healthcheckMustNotLeakCredentials() {
        List<String> offenders = new ArrayList<>();
        services().forEach((name, def) -> {
            Object healthcheck = def.get("healthcheck");
            if (!(healthcheck instanceof Map<?, ?> hm)) {
                return;
            }
            Object test = hm.get("test");
            String joined = (test instanceof List<?> list)
                    ? list.stream().map(String::valueOf).collect(Collectors.joining(" "))
                    : String.valueOf(test);
            if (joined.contains("-p${") || joined.contains("-a${") || joined.contains("--password")) {
                offenders.add(name + " -> " + joined);
            }
        });
        assertThat(offenders)
                .as("以下健康检查把口令写进了命令行（ps / docker inspect 可读）：%s", offenders)
                .isEmpty();
    }

    // ==========================================================
    // 闸门 6：服务侧 Redis 配置必须落在 Boot 3 前缀下
    //
    // 这是本 issue 之外发现的**连带缺陷**：6 个服务的 application.yml 都把 Redis
    // 配置写在了 spring.redis.* 下，而 Spring Boot 3 的 RedisProperties 绑定前缀是
    // spring.data.redis（已用 javap 读字节码确认）。结果是这些配置被**静默忽略** ——
    // 不报错、不告警，各服务的 database 隔离（auth=0/gateway=5/...）从未生效。
    // 若不先修这里就给 compose 的 redis 加 --requirepass，服务会全部连不上。
    // ==========================================================

    @Test
    @DisplayName("各服务 application.yml 的 Redis 配置必须在 spring.data.redis 前缀下（Boot 2 的 spring.redis.* 会被静默忽略）")
    void serviceRedisConfigMustUseBoot3Prefix() {
        List<String> offenders = new ArrayList<>();
        for (String module : SERVICE_MODULES) {
            Path file = ROOT.resolve(module).resolve(Path.of("src", "main", "resources", "application.yml"));
            if (!Files.exists(file)) {
                continue;
            }
            Map<String, Object> yml = loadYaml(file);
            Object spring = yml.get("spring");
            if (!(spring instanceof Map<?, ?> sm)) {
                continue;
            }
            if (sm.containsKey("redis")) {
                offenders.add(module + "/application.yml 仍使用 spring.redis.*");
            }
            Object data = sm.get("data");
            if (!(data instanceof Map<?, ?> dm) || !dm.containsKey("redis")) {
                offenders.add(module + "/application.yml 缺少 spring.data.redis 配置");
            }
        }
        assertThat(offenders).as("Redis 配置前缀不合规：%s", offenders).isEmpty();
    }

    @Test
    @DisplayName("Java 代码里不得再按 spring.redis.* 取值（应改 spring.data.redis.*）")
    void javaCodeMustNotReferenceLegacyRedisPrefix() {
        List<String> offenders = new ArrayList<>();
        for (String module : SERVICE_MODULES) {
            Path root = ROOT.resolve(module).resolve(Path.of("src", "main", "java"));
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
                walk.filter(p -> p.toString().endsWith(".java"))
                        .forEach(p -> {
                            String text = readText(p);
                            if (text.contains("${spring.redis.")) {
                                offenders.add(p.getFileName().toString());
                            }
                        });
            } catch (IOException e) {
                throw new IllegalStateException("遍历源码失败: " + root, e);
            }
        }
        assertThat(offenders).as("以下文件仍按旧前缀取值：%s", offenders).isEmpty();
    }

    // ==========================================================
    // 闸门 7：启动脚本必须把口令注入进程环境
    // ==========================================================

    @Test
    @DisplayName("start-all.ps1 的 env 白名单必须包含 REDIS_PASSWORD（否则服务连不上带口令的 Redis）")
    void launcherMustInjectRedisPassword() {
        Path file = ROOT.resolve("start-all.ps1");
        assertThat(Files.exists(file)).as("找不到 start-all.ps1").isTrue();
        String text = readText(file);
        assertThat(text)
                .as("REDIS_PASSWORD 必须在 allowedEnvKeys 里，否则服务进程拿不到口令")
                .contains("'REDIS_PASSWORD'");
    }

    // ==========================================================
    // 辅助
    // ==========================================================

    private static final Path ROOT = locateRepoRoot();

    private static Map<String, Object> compose() {
        Path file = ROOT.resolve("docker-compose.yml");
        assertThat(Files.exists(file)).as("找不到 docker-compose.yml").isTrue();
        try (InputStream in = Files.newInputStream(file)) {
            Object loaded = new Yaml().load(in);
            assertThat(loaded).as("docker-compose.yml 解析结果应为 Map").isInstanceOf(Map.class);
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) loaded;
            return map;
        } catch (IOException e) {
            throw new IllegalStateException("读取 docker-compose.yml 失败", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> services() {
        Object raw = compose().get("services");
        assertThat(raw).as("compose 里应有 services 段").isInstanceOf(Map.class);
        return (Map<String, Map<String, Object>>) raw;
    }

    private static Map<String, Object> service(String name) {
        return services().get(name);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadYaml(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            Object loaded = new Yaml().load(in);
            assertThat(loaded).as("%s 解析结果应为 Map", file.getFileName()).isInstanceOf(Map.class);
            return (Map<String, Object>) loaded;
        } catch (IOException e) {
            throw new IllegalStateException("读取失败: " + file, e);
        }
    }

    private static String readText(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取失败: " + file, e);
        }
    }

    private static List<?> listOf(Map<String, Object> map, String key) {
        Object raw = map.get(key);
        if (raw == null) {
            return List.of();
        }
        assertThat(raw).as("字段 %s 应为列表", key).isInstanceOf(List.class);
        return (List<?>) raw;
    }

    private static String stringify(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof List<?> list) {
            return list.stream().map(String::valueOf).collect(Collectors.joining(" "));
        }
        return String.valueOf(value);
    }

    private static Path locateRepoRoot() {
        Path cursor = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        for (int i = 0; i < 8 && cursor != null; i++) {
            if (Files.isDirectory(cursor.resolve("init-sql"))) {
                return cursor;
            }
            cursor = cursor.getParent();
        }
        throw new IllegalStateException("未能定位仓库根：任何父目录都没有 init-sql/（user.dir="
                + System.getProperty("user.dir") + "）");
    }
}
