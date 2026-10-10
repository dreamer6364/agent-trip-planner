# ISSUE-025 · JWT 未校验 iss / aud，issuer 配置形同虚设

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-025 |
| 优先级 | **P1** |
| 模块 | gateway / auth-service |
| 类型 | 安全-认证 |
| 状态 | **CLOSED**（已修复并回归验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复日期 | 2026-10-10 |
| 修复版本 | 1.38.25 |
| 验证人 | 测试 |

## 位置

gateway/.../config/SecurityConfig.java:79-96；auth-service/.../config/JwtConfig.java:86-89；auth-service/.../service/JwtTokenService.java:53

## 问题描述

NimbusReactiveJwtDecoder.withPublicKey().build() 默认只装 JwtTimestampValidator（exp/nbf），不校验 issuer 与 audience。签发时确实写了 issuer（配置 trip-planner），但接收端从不校验。

## 代码证据

```
gateway/SecurityConfig.java:92
  return NimbusReactiveJwtDecoder.withPublicKey(publicKey).build();   // 未 setJwtValidator
JwtTokenService.java:53  .issuer(jwtConfig.getIssuer())   // 签了不验
```

## 影响

任何持有同一 RSA 公钥的组件签发的令牌均可被互认；多租户或引入第三方签发者时无法隔离；跨环境（测试签发 → 生产接受）令牌混用。已确认 gateway 与 auth-service 的 public_key.pem MD5 完全一致。

## 复现 / 触发条件

用测试环境签发的 token 访问生产网关，观察是否通过

## 修复方案（已落地）

### 0. 先说清楚一件事：iss / aud 校验 ≠ 跨环境隔离

issue 描述里提到「已确认 gateway 与 auth-service 的 `public_key.pem` MD5 完全一致」——
这在同一个仓库里是**预期行为**（签发方私钥、接收方公钥本就该配对），真正的问题是
**接收端从不校验 iss**。修完之后仍需清楚：

> 若两个环境共用同一把 RSA key **且** `jwt.issuer` / `jwt.audience` 也配成同一个值，
> 令牌依然可以跨环境互认。iss / aud 校验解决的是"同 key 下区分签发者意图"，
> 真正的隔离要靠**各环境独立的密钥 + 独立的 issuer**。

因此本次把 `jwt.issuer` / `jwt.audience` 全部改为环境变量可覆盖（`JWT_ISSUER` / `JWT_AUDIENCE`），
默认值只保留给本地开发，并在 yml 里写明这条约束。kid / JWKS 密钥轮换记为技术债。

### 1. 统一校验器收口到 common-module

新增 `com.tripplanner.common.security.JwtClaimValidators`：

- `strict(issuer, audience)` —— 组合四个维度，任一不满足即拒绝（fail-closed）：
  1. `JwtValidators.createDefaultWithIssuer(issuer)`（内含 60s clock skew 的时间戳校验）
  2. `expiryRequired()`（ISSUE-002 的成果：缺 exp 直接拒，**不许留在"永久有效"**）
  3. `audienceContains(audience)`
- `strictDecoder(RSAPublicKey, issuer, audience)` —— 连解码器装配方式一起收口，
  避免某个服务漏调 `setJwtValidator`（这个坑本 issue 就是这么踩出来的）

> **gateway 能否复用？能。** 一开始以为网关不依赖 common-module，写了份副本；
> 实际上 gateway 依赖它，只是 `exclusions` 掉了 `spring-boot-starter-web`
> （排掉 Tomcat，保留 WebFlux 应用类型）。副本已删除，现三处共用同一份实现。
> common-module 为此新增 `spring-security-oauth2-jose` 依赖。

### 2. 签发端补 `aud`

`JwtTokenService.generateAccessToken` 此前只写 `iss`，**不写 `aud`**。
接收端一旦开始校验 audience，自家签的令牌会被自家服务全拒 —— 必须同步补上。

`JwtConfig` 新增 `jwt.audience`（默认 `trip-planner-api`）及其 getter。

### 3. 三处接收端全部挂校验器

| 服务 | 位置 | 改动 |
|---|---|---|
| auth-service | `JwtConfig.jwtDecoder` | `JwtValidators.createDefault()` → `JwtClaimValidators.strictDecoder(...)` |
| gateway | `SecurityConfig.jwtDecoder` | `NimbusReactiveJwtDecoder.build()` 后不再"裸奔"，补 `setJwtValidator` |
| notification-service | `JwtConfig.createStrictDecoder` | 签名加 issuer / audience 参数，内部同样走 `strictDecoder` |

### 4. 配置

三个服务的 `application.yml` 统一：

```yaml
jwt:
  issuer: ${JWT_ISSUER:trip-planner}
  audience: ${JWT_AUDIENCE:trip-planner-api}
```

## 验证证据

**修复前**（把 `auth-service/JwtConfig`、`auth-service/JwtTokenService`、`gateway/SecurityConfig`、
`notification-service/JwtConfig` 四处还原到 HEAD，其余保持修复版，跑同一批用例）：

```
gateway   SecurityConfigJwtValidatorTest.foreignIssuerToken_mustBeRejectedByGateway
          Expected JwtValidationException to be thrown, but nothing was thrown.
gateway   SecurityConfigJwtValidatorTest.wrongAudienceToken_mustBeRejectedByGateway
          Expected JwtValidationException to be thrown, but nothing was thrown.
auth      JwtTokenIssuerAudienceTest.foreignIssuerToken_mustBeRejectedByOwnDecoder
          Expected JwtValidationException to be thrown, but nothing was thrown.
auth      JwtTokenIssuerAudienceTest.generatedToken_shouldCarryIssuerAndAudience
          audience 不匹配：期望包含 trip-planner-api，实际为 null
notify    NotificationForeignIssuerBeforeTest.foreignIssuer_mustBeRejected
          Expected JwtValidationException to be thrown, but nothing was thrown.
```

即：**uat 环境签发的令牌在三个接收端全部照收，且签发端根本不写 `aud`**。

**修复后**：新增 19 例（`JwtClaimValidatorsTest` 10 / `JwtTokenIssuerAudienceTest` 4 /
`SecurityConfigJwtValidatorTest` 3 / 握手拦截器新增 TC-05b、TC-05c 2 例）。
common-module **71/71**、auth-service **45/45**、gateway **19/19**、
notification-service **45/45** 全通过；连带回归 trip-service **149/149**、
plan-service **124/124**、planning-worker **45/45**，全仓库 BUILD SUCCESS。

## 修复建议（原始）

1) 配置 JwtValidators.createDefaultWithIssuer(issuer) 并 setJwtValidator；
2) 增加 audience 校验；
3) 建议引入 kid 与 JWKS，支持密钥轮换。
