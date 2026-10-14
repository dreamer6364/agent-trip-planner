# ISSUE-058 · ActuatorSecurityTest 的 health 端点用例依赖真实下游，WebTestClient 默认 5s 超时下必然偶发失败

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-058 |
| 优先级 | **P2** |
| 模块 | gateway |
| 类型 | 测试-脆弱性 |
| 状态 | **OPEN**（待修复） |
| 发现日期 | 2026-10-14 |
| 发现人 | 测试 |

## 位置

`gateway/src/test/java/com/tripplanner/gateway/config/ActuatorSecurityTest.java:139`（`healthEndpoint_adminShouldSeeDetails`）

## 问题描述

该用例用 `WebTestClient` 阻塞调用 `/actuator/health`，未设置显式超时，用的是
`WebTestClient` 默认的 5 秒。而 Spring Boot Actuator 的 health 端点会去探测
Redis 等下游 —— 本机/ CI 上这些依赖不可达时，探测要等到连接超时才返回。
实测同一次运行里相邻的 `/api/trips` 用例耗时 4008ms，health 请求超过 5 秒即抛
`IllegalStateException: Timeout on blocking read for 5000000000 NANOSECONDS`。

## 代码证据

```
ActuatorSecurityTest.healthEndpoint_adminShouldSeeDetails:139 ? IllegalState
  Timeout on blocking read for 5000000000 NANOSECONDS
	at reactor.core.publisher.BlockingSingleSubscriber.blockingGet(...)
	at org.springframework.test.web.reactive.server.DefaultWebTestClient$DefaultRequestBodyUriSpec.exchange(...)
	at com.tripplanner.gateway.config.ActuatorSecurityTest.healthEndpoint_adminShouldSeeDetails(ActuatorSecurityTest.java:139)
```

## 影响

- 全仓 `mvn test` 连续两次都在这一项上失败（822 项中 821 通过、1 error），
  **构建结果无法作为"本次改动是否安全"的可信判据** —— 每次都要人工分辨这个红
  是不是自己改出来的，长期下来会让人对回归结果麻木。
- 机器空闲时（如 1.38.44 那次全仓）能过，负载高时必挂，属于典型的时序 flaky。

## 复现 / 触发条件

```
mvn -o -B test            # 全仓，负载较高时稳定复现
mvn -o -B -pl gateway test # 单模块同样复现
```

## 修复建议

1) 该用例的目的是验证 **actuator 端点的权限**（admin 能看到 details、匿名看不到），
   与 health 探测的真实结果无关 —— 应在测试中 stub 掉 health indicator
   （或用 `@MockBean` 替换），让 health 立即返回，不依赖真实 Redis；
2) 或者给 `WebTestClient` 设置显式且充裕的超时（`.mutate().responseTimeout(...)`），
   并把"下游不可达"作为合法结果处理；
3) 顺带检查同文件其它用例与其它 `@SpringBootTest` 是否有同样的隐式超时依赖。
