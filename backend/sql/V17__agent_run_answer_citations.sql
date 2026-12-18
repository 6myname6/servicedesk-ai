-- =============================================================
-- V17 Agent 工作模式：agent_run 增加 answer / citations 两列
-- 依据：docs/数据库设计.md 4.11、接口文档 7.4 / 7.6、附录 A.16
-- 说明：
--   1) 最终回答与结构化引用需要随运行落库，供 7.6 轨迹回放；
--   2) citations 存 JSON，结构与接口文档 A.14 引用列表一致，未调用知识检索时为空数组；
--   3) 不修改已执行的 V11 / V15 / V18，脚本可重复执行。
-- =============================================================

DELIMITER $$

DROP PROCEDURE IF EXISTS `v17_add_agent_run_column` $$
CREATE PROCEDURE `v17_add_agent_run_column`(IN p_column VARCHAR(64), IN p_definition TEXT, IN p_after VARCHAR(64))
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
         WHERE table_schema = DATABASE()
           AND table_name = 'agent_run'
           AND column_name = p_column
    ) THEN
        SET @ddl = CONCAT('ALTER TABLE `agent_run` ADD COLUMN `', p_column, '` ', p_definition,
                          ' AFTER `', p_after, '`');
        PREPARE stmt FROM @ddl;
        EXECUTE stmt;
        DEALLOCATE PREPARE stmt;
    END IF;
END $$

DELIMITER ;

-- 最终回答：工作模式收敛时写入；领域外短路时写固定拒答文案
CALL `v17_add_agent_run_column`(
    'answer',
    'TEXT NULL COMMENT ''最终回答（工作模式收敛时写入）''',
    'latency_ms'
);

-- 知识引用列表：结构化 JSON，与接口文档 A.14 一致；未调用知识检索时为空数组
CALL `v17_add_agent_run_column`(
    'citations',
    'JSON NULL COMMENT ''知识引用列表（结构化，与接口 A.14 一致）；未调用知识检索时为空''',
    'answer'
);

DROP PROCEDURE IF EXISTS `v17_add_agent_run_column`;
