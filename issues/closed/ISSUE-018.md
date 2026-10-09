# ISSUE-018 · ActivityRepository.insertBatch / deleteByVersionId 无 SQL 绑定，分支行程接口必现 500

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-018 |
| 优先级 | **P1** |
| 模块 | trip-service / init-sql |
| 类型 | 功能-阻塞 |
| 状态 | **CLOSED**（已修复并验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复版本 | **1.38.18** |
| 修复日期 | 2026-10-09 |
| 提交 | ISSUE-018 修复（`ActivityRepository` 补 SQL 绑定 + `activities.slogan` 补全） |
| 复核签字 | 测试（2026-10-09） |

## 位置

`trip-service/.../repository/ActivityRepository.java:29-37`；
`trip-service/.../service/TripVersionService.java:322-331`（`copyActivities`）；
`init-sql/01_schema.sql`、`init-sql/04_migration_20260926.sql`

## 问题描述

两个方法既没有 `@Insert`/`@Delete` 注解，全模块也没有任何 mapper XML
（`trip-service/src/main/resources` 下只有 `application.yml`），而 MyBatis-Plus 的
`BaseMapper` 不含 `insertBatch`。MyBatis 是懒解析的：没有语句绑定的方法在**启动期完全静默**，
只有真正被调用时才抛异常。调用链为 `forkFromVersion → copyActivities → insertBatch`。

### 代码证据（修复前）

```java
// ActivityRepository.java:29-37
int insertBatch(@Param("list") List<Activity> list);          // 无 @Insert，无 XML
int deleteByVersionId(@Param("versionId") String versionId);  // 同样无 SQL

// TripVersionService.java:322-331
private void copyActivities(String sourceVersionId, String targetVersionId) {
    List<Activity> activities = activityRepository.findByVersionId(sourceVersionId);
    if (activities != null && !activities.isEmpty()) {
        for (Activity act : activities) { act.setId(...); act.setVersionId(targetVersionId); }
        activityRepository.insertBatch(activities);   // ← 运行到这里才炸
    }
}

find trip-service/src/main/resources -name '*.xml' → 空
```

## 影响

调用 `POST /api/trips/{id}/versions/{n}/fork` 抛
`org.apache.ibatis.binding.BindingException: Invalid bound statement (not found)`
→ HTTP 500，分支功能完全不可用。因为懒解析，这个问题在启动日志里没有任何线索，
只能在 QA 真正调用 fork 时暴露。

## 修复方案

### 1. 补齐 SQL 绑定（`ActivityRepository`）

- `insertBatch` 写成**一条多值 INSERT**（`<script><foreach>` 单趟往返，而非循环逐条 insert）：
  列清单按 `Activity` 实体与 `activities` 表**逐列对齐**（22 列），
  `created_at` **不入列**，交给列的默认值 `CURRENT_TIMESTAMP(6)`；
  `id` 由调用方（`copyActivities`）生成，保持显式赋值
- `deleteByVersionId` 补 `@Delete`

```java
@Insert("<script>" +
        "INSERT INTO activities (id, version_id, seq, poi_id, poi_name, poi_category, poi_location, poi_address," +
        "  activity_type, priority, time_window_start, time_window_end, ... status, transport_mode," +
        "  travel_duration_min, notes, slogan) VALUES " +
        "<foreach collection='list' item='item' separator=','> (#{item.id}, ...) </foreach></script>")
int insertBatch(@Param("list") List<Activity> list);

@Delete("DELETE FROM activities WHERE version_id = #{versionId}")
int deleteByVersionId(@Param("versionId") String versionId);
```

> 注：`created_at` 不在插入列里，因此不依赖 MyBatis-Plus 的 `MetaObjectHandler` 自动填充
> （自定义 `@Insert` 语句是否走自动填充在不同 MP 版本上行为不一致）。
> 空列表会产生非法 SQL，调用方（`copyActivities`）已有非空判断。

### 2. `activities.slogan` 补列（init-sql）

`Activity` 实体有 `slogan` 字段，多个写入路径（含 MP 自动生成的 insert）必然会带上该列，
而 01_schema 没有定义 —— 全新建库后任何活动项写入都会
`Unknown column 'slogan'`，与 ISSUE-013 同出一辙。

