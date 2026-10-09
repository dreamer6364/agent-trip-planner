# ISSUE-012 · init-sql 04 迁移与 01_schema 直接冲突，全新环境数据库初始化必然失败

| 字段 | 值 |
|------|------|
| 编号 | ISSUE-012 |
| 优先级 | **P0** |
| 模块 | init-sql / docker-compose / CI |
| 类型 | 部署-阻塞 |
| 状态 | **CLOSED**（已修复并验证） |
| 发现日期 | 2026-10-08 |
| 发现人 | 测试 |
| 修复人 | 开发 |
| 修复日期 | 2026-10-09 |
| 修复版本 | 1.38.12 |

## 位置

init-sql/04_migration_20260926.sql:37-43；init-sql/01_schema.sql:170-182（activities 表 SPATIAL INDEX 行）；
init-sql/02_indexes.sql:13-47；docker-compose.yml:19

## 问题描述

04 脚本对 `user_preferences` 的 ALTER ADD COLUMN（intensity / dietary_tags / accessibility /
home_location / work_location / preferred_transport_modes / version）在 01_schema.sql 里已全部定义，
且 04 没有任何 IF NOT EXISTS 守卫。docker-compose 把整个 init-sql 挂到 `/docker-entrypoint-initdb.d`，
按 01→02→03→04 顺序执行，到 04 触发 ERROR 1060 Duplicate column name。

## 代码证据（修复前）

```sql
-- 04_migration_20260926.sql:37
ALTER TABLE `user_preferences` ADD COLUMN `intensity` VARCHAR(20) NOT NULL DEFAULT 'standard';
-- 01_schema.sql:176 已定义同名列 -> ERROR 1060
```

## 影响

任何全新环境（新机器、CI、重建 volume）数据库都建不起来，全部服务启动失败。
线上库是手工 DDL 建出来的，脚本从未被真正验证过。

## 实际改动

### 1. 04 迁移改为幂等（information_schema 守卫）

新增临时存储过程 `tp_add_column_if_absent`（用完即 DROP），所有补列改走它：

```sql
DROP PROCEDURE IF EXISTS `tp_add_column_if_absent`;
DELIMITER $$
CREATE PROCEDURE `tp_add_column_if_absent`(IN p_table VARCHAR(64), IN p_column VARCHAR(64), IN p_ddl TEXT)
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM `information_schema`.`COLUMNS`
        WHERE `TABLE_SCHEMA` = DATABASE() AND `TABLE_NAME` = p_table AND `COLUMN_NAME` = p_column
    ) THEN
        SET @tp_sql = CONCAT('ALTER TABLE `', p_table, '` ADD COLUMN ', p_ddl);
        PREPARE tp_stmt FROM @tp_sql; EXECUTE tp_stmt; DEALLOCATE PREPARE tp_stmt;
    END IF;
END $$
DELIMITER ;

CALL `tp_add_column_if_absent`('user_preferences', 'intensity', "...");
-- dietary_tags / accessibility / home_location / work_location / preferred_transport_modes / version 同理
DROP PROCEDURE IF EXISTS `tp_add_column_if_absent`;
```

- 全新环境：列已由 01 建好 → 全部跳过，只补 01 里没有的 `version`；
- 存量漂移库：列缺失 → 正常补列，迁移能力不丢失。

另外 04 原来没有 `USE` 语句（只能靠 entrypoint 的默认库，单独 `mysql < 04.sql` 会报
`ERROR 1046 No database selected`），现补上 `USE \`trip_planner\`;`，手工执行也不会落到错误的库上。

### 2. 01_schema.sql 补 `version` 列

`UserPreference` 实体有 `@TableField("version")`，但 01 里 `user_preferences` 没有这一列，
全新环境建出来的表缺列。现补上：

```sql
`version` BIGINT DEFAULT NULL COMMENT '乐观锁版本号（UserPreference.version）',
```

（本机存量库已有该列，无需对线上做 DDL。）

### 3. 顺带修掉第二个全新环境硬阻断：activities 的 SPATIAL INDEX

回放时才暴露出来的第二个断点（issue 未记录，但同属"全新环境初始化必然失败"）：

```
ERROR 1252 (42000) at line 85: All parts of a SPATIAL index must be NOT NULL
```

