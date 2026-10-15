# ISSUE-058 · ActuatorSecurityTest 的 health 用例依赖真实下游，撞穿 WebTestClient 默认 5s 超时

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-058 |
| 优先级 | **P2** |
| 模块 | gateway（测试） |
| 类型 | 测试-脆弱性 |
| 状态 | **CLOSED**（已修复 · v1.38.58 · 2026-10-15） |
| 发现日期 | 2026-10-14 |
| 发现人 | 测试 |
| 修复人 | 开发 |
| 复核 | 测试（守卫 4 项 + 主用例 10 项全绿 + 两级反向验证） |

## 位置（原）

`gateway/src/test/java/com/tripplanner/gateway/config/ActuatorSecurityTest.java:139`
（`healthEndpoint_adminShouldSeeDetails`）

## 问题描述（原始）

该用例用 `WebTestClient` 阻塞调用 `/actuator/health`，未设置显式超时，吃的是默认的 5 秒。
而该端点在测试上下文里会去探测真实下游 —— 依赖不可达时探测要等连接超时才返回。

```
全仓 mvn -B clean test 连续两次都是这一项：
822 项中 821 通过、1 error
ActuatorSecurityTest.healthEndpoint_adminShouldSeeDetails:139 ? IllegalState
  Timeout on blocking read for 5000000000 NANOSECONDS
    at reactor.core.publisher.BlockingSingleSubscriber.blockingGet(...)
    at ...DefaultWebTestClient$DefaultRequestBodyUriSpec.exchange(...)
    at com.tripplanner.gateway.config.ActuatorSecurityTest.healthEndpoint_adminShouldSeeDetails(ActuatorSecurityTest.java:139)
```

## 原因分析

1. **health 端点是"会出 JVM"的**。本上下文实测注册了 7 个指示器：
   `redis` / `diskSpace` / `ssl` / `ping` / `refreshScope` / `discoveryComposite` /
   `reactiveDiscoveryClients`。本机装着 Redis 时一切正常，一旦 Docker 没起或换到 CI，
   探测就得等连接失败才返回，5 秒很容易被撞穿 —— 这是典型的"本机绿、负载高必挂"。
2. **同一个类里还有第二条外溢路径**：`/api/trips` 会真的转发到未启动的下游
   （`http://localhost:8082`），主配置写着 `connect-timeout: 10000` +
   `response-timeout: 300s`。本机实测一次 TCP 连接尝试约 0.5s~2.2s（`localhost` 还要先试
   `::1`），全仓跑时这一项实测到过 4008ms。
3. **5 秒是隐式默认值**：`@AutoConfigureWebTestClient` 只负责注入客户端，**不放宽超时**；
   用例里没有任何一处提示"这个请求可能在等外部依赖"。于是失败现象指向 reactor，
   与真正的原因（探 Redis / 连下游）隔了三层。
4. **代价不只是"红一次"**：它让全仓回归结果失去可信度 —— 每次都要人工分辨这个红是不是
   自己改出来的，长期下来会让人对回归结果麻木。

## 修复方案

1. 测试上下文切断两条外溢路径（就地写在 `@SpringBootTest(properties = ...)`）：
   - `management.health.defaults.enabled=false`（关掉全部默认健康指示器）；
   - `spring.cloud.discovery.enabled=false` —— 服务发现的两个合成指示器**不吃**
     `management.health.*` 开关（实测关不掉），只能从发现能力本身关；
   - `spring.cloud.gateway.httpclient.connect-timeout=500` + `response-timeout=1s`
     （业务转发快速失败）。
2. **补确定性替身组件而不是"删干净"**：新增 `healthIsolationProbe`（瞬间返回 UP 的
   `HealthIndicator`）。`when_authorized` 的区分度因此仍真实存在：匿名响应无 `components`
   无组件名，ADMIN 响应两者都有。TC-08/TC-09 的断言从"不含 `redis`"升级为
   "不含/含有替身组件名"，比原来更贴近要点（原来关掉 Redis 指示器后那条断言会变成空测）。
