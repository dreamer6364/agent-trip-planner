# ISSUE-039 · Spring Boot BOM 与显式覆盖版本混装两个大版本线，且 3.1.x 已 EOL

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-039 |
| 优先级 | **P1** |
| 模块 | pom.xml |
| 类型 | 依赖-安全 |
| 状态 | **CLOSED**（已修复，v1.38.39） |
| 发现日期 | 2026-10-08 |
| 修复日期 | 2026-10-13 |
| 发现人 | 测试 |
| 修复人 | 开发 |

## 位置

pom.xml:22-23、40-46

## 问题描述

Boot 3.1.5 对应 Spring Framework 6.0.13，却把 spring-boot-starter-data-redis / starter-test 提到 3.2.5（要求 Spring Framework 6.1.x）、Spring Security 提到 6.2.4（官方要求 6.1+）、spring-kafka 提到 3.1.2（Boot 3.1.5 管理的是 3.0.x）。这是同一应用内混装两个 Boot 大版本线。同时 Boot 3.1.x 开源支持已结束，不再有安全补丁。

## 代码证据

```
pom.xml:22-23  <spring-boot.version>3.1.5</spring-boot.version>
pom.xml:40-46
  <spring-boot-starter-data-redis.version>3.2.5</...>
  <spring-boot-starter-test.version>3.2.5</...>
  <spring-kafka.version>3.1.2</...>
  <spring-security.version>6.2.4</...>
```

## 影响

典型后果是运行期 NoSuchMethodError / NoClassDefFoundError；且已知 WebFlux/Spring-Security 相关 CVE 无法在 3.1.5 线上获得修复。

## 复现 / 触发条件

mvn dependency:tree 观察版本冲突；或在压测中留意偶发 NoSuchMethodError

## 修复建议

1) 统一升级到 Spring Boot 3.2.x/3.3.x + Spring Cloud 2023.x 大版本线，删除逐个覆盖的 version 属性；
2) 或把覆盖版本回退到与 Boot 3.1.5 匹配的线；
3) 接入依赖漏洞扫描（如 mvn org.owasp:dependency-check-maven:check）。

---

# 修复记录（v1.38.39）

采纳建议 1（升级到受支持的大版本线）+ 3（接入漏洞扫描）。**没有采纳建议 2**：回退到 3.1.5
只是把"混装"抹平，Boot 3.1.x 一样拿不到安全补丁。

## 1. 目标版本线的选择依据

先看手里有什么，再决定跳到哪：

| 候选 | Spring Cloud | 结论 |
|---|---|---|
| Boot 3.2.x / 3.3.x | 2023.0.x | 建议书里的选项，但**现在也已 EOL**，升级完照样无补丁 |
| Boot 3.4.x | 2024.0.x | 中间态，同样已停止开源支持 |
| **Boot 3.5.16** | **2025.0.3** | ✅ 3.x 的终代线，仍受支持 |
| Boot 4.x | 2025.1.x | ❌ Spring Framework 7 + Jakarta EE 11，springdoc 2.x / mybatis-plus 3.5.x 全线不兼容，属于重写 |

关键约束是**Spring Cloud Gateway 的构件改名**：2025.0.x 里 gateway 还是
`spring-cloud-starter-gateway`（4.3.5）、openfeign 还是 `spring-cloud-starter-openfeign`（4.3.3）——
先查了远端 metadata 确认 `spring-cloud-starter-gateway` 最高只到 4.3.5，而 2025.1.x 已经换成
`spring-cloud-starter-gateway-server-webflux`（5.x）。因此**停在 2025.0.3**，避免把网关构件改名
这一破坏性变更和版本线升级捆在一起做。

最终解析结果（`mvn dependency:tree` 实测，全仓只有一条线）：

```
spring-boot           3.5.16      spring-framework  6.2.19
spring-security-core  6.5.11      spring-kafka      3.3.16
spring-cloud-gateway  4.3.5       spring-cloud-openfeign 4.3.3
```

## 2. 删除全部 BOM 覆盖属性

