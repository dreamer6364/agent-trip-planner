-- ==========================================================
-- 附加索引优化脚本
-- 根据查询模式添加组合索引
--
-- 幂等性说明（ISSUE-012）：
--   早期版本用裸 CREATE INDEX，重复执行（或索引已由 01_schema.sql /
--   手工 DDL 建成）会直接 ERROR 1061 Duplicate key name，让整串
--   init-sql 初始化中断。现统一走 information_schema.STATISTICS 守卫，
--   索引已存在则跳过，可安全地重复执行。
-- ==========================================================

USE `trip_planner`;

-- ==========================================
-- 幂等辅助存储过程（用完即删）
-- ==========================================
DROP PROCEDURE IF EXISTS `tp_create_index_if_absent`;
DELIMITER $$
CREATE PROCEDURE `tp_create_index_if_absent`(
    IN p_table VARCHAR(64),
    IN p_index VARCHAR(64),
    IN p_ddl   TEXT
)
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM `information_schema`.`STATISTICS`
        WHERE `TABLE_SCHEMA` = DATABASE()
          AND `TABLE_NAME`   = p_table
          AND `INDEX_NAME`   = p_index
    ) THEN
        SET @tp_sql = p_ddl;
        PREPARE tp_stmt FROM @tp_sql;
        EXECUTE tp_stmt;
        DEALLOCATE PREPARE tp_stmt;
    END IF;
END $$
DELIMITER ;

-- ==========================================
-- trips 表额外索引
-- ==========================================

-- 查询用户进行中的行程
CALL `tp_create_index_if_absent`('trips', 'idx_user_status_created',
    'CREATE INDEX `idx_user_status_created` ON `trips` (`user_id`, `status`, `created_at` DESC)');

-- 公开分享行程查询
CALL `tp_create_index_if_absent`('trips', 'idx_public_status_created',
    'CREATE INDEX `idx_public_status_created` ON `trips` (`is_public`, `status`, `created_at` DESC)');

-- ==========================================
-- trip_versions 表额外索引
-- ==========================================

-- 查询行程的最新完成版本
CALL `tp_create_index_if_absent`('trip_versions', 'idx_trip_status_version',
    'CREATE INDEX `idx_trip_status_version` ON `trip_versions` (`trip_id`, `status`, `version_num` DESC)');

-- ==========================================
-- activities 表额外索引
-- ==========================================

-- 按版本查询必去地点
CALL `tp_create_index_if_absent`('activities', 'idx_version_priority_status',
    'CREATE INDEX `idx_version_priority_status` ON `activities` (`version_id`, `priority`, `status`)');

-- 时间范围查询（用于冲突检测）
CALL `tp_create_index_if_absent`('activities', 'idx_version_time_window',
    'CREATE INDEX `idx_version_time_window` ON `activities` (`version_id`, `time_window_start`, `time_window_end`)');

-- ==========================================
-- planning_tasks 表额外索引
-- ==========================================

-- 查询待处理任务（Worker 消费）
CALL `tp_create_index_if_absent`('planning_tasks', 'idx_status_type_created',
    'CREATE INDEX `idx_status_type_created` ON `planning_tasks` (`status`, `task_type`, `created_at`)');

-- ==========================================
-- audit_logs 表额外索引
-- ==========================================

-- 按资源查询操作历史
CALL `tp_create_index_if_absent`('audit_logs', 'idx_resource_action_created',
    'CREATE INDEX `idx_resource_action_created` ON `audit_logs` (`resource_type`, `resource_id`, `action`, `created_at` DESC)');

DROP PROCEDURE IF EXISTS `tp_create_index_if_absent`;

-- ==========================================
-- POI 空间查询优化
-- ==========================================

-- 组合索引：分类 + 空间（MySQL 8.0 支持 SPATIAL 索引与普通索引组合查询）
-- 注意：MySQL 一个查询只能用一个空间索引，但可以通过 FORCE INDEX 指定

-- ==========================================
-- 分区表建议（数据量大时考虑）
-- ==========================================

-- audit_logs 可按月分区
-- ALTER TABLE `audit_logs` PARTITION BY RANGE (YEAR(`created_at`)*100 + MONTH(`created_at`)) (
--     PARTITION p202401 VALUES LESS THAN (202402),
--     PARTITION p202402 VALUES LESS THAN (202403),
--     ...
-- );

-- planning_tasks 可按周分区

-- ==========================================
-- 统计信息更新
-- ==========================================
ANALYZE TABLE `users`, `trips`, `trip_versions`, `activities`, `pois`, `planning_tasks`, `user_preferences`, `audit_logs`, `system_configs`;

SELECT 'Additional indexes created successfully!' AS message;
