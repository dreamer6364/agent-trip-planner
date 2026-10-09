# ISSUE-013 · planning_tasks 表缺 updated_at / retry_count / version 三列，任务状态更新必然 SQL 报错

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-013 |
| 优先级 | **P0** |
| 模块 | plan-service / init-sql |
| 类型 | 数据-阻塞 |
| 状态 | **CLOSED**（已修复并验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发 |
| 修复日期 | 2026-10-09 |
| 修复版本 | 1.38.13 |

## 位置

plan-service/.../entity/PlanTask.java:50-51、62-63、65-67；plan-service/.../service/PlanTaskService.java:44、118、135；
init-sql/01_schema.sql:144-168；init-sql/04_migration_20260926.sql

## 问题描述

实体声明了 `retry_count`、`updated_at`（`FieldFill.INSERT_UPDATE`）、`@Version version` 三个字段，
但 01_schema.sql 的 `planning_tasks` 只有 started_at / completed_at / created_at。
common-module 的 `MetaObjectHandler` 会自动填充 `updated_at` 并写入 INSERT/UPDATE 列，
`@Version` 会追加版本字段。已连本机 MySQL 核实线上库同样缺这三列。

## 影响

`updateById` 抛 `Unknown column 'updated_at'` / `'retry_count'`，任务进度无法推进、
重试与死信逻辑失效，规划流程卡在 pending。04 迁移声称修复 drift 却未补这三列，迁移不完整。

## 实际改动

### 1. init-sql 建表补三列（01_schema.sql + 04 迁移都补）

```sql
`retry_count` INT NOT NULL DEFAULT 0 COMMENT '重试次数，达到上限转 dead_letter（ISSUE-013 补）',
...
`updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
`version` BIGINT NOT NULL DEFAULT 0,
```

04 迁移新增第 3 节，沿用 ISSUE-012 的幂等守卫给**存量库**补列（本机 trip_planner 就是这种情况）：

```sql
CALL `tp_add_column_if_absent`('planning_tasks', 'retry_count', "...");
CALL `tp_add_column_if_absent`('planning_tasks', 'updated_at',  "...");
CALL `tp_add_column_if_absent`('planning_tasks', 'version',      "...");
```

—— `CREATE TABLE IF NOT EXISTS` 对已存在的表不会补列，所以存量库必须靠这一节。

### 2. Java 侧给出确定初值（否则插进去的是 NULL）

```java
// PlanTaskService.createTask
task.setRetryCount(0);
task.setVersion(0L);   // ISSUE-013：version 列 NOT NULL，且实体带 @Version
```

`version` 没有像 `created_at/updated_at` 那样配 `FieldFill`，不显式给初值插入的就是 NULL
（后续按 version 判断会对不上）。

### 3. retry_count 为 NULL 时不得 NPE

补列之前插入的存量行 `retry_count` 未必有值，而 `incrementRetryAndReset` 原样 `+ 1`：

```java
int newRetryCount = (task.getRetryCount() == null ? 0 : task.getRetryCount()) + 1;
```

### 4. 超时扫描口径改为「最后更新时间」（ISSUE-011 看门狗顺带修正）

`planning_tasks` 有了 `updated_at` 之后，`PlanTaskRepository.findStuckTasks` 不再只能看
`created_at`：仍在推进的任务每次 `updateProgress` 都会刷新 `updated_at`，不会被误判为卡死；
pending 任务的 `updated_at` 等于 `created_at`，"消息丢失、连 running 都进不去"的场景照样能扫到。

```sql
WHERE status IN ('pending', 'running')
  AND COALESCE(updated_at, created_at) < DATE_SUB(NOW(), INTERVAL #{timeoutMinutes} MINUTE)
```

### 5. 回归测试

- `InitSqlPlanningTasksColumnsTest`（3 例）：断言 01 脚本里 `planning_tasks` 含
  updated_at（含 ON UPDATE）/ retry_count / version；断言 04 迁移会补这三列，且**不允许出现裸
  `ALTER TABLE ... ADD COLUMN`**（ISSUE-012 的 ERROR 1060 不能重现）；断言 activities 不再给
  可空的 `poi_location` 建 SPATIAL INDEX（ISSUE-012 的 ERROR 1252 不能重现）。
- `PlanTaskSchemaFieldsTest`（4 例）：createTask 必须给出 version=0 / retryCount=0；
  retry_count 为 NULL 自增不 NPE；达到上限转 dead_letter；未达上限重置为 pending 并清空错误。

## 验证

### 修复前（真实复现，用旧列清单建表后跑同一条 INSERT）

```
ERROR 1054 (42S22) at line 1: Unknown column 'retry_count' in 'field list'
```

（同一条语句在补列前还会继续报 `updated_at` / `version`。）

### 修复后（本机真实库 `trip_planner`）

1. 执行 `mysql -D trip_planner < init-sql/04_migration_20260926.sql`
   → `Schema migration 20260926 applied (idempotent).`
2. 三列已补且非 null：

```
retry_count   0                     NO
updated_at    CURRENT_TIMESTAMP(6)  NO
version       0                     NO
```

3. 模拟 MyBatis-Plus 的 insert + updateById 全链路跑通：

```
INSERT INTO planning_tasks (..., retry_count, ..., created_at, updated_at, version) VALUES (...)   -- OK
UPDATE planning_tasks SET progress=42, stage='solve', updated_at=NOW(6), version=version+1 ...     -- OK
SELECT status, progress, retry_count, version, updated_at -> pending | 42 | 0 | 1 | 2026-10-09 16:54:36.510202
```

（验证数据已删除，`planning_tasks` 仍为 0 行，未污染业务数据。）

4. `mvn -o -pl plan-service -am test` → 12/12 通过（新增 7 例 + ISSUE-011 看门狗 5 例回归）；
   全模块 `mvn -o -DskipTests compile` BUILD SUCCESS。

## 踩坑记录

- **`CREATE TABLE IF NOT EXISTS` 不会给已存在的表补列**：04 第 1 节建表对存量库完全无效，
  必须单独写幂等 ALTER（第 3 节），否则"迁移脚本跑过了、列还是没补上"。
- **`version` 不在 `MetaObjectHandler` 的 fill 列表里**：`created_at/updated_at` 会自动填，
  `version` 不会 —— 不显式 `setVersion(0L)` 插入的就是 NULL，`NOT NULL DEFAULT 0` 也救不了
  （MP 会把 entity 的 null 原样写进 INSERT 列）。
- **`@Version` 目前是" inert"的**：全仓库没有注册 `OptimisticLockerInnerInterceptor`
  （`MyBatisPlusConfig` 只实现了 `MetaObjectHandler`），所以乐观锁不会真的生效。
  本次只补列、不启用拦截器 —— 启用后并发的进度上报会互相覆盖失败，属于另一个议题，不在本 issue 范围内。
- **中文 DDL 需要 `--default-character-set=utf8mb4`**：直接 `mysql < 04.sql` 在 Windows 客户端
  默认 GBK 下会报 `ERROR 1366 Incorrect string value`（CI 与 docker-entrypoint 默认 utf8mb4，不受影响）。

## 关联

- ISSUE-011（超时看门狗：本次把判定口径从 created_at 改为 updated_at）
- ISSUE-012（init-sql 幂等化与 CI 门禁 —— 04 迁移的补列正是复用它的守卫）