```diff
-        <spring-boot.version>3.1.5</spring-boot.version>
-        <spring-cloud.version>2022.0.5</spring-cloud.version>
+        <spring-boot.version>3.5.16</spring-boot.version>
+        <spring-cloud.version>2025.0.3</spring-cloud.version>
-        <!-- 显式指定 Spring Boot 管理的依赖版本（避免 Spring Cloud BOM 覆盖） -->
-        <spring-boot-starter-data-redis.version>3.2.5</...>
-        <spring-boot-starter-test.version>3.2.5</...>
-        <spring-kafka.version>3.1.2</...>
-        <spring-security.version>6.2.4</...>
```

同时把 `dependencyManagement` 里对应的 4 个条目整块删掉（`spring-boot-starter-data-redis`、
`spring-boot-starter-test`、`spring-kafka`、`spring-security-bom`）。**不是改成"写死正确版本"，
而是彻底删掉** —— 留着就一定会再次漂移到另一条线，这正是本 issue 的成因。

顺带清掉两个同源的孤儿 pin：
- `<redis.version>6.3.0.RELEASE</redis.version>`（lettuce-core）：Boot 3.1 线的版本，
  与 spring-data-redis 3.5 不是一个时代；
- `<kafka.version>3.6.1</kafka.version>`：全仓**无人引用**的死属性。

## 3. 附带发现的两个缺陷（issue 原文未提及）

### (a) spring-boot-maven-plugin 没有版本，Maven 正在按 LATEST 解析

7 个模块都写了 `spring-boot-maven-plugin` 却不写 `<version>`。Maven 对未声明版本的插件
**按元数据里的 LATEST 解析**，不是"继承 Boot BOM"。证据直接躺在本地仓库里：

```
~/.m2/repository/org/springframework/boot/spring-boot-maven-plugin/
    3.5.7  4.0.7  4.1.0  4.1.1  4.2.0-M1     ← 4.x 已经被拉下来了
```

远端 `maven-metadata.xml` 的 `<latest>` 现在是 `4.2.0-M2`。也就是说：**每次构建都可能在
打包阶段用到一个和运行期 3.x 完全不同源的 4.x 插件**；平时不炸只是因为日常跑的是 `mvn test`，
`repackage` 目标没被执行。修复：父 POM `pluginManagement` 里显式声明
`<version>${spring-boot.version}</version>`。

### (b) Nimbus JOSE JWT 的 pin 与 Spring Security 实际要求不一致

Boot 3.5 与 Spring Security 两条 BOM **都不管辖** `com.nimbusds:nimbus-jose-jwt`
（删掉 pin 后 Maven 直接报 `dependencies.dependency.version is missing`，实测确认），
所以这个 pin 只能留着。但留着就必须对齐 —— 查 `spring-security-oauth2-jose` 的发布 pom：

| Spring Security | 它依赖的 Nimbus |
|---|---|
| 6.2.4（原 pin 组合） | **9.24.4** |
| 6.5.11（本次升级后） | **9.37.4** |

而父 POM 一直 pin 着 `9.37.3` —— 对旧的 6.2.4 而言偏高，对新的 6.5.11 而言又差一位。
这类不匹配不会在编译期报错，只会在 JWK 解析路径上以 `NoSuchMethodError` 的形式出现。
已把 pin 改为 `9.37.4`，并加了守卫（见下）自动核对。

## 4. springdoc 版本收敛到父 POM

6 个模块各自硬编码 `springdoc-openapi-starter-*-ui:2.3.0`。springdoc 对 Boot 版本线极敏感
（2.3.0 是 Boot 3.1/3.2 时代），大版本升级后它会**静默失效**：不报错，只是 `/v3/api-docs`
变成空文档。已统一为父 POM 的 `${springdoc.version}` = `2.8.17`。

## 5. 接入 OWASP 依赖漏洞扫描（建议 3）

新增 `security-scan` profile（**默认不激活**，因为它要拉 NVD 漏洞库，很慢）：

```bash
mvn -Psecurity-scan org.owasp:dependency-check-maven:check
```

`failBuildOnCVSS=7`，只卡高危及以上，避免一上来就被一堆中危噪声淹没。

## 6. 编译期唯一需要改的代码：HttpRequest#getMethodValue() 已被移除

