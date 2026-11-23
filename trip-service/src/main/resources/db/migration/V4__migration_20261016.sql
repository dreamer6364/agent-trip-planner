-- ==========================================================
-- Trip Planner schema migration: 2026-10-16 (v1.41.0)
-- 功能 2「规划后对话改稿」：新增 trip_chat_messages 表，持久化行程改稿对话。
--
-- 为什么必须落库（而不是只放前端/内存）：
--   改稿是一次次累积的（"把故宫换成颐和园" → "第二天还是太赶" → "那删掉恭王府"），
--   只放内存的话刷新页面就全没了，用户既看不到自己说过什么，也无法追溯
--   "这一版行程是为什么变成这样的"。每条 assistant 消息还携带落地的结构化意图
--   （intent_json）与结果（result_json），便于复盘与排障。
--
-- 幂等性：本文件挂在 docker-entrypoint-initdb.d 下，全新库与存量库都会执行。
--   建表用 CREATE TABLE IF NOT EXISTS；索引/列用 information_schema 守卫，
--   可重复执行，任何时候跑都不会报错（ISSUE-012 的教训）。
-- ==========================================================

USE `trip_planner`;

CREATE TABLE IF NOT EXISTS `trip_chat_messages` (
    `id`          CHAR(36) PRIMARY KEY DEFAULT (UUID()),
    `trip_id`     CHAR(36) NOT NULL COMMENT '所属行程',
    `user_id`     CHAR(36) NULL COMMENT '发言用户；NULL 表示游客行程',
    `role`        VARCHAR(16) NOT NULL COMMENT 'user | assistant',
    `content`     TEXT NOT NULL COMMENT '消息正文',
    -- assistant 消息：解析出的结构化意图（action/targetName/newName/day/...），JSON
    `intent_json` JSON NULL,
    -- assistant 消息：是否已真的落地生效（解析失败/目标不存在时为 0）
    `applied`     BOOLEAN NOT NULL DEFAULT FALSE,
    -- assistant 消息：落地结果（新版本 id、改动摘要、重算后的邻接段），JSON
    `result_json` JSON NULL,
    -- 解析失败或落地失败的原因，直接展示给用户，不静默吞掉
    `error_msg`   VARCHAR(512) NULL,
    `created_at`  TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `updated_at`  TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    -- ISSUE-037：实体声明了 @TableField("version")，缺列会让 updateById 报 Unknown column
    `version`     BIGINT NOT NULL DEFAULT 0
-- 排序规则必须显式写成 utf8mb4_0900_ai_ci，与 01_schema.sql 里每一张表保持一致：
-- 若省略（或写成别的），新表会继承「数据库默认」排序规则，而库默认随部署环境而变，
-- 结果就是 trip_id 与 trips.id 排序规则不同 —— 下面清孤儿行的 NOT IN 比较直接抛
-- ERROR 1267 Illegal mix of collations，后面的外键也一并加不上。
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='功能2：行程改稿对话记录（每轮的意图与落地结果）';

-- ---- 自愈：存量库里若已按错误排序规则建过表，CREATE TABLE IF NOT EXISTS 不会再改它，
--      这里按 information_schema 比对后只在不一致时才 CONVERT（一致时是纯查询、零开销）。
DROP PROCEDURE IF EXISTS `tp_fix_collation_if_needed_20261016`;
DELIMITER $$
CREATE PROCEDURE `tp_fix_collation_if_needed_20261016`()
BEGIN
    IF EXISTS (
        SELECT 1
        FROM information_schema.TABLES
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME   = 'trip_chat_messages'
          AND TABLE_COLLATION <> 'utf8mb4_0900_ai_ci'
    ) THEN
        ALTER TABLE `trip_chat_messages`
            CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
    END IF;
END$$
DELIMITER ;

CALL `tp_fix_collation_if_needed_20261016`();
DROP PROCEDURE IF EXISTS `tp_fix_collation_if_needed_20261016`;

-- ---- 索引（幂等：先查 information_schema 再建）
-- 主查询是「按行程取时间正序的整段对话」，所以 (trip_id, created_at) 是唯一需要的复合索引。
-- 注意不要再给 trip_id 单独建一个 INDEX：它是该复合索引的最左前缀，完全重复，
-- 每次写入都要多维护一棵 B+Tree（ISSUE-054 的教训）。
DROP PROCEDURE IF EXISTS `tp_add_index_if_absent_20261016`;
DELIMITER $$
CREATE PROCEDURE `tp_add_index_if_absent_20261016`(
    IN p_table  VARCHAR(64),
    IN p_index  VARCHAR(64),
    IN p_ddl    TEXT
)
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM information_schema.STATISTICS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME   = p_table
          AND INDEX_NAME   = p_index
    ) THEN
        SET @ddl = p_ddl;
        PREPARE stmt FROM @ddl;
        EXECUTE stmt;
        DEALLOCATE PREPARE stmt;
    END IF;
END$$
DELIMITER ;

CALL `tp_add_index_if_absent_20261016`('trip_chat_messages', 'idx_chat_trip_created',
    'CREATE INDEX `idx_chat_trip_created` ON `trip_chat_messages` (`trip_id`, `created_at`)');

-- 外键：行程删除时连带清理对话（必须先清孤儿行，否则 ERROR 1452 中断迁移）
DELETE FROM `trip_chat_messages`
WHERE `trip_id` NOT IN (SELECT `id` FROM `trips`);

DROP PROCEDURE IF EXISTS `tp_add_fk_if_absent_20261016`;
DELIMITER $$
CREATE PROCEDURE `tp_add_fk_if_absent_20261016`()
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM information_schema.TABLE_CONSTRAINTS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME   = 'trip_chat_messages'
          AND CONSTRAINT_NAME = 'fk_chat_trip'
    ) THEN
        ALTER TABLE `trip_chat_messages`
            ADD CONSTRAINT `fk_chat_trip`
            FOREIGN KEY (`trip_id`) REFERENCES `trips`(`id`) ON DELETE CASCADE;
    END IF;
END$$
DELIMITER ;

CALL `tp_add_fk_if_absent_20261016`();

DROP PROCEDURE IF EXISTS `tp_add_index_if_absent_20261016`;
DROP PROCEDURE IF EXISTS `tp_add_fk_if_absent_20261016`;
