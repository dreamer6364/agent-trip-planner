# ISSUE-002 · auth-service 自身 JWT 校验完全不验签，任意伪造令牌可接管任意账号

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-002 |
| 优先级 | **P0** |
| 模块 | auth-service |
| 类型 | 安全-认证 |
| 状态 | **CLOSED**（已修复） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发（TripForge Dev Agent） |
| 修复日期 | 2026-10-08 |
| 验证版本 | 1.38.2 |

## 实际改动

**一句话摘要**：`JwtConfig` 的死 `JwtDecoder` bean 改为强校验 decoder（RSA 验签 + 默认时间戳校验 + 强制 exp），`JwtTokenService` 删除手写 base64 解析（`parseClaims`）并全程改用 `jwtDecoder.decode()`，auth-service 的 JWT 校验从「完全不验签」变为「验签 + 强制过期校验、fail-closed」。

- 提交信息：`fix(auth): JWT 校验改用 JwtDecoder 强验签并强制 exp`
- 改动文件：
  - `auth-service/src/main/java/com/tripplanner/auth/config/JwtConfig.java` — `jwtDecoder` bean 由裸 `NimbusJwtDecoder.build()` 改为 `JwtValidators.createDefault()`（保留默认 60s clock skew）+ 自定义 exp 必填 validator 的 `DelegatingOAuth2TokenValidator`；明确不启用 iss/aud 校验（属 ISSUE-025）
  - `auth-service/src/main/java/com/tripplanner/auth/service/JwtTokenService.java` — 注入 `JwtDecoder`；**删除** `parseClaims()`（手写 base64 丢弃签名段）与不再使用的 `jsonUtils` 字段及 import；`decodeToken()` 改为单行 `jwtDecoder.decode(token)`（删除 exp 缺失兜底、硬编码 `.header("alg","RS256")`、手写拆段）；`getAuthentication()` 改为验签后按 `jwt.getSubject()/getClaim()` 构造；`validateToken()` catch 全部异常一律返回 `false`（fail-closed），日志仅 `log.debug(e.getMessage())`，不含令牌/密钥内容
  - 新增测试：`auth-service/src/test/java/com/tripplanner/auth/service/JwtTokenServiceTest.java`（9 例：TC-01 正常令牌 / TC-02 篡改 payload / TC-03 alg=none / TC-04 异私钥签发 / TC-05 缺 exp / TC-06 已过期 / TC-07 畸形与 null 输入 / TC-08 伪造提权 + 异常输入恒 false 补充用例；不依赖 Spring 容器与 Docker）
- 设计要点（与任务单的差异已说明）：
  - 修复前复现用的临时 `JwtTokenServiceReproTest`（3 例，取证输出见下表）在取证后**已删除**，任务单 §11.4 限定「本轮只允许一个新测试文件」，三类伪造输入的正式断言收编于 `JwtTokenServiceTest` 的 TC-02 / TC-03 / TC-08；
  - `validateToken()` 的 catch 采用 `Exception`（覆盖任务单要求的 `JwtException | IllegalArgumentException` 及任何意外异常），语义仍为「任何异常一律 false」；
  - 任务单 §九.3 写「走 http://localhost:8080」，但本机网关实际端口为 **8086**（8080 被另一进程占用），已按 8086 完成经网关链路验证，网关与 auth-service 公钥同源（classpath 同一对密钥），真实令牌 200、伪造/过期令牌 401；
  - 服务级验证起的是本轮新打包的 auth-service（8081）与 gateway（8086），并注入 `GATEWAY_INTERNAL_TOKEN`；Docker 未运行（无 Kafka），仅影响 planning-worker / notification，不在本单回归范围。
- 验证结果（2026-10-08）：

