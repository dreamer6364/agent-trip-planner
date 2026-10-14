-- ==========================================
-- Trip Planner 数据库初始化脚本
-- 执行顺序：01_schema.sql -> 02_indexes.sql -> 03_data.sql
-- ==========================================

-- 创建数据库（如果不存在）
CREATE DATABASE IF NOT EXISTS `trip_planner` 
    DEFAULT CHARACTER SET utf8mb4 
    DEFAULT COLLATE utf8mb4_0900_ai_ci;

USE `trip_planner`;

-- ==========================================
-- 1. 用户表
-- ==========================================
CREATE TABLE IF NOT EXISTS `users` (
    `id` CHAR(36) PRIMARY KEY DEFAULT (UUID()),
    `email` VARCHAR(255) NOT NULL UNIQUE,
    `password_hash` VARCHAR(255) NOT NULL,
    `name` VARCHAR(100),
    `avatar_url` TEXT,
    `preferences` JSON DEFAULT ('{}'),
    `status` VARCHAR(20) NOT NULL DEFAULT 'active' COMMENT 'active, disabled, deleted',
    `last_login_at` TIMESTAMP(6) NULL,
    `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    -- ISSUE-037: User 实体声明了 @TableField("version")，MyBatis-Plus 生成的 SELECT/UPDATE
    -- 都会带上该列，早期建表语句没有 -> 全新建库后登录/注册一律 Unknown column 'version'。
    -- 线上该列是 int，与 trips/notifications 等的 bigint 不一致，统一为 BIGINT；
    -- 存量库的类型对齐由 04_migration_20260926.sql 负责。
    `version` BIGINT NOT NULL DEFAULT 0 COMMENT 'ISSUE-037 补：乐观锁版本号（User.version）',
    -- ISSUE-054：email 上的 UNIQUE 约束本身就是一个索引，原先另建的 `idx_email`
    -- 与它完全重复（同样的列、同样的顺序）—— 每次写 users 都要多维护一棵 B+Tree。
    -- 存量库上该重复索引由 04_migration 收敛。
    INDEX `idx_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户表';

-- ==========================================
-- 2. 行程主表
-- ==========================================
CREATE TABLE IF NOT EXISTS `trips` (
    `id` CHAR(36) PRIMARY KEY DEFAULT (UUID()),
    `user_id` CHAR(36) NULL COMMENT 'NULL 表示游客行程',
    `title` VARCHAR(200) NOT NULL,
    `raw_input` TEXT NOT NULL COMMENT '用户原始自由文本输入',
    `parsed_input` JSON NOT NULL COMMENT '结构化解析结果',
    `time_start` DATETIME(6) NOT NULL COMMENT '行程开始时间',
    `time_end` DATETIME(6) NOT NULL COMMENT '行程结束时间',
    `transport_mode` VARCHAR(20) NOT NULL DEFAULT 'mixed' COMMENT 'walk, transit, drive, bike, mixed',
    `pace` VARCHAR(20) NOT NULL DEFAULT 'moderate' COMMENT '活动频率：compact(紧凑 8~10小时/天), moderate(适中 6~8小时/天), relaxed(宽松 3~5小时/天)',
    `preferences` JSON NOT NULL DEFAULT ('{}') COMMENT '用户偏好配置快照',
    `status` VARCHAR(20) NOT NULL DEFAULT 'draft' COMMENT 'draft, planning, completed, failed, archived',
    `current_version_id` CHAR(36) NULL COMMENT '当前生效版本',
    `is_public` BOOLEAN NOT NULL DEFAULT FALSE COMMENT '是否公开分享',
    `share_token` VARCHAR(64) UNIQUE NULL COMMENT '分享链接 token',
    `view_count` INT NOT NULL DEFAULT 0 COMMENT '查看次数',
    `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    -- ISSUE-037: Trip 实体声明了 @TableField("version")，缺失会导致行程列表/详情查询
    -- 直接 Unknown column 'version'（MyBatis-Plus 的 SELECT 带上所有 @TableField）。
    `version` BIGINT NOT NULL DEFAULT 0 COMMENT 'ISSUE-037 补：乐观锁版本号（Trip.version）',
    INDEX `idx_user_created` (`user_id`, `created_at` DESC),
    INDEX `idx_status` (`status`),
    -- ISSUE-054：share_token 上的 UNIQUE 已经自带索引，原先另建的 `idx_share_token`
    -- 与之完全重复，去掉（存量库由 04_migration 收敛）。
    INDEX `idx_time_range` (`time_start`, `time_end`),
    CONSTRAINT `fk_trips_user` FOREIGN KEY (`user_id`) REFERENCES `users`(`id`) ON DELETE SET NULL
    -- ISSUE-054：current_version_id → trip_versions(id) 的外键不能写在这里 ——
    -- trips 是第 2 节、trip_versions 是第 3 节，InnoDB 要求被引用的表先存在。
    -- 该外键统一由 04_migration_20260926.sql 的「ISSUE-054」段补齐（全新库同样会跑到）。
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='行程主表';

-- ==========================================
-- 3. 行程版本表
-- ==========================================
CREATE TABLE IF NOT EXISTS `trip_versions` (
    `id` CHAR(36) PRIMARY KEY DEFAULT (UUID()),
    `trip_id` CHAR(36) NOT NULL,
    `version_num` INT NOT NULL COMMENT '版本号，从 1 开始递增',
    `parent_version_id` CHAR(36) NULL COMMENT '父版本 ID，用于版本树追溯',
    `activities` JSON NOT NULL DEFAULT ('[]') COMMENT '活动列表完整快照',
    `routes` JSON NOT NULL DEFAULT ('[]') COMMENT '路线片段列表',
    `conflicts` JSON NOT NULL DEFAULT ('[]') COMMENT '冲突/降级信息',
    `stats` JSON NOT NULL DEFAULT ('{}') COMMENT '统计信息',
    `feedback` TEXT NULL COMMENT '触发本版本的用户反馈',
    `solver_meta` JSON DEFAULT ('{}') COMMENT '求解器元数据：耗时、迭代次数、目标值等',
    `status` VARCHAR(20) NOT NULL DEFAULT 'draft' COMMENT 'draft, planning, completed, failed',
    `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    -- ISSUE-037: TripVersion 实体声明了 @TableField("version")，缺失会让所有版本读写 500。
    -- 线上该列是 int，统一取 BIGINT。
    `version` BIGINT NOT NULL DEFAULT 0 COMMENT 'ISSUE-037 补：乐观锁版本号（TripVersion.version）',
    UNIQUE KEY `uk_trip_version` (`trip_id`, `version_num`),
    INDEX `idx_trip_version` (`trip_id`, `version_num` DESC),
    INDEX `idx_parent_version` (`parent_version_id`),
    CONSTRAINT `fk_version_trip` FOREIGN KEY (`trip_id`) REFERENCES `trips`(`id`) ON DELETE CASCADE,
    CONSTRAINT `fk_version_parent` FOREIGN KEY (`parent_version_id`) REFERENCES `trip_versions`(`id`) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='行程版本表';

-- ==========================================
-- 4. 活动项表 (扁平化存储，便于查询)
-- ==========================================
CREATE TABLE IF NOT EXISTS `activities` (
    `id` CHAR(36) PRIMARY KEY DEFAULT (UUID()),
    `version_id` CHAR(36) NOT NULL,
    `seq` INT NOT NULL COMMENT '在行程中的顺序',
    -- ISSUE-054（有意不建外键）：poi_id 是对 `pois` 缓存表的**软引用** —— POI 行
    -- 可能尚未被缓存、也可能被定期清理，而 activities 已冗余保存 poi_name /
    -- poi_address / poi_location，查询从不 JOIN pois。若在这里加外键，任何一条
    -- 未缓存 POI 的活动都会让整个版本落库失败（ERROR 1452），风险远大于收益。
    `poi_id` CHAR(36) NULL COMMENT '关联 POI 表（软引用，pois 是缓存表，故不建外键）',
    `poi_name` VARCHAR(200) NOT NULL COMMENT '地点名称（冗余，避免连表）',
    `poi_category` VARCHAR(50) NULL COMMENT '地点分类',
    -- ISSUE-037: 三方不一致 —— 实体 Activity.poiLocation 是 String、线上实际是 varchar(100)，
    -- 只有本文件写成 POINT SRID 4326。MyBatis-Plus 拿字符串去写 GEOMETRY 列会被 MySQL 拒绝
    -- （Cannot get geometry object from data you send to the GEOMETRY field），读回来则是二进制。
    -- 全库未使用任何空间函数，统一按实体口径取 VARCHAR(100)，内容为「lat,lng」。
    `poi_location` VARCHAR(100) NULL COMMENT '地点坐标（lat,lng，如 39.90923,116.397428）',
    `poi_address` TEXT NULL COMMENT '地点地址',
    `activity_type` VARCHAR(20) NOT NULL COMMENT 'visit, meal, stay, transit, buffer',
    `priority` VARCHAR(20) NOT NULL COMMENT 'must, recommended, optional, excluded',
    `time_window_start` DATETIME(6) NULL COMMENT '最早可开始时间（硬约束）',
    `time_window_end` DATETIME(6) NULL COMMENT '最晚可结束时间（硬约束）',
    `scheduled_start` DATETIME(6) NULL COMMENT '实际安排开始时间（求解结果）',
    `scheduled_end` DATETIME(6) NULL COMMENT '实际安排结束时间（求解结果）',
    `duration_min` INT NOT NULL COMMENT '偏好时长（分钟）',
    `min_duration` INT NULL COMMENT '最小时长（分钟）',
    `max_duration` INT NULL COMMENT '最长时长（分钟）',
    `status` VARCHAR(20) NOT NULL DEFAULT 'scheduled' COMMENT 'scheduled, removed, conflict',
    `transport_mode` VARCHAR(20) NULL COMMENT '到达该地点的交通方式',
    `travel_duration_min` INT NULL COMMENT '从上一地点的在途时长（分钟）',
    `notes` TEXT NULL,
    -- ISSUE-018/ISSUE-037: Activity 实体有 slogan 字段，MyBatis-Plus 生成的 INSERT 必然带上该列，
    -- 早期版本的建表语句却没有定义 -> 全新建库后活动项落库直接 Unknown column 'slogan'。
    `slogan` VARCHAR(500) NULL COMMENT '活动个性化签名（由 SloganService 生成）',
    `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    INDEX `idx_version_seq` (`version_id`, `seq`),
    INDEX `idx_scheduled_time` (`scheduled_start`, `scheduled_end`),
    INDEX `idx_priority` (`priority`),
    INDEX `idx_poi_id` (`poi_id`),
    -- ISSUE-012: `poi_location` 可为 NULL（自定义活动无坐标），而 SPATIAL INDEX
    -- 要求列 NOT NULL，全新环境执行到这里会直接 ERROR 1252 中断初始化。
    -- 全库未使用任何空间函数（无 ST_Distance / MBRContains 查询），故去掉该索引。
    CONSTRAINT `fk_act_version` FOREIGN KEY (`version_id`) REFERENCES `trip_versions`(`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='活动项表';

-- ==========================================
-- 5. POI 缓存表
-- ==========================================
CREATE TABLE IF NOT EXISTS `pois` (
    `id` CHAR(36) PRIMARY KEY DEFAULT (UUID()),
    `external_id` VARCHAR(100) NULL COMMENT '高德/百度/OSM 原始 ID',
    `source` VARCHAR(20) NOT NULL COMMENT 'amap, baidu, osm, manual',
    `name` VARCHAR(200) NOT NULL,
    `aliases` JSON DEFAULT ('[]') COMMENT '别名列表，用于模糊匹配',
    `category` VARCHAR(50) NULL COMMENT '分类：scenic, restaurant, hotel, shopping, transport 等',
    `location` POINT NOT NULL SRID 4326 COMMENT '坐标',
    `address` TEXT NULL,
    `phone` VARCHAR(50) NULL,
    `opening_hours` JSON NULL COMMENT '营业时间：{"mon": "09:00-18:00", ...}',
    `rating` DECIMAL(2,1) NULL COMMENT '评分',
    `tags` JSON DEFAULT ('[]') COMMENT '标签：wifi, parking, accessible 等',
    `metadata` JSON DEFAULT ('{}') COMMENT '扩展字段：门票价格、推荐时长等',
    `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    SPATIAL INDEX `idx_location` (`location`),
    FULLTEXT INDEX `idx_name` (`name`),
    UNIQUE KEY `uk_external_source` (`external_id`, `source`),
    INDEX `idx_category` (`category`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='POI 缓存表';

-- ==========================================
-- 6. 规划任务表
-- ==========================================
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
    `retry_count` INT NOT NULL DEFAULT 0 COMMENT '重试次数，达到上限转 dead_letter（ISSUE-013 补）',
    `started_at` TIMESTAMP(6) NULL,
    `completed_at` TIMESTAMP(6) NULL,
    `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6) COMMENT 'ISSUE-013 补：MetaObjectHandler 会写入，缺失会 Unknown column',
    `version` BIGINT NOT NULL DEFAULT 0 COMMENT 'ISSUE-013 补：PlanTask.@Version 字段',
    INDEX `idx_trip_status` (`trip_id`, `status`),
    INDEX `idx_version` (`version_id`),
    INDEX `idx_status_created` (`status`, `created_at`),
    CONSTRAINT `fk_task_trip` FOREIGN KEY (`trip_id`) REFERENCES `trips`(`id`) ON DELETE CASCADE,
    CONSTRAINT `fk_task_version` FOREIGN KEY (`version_id`) REFERENCES `trip_versions`(`id`) ON DELETE CASCADE,
    CONSTRAINT `fk_task_result_version` FOREIGN KEY (`result_version_id`) REFERENCES `trip_versions`(`id`) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='规划任务表';

-- ==========================================
-- 7. 用户偏好表
-- ==========================================
CREATE TABLE IF NOT EXISTS `user_preferences` (
    `user_id` CHAR(36) PRIMARY KEY,
    `visit_duration_defaults` JSON DEFAULT ('{}') COMMENT '按分类的默认游玩时长：{"scenic": 120, "museum": 180}',
    `meal_durations` JSON DEFAULT ('{"breakfast": 60, "lunch": 90, "dinner": 120}') COMMENT '各餐时长（分钟）',
    `active_window` JSON NOT NULL DEFAULT ('{"start": "08:00", "end": "23:00"}') COMMENT '可安排活动时间窗',
    `blocked_periods` JSON DEFAULT ('[]') COMMENT '不可安排时段：[{"start": "13:00", "end": "14:00"}]',
    `intensity` VARCHAR(20) NOT NULL DEFAULT 'standard' COMMENT 'relaxed, standard, packed',
    `dietary_tags` JSON DEFAULT ('[]') COMMENT '饮食偏好标签',
    `accessibility` BOOLEAN NOT NULL DEFAULT FALSE COMMENT '无障碍需求',
    -- ISSUE-037: 与 activities.poi_location 同类漂移 —— UserPreference 的 home/workLocation
    -- 实体类型是 String，这里却声明 POINT。看似能用（INSERT 会落到子类 mesh），
    -- 实际 select 出来是一段无法解析的二进制，保存偏好再读回来必然失真。统一取 VARCHAR。
    `home_location` VARCHAR(100) NULL COMMENT '家庭位置（lat,lng）',
    `work_location` VARCHAR(100) NULL COMMENT '工作位置（lat,lng）',
    `preferred_transport_modes` JSON DEFAULT ('["transit", "walk"]') COMMENT '偏好交通方式顺序',
    `version` BIGINT DEFAULT NULL COMMENT '乐观锁版本号（UserPreference.version）',
    `updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT `fk_prefs_user` FOREIGN KEY (`user_id`) REFERENCES `users`(`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户偏好表';

-- ==========================================
-- 8. 审计日志表 (可选，生产环境建议单独存储)
-- ==========================================
CREATE TABLE IF NOT EXISTS `audit_logs` (
    `id` BIGINT PRIMARY KEY AUTO_INCREMENT,
    -- ISSUE-054：user_id → users(id) 的外键由 04_migration 补齐（ON DELETE SET NULL），
    -- 用户是软删除（status='deleted'），故不会因删账号而丢审计记录。
    `user_id` CHAR(36) NULL,
    `action` VARCHAR(50) NOT NULL COMMENT 'create_trip, update_trip, delete_trip, plan, replan, export, share',
    `resource_type` VARCHAR(30) NOT NULL COMMENT 'trip, version, user',
    `resource_id` CHAR(36) NULL,
    `request_ip` VARCHAR(45) NULL,
    `user_agent` TEXT NULL,
    `request_params` JSON NULL,
    `result` VARCHAR(20) NOT NULL DEFAULT 'success' COMMENT 'success, fail',
    `error_message` TEXT NULL,
    `duration_ms` INT NULL,
    `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    INDEX `idx_user_created` (`user_id`, `created_at` DESC),
    INDEX `idx_resource` (`resource_type`, `resource_id`),
    INDEX `idx_action_created` (`action`, `created_at` DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='审计日志表';

-- ==========================================
-- 9. 系统配置表
-- ==========================================
CREATE TABLE IF NOT EXISTS `system_configs` (
    `id` BIGINT PRIMARY KEY AUTO_INCREMENT,
    `config_key` VARCHAR(100) NOT NULL UNIQUE,
    `config_value` JSON NOT NULL,
    `description` VARCHAR(255) NULL,
    `is_public` BOOLEAN NOT NULL DEFAULT FALSE COMMENT '是否可前端读取',
    `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='系统配置表';

-- ==========================================
-- 10. 通知表
--
-- ISSUE-037：本表此前在四个 SQL 脚本里都没有 DDL，而 Notification 实体声明了
-- @TableName("notifications") —— 线上库是手工建的。按 init-sql 全新建库后
-- 通知列表/未读数/标记已读全部 ERROR 1146 Table 'trip_planner.notifications'
-- doesn't exist；WebSocket 推送写历史同样失败。
-- 列定义与线上现存表保持一致，索引按 NotificationRepository 的实际查询补齐。
-- ==========================================
CREATE TABLE IF NOT EXISTS `notifications` (
    `id` CHAR(36) PRIMARY KEY DEFAULT (UUID()),
    `user_id` CHAR(36) NOT NULL COMMENT '接收用户',
    `type` VARCHAR(30) NOT NULL COMMENT 'PROGRESS, COMPLETED, FAILED, REPLAN_COMPLETED, REPLAN_FAILED, SYSTEM, SHARE',
    `title` VARCHAR(200) NOT NULL,
    `content` TEXT NULL,
    `data` JSON NULL COMMENT 'JSON 扩展数据',
    -- `read` 是 MySQL 关键字（非保留），必须反引号包裹，否则部分 SQL 解析器会失败
    `read` BOOLEAN NOT NULL DEFAULT FALSE COMMENT '是否已读',
    `priority` VARCHAR(20) NOT NULL DEFAULT 'normal' COMMENT 'low, normal, high, urgent',
    `version` BIGINT NOT NULL DEFAULT 0 COMMENT '乐观锁版本号（Notification.@Version）',
    `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    -- countUnreadByUserId / findUnreadByUserId：WHERE user_id = ? AND `read` = false
    INDEX `idx_user_read` (`user_id`, `read`),
    -- findByUserId / deleteOldNotifications：WHERE user_id = ? ORDER BY created_at DESC
    INDEX `idx_user_created` (`user_id`, `created_at` DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='通知表';

-- ==========================================
-- 11. 地理编码缓存表
--
-- ISSUE-037：同 notifications —— GeocodeCache 实体存在、DDL 全缺。
-- 全新建库后每次地理编码都要打高德（缓存写不进去必然失败，实际表现为
-- 规划耗时暴涨 + QPS 打满限流）。
-- ==========================================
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
    `version` BIGINT NOT NULL DEFAULT 0 COMMENT '乐观锁版本号（GeocodeCache.@Version）',
    `created_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `updated_at` TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    -- findByHash / findByHashes：WHERE query_hash = ? AND source = ?
    UNIQUE KEY `uk_query_hash` (`query_hash`),
    INDEX `idx_source_updated` (`source`, `updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='地理编码缓存表';

-- ==========================================
-- 初始化系统配置
-- ==========================================
INSERT IGNORE INTO `system_configs` (`config_key`, `config_value`, `description`, `is_public`) VALUES
('planning.solver.timeout_seconds', '30', '求解器最大运行时间（秒）', false),
('planning.solver.workers', '4', '求解器并行工作线程数', false),
('planning.heuristic.max_iterations', '1000', '启发式算法最大迭代次数', false),
('planning.max_poi_count_exact', '15', '超过该数量使用启发式算法', false),
('geocode.cache_ttl_days', '30', '地理编码缓存过期天数', false),
('route.cache_ttl_days', '7', '路线规划缓存过期天数', false),
('rate_limit.default.qps', '100', '默认接口限流 QPS', false),
('rate_limit.auth.qps', '10', '认证接口限流 QPS', false),
('frontend.max_trips_per_guest', '5', '游客最大保存行程数', true),
('frontend.guest_data_ttl_days', '7', '游客数据过期天数', true);

-- ==========================================
-- 完成
-- ==========================================
SELECT 'Database schema initialized successfully!' AS message;