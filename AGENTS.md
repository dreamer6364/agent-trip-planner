# AGENTS.md - AI Agent 开发约束规范

本文件为 AI Agent 在本项目中工作时的约束文档，确保代码质量和一致性。

---

## 1. 项目概述

**项目名称**: Agent Trip Planner (TripForge)  
**项目类型**: AI 智能行程规划系统（微服务架构）  
**核心功能**: 用户输入自然语言行程需求，AI 自动生成结构化行程方案

---

## 2. 技术栈与版本要求

### 2.1 后端技术栈

| 技术 | 版本 | 说明 |
|------|------|------|
| Java | 21 (LTS) | 必须使用 |
| Spring Boot | 3.5.16 | 框架基础 |
| Spring Cloud | 2025.0.3 | 微服务治理 |
| Maven | 3.9.6（wrapper） | 构建工具；仓库自带 `mvnw` |
| MyBatis-Plus | 3.5.10.1 | 数据访问 |
| Flyway | Boot BOM 管理 | 数据库迁移（仅 trip-service 执行） |
| MySQL | 8.0 | 带 Spatial Extension |
| Redis | 7.x | 缓存/Session |
| Kafka | Confluent 7.5.0 | 消息队列（ZooKeeper 模式） |
| Lombok | 1.18.30 | 代码简化（必须） |
| MapStruct | 1.5.5.Final | 对象映射（推荐） |
| Hutool | 5.8.22 | 工具库 |
| LangChain4j | 0.35.0 | LLM 集成（plan-service） |

### 2.2 前端技术栈

> 2026-11-22 更正：早期版本曾要求「纯 JavaScript 无框架」，但 `frontend-new` 已实际采用
> Vue 3 + TypeScript + Vite 实现并持续演进。规范以当前主工程为准，避免文档与代码冲突。

- Vue 3（`<script setup lang="ts">`）、TypeScript、Vite（主工程 `frontend-new`）
- Pinia（状态管理）、Vue Router（路由）、vue-i18n（中英文案）
- Tailwind CSS
- Remix Icons
- **禁止**在 `frontend-new` 中混用 React / Angular；旧 `frontend/` 目录如存在仅作历史保留，不再新增功能

---

## 3. 代码规范

### 3.1 Java 编码规范

#### 必须遵守

```java
// 1. 所有实体类使用 Lombok
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("table_name")
public class TripEntity {
    @TableId(type = IdType.ASSIGN_UUID)
    private String id;
    
    @NotBlank(message = "标题不能为空")
    @Size(max = 200)
    private String title;
    
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    
    @TableField(fill = FieldFill.INSERT)
    private String createdBy;
}

// 2. Service 层使用 @Transactional 注解
@Service
@RequiredArgsConstructor
public class TripService {
    private final TripRepository tripRepository;
    
    @Transactional(rollbackFor = Exception.class)
    public Trip createTrip(TripCreateRequest request, String userId) {
        // 实现
    }
}

// 3. Controller 统一返回格式
@RestController
@RequestMapping("/api/trips")
@RequiredArgsConstructor
public class TripController {
    @PostMapping
    public ResponseEntity<ApiResponse<Trip>> createTrip(
            @Valid @RequestBody TripCreateRequest request,
            @AuthenticationPrincipal String userId) {
        // 实现
    }
}
```

#### 命名约定

| 类型 | 规范 | 示例 |
|------|------|------|
| 实体类 | `Xxx` | `Trip`, `Activity` |
| Repository | `XxxRepository` | `TripRepository` |
| Service | `XxxService` | `TripService` |
| Controller | `XxxController` | `TripController` |
| DTO Request | `XxxRequest` | `TripCreateRequest` |
| DTO Response | `XxxResponse` | `TripResponse` |
| 常量 | `UPPER_SNAKE_CASE` | `MAX_RETRY_COUNT` |
| 方法 | `camelCase` | `getTripById()` |
| 变量 | `camelCase` | `tripList` |

#### 包结构

```
com.tripplanner.{module}.controller    # 控制器
com.tripplanner.{module}.service       # 业务逻辑（当前工程不强制 service.impl 分层）
com.tripplanner.{module}.repository    # 数据访问
com.tripplanner.{module}.entity        # 实体类
com.tripplanner.{module}.dto           # 数据传输对象
com.tripplanner.{module}.config        # 配置类
com.tripplanner.{module}.exception     # 异常定义
com.tripplanner.{module}.constant      # 常量
```

### 3.2 前端编码规范

主工程 `frontend-new` 使用 Vue 3 + TypeScript，以下为强制约定：

