-- ==========================================================
-- Trip Planner schema migration: 2026-09-26 (v1.14.4)
-- Live trip_planner schema drifted from init-sql/01_schema.sql:
--   1) user_preferences was created by an older DDL and lacks
--      the columns written by UserPreferenceService/register
--      => POST /api/auth/register failed with 500
--   2) planning_tasks table was never created in this DB
--      => plan-service task progress endpoints would 500
--   3) planning_tasks 缺 retry_count / updated_at / version 三列（ISSUE-013），
--      => MetaObjectHandler 写 updated_at 时 Unknown column，updateById 必炸
--   4) ISSUE-037：notifications / geocode_cache 两张表从未出现在 init-sql 里；
--      users / trips / trip_versions 缺 version 列（实体全都声明了 @TableField("version")）；
--      activities.poi_location 与 user_preferences.home|work_location 在 DDL 里是 POINT
--      而实体是 String（内容为「lat,lng」）。第 5 节同时覆盖全新库与存量漂移库。
--
-- 幂等性说明（ISSUE-012）：
--   本文件挂在 docker-entrypoint-initdb.d 下，全新环境会与 01_schema.sql
--   连续执行；而 01_schema.sql 已经定义了 user_preferences 的
--   intensity/dietary_tags/accessibility/home_location/work_location/
--   preferred_transport_modes 六列，早期版本本文件用裸 ALTER ADD COLUMN
--   直接触发 ERROR 1060 Duplicate column name，导致全新环境初始化失败。
--   现所有 DDL 改为 information_schema 守卫的幂等写法：
--   - 全新环境：列已存在 -> 跳过，仅补 01 里没有的 `version`
--   - 存量漂移库：列缺失 -> 正常补列
--   可重复执行，任何时候跑都不会报错。
-- ==========================================================

USE `trip_planner`;

-- ---- 0. 幂等辅助存储过程（用完即删）
DROP PROCEDURE IF EXISTS `tp_add_column_if_absent`;
DELIMITER $$
CREATE PROCEDURE `tp_add_column_if_absent`(
    IN p_table  VARCHAR(64),
    IN p_column VARCHAR(64),
    IN p_ddl    TEXT
)
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM `information_schema`.`COLUMNS`
        WHERE `TABLE_SCHEMA` = DATABASE()
          AND `TABLE_NAME`   = p_table
          AND `COLUMN_NAME`  = p_column
    ) THEN
        SET @tp_sql = CONCAT('ALTER TABLE `', p_table, '` ADD COLUMN ', p_ddl);
        PREPARE tp_stmt FROM @tp_sql;
        EXECUTE tp_stmt;
        DEALLOCATE PREPARE tp_stmt;
    END IF;
END $$
DELIMITER ;

-- 补列 + 对齐类型：列缺失则 ADD，存在但 DATA_TYPE 与期望不符则 MODIFY。
-- ISSUE-037：同一逻辑列在不同库里三种类型（int / bigint / point），仅靠 ADD COLUMN
-- 守不住 —— 全新库已有正确类型不会重建，存量库的类型漂移必须显式 MODIFY 才会收敛。
DROP PROCEDURE IF EXISTS `tp_ensure_column`;
DELIMITER $$
CREATE PROCEDURE `tp_ensure_column`(
    IN p_table     VARCHAR(64),
    IN p_column    VARCHAR(64),
    IN p_want_type VARCHAR(32),
    IN p_ddl       TEXT
)
BEGIN
    DECLARE v_cur_type VARCHAR(32) DEFAULT NULL;

    SELECT `DATA_TYPE` INTO v_cur_type
    FROM `information_schema`.`COLUMNS`
    WHERE `TABLE_SCHEMA` = DATABASE()
      AND `TABLE_NAME`   = p_table
      AND `COLUMN_NAME`  = p_column;

    IF v_cur_type IS NULL THEN
        SET @tp_sql = CONCAT('ALTER TABLE `', p_table, '` ADD COLUMN ', p_ddl);
    ELSEIF LOWER(v_cur_type) <> LOWER(p_want_type) THEN
        SET @tp_sql = CONCAT('ALTER TABLE `', p_table, '` MODIFY COLUMN ', p_ddl);
    ELSE
        SET @tp_sql = NULL;
    END IF;

    IF @tp_sql IS NOT NULL THEN
        PREPARE tp_stmt FROM @tp_sql;
        EXECUTE tp_stmt;
        DEALLOCATE PREPARE tp_stmt;
        SET @tp_sql = NULL;
    END IF;
