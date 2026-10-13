# ISSUE-037 · init-sql 与实体双向漂移：缺 notifications / geocode_cache 表，多表缺 version 列

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-037 |
| 优先级 | **P1** |
| 模块 | init-sql |
| 类型 | 数据-一致性 |
| 状态 | **CLOSED**（已修复，v1.38.37） |
| 发现日期 | 2026-10-08 |
| 修复日期 | 2026-10-13 |
| 发现人 | 测试 |
| 修复人 | 开发 |

## 位置

init-sql/01_schema.sql（仅 9 张表）；notification-service/.../entity/Notification.java:14；plan-service/.../entity/GeocodeCache.java:14；auth-service/.../entity/User.java:49-50；trip-service/.../entity/Trip.java:68-69；trip-service/.../entity/TripVersion.java:53-54；init-sql/01_schema.sql:92、112；trip-service/.../entity/Activity.java:35-36、80-81

## 问题描述

1) notifications 与 geocode_cache 两张表在四个 SQL 脚本里都没有 DDL，但线上库存在（手工建的）；
2) users / trips / trip_versions 三张表均无 version 列，而三个实体都声明了 @TableField("version")，MyBatis-Plus 生成 SELECT ... version FROM users 会直接报 Unknown column；线上虽有该列但类型三种不一致（int/bigint/int）；
3) activities.poi_location 三方不一致：schema 是 POINT SRID 4326 + 空间索引，实体是 String(WKT)，线上是 varchar(100)；
4) schema 缺 slogan 列而实体有。

## 代码证据

```
01_schema.sql 表清单：users/trips/trip_versions/activities/pois/planning_tasks/user_preferences/audit_logs/system_configs
  —— 无 notifications、无 geocode_cache
User.java:49-50 / Trip.java:68-69 / TripVersion.java:53-54  均声明 version 字段，schema 无对应列
Activity.java:35-36  private String poiLocation;  vs  schema:92  poi_location POINT SRID 4326
```

## 影响

按 init-sql 重建库后：注册/登录/行程查询全部 500（Unknown column 'version'）；通知列表与地理编码缓存表不存在；活动项无法落库（POINT 类型与 WKT 字符串不匹配、缺 slogan 列）。

## 复现 / 触发条件

用 init-sql 全新建库后启动全部服务并执行一次完整规划

---

# 修复记录（v1.38.37）

## 实际改动

### 1. `init-sql/01_schema.sql` —— 补齐 2 张缺失的表

- **`notifications`**：`id` / `user_id` / `type` / `title` / `content` / `data` / `read` /
  `priority` / `version` / `created_at` / `updated_at`。列定义与线上现存表逐列核对一致；
  索引按 `NotificationRepository` 的真实查询补齐：
  - `idx_user_read (user_id, read)` ← `countUnreadByUserId` / `findUnreadByUserId`
  - `idx_user_created (user_id, created_at DESC)` ← `findByUserId` 分页 / `deleteOldNotifications`
- **`geocode_cache`**：`id` / `query_hash` / `query_text` / `source` / `formatted_address` /
  `location` / `province` / `city` / `district` / `poi_type` / `confidence` / `raw_response` /
  `version` / `created_at` / `updated_at`；`uk_query_hash` 唯一键 + `idx_source_updated`。

### 2. `init-sql/01_schema.sql` —— 补 3 个缺失的 `version` 列

`users` / `trips` / `trip_versions` 各补 `version BIGINT NOT NULL DEFAULT 0`。

### 3. 几何列口径收敛

`activities.poi_location`、`user_preferences.home_location`、`user_preferences.work_location`
由 `POINT SRID 4326` 改为 `VARCHAR(100)`，按实体口径存 `lat,lng`。
`pois.location` 保持 `POINT`（该表无 `@TableName` 实体映射，且有 SPATIAL INDEX）。

### 4. `init-sql/04_migration_20260926.sql` —— 新增两个幂等过程