```vue
<script setup lang="ts">
// 1. 组件统一使用 <script setup lang="ts">，组合式 API
import { ref, computed } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { useTripStore } from '@/stores/trip'
import { planApi } from '@/api/plan'

const { t } = useI18n()
const router = useRouter()
const tripStore = useTripStore()
const isSubmitting = ref(false)
const canSubmit = computed(() => !isSubmitting.value)

// 2. API 调用统一走 @/api/* 封装（含 token 注入、401 刷新、错误归一化）
async function submit() {
  if (!canSubmit.value) return
  isSubmitting.value = true
  try {
    const trip = await tripStore.createTrip(payload)
    router.push(`/trips/${trip.id}/planning`)
  } finally {
    isSubmitting.value = false
  }
}
</script>
```

- 文案必须走 `vue-i18n`，新增文案需同时补齐 `zh-CN.json` / `en-US.json`。
- 跨页面状态放 Pinia store，不在组件里直接读写 `localStorage` 中的 token。
- DOM 操作仅在确实需要时使用 `ref`，命名保持语义化（如 `tripForm`、`itineraryContainer`）。

---

## 4. 架构约束

### 4.1 微服务职责边界

| 服务 | 职责 | 禁止事项 |
|------|------|----------|
| **Gateway** | 路由、鉴权、限流 | 禁止业务逻辑 |
| **Auth Service** | 用户认证、JWT | 禁止行程相关逻辑 |
| **Trip Service** | 行程 CRUD、版本管理 | 禁止 AI/LLM 调用 |
| **Plan Service** | 输入解析、任务创建、LLM/Agent、地图能力 | 禁止写行程/版本表（只写自己的 `planning_tasks`、`geocode_cache`） |
| **Planning Worker** | 求解优化、路线补全、结果回写 | 禁止暴露业务 HTTP 接口（仅 Actuator） |
| **Notification Service** | 通知持久化、WebSocket/STOMP 推送 | 禁止行程/规划业务 |

### 4.2 服务间通信

```java
// ✅ 正确: 通过 Kafka 异步通信（topic 以 planning.* 为准）
kafkaTemplate.send("planning.jobs", planningJob);

// ✅ 正确: 通过 HTTP 调用其他服务
@FeignClient(name = "trip-service")
public interface TripClient {
    @GetMapping("/api/internal/trips/{id}")
    Trip getTripById(@PathVariable String id);
}

// ❌ 禁止: 直接访问其他服务的数据库
// ❌ 禁止: 服务间循环依赖
```

### 4.3 数据库规范

```sql
-- 表名: 小写下划线，复数形式
CREATE TABLE trips (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    title VARCHAR(200) NOT NULL COMMENT '行程标题',
    user_id BIGINT NOT NULL COMMENT '用户ID',
    status ENUM('DRAFT', 'PUBLISHED', 'ARCHIVED') DEFAULT 'DRAFT',
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    deleted_at TIMESTAMP NULL COMMENT '软删除',
    INDEX idx_user_id (user_id),
    INDEX idx_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 必须使用软删除
-- 必须包含 created_at, updated_at
-- 必须有合理的索引
```

---

## 5. 安全规范

### 5.1 敏感信息处理

```java
// ✅ 正确: 使用环境变量
@Value("${amap.api.key}")
private String amapApiKey;

// ❌ 禁止: 硬编码密钥
private String apiKey = "abc123";  // 绝对禁止

// ❌ 禁止: 日志输出敏感信息
log.info("User password: {}", password);  // 禁止
```

### 5.2 认证授权

- JWT RS256 非对称加密
- Access Token: 30分钟有效期
- Refresh Token: 7天有效期
- 所有 API 需认证（除白名单路径）
- RBAC 权限控制

### 5.3 输入验证

```java
// 所有用户输入必须验证
@PostMapping
public ResponseEntity<?> createTrip(
        @Valid @RequestBody TripCreateRequest request) {
    // @Valid 触发 JSR 380 验证
}

// DTO 中定义验证规则（与现有 CreateTripRequest 一致）
public class TripCreateRequest {
    @Size(max = 200, message = "标题长度不能超过 200 字符")
    private String title;

    @NotBlank(message = "行程描述不能为空")
    @Size(max = 10000, message = "描述长度不能超过 10000 字符")
    private String rawInput;

    @NotNull(message = "开始时间不能为空")
    private LocalDateTime timeStart;

    @NotNull(message = "结束时间不能为空")
    private LocalDateTime timeEnd;
}
```

---

## 6. 测试规范

### 6.1 测试结构

当前工程**没有** `unit/`、`integration/`、`e2e/` 分层目录，测试类直接放在各模块标准的
`src/test/java` 下，按被测包组织（如 `service/`、`controller/`、`security/`）。新增测试沿用
现有包路径即可，不要为了“分层”另建一套目录。

