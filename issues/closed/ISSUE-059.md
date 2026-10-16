# ISSUE-059 · 依赖版本线混装：mybatis-plus 用了 Boot 2 线构件 + httpclient5 写死旧版，jar 一启动就崩

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-059 |
| 优先级 | **P0** |
| 模块 | 全模块（父 POM + 6 个服务） |
| 类型 | 依赖-版本线混装 |
| 状态 | **CLOSED**（已修复 · v1.39.1 · 2026-10-16） |
| 发现日期 | 2026-10-16 |
| 发现人 | 开发（重写一键启动脚本时实测启动，6 个服务全部启动即崩） |
| 修复人 | 开发 |
| 复核 | 开发（守卫 4 项 + 全仓测试 + 真实启动 6 服务全 UP） |

## 位置（原）

**甲：mybatis-plus 引的是 Boot 2 线构件**

- `pom.xml:31` — `<mybatis-plus.version>3.5.5</mybatis-plus.version>`
- `pom.xml:76`、`auth-service/pom.xml:52`、`common-module/pom.xml:88`、
  `notification-service/pom.xml:60`、`plan-service/pom.xml:56`、
  `planning-worker/pom.xml:56`、`trip-service/pom.xml:52`
  — 一律写的是 `com.baomidou:mybatis-plus-boot-starter`

**乙：planning-worker 把 httpclient5 写死在旧版本**

- `planning-worker/pom.xml:91` — `<version>5.3.1</version>`

## 问题描述（原始）

用重新写的一键启动脚本启动整个项目，**6 个服务全部启动即崩**，端口一个都不监听。

`logs\auth-service.log`（ab 两组服务表现一致，只是异常不同）：

```
2026-10-16 11:25:45.629 WARN ... AnnotationConfigServletWebServerApplicationContext
  - Exception encountered during context initialization - cancelling refresh attempt:
  org.springframework.beans.factory.BeanDefinitionStoreException:
  Invalid bean definition with name 'userPreferenceRepository'
  defined in URL [jar:nested:/D:/agent-trip-planner/auth-service/target/auth-service-1.0.0-SNAPSHOT.jar/!BOOT-INF/classes!/com/tripplanner/auth/repository/UserPreferenceRepository.class]:
  Invalid value type for attribute 'factoryBeanObjectType': java.lang.String
```

```
Caused by: java.lang.NoClassDefFoundError: org/apache/hc/client5/http/ssl/TlsSocketStrategy
  at org.springframework.boot.http.client.HttpComponentsHttpClientBuilder.<init>
  at org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder.detect
  at org.springframework.boot.autoconfigure.http.client.HttpClientAutoConfiguration.clientHttpRequestFactoryBuilder
```

而**同一份代码全仓 `mvn -B clean test` 是 BUILD SUCCESS**，`mvn -o package` 也能打包成功 ——
只有把包装好后真正运行才会炸。

## 原因分析

### 甲：构件名选错了线（影响 6 个服务）

1. `mybatis-plus-boot-starter`（不带 `spring-boot3` 前缀）是 **Spring Boot 2 线**的产物，
   它自己声明的传递依赖就是 `org.mybatis:mybatis-spring:2.1.2`：

   ```
   [INFO] \- com.baomidou:mybatis-plus-boot-starter:jar:3.5.5:compile
   [INFO]    \- org.mybatis:mybatis-spring:jar:2.1.2:compile
   ```

   Boot 3 线要用的构件名是 `mybatis-plus-spring-boot3-starter`（3.5.10.1 起带
   `mybatis-spring:3.0.4`）。

2. **Spring Framework 6.2 收紧了 `factoryBeanObjectType`**。6.2 起
   `AbstractAutowireCapableBeanFactory#getTypeForFactoryBean` 只接受 `Class` / `ResolvableType`，
   而 mybatis-spring 3.0.4 之前的 `ClassPathMapperScanner` 往这个属性里塞的是**接口名的 String**。
   触发点是 `AnnotationDependsOnDatabaseInitializationDetector` 去问每个 bean 的类型 ——
   于是崩在上下文刷新阶段，连端口都来不及监听。