- **`tp_ensure_column(table, column, want_type, ddl)`**：列不存在 → ADD；
  存在但 `information_schema.DATA_TYPE` 与期望不符 → MODIFY；一致 → 空操作。
- **`tp_convert_point_to_latlng(table, column)`**：POINT → `lat,lng` 字符串。
  **不能直接 MODIFY** —— MySQL 会拿 GEOMETRY 既有二进制当字符串校验，只要表里已有坐标就
  `ERROR 1366 Incorrect string value`，迁移中断且此前步骤已提交，库停在半吊子状态。
  正确顺序：建临时列 → `CONCAT(ROUND(ST_X()), ',', ROUND(ST_Y()))` → 删旧列 → 改名。
  `ROUND(...,6)` 消掉 `ST_Y` 的浮点尾差（`120.15357599999999`）。

### 5. `init-sql/03_test_data.sql`

activities 的坐标从 `ST_PointFromText('POINT(lat lng)', 4326)` 改为 `'lat,lng'` 字符串；
pois 段保持原写法。

### 6. 纠正误导性注释

`Activity.poiLocation` / `UserPreference.home|workLocation` 上的 `// WKT POINT` 是错的，
改为说明真实格式是「lat,lng」。

## 三处 issue 原文未提及的发现

1. **实体注释 `// WKT POINT` 是错的**。真正的使用者是 `ResultPersistService#toActivityMap`
   （写 `lat + "," + lng`）与 `PlanningOrchestrator#parseLocation`（按逗号切成 `[lat, lng]`）。
   我的第一版迁移照注释写了 `ST_AsText()`，产出 `POINT(lat lng)` —— **`parseLocation` 切不出
   逗号会返回 null，坐标在规划侧静默丢失，而迁移显示为"成功"**。
   这是本轮最值钱的教训：**照着注释修，可能比不修更糟**。
2. **MySQL 的 `MODIFY` 拒绝 POINT → VARCHAR 的既有数据**（`ERROR 1366`），
   必须走「临时列 + ST_X/ST_Y + 改名」三步，否则迁移中断在半路。
3. **既有守卫 `InitSqlPlanningTasksColumnsTest` 与本修复冲突**：它的 DisplayName 讲的是
   「可空列不得有 SPATIAL INDEX」，却夹了一条 `contains("`poi_location` POINT")` 的类型断言。
   已保留原不变量、把类型断言改成 `VARCHAR(100)` 并加一条反向断言，守卫强度不降反升。

## 验证

| 项 | 结果 |
|------|------|
| 静态守卫 `SchemaEntityConsistencyTest`（5 项，全库 `@TableName` 实体 ↔ init-sql 逐列对账） | 5/5 通过 |
| `scripts/verify-init-sql.sh` 第 1 段：全新库完整回放 01→02→03→04 | 通过，11 张表 |
| 第 2 段：幂等复跑 | 通过 |
| 第 3 段：人为制造漂移（缺表 / 缺 version / POINT 有数据）后跑 04 migration | 收敛为 `11 / 2 / 7 / 3 / 30.244752,120.153576` |
| 反向验证（还原 init-sql 到 HEAD） | 5 项全红，原因各自正确 |
| 全仓 `mvn -o test` | BUILD SUCCESS，705 全绿（common 99 / auth 94 / trip 153 / plan 124 / worker 77 / notification 83 / gateway 75） |

## 遗留

1. `activities.poi_location` 的坐标顺序缺少统一约定：测试数据写 `(lat lng)`，
   `ResultPersistService` 写 `lat + "," + lng`，两者恰好一致；但 `pois` 表历史写法与
   WKT 标准 `(lng lat)` 相反，容易再踩。建议另开 issue 收敛并加校验。
2. `notifications` / `geocode_cache` 的索引是按当前 repository 查询推断补齐的，
   未做真实数据量下的执行计划验证。