- 单元测试：JUnit 5 + Mockito + AssertJ，不依赖外部服务。
- 上下文测试：`@SpringBootTest` + 进程内桩（参考 gateway 的 `StubDownstreamServers`）。
- 端到端脚本：根目录 `e2e-*.js` / `scripts/verify-*.mjs`，需服务已启动，不作为 CI 必跑项。

### 6.2 测试命名

```java
class TripServiceTest {
    @Test
    @DisplayName("创建行程 - 正常场景 - 应返回行程ID")
    void createTrip_normalCase_shouldReturnTripId() {
        // Given
        TripCreateRequest request = createValidRequest();
        String userId = "user-1";
        
        // When
        Trip result = tripService.createTrip(request, userId);
        
        // Then
        assertThat(result).isNotNull();
        assertThat(result.getId()).isNotNull();
    }
    
    @Test
    @DisplayName("创建行程 - 标题为空 - 应抛出异常")
    void createTrip_emptyTitle_shouldThrowException() {
        // 测试异常场景
    }
}
```

### 6.3 测试覆盖率要求

| 模块 | 最低覆盖率 |
|------|-----------|
| Service 层 | 80% |
| Repository 层 | 70% |
| Controller 层 | 60% |
| 工具类 | 90% |

---

## 7. Git 提交规范

### 7.1 提交信息格式

```
<type>(<scope>): <subject>

<body>

<footer>
```

### 7.2 Type 类型

| Type | 说明 | 示例 |
|------|------|------|
| feat | 新功能 | feat(trip): 添加行程版本管理 |
| fix | 修复 Bug | fix(auth): 修复 JWT 过期验证问题 |
| docs | 文档更新 | docs: 更新 API 文档 |
| style | 代码格式 | style: 格式化代码 |
| refactor | 重构 | refactor(plan): 重构输入解析逻辑 |
| test | 测试 | test: 添加 TripService 单元测试 |
| chore | 构建/工具 | chore: 更新 Maven 依赖 |

### 7.3 示例

```
feat(trip): 添加行程分享功能

- 实现分享链接生成
- 添加分享权限控制
- 支持设置分享有效期

Closes #123
```

---

## 8. 文档规范

### 8.1 代码注释

```java
/**
 * 行程规划服务
 * 
 * 负责行程的创建、查询、更新、删除等核心业务逻辑。
 * 支持行程版本管理和增量更新。
 * 
 * @author TripForge Team
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor
public class TripService {
    
    /**
     * 创建新行程
     * 
     * @param request 行程创建请求
     * @param userId 用户ID
     * @return 创建的行程信息
     * @throws BusinessException 当用户行程数超过限制时
     */
    @Transactional(rollbackFor = Exception.class)
    public Trip createTrip(TripCreateRequest request, String userId) {
        // 实现
    }
}
```

### 8.2 API 文档

- 使用 SpringDoc OpenAPI 3.0
- 所有 Controller 添加 `@Tag` 和 `@Operation` 注解
- 示例：

```java
@Tag(name = "行程管理", description = "行程的CRUD操作")
@RestController
@RequestMapping("/api/trips")
public class TripController {
    
    @Operation(summary = "创建行程", description = "根据用户输入创建新行程")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "200", description = "创建成功"),
        @ApiResponse(responseCode = "400", description = "参数错误")
    })
    @PostMapping
    public ResponseEntity<ApiResponse<Trip>> createTrip(...) {
    }
}
```

### 8.3 版本文档（强制）

**每次功能变化都必须当场写入版本文档，不允许攒批、不允许事后补记。**

| 变更类型 | 写入文件 | 版本号变化 |
|----------|----------|-----------|
| 新功能 / 功能增强 / 重构 / 优化 | `docs/CHANGELOG.md` | 次版本 +1（如 1.12.0 → 1.13.0） |
| Bug 修复 / 部署修复 / 数据修复 | `docs/BUGFIX.md` | 修订号 +1（如 1.12.0 → 1.12.1） |
| 同一轮改动既有功能又有修复 | 两份文件都写，**版本号保持一致** | 按主要变更类型取号 |

规则：

1. 条目一律**追加在文件最上方**（紧随 `---` 之后），格式 `## [版本号] - YYYY-MM-DD`
2. 条目须包含：改动点、涉及文件、原因/设计要点、**验证方式与结果**（可附验证表格）
3. 版本号三段十进制，基线 1.11.0，只增不改历史条目
4. 涉及前端功能改动时，必须同步执行并在验证结果中登记：
   `npm run build` → `robocopy frontend-new\dist gateway\src\main\resources\static /MIR` → `.\mvnw.cmd -o package -DskipTests` → `.\start-all.ps1 -Action restart`