END $$
DELIMITER ;

-- POINT -> VARCHAR("lat,lng") 转换（ISSUE-037）
--
-- 不能直接 MODIFY COLUMN：MySQL 会把既有的 GEOMETRY 二进制当字符串校验，
-- 只要表里已经有坐标数据就报 ERROR 1366 Incorrect string value —— 迁移中断，
-- 且这条 ALTER 之前的所有步骤已经提交，库停在半吊子状态。
--
-- 正确顺序是：新建临时列 -> 把坐标转成实体本来就期望的 "lat,lng" -> 删旧列 -> 改名。
--
-- 为什么是 "lat,lng" 而不是 WKT：实体注释写的 "WKT POINT" 是**错的**。真正的使用者
-- 是 `ResultPersistService#toActivityMap`（写 `lat + "," + lng`）与
-- `PlanningOrchestrator#parseLocation`（按逗号切成 [lat, lng]）—— 两侧约定的
-- 都是逗号串。若这里转成 `POINT(30.24 120.15)`，parseLocation 切不出逗号会返回
-- null，坐标在规划侧直接丢掉：迁移「成功」了但数据语义丢了，比报错更难发现。
-- ROUND(...,6) 是为了消掉 ST_Y 的浮点尾差（120.15357599999999）。
DROP PROCEDURE IF EXISTS `tp_convert_point_to_latlng`;
DELIMITER $$
CREATE PROCEDURE `tp_convert_point_to_latlng`(
    IN p_table  VARCHAR(64),
    IN p_column VARCHAR(64)
)
BEGIN
    DECLARE v_cur_type VARCHAR(32) DEFAULT NULL;
    DECLARE v_tmp      VARCHAR(70);

    SELECT `DATA_TYPE` INTO v_cur_type
    FROM `information_schema`.`COLUMNS`
    WHERE `TABLE_SCHEMA` = DATABASE()
      AND `TABLE_NAME`   = p_table
      AND `COLUMN_NAME`  = p_column;

    IF v_cur_type IS NULL THEN
        SET @tp_sql = CONCAT('ALTER TABLE `', p_table, '` ADD COLUMN `', p_column,
                             '` VARCHAR(100) NULL');
        PREPARE tp_stmt FROM @tp_sql; EXECUTE tp_stmt; DEALLOCATE PREPARE tp_stmt;
        SET @tp_sql = NULL;

    ELSEIF LOWER(v_cur_type) IN ('point', 'geometry', 'linestring', 'polygon', 'geomcollection') THEN
        SET v_tmp = CONCAT(p_column, '_wkt_tmp');

        SET @tp_sql = CONCAT('ALTER TABLE `', p_table, '` ADD COLUMN `', v_tmp, '` VARCHAR(100) NULL');
        PREPARE tp_stmt FROM @tp_sql; EXECUTE tp_stmt; DEALLOCATE PREPARE tp_stmt;

        SET @tp_sql = CONCAT('UPDATE `', p_table, '` SET `', v_tmp, '` = CONCAT(ROUND(ST_X(`',
                             p_column, '`), 6), \',\', ROUND(ST_Y(`', p_column,
                             '`), 6)) WHERE `', p_column, '` IS NOT NULL');
        PREPARE tp_stmt FROM @tp_sql; EXECUTE tp_stmt; DEALLOCATE PREPARE tp_stmt;

        SET @tp_sql = CONCAT('ALTER TABLE `', p_table, '` DROP COLUMN `', p_column, '`');
        PREPARE tp_stmt FROM @tp_sql; EXECUTE tp_stmt; DEALLOCATE PREPARE tp_stmt;

        SET @tp_sql = CONCAT('ALTER TABLE `', p_table, '` CHANGE COLUMN `', v_tmp, '` `', p_column,
                             '` VARCHAR(100) NULL');
        PREPARE tp_stmt FROM @tp_sql; EXECUTE tp_stmt; DEALLOCATE PREPARE tp_stmt;
        SET @tp_sql = NULL;
    END IF;
