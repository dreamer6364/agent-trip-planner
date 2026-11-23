-- ==========================================================
-- Trip Planner schema migration: 2026-10-22 (v1.55.0)
-- 功能：为行程助手增加持久化动作记忆（assistant_memories）。
--
-- 为什么单独建表，而不是从 trip_chat_messages 现算：
--   聊天记录是「用户说过什么」的流水，记忆是「行程真的发生了什么变化」的结论。
--   一次改稿可能产生多条消息（发送 → 候选点选 → 放不下选择），也可能失败、
--   只诊断不改动；从流水反推既慢又容易把失败轮当成改动。这里只记录
--   AlternativeService.applyEditIntent 成功后的摘要，后续对话/意图解析直接引用。
--
-- 幂等性：本文件挂在 docker-entrypoint-initdb.d 下，全新库与存量库都会执行。
--   建表用 CREATE TABLE IF NOT EXISTS；索引/外键用 information_schema 守卫，
--   可重复执行。
-- ==========================================================

USE `trip_planner`;

CREATE TABLE IF NOT EXISTS `assistant_memories` (
    `id`                CHAR(36) PRIMARY KEY DEFAULT (UUID()),
    `user_id`           CHAR(36) NULL COMMENT '记忆所属用户；NULL 表示游客',
    `trip_id`           CHAR(36) NULL COMMENT '所属行程；NULL 预留给未来跨行程偏好',
    `memory_type`       VARCHAR(20) NOT NULL DEFAULT 'ACTION' COMMENT 'ACTION：一次已落地的改稿动作；PREFERENCE：用户偏好（预留）',
    `content`           VARCHAR(500) NOT NULL COMMENT '可直接展示/注入提示词的一句话记忆',
    -- 产生这条记忆的改稿意图与落地结果，便于排障和后续扩展
    `intent_json`       JSON NULL,
    `result_json`       JSON NULL,
    -- 来源助手消息；同一条消息最多记一条记忆，唯一索引兜底防重复写入
    `source_message_id` CHAR(36) NULL,
    `created_at`        TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `updated_at`        TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    -- 软删除：用户清除记忆后保留行，便于审计与误删恢复
    `deleted_at`        TIMESTAMP(6) NULL,
    UNIQUE KEY `uk_memory_source_message` (`source_message_id`),
    KEY `idx_memory_user_trip_created` (`user_id`, `trip_id`, `created_at`),
    CONSTRAINT `fk_memory_user` FOREIGN KEY (`user_id`) REFERENCES `users`(`id`) ON DELETE CASCADE,
    CONSTRAINT `fk_memory_trip` FOREIGN KEY (`trip_id`) REFERENCES `trips`(`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='行程助手动作记忆：只记已成功落地的改稿结论';

-- ---- 索引（幂等：先查 information_schema 再建；存量库若已建过表也能补齐）
DROP PROCEDURE IF EXISTS `tp_add_index_if_absent_20261022`;
DELIMITER $$
CREATE PROCEDURE `tp_add_index_if_absent_20261022`(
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

CALL `tp_add_index_if_absent_20261022`('assistant_memories', 'uk_memory_source_message',
    'ALTER TABLE `assistant_memories` ADD UNIQUE KEY `uk_memory_source_message` (`source_message_id`)');
CALL `tp_add_index_if_absent_20261022`('assistant_memories', 'idx_memory_user_trip_created',
    'ALTER TABLE `assistant_memories` ADD KEY `idx_memory_user_trip_created` (`user_id`, `trip_id`, `created_at`)');

-- 外键：行程/用户删除时连带清理记忆（先清孤儿行，避免 ERROR 1452 中断迁移）
DELETE FROM `assistant_memories`
WHERE `trip_id` IS NOT NULL
  AND `trip_id` NOT IN (SELECT `id` FROM `trips`);
DELETE FROM `assistant_memories`
WHERE `user_id` IS NOT NULL
  AND `user_id` NOT IN (SELECT `id` FROM `users`);

DROP PROCEDURE IF EXISTS `tp_add_fk_if_absent_20261022`;
DELIMITER $$
CREATE PROCEDURE `tp_add_fk_if_absent_20261022`(
    IN p_constraint VARCHAR(64),
    IN p_ddl        TEXT
)
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM information_schema.TABLE_CONSTRAINTS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME   = 'assistant_memories'
          AND CONSTRAINT_NAME = p_constraint
    ) THEN
        SET @ddl = p_ddl;
        PREPARE stmt FROM @ddl;
        EXECUTE stmt;
        DEALLOCATE PREPARE stmt;
    END IF;
END$$
DELIMITER ;

CALL `tp_add_fk_if_absent_20261022`('fk_memory_user',
    'ALTER TABLE `assistant_memories` ADD CONSTRAINT `fk_memory_user` FOREIGN KEY (`user_id`) REFERENCES `users`(`id`) ON DELETE CASCADE');
CALL `tp_add_fk_if_absent_20261022`('fk_memory_trip',
    'ALTER TABLE `assistant_memories` ADD CONSTRAINT `fk_memory_trip` FOREIGN KEY (`trip_id`) REFERENCES `trips`(`id`) ON DELETE CASCADE');

DROP PROCEDURE IF EXISTS `tp_add_index_if_absent_20261022`;
DROP PROCEDURE IF EXISTS `tp_add_fk_if_absent_20261022`;