`activities.poi_location` 允许 NULL（自定义活动没有坐标），却建了 `SPATIAL INDEX`。
全仓库 grep 确认**没有任何空间查询**（无 `ST_Distance` / `MBRContains` / `ST_Within`），
故直接去掉该索引，列的可空语义保持不变。

### 4. 02_indexes.sql 一并幂等化

`CREATE INDEX` 裸语句重复执行（或索引已由手工 DDL 建成）会 ERROR 1061 打断整串初始化。
改为 `tp_create_index_if_absent`（查 `information_schema.STATISTICS`）后逐个 CALL，用完即 DROP。

### 5. 新增验证脚本与 CI 门禁（issue 建议第 3 条）

- `scripts/verify-init-sql.sh`：在**一次性临时库** `trip_planner_initcheck` 上按文件名顺序回放整个
  init-sql 目录（把脚本里硬编码的 `USE \`trip_planner\`` 改指向临时库，避免污染真实库），
  任一步报错即失败退出；成功后**再复跑一遍**验证幂等性；最后自动 DROP 临时库。
  支持 `USE_DOCKER=1` 走 `docker compose exec mysql`，凭据缺失时自动回读 `.env`。
- `.github/workflows/init-sql-check.yml`：init-sql / docker-compose / 脚本任一改动即在
  `mysql:8.0` service 容器上跑一遍该脚本，把"全新环境能否初始化"变成 CI 门禁。

## 验证

### 修复前（真实复现）

```
$ mysql -D tp_oldcheck < 01_schema.sql   # -> Database schema initialized successfully!
$ mysql -D tp_oldcheck < 04_migration_20260926.sql   # 旧版
ERROR 1060 (42S21) at line 37: Duplicate column name 'intensity'

$ mysql < 01_schema.sql                  # 旧版（activities SPATIAL INDEX）
ERROR 1252 (42000) at line 85: All parts of a SPATIAL index must be NOT NULL
```

### 修复后（真实回放）

```
$ ./scripts/verify-init-sql.sh
==> 执行 01_schema.sql
==> 执行 02_indexes.sql
==> 执行 03_test_data.sql
==> 执行 04_migration_20260926.sql
    Schema migration 20260926 applied (idempotent).
==> 校验关键表与列
    table_count = 9
    user_preferences: user_id ... preferred_transport_modes, version, updated_at
==> 幂等性复跑一遍（重复执行必须同样成功）
    Database schema initialized successfully! / Additional indexes created successfully!
    Test data inserted successfully! / Schema migration 20260926 applied (idempotent).
==> init-sql 全新环境初始化 + 重复执行 均通过 ✅
```

- 9 张表全部建出、`user_preferences` 含 `version` 列；
- 连续两轮回放（模拟"全新环境" + "重复执行迁移"）均无报错；
- 临时库自动回收，真实 `trip_planner` 库未被触碰；
- 存量库兼容：本机 `trip_planner.user_preferences` 已有 `version` 列，无需额外 DDL。

## 踩坑记录

- **MySQL 没有 `ADD COLUMN IF NOT EXISTS`**：必须走 `information_schema.COLUMNS` + 预处理语句。
  用存储过程封装时，客户端需要 `DELIMITER` 支持 —— `mysql` 客户端与 docker-entrypoint 都支持，
  但通过 JDBC 执行会报错，所以这类脚本只能由 mysql 客户端跑（本仓库正是这个场景）。
- **脚本里硬编码 `USE \`trip_planner\``** 让"在临时库上验证"变麻烦：验证脚本用 sed 替换库名，
  不改业务脚本本身（保持 docker-entrypoint 行为一致）。
- **`.env` 带 BOM 且含中文注释**：解析时先去 BOM、跳过注释行，并对 key 做
  `^[A-Za-z_][A-Za-z0-9_]*$` 校验，否则 `export "$key=..."` 会直接报 invalid variable name。
- **SPATIAL INDEX 要求列 NOT NULL**：这是 MySQL 8.0 的硬约束，`POINT NULL SRID 4326` 上建必然失败，
  而本库根本没用到空间查询，去掉索引比把列改成 NOT NULL 更安全。

## 关联

- ISSUE-013（`planning_tasks` 缺 `updated_at` / `retry_count` / `version` 三列 —— 同属 init-sql 漂移）
