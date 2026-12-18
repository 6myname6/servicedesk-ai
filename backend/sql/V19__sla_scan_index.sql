-- =============================================================
-- V19 SLA 兜底扫描索引调整：先按升级标记 / 处理时间收窄，再按 deadline 扫描
-- 依据：docs/数据库设计.md 第 5 节索引设计、开发文档 7.2 扫描兜底
-- 说明：
--   1) 原索引 (tenant_id, deadline, first_response_at / resolved_at) 在无待升级单时
--      仍要遍历 deadline < now 的历史索引区间；调整后把升级标记、首次响应 / 解决时间
--      放到 deadline 前面，索引区间只剩「未升级 + 未响应 / 未解决 + 已过期」的待升级行；
--   2) status 追加在末尾用于覆盖索引内过滤终态，避免回表；
--   3) 索引名保持不变，先删旧、再建新，脚本可重复执行；
--   4) 执行顺序：V1 ~ V18 全部执行之后再执行本脚本；
--   5) 执行时必须指定库：mysql -u root -p -D servicedesk_ai < V19__sla_scan_index.sql
-- =============================================================

DELIMITER $$

DROP PROCEDURE IF EXISTS `v19_drop_index` $$
CREATE PROCEDURE `v19_drop_index`(IN p_table VARCHAR(64), IN p_index VARCHAR(64))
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

DROP PROCEDURE IF EXISTS `v19_add_index` $$
CREATE PROCEDURE `v19_add_index`(IN p_table VARCHAR(64), IN p_index VARCHAR(64), IN p_cols VARCHAR(255))
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.statistics
         WHERE table_schema = DATABASE() AND table_name = p_table AND index_name = p_index
    ) THEN
        SET @ddl = CONCAT('ALTER TABLE `', p_table, '` ADD INDEX `', p_index, '` (', p_cols, ')');
        PREPARE stmt FROM @ddl;
        EXECUTE stmt;
        DEALLOCATE PREPARE stmt;
    END IF;
END $$

DELIMITER ;

-- -------------------------------------------------------------
-- 1. 重建两张 SLA 扫描索引
-- -------------------------------------------------------------
CALL `v19_drop_index`('ticket', 'idx_tenant_sla_response');
CALL `v19_add_index`('ticket', 'idx_tenant_sla_response',
    '`tenant_id`, `response_escalated_at`, `first_response_at`, `response_deadline`, `status`');

CALL `v19_drop_index`('ticket', 'idx_tenant_sla_resolve');
CALL `v19_add_index`('ticket', 'idx_tenant_sla_resolve',
    '`tenant_id`, `resolve_escalated_at`, `resolved_at`, `resolve_deadline`, `status`');

-- -------------------------------------------------------------
-- 2. 清理辅助过程，不留运行时依赖
-- -------------------------------------------------------------
DROP PROCEDURE IF EXISTS `v19_drop_index`;
DROP PROCEDURE IF EXISTS `v19_add_index`;