3. **显式放宽响应超时**：`@AutoConfigureWebTestClient(timeout = ...)` 在
   **Boot 3.5.16 里没有人消费** —— 反编译可见 `SpringBootWebTestClientBuilderCustomizer`
   有 `setTimeout(Duration)`，但 `WebTestClientAutoConfiguration#webTestClient(...)` 造它时
   并不调用。改用自备 `WebTestClientBuilderCustomizer` bean 把 `responseTimeout` 设为 30s。
4. 新增守卫 `ActuatorHealthIsolationTest`（4 项，**全反射读取**）。

## 改动文件

| 文件 | 改动 |
|---|---|
| `gateway/src/test/.../config/ActuatorSecurityTest.java` | `@SpringBootTest` 加 5 条隔离属性；新增内嵌 `@TestConfiguration`（替身 health 组件 + 30s 超时的 Builder 定制器）；TC-08/TC-09 改为对替身组件名断言；新增两个 public 常量（`HEALTH_PROBE_NAME` / `RESPONSE_TIMEOUT`）供守卫对账 |
| `gateway/src/test/.../config/ActuatorHealthIsolationTest.java` | **新增**守卫：反射读取上述声明套到真实上下文，断言隔离生效、两条逃逸路径都有开关、替身与超时都还在、health < 2s 且匿名无明细 |

## 验证方式

- 正向：守卫 14 项全绿（`ActuatorHealthIsolationTest` 4 + `ActuatorSecurityTest` 10）；
  gateway 全模块 107 项全绿。**`ActuatorSecurityTest` 单类耗时 11.96s → 6.08s**。
- 反向验证 A（`git checkout HEAD -- ActuatorSecurityTest.java`）→ **红 3 项**：
  `healthRegistryHasNoExternalIndicator` / `bothEscapePathsAreDeclared` /
  `permissionSemanticsSurviveIsolation`。
- 反向验证 B：

  | 退化 | 红 |
  |---|---|
  | 留着服务发现的两个合成指示器 | 1（`healthRegistryHasNoExternalIndicator`） |
  | 恢复默认 health 指示器 | 2（`bothEscapePathsAreDeclared` / `healthRegistryHasNoExternalIndicator`） |
  | 显式超时 30s → 3s | 1（`permissionSemanticsSurviveIsolation`） |
  | 删掉替身 health 组件 | 1（`permissionSemanticsSurviveIsolation`） |

- 恢复后 14/14 全绿；全仓 `mvn -B clean test` **BUILD SUCCESS**。

## 留给后续的两条经验

1. **"关掉某个指示器"的属性名不能靠猜**：`management.health.discovery-composite.enabled=false`
   与 `management.health.reactive-discovery-clients.enabled=false` 实测都**无效**（打注册表
   验证过），得关 `spring.cloud.discovery.enabled`。凡是"我关了但它还在"的情况，一律把
   注册表/bean 清单打出来看。
2. **A 级反向验证能否做，取决于守卫怎么写**：守卫全部走反射读取，`git checkout HEAD`
   之后仍能编译、能列出红的清单；若直接引用新增成员（`RESPONSE_TIMEOUT` 等），还原后就
   只是编译失败 —— 什么也验证不了。与 ISSUE-057 是同一类坑的两种表现。

## 未覆盖的相邻风险（不在本 issue 范围）

- `CorsOriginReflectionTest` / `InternalRouteDenyTest` 等其它 `@SpringBootTest` 未逐一体检
  是否也有隐式超时依赖；本次全仓跑通，暂按"健康"处理。
- 单次连接 `localhost` 失败要 0.5s~2.2s 是本机特性（`::1` 先试 + 无 RST），CI 上表现可能
  不同 —— 所以本 issue 的修法是"不让请求出 JVM"，而不是"把超时调大"。