| 项 | 结果 |
|----|------|
| 修复前复现 `mvn -o -pl auth-service -am test`（临时复现测试） | **Tests run: 3, Failures: 3**（篡改 payload 判有效、alg=none 判有效、伪造 ADMIN 获得 ROLE_ADMIN），日志 `issue002-prefix.log` |
| 修复后 `mvn -o -pl auth-service -am test` | BUILD SUCCESS：auth-service **19/19**（`JwtTokenServiceTest` 9 + `AvatarStorageServiceTest` 10）+ common-module **21/21** |
| 服务端复现（直连 :8081 `/api/auth/me`） | 篡改 payload / alg=none / 真密钥过期签名 → 全部 **401**，无法重现 |
| 登录态主链路（§9.1/§9.2） | register / login / refresh / logout / GET\|PUT `/api/auth/me` / PUT `/me/password` 全 **200**，改密后新密码登录 OK；真实令牌 200、过期令牌 401 |
| 经网关链路（§9.3，8086） | login 200、真实令牌 `/api/auth/me` 200、伪造（alg=none）与过期令牌 401 |
| 跨服务调用点（§9.4） | `GET /api/users/names?ids=<uuid>` → 200 返回作者名映射 |
| 过滤器断点（§9.5） | `/actuator/health` 200、`/v3/api-docs` 200、`/swagger-ui/index.html` 200、头像公开读取 404（非 500） |
| 静态自证（§5.4） | `grep Base64.getUrlDecoder auth-service/src/main/java` 0 命中；`jwtDecoder` 真实注入（`JwtTokenService.java:38/92/101`）；全仓 `new JwtTokenService(` 仅测试构造一处 |
| 改动面 | 仅 auth-service 2 个主文件 + 1 个新测试；未改 gateway / common-module / 其它服务；接口契约零变化（`docs/API.md` 无需更新） |

- 文档：`docs/BUGFIX.md` 已登记 1.38.2（纯修复，按 AGENTS.md §8.3 不写 `docs/CHANGELOG.md`）

## 位置

auth-service/.../service/JwtTokenService.java:83-127（修复前行号；修复后 `parseClaims` 已删除）；auth-service/.../security/JwtAuthenticationFilter.java:51-54（调用点，未改动）；auth-service/.../config/JwtConfig.java:86-89（修复前行号）

## 问题描述

parseClaims 把 token 按 '.' 拆三段后，只 base64 解 payload，签名段 parts[2] 被完全丢弃，全文件从未有任何 RSA 验签调用。JwtConfig 中定义了 jwtDecoder bean 却从未注入使用（死 bean）。此外 exp 缺失时默认放行，且硬编码 header alg=RS256 掩盖真实算法。

## 代码证据

```
JwtTokenService.java:83-92
  public Map<String,Object> parseClaims(String token) {
      String[] parts = token.split("\\.");
      String payload = new String(Base64.getUrlDecoder().decode(parts[1]));  // parts[2] 丢弃
      return jsonUtils.fromJson(payload, Map.class);
  }
JwtTokenService.java:96-104  if (expiresAt == null) { expiresAt = now.plus(...) }  // 无 exp 也算有效
JwtTokenService.java:110-115 .header("alg", "RS256")  // 无论真实算法
```

## 影响

凡是能绕过网关直连 auth-service:8081 的场景（容器网络横向移动、本机端口未隔离、其他微服务调用）均可完全接管任意账号。当前网关是唯一有效验签点，一旦绕过全盘失守。

## 复现 / 触发条件

python 构造 header={'alg':'none'} payload={'sub':'<受害者UUID>','roles':['ADMIN']} 签名填任意字符，Authorization: Bearer <token> 直连 :8081 的 /api/auth/me（修复前返回 200 且带 ROLE_ADMIN；修复后 401，见上方验证结果表）

## 修复建议

1) JwtTokenService 注入 JwtConfig 已存在的 JwtDecoder（NimbusJwtDecoder.withPublicKey），删除手写 parseClaims；
2) 删除 exp 缺失时的默认放行分支；
3) 删除硬编码 alg 头；
4) 配置 JwtDecoder 的 validator 校验 exp/nbf。