3. 升级还带出一个编译期副作用：3.5.9+ 给 `BaseMapper` 新增了集合重载
   （`insert(Collection<T>)` / `updateById(Collection<T>)`），于是测试里原本合法的
   `insert(any())` / `updateById(ArgumentMatchers.any())` 变成**引用不明确**，
   `testCompile` 直接失败。

### 乙：越过 BOM 写死版本（影响 planning-worker）

`httpclient5` 由 `spring-boot-dependencies` BOM 管辖（Boot 3.5.16 → 5.5.2），
但 pom 里写死了 `5.3.1`。Boot 3.5 的 `HttpClientAutoConfiguration` 会**按 classpath 探测**
HttpClient5，命中后构造 `HttpComponentsHttpClientBuilder` —— 它的构造器直接引用
`org.apache.hc.client5.http.ssl.TlsSocketStrategy`，**这个类 5.4 才引入**，
5.3.1 上自然 `NoClassDefFoundError`。

### 共同点：为什么测试一直没发现

两处都只在**打包后的可执行 jar** 里才走到（`jar:nested:` 资源扫描 / 按 classpath 探测），
各服务单测不加载完整的 Web + MyBatis + HTTP 客户端上下文。
这正是"全仓绿 + 起不来"能长期并存的原因 —— 也是"必须有一步真正的端到端启动"的理由。

### 与 ISSUE-039 的关系

ISSUE-039 把 Boot 3.1.5 → 3.5.16、Cloud → 2025.0.3 时，只对齐了 Spring 官方那几条线
（Framework / Security / Kafka），漏掉了两类"贴着 Spring 走"的构件：
BOM 之外的第三方 starter（MyBatis），以及 BOM 之内但被显式写死版本的构件（httpclient5）。
它的守卫只检查 Spring 官方 groupId，对这两类都是盲区。

## 修复方案

1. 父 POM：`mybatis-plus.version` 3.5.5 → **3.5.10.1**，dependencyManagement 构件名换成
   `mybatis-plus-spring-boot3-starter`。
2. 6 个业务模块的 `artifactId` 同步换名（版本仍只在父 POM 管）。
3. 3 处歧义调用补上实参类型：
   - `InternalControllerIdempotencyTest` → `insert(any(Activity.class))` ×2
   - `TripServiceShareTokenDelegationTest` → `updateById(ArgumentMatchers.any(Trip.class))`
4. `planning-worker/pom.xml` 删掉 httpclient5 的 `<version>`，交回 BOM（5.5.2）。
5. 新增守卫 `MyBatisStarterAlignmentTest`（**5 项**）。它不只盯构件名，还把
   **运行期真实生效的 mybatis-spring 版本**与 **Spring Framework 大版本**绑成一条因果
   （6.2 起必须 ≥ 3.0.4）：以后 Framework 再升线会自己红，而不是等到打包启动才发现。
   第 5 项把"BOM 管辖的构件不得写死版本"泛化 —— 从 `~/.m2` 读 `spring-boot-dependencies`
   的发布 pom 拿到**真实构件清单**，再逐个模块交叉对账，httpclient5 那类缺陷从此有闸门。

## 改动文件

| 文件 | 改动 |
|---|---|
| `pom.xml` | `mybatis-plus.version` 3.5.5 → **3.5.10.1**；dependencyManagement 构件改名 + 注释说明为什么不能省 `spring-boot3` |
| `auth-service` / `common-module` / `notification-service` / `plan-service` / `planning-worker` / `trip-service` 的 `pom.xml` | `mybatis-plus-boot-starter` → `mybatis-plus-spring-boot3-starter`（6 处） |
| `planning-worker/pom.xml` | 删掉 httpclient5 的 `<version>5.3.1</version>`，交回 BOM 管辖 |
| `trip-service/.../InternalControllerIdempotencyTest.java` | 2 处 `insert(any())` → `insert(any(Activity.class))`；补 `Activity` import |
| `trip-service/.../TripServiceShareTokenDelegationTest.java` | 1 处 `updateById(any())` → `updateById(any(Trip.class))` |
| `common-module/src/test/.../deps/MyBatisStarterAlignmentTest.java` | **新增**守卫 5 项（4 项依赖线 + 1 项 BOM 管辖泛化） |
| `common-module/src/test/.../deploy/StartScriptSecretLeakTest.java` | 同步修正 1 条过严断言（见下） |

