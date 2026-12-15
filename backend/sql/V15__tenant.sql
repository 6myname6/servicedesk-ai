-- =============================================================
-- V15 多租户结构：tenant 表、16 张 MySQL 业务表加 tenant_id、索引重建
-- 依据：docs/数据库设计.md 4.0 / 第 5 节，需求变化 RC-010
-- 说明：
--   1) 本期不迁移存量数据，本脚本只做结构变更，不含任何回填；
--   2) 执行顺序：V1 ~ V14 全部执行之后再执行本脚本；
--   3) 执行时必须指定库：mysql -u root -p -D servicedesk_ai < V15__tenant.sql
--   4) 表 / 列 / 索引均做存在性判断，脚本可重复执行；
--      唯一索引一律「先删旧、再建新」，索引名与数据库设计第 5 节一致；
--   5) PG 的 kb_chunk 加列见 sql/pg/V2__kb_chunk_tenant.sql。
-- =============================================================

-- -------------------------------------------------------------
-- 1. 租户表：隔离根，唯一不带 tenant_id 的业务表
-- -------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `tenant` (
    `id`            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `code`          VARCHAR(32)  NOT NULL                COMMENT '企业编码，登录时输入，全局唯一；小写字母、数字、短横线',
    `name`          VARCHAR(64)  NOT NULL                COMMENT '企业名称',
    `type`          VARCHAR(16)  NOT NULL DEFAULT 'TENANT' COMMENT 'PLATFORM 平台 / TENANT 租户；平台记录唯一',
    `status`        VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE 启用 / SUSPENDED 停用；平台记录不可停用',
    `contact_name`  VARCHAR(32)  NULL     DEFAULT NULL   COMMENT '联系人',
    `contact_email` VARCHAR(64)  NULL     DEFAULT NULL   COMMENT '联系邮箱',
    `remark`        VARCHAR(255) NULL     DEFAULT NULL   COMMENT '备注',
    `created_at`    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updated_at`    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_code` (`code`),
    KEY `idx_type_status` (`type`, `status`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '租户主体；除本表外所有业务表都含 tenant_id';

-- -------------------------------------------------------------
-- 2. 幂等辅助过程：加列、删索引、建索引
--    说明：MySQL 8.0 的 ADD COLUMN / DROP INDEX 不支持 IF (NOT) EXISTS，
--          统一用 information_schema 判断后走动态 SQL
-- -------------------------------------------------------------
DELIMITER $$

DROP PROCEDURE IF EXISTS `v15_add_tenant_columns` $$
CREATE PROCEDURE `v15_add_tenant_columns`()
BEGIN
    DECLARE done INT DEFAULT 0;
    DECLARE tbl VARCHAR(64);
    DECLARE cur CURSOR FOR
        SELECT table_name
          FROM information_schema.tables
         WHERE table_schema = DATABASE()
           AND table_name IN (
               'sys_user', 'team', 'customer', 'device', 'ticket',
               'ticket_event', 'ticket_attachment', 'ticket_feedback', 'sla_policy',
               'kb_article', 'conversation', 'conversation_message', 'conversation_read',
               'agent_run', 'agent_step', 'llm_call'
           );
    DECLARE CONTINUE HANDLER FOR NOT FOUND SET done = 1;

    OPEN cur;
    add_loop: LOOP
        FETCH cur INTO tbl;
        IF done = 1 THEN
            LEAVE add_loop;
        END IF;
        IF NOT EXISTS (
            SELECT 1 FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = tbl AND column_name = 'tenant_id'
        ) THEN
            SET @ddl = CONCAT(
                'ALTER TABLE `', tbl, '` ADD COLUMN `tenant_id` BIGINT NOT NULL ',
                'COMMENT ''所属租户，逻辑外键 tenant.id'' AFTER `id`'
            );
            PREPARE stmt FROM @ddl;
            EXECUTE stmt;
            DEALLOCATE PREPARE stmt;
        END IF;
    END LOOP;
    CLOSE cur;
END $$

DROP PROCEDURE IF EXISTS `v15_drop_index` $$
CREATE PROCEDURE `v15_drop_index`(IN p_table VARCHAR(64), IN p_index VARCHAR(64))
BEGIN
    IF EXISTS (
        SELECT 1 FROM information_schema.statistics
         WHERE table_schema = DATABASE() AND table_name = p_table AND index_name = p_index
    ) THEN
        SET @ddl = CONCAT('ALTER TABLE `', p_table, '` DROP INDEX `', p_index, '`');
        PREPARE stmt FROM @ddl;
        EXECUTE stmt;
        DEALLOCATE PREPARE stmt;
    END IF;
END $$

DROP PROCEDURE IF EXISTS `v15_add_index` $$
CREATE PROCEDURE `v15_add_index`(IN p_table VARCHAR(64), IN p_index VARCHAR(64), IN p_cols VARCHAR(255), IN p_unique TINYINT)
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
         WHERE table_schema = DATABASE() AND table_name = p_table AND index_name = p_index
    ) THEN
        SET @ddl = CONCAT(
            'ALTER TABLE `', p_table, '` ADD ', IF(p_unique = 1, 'UNIQUE ', ''), 'INDEX `', p_index, '` (', p_cols, ')'
        );
        PREPARE stmt FROM @ddl;
        EXECUTE stmt;
        DEALLOCATE PREPARE stmt;
    END IF;
END $$

DELIMITER ;

-- -------------------------------------------------------------
-- 3. 16 张业务表加 tenant_id（BIGINT NOT NULL，紧跟 id）
-- -------------------------------------------------------------
CALL `v15_add_tenant_columns`();

-- -------------------------------------------------------------
-- 4. 唯一索引重建：租户内唯一，跨租户允许重复
-- -------------------------------------------------------------
CALL `v15_drop_index`('sys_user', 'uk_username');
CALL `v15_add_index`('sys_user', 'uk_tenant_username', '`tenant_id`, `username`', 1);

CALL `v15_drop_index`('sys_user', 'uk_email');
CALL `v15_add_index`('sys_user', 'uk_tenant_email', '`tenant_id`, `email`', 1);

CALL `v15_drop_index`('team', 'uk_name');
CALL `v15_add_index`('team', 'uk_tenant_name', '`tenant_id`, `name`', 1);

CALL `v15_drop_index`('device', 'uk_serial_no');
CALL `v15_add_index`('device', 'uk_tenant_serial', '`tenant_id`, `serial_no`', 1);

CALL `v15_drop_index`('ticket', 'uk_ticket_no');
CALL `v15_add_index`('ticket', 'uk_tenant_ticket_no', '`tenant_id`, `ticket_no`', 1);

CALL `v15_drop_index`('sla_policy', 'uk_priority');
CALL `v15_add_index`('sla_policy', 'uk_tenant_priority', '`tenant_id`, `priority`', 1);

CALL `v15_drop_index`('ticket_feedback', 'uk_ticket');
CALL `v15_add_index`('ticket_feedback', 'uk_tenant_ticket', '`tenant_id`, `ticket_id`', 1);

CALL `v15_drop_index`('conversation', 'uk_conversation_key');
CALL `v15_add_index`('conversation', 'uk_tenant_conversation_key', '`tenant_id`, `conversation_key`', 1);

CALL `v15_drop_index`('conversation_read', 'uk_conversation_user');
CALL `v15_add_index`('conversation_read', 'uk_tenant_conversation_user', '`tenant_id`, `conversation_id`, `user_id`', 1);

-- -------------------------------------------------------------
-- 5. 普通索引重建：tenant_id 放最左列，保证单租户查询只扫本租户
-- -------------------------------------------------------------
CALL `v15_drop_index`('sys_user', 'idx_team_role');
CALL `v15_add_index`('sys_user', 'idx_tenant_team_role', '`tenant_id`, `team_id`, `role`', 0);

CALL `v15_drop_index`('team', 'idx_supervisor');
CALL `v15_add_index`('team', 'idx_tenant_supervisor', '`tenant_id`, `supervisor_id`', 0);

CALL `v15_drop_index`('customer', 'idx_name');
CALL `v15_add_index`('customer', 'idx_tenant_name', '`tenant_id`, `name`', 0);

CALL `v15_drop_index`('customer', 'idx_phone');
CALL `v15_add_index`('customer', 'idx_tenant_phone', '`tenant_id`, `phone`', 0);

CALL `v15_drop_index`('device', 'idx_customer');
CALL `v15_add_index`('device', 'idx_tenant_customer', '`tenant_id`, `customer_id`', 0);

CALL `v15_drop_index`('device', 'idx_warranty');
CALL `v15_add_index`('device', 'idx_tenant_warranty', '`tenant_id`, `warranty_end`', 0);

CALL `v15_drop_index`('ticket', 'idx_status_created');
CALL `v15_add_index`('ticket', 'idx_tenant_status_created', '`tenant_id`, `status`, `created_at`', 0);

CALL `v15_drop_index`('ticket', 'idx_assignee_status');
CALL `v15_add_index`('ticket', 'idx_tenant_assignee_status', '`tenant_id`, `assignee_id`, `status`', 0);

CALL `v15_drop_index`('ticket', 'idx_reporter_created');
CALL `v15_add_index`('ticket', 'idx_tenant_reporter_created', '`tenant_id`, `reporter_id`, `created_at`', 0);

CALL `v15_drop_index`('ticket', 'idx_team_status');
CALL `v15_add_index`('ticket', 'idx_tenant_team_status', '`tenant_id`, `team_id`, `status`', 0);

CALL `v15_drop_index`('ticket', 'idx_sla_response');
CALL `v15_add_index`('ticket', 'idx_tenant_sla_response', '`tenant_id`, `response_deadline`, `first_response_at`', 0);

CALL `v15_drop_index`('ticket', 'idx_sla_resolve');
CALL `v15_add_index`('ticket', 'idx_tenant_sla_resolve', '`tenant_id`, `resolve_deadline`, `resolved_at`', 0);

CALL `v15_drop_index`('ticket', 'idx_customer');
CALL `v15_add_index`('ticket', 'idx_tenant_customer', '`tenant_id`, `customer_id`', 0);

CALL `v15_drop_index`('ticket_event', 'idx_ticket_created');
CALL `v15_add_index`('ticket_event', 'idx_tenant_ticket_created', '`tenant_id`, `ticket_id`, `created_at`', 0);

CALL `v15_drop_index`('ticket_attachment', 'idx_ticket');
CALL `v15_add_index`('ticket_attachment', 'idx_tenant_ticket', '`tenant_id`, `ticket_id`', 0);

CALL `v15_drop_index`('kb_article', 'idx_status');
CALL `v15_add_index`('kb_article', 'idx_tenant_status', '`tenant_id`, `status`', 0);

CALL `v15_drop_index`('kb_article', 'idx_category');
CALL `v15_add_index`('kb_article', 'idx_tenant_category', '`tenant_id`, `category`', 0);

CALL `v15_drop_index`('llm_call', 'idx_trace');
CALL `v15_add_index`('llm_call', 'idx_tenant_trace', '`tenant_id`, `trace_id`', 0);

CALL `v15_drop_index`('llm_call', 'idx_user_created');
CALL `v15_add_index`('llm_call', 'idx_tenant_user_created', '`tenant_id`, `user_id`, `created_at`', 0);

CALL `v15_drop_index`('llm_call', 'idx_scene_created');
CALL `v15_add_index`('llm_call', 'idx_tenant_scene_created', '`tenant_id`, `scene`, `created_at`', 0);

CALL `v15_drop_index`('agent_run', 'idx_user_created');
CALL `v15_add_index`('agent_run', 'idx_tenant_user_created', '`tenant_id`, `user_id`, `created_at`', 0);

CALL `v15_drop_index`('agent_step', 'idx_run_step');
CALL `v15_add_index`('agent_step', 'idx_tenant_run_step', '`tenant_id`, `run_id`, `step_no`', 0);

CALL `v15_drop_index`('conversation', 'idx_participant_a');
CALL `v15_add_index`('conversation', 'idx_tenant_participant_a', '`tenant_id`, `participant_a_id`, `last_message_at`', 0);

CALL `v15_drop_index`('conversation', 'idx_participant_b');
CALL `v15_add_index`('conversation', 'idx_tenant_participant_b', '`tenant_id`, `participant_b_id`, `last_message_at`', 0);

CALL `v15_drop_index`('conversation_message', 'idx_conversation_created');
CALL `v15_add_index`('conversation_message', 'idx_tenant_conversation_created', '`tenant_id`, `conversation_id`, `created_at`', 0);

-- -------------------------------------------------------------
-- 6. 清理辅助过程，不留运行时依赖
-- -------------------------------------------------------------
DROP PROCEDURE IF EXISTS `v15_add_tenant_columns`;
DROP PROCEDURE IF EXISTS `v15_drop_index`;
DROP PROCEDURE IF EXISTS `v15_add_index`;