5. 完成变更后自查：`docs/CHANGELOG.md` / `docs/BUGFIX.md` 顶部是否已有本次版本号条目

---

## 9. 性能规范

### 9.1 数据库

- 避免 N+1 查询，使用 JOIN 或批量查询
- 大表必须有索引
- 分页查询使用游标分页（大数据量）

```java
// ✅ 正确: 一次批量查询（MyBatis-Plus 注解 SQL）
@Select("SELECT * FROM activities WHERE trip_id = #{tripId} ORDER BY seq")
List<Activity> findByTripId(@Param("tripId") String tripId);

// ✅ 正确: 列表场景批量加载关联数据，避免逐条查询
Map<String, List<Activity>> byTrip = activityRepository.findByTripIds(tripIds)
        .stream().collect(Collectors.groupingBy(Activity::getTripId));

// ❌ 禁止: 循环里逐条查（N+1）
for (Trip trip : trips) {
    activities.addAll(activityRepository.findByTripId(trip.getId()));
}
```

### 9.2 缓存使用

```java
// 热点数据使用 Redis 缓存
@Cacheable(value = "trip", key = "#tripId", unless = "#result == null")
public Trip getTripById(String tripId) {
    return tripRepository.selectById(tripId);
}

// 缓存失效
@CacheEvict(value = "trip", key = "#tripId")
public void deleteTrip(String tripId) {
    tripRepository.deleteById(tripId);
}
```

### 9.3 异步处理

```java
// 耗时操作使用异步
@Async("taskExecutor")
public void sendNotification(String userId, String message) {
    // 异步发送通知
}

// 或通过 Kafka 异步
kafkaTemplate.send("notifications", notificationEvent);
```

---

## 10. 部署规范

### 10.1 环境变量

所有配置通过环境变量注入，禁止在代码中硬编码：

```yaml
# application.yml
spring:
  datasource:
    url: ${DB_URL:jdbc:mysql://localhost:3306/trip_planner}
    username: ${DB_USER:root}
    password: ${DB_PASSWORD:}

redis:
  host: ${REDIS_HOST:localhost}
  port: ${REDIS_PORT:6379}

amap:
  api-key: ${AMAP_API_KEY}
```

### 10.2 Docker 规范

```dockerfile
# 使用多阶段构建
FROM eclipse-temurin:21-jre AS runtime
WORKDIR /app
COPY target/*.jar app.jar
# 按实际服务端口替换（如 gateway 8086）
EXPOSE 8086
ENTRYPOINT ["java", "-jar", "app.jar"]
```

---

## 11. 禁止事项

### 11.1 代码层面

- ❌ 禁止使用 `System.out.println()`，必须使用 SLF4J
- ❌ 禁止在 Controller 写业务逻辑
- ❌ 禁止使用 `@SuppressWarnings` 忽略警告
- ❌ 禁止提交未处理的异常
- ❌ 禁止使用 `Thread.sleep()` 处理并发
- ❌ 禁止硬编码配置值

### 11.2 架构层面

- ❌ 禁止服务间直接访问数据库
- ❌ 禁止循环依赖
- ❌ 禁止在 Service 层处理 HTTP 请求
- ❌ 禁止在代码中存储密码/密钥

### 11.3 安全层面

- ❌ 禁止日志输出敏感信息（密码、Token、密钥）
- ❌ 禁止使用不安全的加密算法（MD5、SHA1）
- ❌ 禁止禁用 CSRF/XSS 防护
- ❌ 禁止使用 `*` 通配符查询

---

## 12. 代码审查清单

每次提交前，确保：

- [ ] 代码符合命名规范
- [ ] 添加了必要的注释
- [ ] 通过 Lint 检查
- [ ] 单元测试通过
- [ ] 无敏感信息泄露
- [ ] 异常处理完善
- [ ] 无循环依赖
- [ ] 数据库变更已添加索引

---

## 13. 常用命令

```powershell
# Windows（仓库自带 wrapper，无需预装 Maven）
.\mvnw.cmd clean compile
.\mvnw.cmd -o test
.\mvnw.cmd -o package -DskipTests
.\mvnw.cmd -o -pl trip-service test -Dtest=TripServiceTest
.\mvnw.cmd spotless:apply
.\mvnw.cmd spring-boot:run -pl trip-service

# Linux / macOS 把 .\mvnw.cmd 换成 ./mvnw
```

---

## 14. 参考文档

- [Spring Boot 官方文档](https://spring.io/projects/spring-boot)
- [Spring Cloud 官方文档](https://spring.io/projects/spring-cloud)
- [MyBatis-Plus 官方文档](https://baomidou.com/)
- [LangChain4j 官方文档](https://docs.langchain4j.dev/)

---

**最后更新**: 2026-12-09
**维护者**: TripForge Team
