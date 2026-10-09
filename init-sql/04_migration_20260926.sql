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

DROP PROCEDURE IF EXISTS `tp_add_column_if_absent`;

SELECT 'Schema migration 20260926 applied (idempotent).' AS message;