END $$
DELIMITER ;

-- ---- 1. 缺失的表：planning_tasks（含 ISSUE-013 补的 retry_count / updated_at / version）
CREATE TABLE IF NOT EXISTS `planning_tasks` (
    `id` CHAR(36) PRIMARY KEY DEFAULT (UUID()),
    `trip_id` CHAR(36) NOT NULL,
    `version_id` CHAR(36) NOT NULL,
    `task_type` VARCHAR(20) NOT NULL DEFAULT 'plan' COMMENT 'plan, replan',
    `status` VARCHAR(20) NOT NULL DEFAULT 'pending' COMMENT 'pending, running, completed, failed',
    `progress` INT NOT NULL DEFAULT 0 COMMENT '进度 0-100',
    `stage` VARCHAR(50) NULL COMMENT 'parse_input, geocode, build_model, solve, route, persist',
    `input_snapshot` JSON NOT NULL COMMENT '任务输入快照',
    `result_version_id` CHAR(36) NULL COMMENT '完成后生成的版本 ID',
    `error_message` TEXT NULL,
    `solver_stats` JSON NULL COMMENT '求解器统计：objective_value, iterations, solve_time_ms',
    `retry_count` INT NOT NULL DEFAULT 0 COMMENT '重试次数，达到上限转 dead_letter',
    `started_at` TIMESTAMP(6) NULL,
    `completed_at` TIMESTAMP(6) NULL,
    `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    `version` BIGINT NOT NULL DEFAULT 0,
    INDEX `idx_trip_status` (`trip_id`, `status`),
    INDEX `idx_version` (`version_id`),
    INDEX `idx_status_created` (`status`, `created_at`),
    CONSTRAINT `fk_task_trip` FOREIGN KEY (`trip_id`) REFERENCES `trips`(`id`) ON DELETE CASCADE,
    CONSTRAINT `fk_task_version` FOREIGN KEY (`version_id`) REFERENCES `trip_versions`(`id`) ON DELETE CASCADE,
    CONSTRAINT `fk_task_result_version` FOREIGN KEY (`result_version_id`) REFERENCES `trip_versions`(`id`) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='规划任务表';

-- ---- 2. user_preferences: 存量库漂移列（全新环境 01 已建，自动跳过）
CALL `tp_add_column_if_absent`('user_preferences', 'intensity',
    "`intensity` VARCHAR(20) NOT NULL DEFAULT 'standard' COMMENT 'relaxed, standard, packed'");
CALL `tp_add_column_if_absent`('user_preferences', 'dietary_tags',
    "`dietary_tags` JSON DEFAULT ('[]') COMMENT '饮食偏好标签'");
CALL `tp_add_column_if_absent`('user_preferences', 'accessibility',
    "`accessibility` BOOLEAN NOT NULL DEFAULT FALSE COMMENT '无障碍需求'");
CALL `tp_add_column_if_absent`('user_preferences', 'home_location',
    "`home_location` POINT NULL SRID 4326 COMMENT '家庭位置'");
CALL `tp_add_column_if_absent`('user_preferences', 'work_location',
    "`work_location` POINT NULL SRID 4326 COMMENT '工作位置'");
CALL `tp_add_column_if_absent`('user_preferences', 'preferred_transport_modes',
    "`preferred_transport_modes` JSON DEFAULT ('[\"transit\", \"walk\"]') COMMENT '偏好交通方式顺序'");
CALL `tp_add_column_if_absent`('user_preferences', 'version',
    "`version` BIGINT DEFAULT NULL COMMENT '乐观锁版本号'");

-- ---- 3. planning_tasks: ISSUE-013 —— 实体声明了 retry_count / updated_at / @Version version，
--         而早期版本的建表语句（含本文件第 1 节）没有这三列。MetaObjectHandler 的
--         insertFill/updateFill 会写 updated_at，缺失时 updateById 直接 Unknown column，
--         任务进度推不动、重试与死信全废。存量库（本机 trip_planner 同样缺列）在此补齐。
CALL `tp_add_column_if_absent`('planning_tasks', 'retry_count',
    "`retry_count` INT NOT NULL DEFAULT 0 COMMENT '重试次数，达到上限转 dead_letter'");
CALL `tp_add_column_if_absent`('planning_tasks', 'updated_at',
    "`updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)");