- `01_schema.sql` 的 `activities` 增加 `slogan VARCHAR(500) NULL`
- `04_migration_20260926.sql` 新增第 4 节，用既有的 `tp_add_column_if_absent` 幂等补列
  （类型与线上一致 varchar(500)）

> 与 ISSUE-037（schema 与实体系统性对齐）同源，本次只补齐 fork 链路真正依赖的那一列；
> `poi_location` 三方类型不一致（schema POINT / 实体 String / 线上 varchar）留给 ISSUE-037。

### 3. 回归闸门（防同类 defect 复发）

新增 `MapperSqlBindingGuardTest`：扫描 repository 包下全部 `@Mapper` 接口，
在 headless `MybatisConfiguration` 里注册后逐个方法断言语句已注入 ——
「写了方法却没有 SQL」从此在 CI 里现形，不再等到运行时。

> 当前只覆盖 trip-service 的 repository 包；其余模块（plan / notification / auth）尚未纳入扫描。

## 验证

### 修复前后对照（同一组用例）

| | 修复前（`git show HEAD:...ActivityRepository.java`） | 修复后 |
|---|---|---|
| `ActivityRepositorySqlBindingTest` | **3 例 → 2 失败 + 1 报错**（`hasStatement == false`） | **3/3 通过** |

报错信息即为失效链路的入口：
`[insertBatch 必须绑定 SQL，否则 fork 调用时会抛 Invalid bound statement]`。

### 真实数据库执行（非仅单测）

在按 init-sql 全新建立的临时库上执行 MyBatis 生成的同形 SQL：

| 步骤 | 结果 |
|---|---|
| 3 行批量 INSERT | `inserted=3`，`created_at_filled=1`（默认填充生效） |
| 回查 | seq 1/2/3、`poi_name`/`slogan`/`scheduled_start` 均正确写回 |
| `DELETE FROM activities WHERE version_id='V-FORK'` | `after_delete=0` |
| 临时库回收 | 已 DROP |

`activities.slogan` 迁移在存量库 `trip_planner` 上实际执行：该列已存在故跳过，
输出 `Schema migration 20260926 applied (idempotent).`；
`scripts/verify-init-sql.sh` 全新库初始化 + 幂等复跑两轮全通过。

### 测试与编译

| 项 | 结果 |
|---|---|
| `ActivityRepositorySqlBindingTest`（新，3 例） | 通过（语句已绑定 / 3 组值组 / 22×3 参数 / 不含 created_at） |
| `TripVersionServiceForkActivitiesTest`（新，3 例） | 通过（换 id、换 versionId、顺序不变、空列表不批插、负载原样保留） |
| `MapperSqlBindingGuardTest`（新，1 例） | 通过（3 个 Mapper 全部绑定） |
| trip-service 全量 | **89/89** |
| common-module 全量 | **61/61** |
| 8 模块 `mvn -o -DskipTests compile` | **BUILD SUCCESS** |

### 验证边界

- fork 接口的**端到端 HTTP 调用**未实测（需启动 trip-service + MySQL + 网关与 JWT 鉴权链路），
  本次以「Mapper 绑定 + Service 调用契约 + 真实 SQL 执行」三段拼合覆盖
- `MapperSqlBindingGuardTest` 仅扫描 trip-service 的 repository 包
- 批量 INSERT 未做分片：单次 SQL 行数受 `max_allowed_packet` 约束，
  版本活动量在数十条量级，暂不需分片

## 遗留 / 后续

1. **`poi_location` 三方类型不一致**（init-sql POINT SRID 4326 / 实体 String / 线上 varchar(100)），
   fork 复制时该列按原样写入不做几何解析 —— 归 ISSUE-037 统一处理
2. `MapperSqlBindingGuardTest` 建议推广到 plan-service / notification-service / auth-service
3. `activities`、`trip_versions` 均无 `updated_at`，后续如需审计/增量同步要另行加列

## 关闭

已按 P1 修复标准完成：定位 → 修复 → 真实数据库验证 → 全量回归 → 文档同步 → 归档签字（2026-10-09）。
