-- =============================================================
-- PG V2 多租户：kb_chunk 加 tenant_id、重建唯一约束与索引
-- 依据：docs/数据库设计.md 4.10 / 第 5 节，需求变化 RC-010
-- 执行：psql "postgresql://postgres:$DB_PASSWORD@localhost:5432/servicedesk_kb" \
--            -f backend/sql/pg/V2__kb_chunk_tenant.sql
-- 说明：
--   1) 本期不迁移存量数据，本脚本只做结构变更，不含回填；
--   2) 先执行 V1__kb_chunk.sql 再执行本脚本；
--   3) 加列、约束、索引都做存在性判断，可重复执行；
--   4) HNSW 与 GIN 是列级索引，保持不变，租户过滤写在检索 SQL 的 WHERE 中。
-- =============================================================

SET client_encoding = 'UTF8';

-- -------------------------------------------------------------
-- 1. 加 tenant_id（空表直接加 NOT NULL，无默认值）
-- -------------------------------------------------------------
ALTER TABLE kb_chunk ADD COLUMN IF NOT EXISTS tenant_id BIGINT NOT NULL;

COMMENT ON COLUMN kb_chunk.tenant_id IS '所属租户，跨库逻辑外键 MySQL tenant.id；检索 SQL 必须显式过滤';

-- -------------------------------------------------------------
-- 2. 唯一约束：租户内分块号唯一，跨租户允许重复
-- -------------------------------------------------------------
ALTER TABLE kb_chunk DROP CONSTRAINT IF EXISTS uk_article_chunk;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'uk_tenant_article_chunk'
    ) THEN
        ALTER TABLE kb_chunk
            ADD CONSTRAINT uk_tenant_article_chunk UNIQUE (tenant_id, article_id, chunk_no);
    END IF;
END $$;

-- -------------------------------------------------------------
-- 3. 普通索引：tenant_id 前置
-- -------------------------------------------------------------
DROP INDEX IF EXISTS idx_article_active;
CREATE INDEX IF NOT EXISTS idx_tenant_article_active
    ON kb_chunk (tenant_id, article_id, is_active);