CALL `tp_add_column_if_absent`('planning_tasks', 'version',
    "`version` BIGINT NOT NULL DEFAULT 0");

-- ---- 4. activities: ISSUE-018 / ISSUE-037 —— 实体有 slogan 字段而早期建表语句没有，
--         MyBatis-Plus 生成的 insert 与 ActivityRepository.insertBatch 都会带上该列，
--         缺列时活动项无法落库（分支、规划结果保存均受影响）。类型与线上一致用 VARCHAR(500)。
CALL `tp_add_column_if_absent`('activities', 'slogan',
    "`slogan` VARCHAR(500) NULL COMMENT '活动个性化签名（由 SloganService 生成）'");

-- ---- 5. ISSUE-037：init-sql 与实体双向漂移
--
--         5.1 notifications / geocode_cache 两张表在 init-sql 里从未出现过，线上是手工建的 ——
--             按脚本全新建库后通知与地理编码缓存直接 ERROR 1146。01_schema.sql 已补 DDL，
--             这里用 CREATE TABLE IF NOT EXISTS 兼容只跑旧 01 的存量库（表已存在则跳过）。

CREATE TABLE IF NOT EXISTS `notifications` (
    `id` CHAR(36) PRIMARY KEY DEFAULT (UUID()),
    `user_id` CHAR(36) NOT NULL COMMENT '接收用户',
    `type` VARCHAR(30) NOT NULL COMMENT 'PROGRESS, COMPLETED, FAILED, REPLAN_COMPLETED, REPLAN_FAILED, SYSTEM, SHARE',
    `title` VARCHAR(200) NOT NULL,
    `content` TEXT NULL,
    `data` JSON NULL COMMENT 'JSON 扩展数据',
    `read` BOOLEAN NOT NULL DEFAULT FALSE COMMENT '是否已读',
    `priority` VARCHAR(20) NOT NULL DEFAULT 'normal' COMMENT 'low, normal, high, urgent',
    `version` BIGINT NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    INDEX `idx_user_read` (`user_id`, `read`),
    INDEX `idx_user_created` (`user_id`, `created_at` DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='通知表';

CREATE TABLE IF NOT EXISTS `geocode_cache` (
    `id` CHAR(36) PRIMARY KEY DEFAULT (UUID()),
    `query_hash` CHAR(64) NOT NULL COMMENT 'SHA256(query + source)，缓存命中键',
    `query_text` VARCHAR(500) NOT NULL,
    `source` VARCHAR(20) NOT NULL COMMENT 'amap, baidu',
    `formatted_address` VARCHAR(500) NULL,
    `location` VARCHAR(100) NULL COMMENT '坐标（lat,lng）',
    `province` VARCHAR(100) NULL,
    `city` VARCHAR(100) NULL,
    `district` VARCHAR(100) NULL,
    `poi_type` VARCHAR(100) NULL,
    `confidence` DOUBLE NULL,
    `raw_response` JSON NULL COMMENT '原始响应 JSON',
    `version` BIGINT NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    UNIQUE KEY `uk_query_hash` (`query_hash`),
    INDEX `idx_source_updated` (`source`, `updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='地理编码缓存表';

--         5.2 version 乐观锁列：users / trips / trip_versions 三张表此前一列都没有，
--             而 User / Trip / TripVersion 三个实体都声明了 @TableField("version") ——
--             MyBatis-Plus 的 SELECT/UPDATE 会带上它，缺列时注册/登录/行程查询全部
--             Unknown column 'version'。线上虽已有该列，类型却是 int / bigint / int 三种，
--             这里统一 MODIFY 成 BIGINT，让三者口径一致。

CALL `tp_ensure_column`('users', 'version', 'bigint',
    "`version` BIGINT NOT NULL DEFAULT 0 COMMENT '乐观锁版本号（User.version）'");
CALL `tp_ensure_column`('trips', 'version', 'bigint',
    "`version` BIGINT NOT NULL DEFAULT 0 COMMENT '乐观锁版本号（Trip.version）'");
CALL `tp_ensure_column`('trip_versions', 'version', 'bigint',
    "`version` BIGINT NOT NULL DEFAULT 0 COMMENT '乐观锁版本号（TripVersion.version）'");

--         5.3 几何列口径统一：Activity.poiLocation / UserPreference.home|workLocation 实体类型
--             都是 String，可 activities.poi_location 在 DDL 里是 POINT SRID 4326，
--             user_preferences 的两个位置列同样。字符串写 GEOMETRY 列会被 MySQL 拒绝
--             （Cannot get geometry object from data you send to the GEOMETRY field），
--             读回来则是一段实体无法解析的二进制 —— 两侧都不成立，统一按其真正使用者
--             （Java 实体）的口径改为 VARCHAR(100)。全库并无任何空间函数查询这些列。
--             注：`pois`.`location` 保持 POINT —— 那张表没有对应的 @TableName 实体，且有 SPATIAL INDEX。
--
--             注意：**不能直接 MODIFY COLUMN**。MySQL 会把 GEOMETRY 列的既有二进制当字符串
--             校验，只要表里已经有坐标数据就报 ERROR 1366 Incorrect string value ——
--             迁移中断，且这条 ALTER 之前的步骤都已提交，库停在一半。因此走
--             `tp_convert_point_to_latlng`：新建临时列 -> 坐标转 "lat,lng" -> 删旧列 -> 改名。
--             注意转换目标必须是 "lat,lng" 而非 WKT：worker 侧
--             `PlanningOrchestrator#parseLocation` 是按逗号切的，转成
--             `POINT(lat lng)` 会让它返回 null，坐标在规划时静默丢失。

CALL `tp_convert_point_to_latlng`('activities', 'poi_location');
CALL `tp_convert_point_to_latlng`('user_preferences', 'home_location');
CALL `tp_convert_point_to_latlng`('user_preferences', 'work_location');

-- ==========================================================
--         6. ISSUE-054：重复索引收敛 + 补齐核心外键
--
--             6.1 重复索引：`users.email` / `trips.share_token` 各自同时有 UNIQUE
--                 约束和一个普通的 `idx_email` / `idx_share_token`。MySQL 的 UNIQUE
--                 约束**本身就是一个索引**，再建一个同列同序的普通索引纯属浪费：
--                 每次 INSERT/UPDATE 都要多维护一棵 B+Tree，且优化器在两者之间随机挑，
--                 执行计划不稳定。01_schema.sql 已不再建它们，这里负责把存量库也收敛掉。
--
--             6.2 缺失外键：`trips.current_version_id` 与 `audit_logs.user_id` 此前
--                 没有任何约束，版本被删后行程会指向一个不存在的版本（孤儿指针），
--                 表现为详情页取不到活动却又不报错。这里补上 ON DELETE SET NULL ——
--                 注意必须是 SET NULL 而不是 RESTRICT：trip_versions 走
--                 `fk_version_trip ON DELETE CASCADE`，删行程会连带删掉所有版本，
--                 RESTRICT 会让"删除行程"这个最基础的操作直接失败。
--
--             6.3 有意不补的：`activities.poi_id` → `pois(id)`。pois 是一张**缓存表**，
--                 POI 行可能尚未缓存、也可能被定期清理，而 activities 已冗余保存
--                 poi_name / poi_address / poi_location，查询从不 JOIN。加外键会让
--                 任何一条未缓存 POI 的活动在落库时 ERROR 1452，风险远大于收益
--                 （理由同步写在 01_schema.sql 的 activities 段）。
--
--             两段都走 information_schema 守卫：本文件在全新库与存量漂移库上都会跑，
--                 裸 DROP INDEX / ADD CONSTRAINT 在重复执行时报 ERROR 1061/1826。
-- ==========================================================

DROP PROCEDURE IF EXISTS `tp_drop_index_if_exists`;
DELIMITER $$
CREATE PROCEDURE `tp_drop_index_if_exists`(
    IN p_table VARCHAR(64),
    IN p_index VARCHAR(64)
)
BEGIN
    IF EXISTS (
        SELECT 1
        FROM `information_schema`.`STATISTICS`
        WHERE `TABLE_SCHEMA` = DATABASE()
          AND `TABLE_NAME`   = p_table
          AND `INDEX_NAME`   = p_index
    ) THEN
        SET @tp_sql = CONCAT('DROP INDEX `', p_index, '` ON `', p_table, '`');
        PREPARE tp_stmt FROM @tp_sql; EXECUTE tp_stmt; DEALLOCATE PREPARE tp_stmt;
        SET @tp_sql = NULL;
    END IF;
END $$
DELIMITER ;

DROP PROCEDURE IF EXISTS `tp_add_fk_if_absent`;
DELIMITER $$
CREATE PROCEDURE `tp_add_fk_if_absent`(
    IN p_table      VARCHAR(64),
    IN p_constraint VARCHAR(64),
    IN p_ddl        TEXT
)
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM `information_schema`.`TABLE_CONSTRAINTS`
        WHERE `CONSTRAINT_SCHEMA` = DATABASE()
          AND `TABLE_NAME`        = p_table
          AND `CONSTRAINT_NAME`   = p_constraint
          AND `CONSTRAINT_TYPE`   = 'FOREIGN KEY'
    ) THEN
        SET @tp_sql = p_ddl;
        PREPARE tp_stmt FROM @tp_sql; EXECUTE tp_stmt; DEALLOCATE PREPARE tp_stmt;
        SET @tp_sql = NULL;
    END IF;
END $$
DELIMITER ;

-- 6.4 收敛重复索引
CALL `tp_drop_index_if_exists`('users', 'idx_email');
CALL `tp_drop_index_if_exists`('trips', 'idx_share_token');

-- 6.5 加外键前必须先清孤儿行：只要表里还有一行指向不存在的版本/用户，
--     ADD CONSTRAINT 就会 ERROR 1452 中断整条迁移（且前面的步骤已提交）。
UPDATE `trips` `t`
    LEFT JOIN `trip_versions` `v` ON `v`.`id` = `t`.`current_version_id`
   SET `t`.`current_version_id` = NULL
 WHERE `t`.`current_version_id` IS NOT NULL AND `v`.`id` IS NULL;

UPDATE `audit_logs` `a`
    LEFT JOIN `users` `u` ON `u`.`id` = `a`.`user_id`
   SET `a`.`user_id` = NULL
 WHERE `a`.`user_id` IS NOT NULL AND `u`.`id` IS NULL;

-- 6.6 补外键
CALL `tp_add_fk_if_absent`('trips', 'fk_trips_current_version',
    'ALTER TABLE `trips` ADD CONSTRAINT `fk_trips_current_version` FOREIGN KEY (`current_version_id`) REFERENCES `trip_versions`(`id`) ON DELETE SET NULL');
CALL `tp_add_fk_if_absent`('audit_logs', 'fk_audit_user',
    'ALTER TABLE `audit_logs` ADD CONSTRAINT `fk_audit_user` FOREIGN KEY (`user_id`) REFERENCES `users`(`id`) ON DELETE SET NULL');

DROP PROCEDURE IF EXISTS `tp_drop_index_if_exists`;
DROP PROCEDURE IF EXISTS `tp_add_fk_if_absent`;
DROP PROCEDURE IF EXISTS `tp_add_column_if_absent`;
DROP PROCEDURE IF EXISTS `tp_ensure_column`;
DROP PROCEDURE IF EXISTS `tp_convert_point_to_latlng`;

SELECT 'Schema migration 20260926 applied (idempotent).' AS message;