## 验证方式

- 依赖树收敛：
  `mybatis-plus-spring-boot3-starter:3.5.10.1` → `mybatis-spring:3.0.4`（原先 2.1.2）；
  `httpclient5` 由写死的 5.3.1 变为 BOM 的 **5.5.2**。
- **反向验证 A**（`git checkout HEAD` 还原 7 个 pom）：5 项中 **4 项如实变红**
  （父 POM 用 Boot 2 starter / 6 个模块仍引用 Boot 2 starter / classpath 上是 mybatis-spring 2.1.2 /
  planning-worker 写死 httpclient5:5.3.1）；第 5 项（MyBatis-Plus 不得写死字面版本）在旧版本下
  本就无 offender，绿属预期而非漏报。
- **反向验证 B**（语义退化实现）：把 httpclient5 退回写死 5.3.1 → BOM 闸门立刻变红。
  （先试的两种退化——"只查 com.baomidou 组"与"只扫一个模块"——都打到不了当前唯一 offender，
  全绿；按"退化没打到最危险位置就不是有效退化"的教训，换成退化实现本身。）
- 打包：`mvn -o -B -DskipTests package` BUILD SUCCESS。
- 真实启动：一键启动脚本按 4 层拉起 6 个服务，逐个 `/actuator/health` 判 UP ——
  **6/6 全 UP，耗时 86 秒**；`http://localhost:8086/` 返回 200 与 index.html。
- 全仓 `mvn -B clean test`：BUILD SUCCESS，**963 项全绿**
  （common 166 / auth 106 / trip 174 / plan 228 / worker 99 / notification 83 / gateway 107）。

## 留给后续的经验

1. **"BOM 管辖之外"的第三方 starter，也要跟着大版本线一起对齐**。
   判据很简单：它的构件名/依赖里带不带 `spring-boot3`、带进来的 `mybatis-spring` 是 2.x 还是 3.x。
2. **BOM 管辖之内的构件，也不要写版本**。写死的那一刻就把自己从 BOM 的保护里摘出来了，
   而且失效方式是"缺一个类"而不是"版本冲突报错"。
3. **能编译 / 能打包 ≠ 能启动**。凡是"打包后才会走到"的路径（jar 内资源扫描、SPI、
   按 classpath 探测自动配置），只有真起一次才算验证过。一键启动脚本因此不只是便利工具，
   它是这条链路上唯一的端到端闸门。
4. **新增的集合重载会在编译期制造歧义**。升级依赖后先跑 `testCompile`，越晚发现越像
   "自己写的代码有问题"。
5. **重写启动脚本撞红了 ISSUE-040 的两道既有闸门**（`StartScriptFalseReadyTest` /
   `StartScriptSecretLeakTest`）——它们盯的是真事实（健康判定、分层启动、密钥不落命令行），
   按事实改脚本命名与结构去适配；只对"主流程必须收敛为单一出口 `exit $exitCode`"这条
   **把实现细节当判据**的断言改为按语义判定（每个提前 exit 前必须已还原密钥，且末尾仍有统一出口）。
   既有的闸门被撞红是资产，不是阻碍。
6. **PowerShell 的 `Start-Process` 会在环境块里存在只差大小写的重复变量时直接失败**
   （报错是「无法创建子进程 … 字典中的关键字 https_proxy 所添加的关键字 HTTPS_PROXY」，
   完全不像环境问题）。启动脚本因此自带一段环境自愈：先枚举去重，再创建子进程。