`Utf8EncodingFilter` 用了 `original.getMethodValue()`（字符串）。Spring Framework 6.2
把它删了，`javap` 确认 `HttpRequest` 现在只剩 `HttpMethod getMethod()`：

```java
// 修复后
if (HttpMethod.POST.equals(original.getMethod())) {
```

这是全仓**唯一**一处因升级而编译不过的地方，其余 7 个模块零改动。

## 7. 新增守卫：DependencyVersionAlignmentTest（common-module，9 项）

静态层（解析 POM）+ 运行层（读取 classpath 上真实生效的版本）双层校验：

| # | 断言 |
|---|---|
| 1 | 父 POM 不得出现 `<spring-*.version>` 覆盖属性（白名单只有 `spring-boot.version` / `spring-cloud.version`） |
| 2 | 父 POM `dependencyManagement` 里的 Spring 官方构件不得带 `<version>`（BOM import 除外） |
| 3 | Boot 必须 ≥ 3.5.0（3.1/3.2/3.3/3.4 均已 EOL） |
| 4 | Boot ↔ Cloud release train 必须成对（内置官方兼容矩阵 3.2/3.3→2023、3.4→2024、3.5→2025） |
| 5 | 各模块 POM 不得给 Spring 官方构件写死版本 |
| 6 | `spring-boot-maven-plugin` 必须显式对齐 `${spring-boot.version}` |
| 7 | springdoc 版本必须统一引用 `${springdoc.version}` |
| 8 | 运行期 `SpringBootVersion` / `SpringVersion` / `SpringSecurityCoreVersion` 必须同属一个版本线 |
| 9 | pin 的 nimbus 版本必须等于 `spring-security-oauth2-jose` 发布 pom 里声明的版本 |

第 8 项是关键：它读的是**当前 classpath 上真正生效**的版本，而不是 POM 里写了什么 ——
"POM 写对了但被别处覆盖"这类情况也能兜住。

## 验证

| 项 | 结果 |
|------|------|
| `mvn -B -DskipTests compile`（全 8 模块） | BUILD SUCCESS（仅网关 1 处编译错误，已修） |
| 静态守卫 `DependencyVersionAlignmentTest`（9 项） | **9/9 通过** |
| 反向验证（父 POM + 7 个模块 POM 还原到 HEAD） | **8/9 变红**：版本线不在矩阵内、Boot 3.1.5 低于门槛、4 个覆盖属性、dependencyManagement pin 了 Spring 构件、插件未 pin、springdoc 分散硬编码、运行期 3.1.5 低于门槛、nimbus pin 9.37.3 ≠ 9.24.4 |
| 恢复修复后 | 9/9 全绿 |
| 全仓 `mvn -B test` | **BUILD SUCCESS，723 全绿**（原 714 + 新增 9） |
| `mvn dependency:tree` | 全仓 Spring 构件只有 3.5.16 / 6.2.19 / 6.5.11 / 3.3.16 一条线 |

> 反向验证里唯一没红的第 5 项（模块 POM 不得 pin Spring 构件）本来就不该红 —— 它守的是
> 另一种失效模式，HEAD 版本的模块 POM 确实没 pin。

## 遗留

1. **未在真实容器/真实数据库上做启动冒烟**。测试只覆盖了编译 + 723 个单测（其中 4 个
   `@SpringBootTest` 全在 gateway，已覆盖 WebFlux + Security + Cloud Gateway 的上下文装配）。
   建议上线前至少把一个 WebMVC 服务（如 auth-service，含 MyBatis-Plus + MySQL + Security）
   真起一次。
2. `mybatis-plus` 仍停在 3.5.5。已确认它的自动装配元数据是 Boot 3 风格
   （`META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`），
   升级风险低，但本次不与版本线升级捆绑，另立议题。
3. `testcontainers`（1.19.3）、`langchain4j`（0.35.0）、`resilience4j`（2.1.0）等第三方 pin
   本次未动 —— 它们不受 Spring BOM 管辖，与"混装版本线"无关。
4. `mvn -Psecurity-scan org.owasp:dependency-check-maven:check` 尚未实跑（需下载 NVD 库），
   首次运行会耗时较长，建议放 CI 周级任务。
