-- =============================================================
-- V11 AI 域：kb_article / llm_call / agent_run / agent_step
-- 依据：docs/数据库设计.md 4.9、4.11、4.12、4.13 与第 5 节索引设计
-- 说明：
--   1. 向量表 kb_chunk 在 PostgreSQL 库 servicedesk_kb，见 sql/pg/V1__kb_chunk.sql，不在本脚本；
--   2. kb_article / agent_run / agent_step / llm_call 均在 MySQL；
--   3. article_id、run_id、user_id 均为逻辑外键，不建物理 FK，写入前由业务层显式校验；
--   4. kb_article.file_url 对应接口 6.7 的原始文件保留（2026-11-28 决策），手工文章为 NULL；
--   5. 字段与枚举取值以开发文档 12.1 为准；
--   6. 上传文档先落 PARSING 记录，content 写空串后再异步解析更新，因此 content NOT NULL 但无默认值；
--   7. kb_article.version 是内容版本，不是乐观锁版本号，不要加 @Version。
-- =============================================================

CREATE TABLE IF NOT EXISTS `kb_article` (
    `id`            BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    `title`         VARCHAR(255)  NOT NULL                COMMENT '标题',
    `category`      VARCHAR(32)   NULL     DEFAULT NULL   COMMENT '分类：复用 6 类故障分类，可空',
    `content`       LONGTEXT      NOT NULL                COMMENT '正文（Markdown/纯文本；上传文档解析后写入）',
    `source`        VARCHAR(255)  NULL     DEFAULT NULL   COMMENT '来源：手册/历史工单/自写',
    `file_url`      VARCHAR(512)  NULL     DEFAULT NULL   COMMENT '原始文件 OSS 地址；手工文章为 NULL',
    `status`        VARCHAR(16)   NOT NULL DEFAULT 'PENDING' COMMENT '状态：PENDING/PARSING/INDEXING/READY/FAILED',
    `error_message` VARCHAR(1024) NULL     DEFAULT NULL   COMMENT '失败原因',
    `chunk_count`   INT           NOT NULL DEFAULT 0      COMMENT '分块数',
    `version`       INT           NOT NULL DEFAULT 1      COMMENT '内容版本',
    `created_at`    DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updated_at`    DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    KEY `idx_status` (`status`),
    KEY `idx_category` (`category`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = '知识文章';

CREATE TABLE IF NOT EXISTS `llm_call` (
    `id`                BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    `trace_id`          VARCHAR(64)   NOT NULL                COMMENT '链路 ID，一次请求内复用',
    `user_id`           BIGINT        NULL     DEFAULT NULL   COMMENT '发起人，逻辑外键 sys_user.id；系统任务可空',
    `scene`             VARCHAR(32)   NOT NULL                COMMENT '场景：CLASSIFY/SUGGEST/RAG/AGENT/NL2SQL/SUMMARY/EMBEDDING',
    `model`             VARCHAR(64)   NOT NULL                COMMENT '模型名',
    `prompt_tokens`     INT           NOT NULL DEFAULT 0      COMMENT '输入 token',
    `completion_tokens` INT           NOT NULL DEFAULT 0      COMMENT '输出 token',
    `latency_ms`        INT           NOT NULL DEFAULT 0      COMMENT '耗时（毫秒）',
    `cost`              DECIMAL(10,6) NOT NULL DEFAULT 0      COMMENT '估算成本（元），未配置单价时为 0',
    `cache_hit`         TINYINT       NOT NULL DEFAULT 0      COMMENT '是否命中缓存：0 否 / 1 是',
    `status`            VARCHAR(16)   NOT NULL DEFAULT 'OK'   COMMENT '状态：OK/FAILED',
    `error_message`     VARCHAR(512)  NULL     DEFAULT NULL   COMMENT '失败原因',
    `created_at`        DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '调用时间',
    PRIMARY KEY (`id`),
    KEY `idx_trace` (`trace_id`),
    KEY `idx_user_created` (`user_id`, `created_at`),
    KEY `idx_scene_created` (`scene`, `created_at`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = '模型调用计量';

CREATE TABLE IF NOT EXISTS `agent_run` (
    `id`              BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    `user_id`         BIGINT        NOT NULL                COMMENT '发起人，逻辑外键 sys_user.id',
    `conversation_id` VARCHAR(64)   NULL     DEFAULT NULL   COMMENT '会话 ID',
    `goal`            VARCHAR(1024) NULL     DEFAULT NULL   COMMENT '用户目标',
    `status`          VARCHAR(16)   NOT NULL DEFAULT 'RUNNING' COMMENT '状态：RUNNING/SUCCESS/FAILED/NEED_CONFIRM',
    `step_count`      INT           NOT NULL DEFAULT 0      COMMENT '实际步数',
    `total_tokens`    INT           NOT NULL DEFAULT 0      COMMENT 'token 总量',
    `latency_ms`      INT           NOT NULL DEFAULT 0      COMMENT '总耗时（毫秒）',
    `error_message`   VARCHAR(1024) NULL     DEFAULT NULL   COMMENT '失败原因',
    `created_at`      DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updated_at`      DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    KEY `idx_user_created` (`user_id`, `created_at`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = 'Agent 运行记录';

CREATE TABLE IF NOT EXISTS `agent_step` (
    `id`             BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `run_id`         BIGINT       NOT NULL                COMMENT '所属运行，逻辑外键 agent_run.id',
    `step_no`        INT          NOT NULL                COMMENT '步序号，从 1 起',
    `type`           VARCHAR(16)  NOT NULL                COMMENT '类型：LLM/TOOL',
    `tool_name`      VARCHAR(64)  NULL     DEFAULT NULL   COMMENT '工具名，LLM 步骤为 NULL',
    `arguments`      JSON         NULL                    COMMENT '工具入参 JSON；模型不得提供 userId',
    `result_summary` TEXT         NULL                    COMMENT '结果摘要，不落完整响应',
    `status`         VARCHAR(16)  NOT NULL                COMMENT '状态：OK/FAILED/BLOCKED',
    `latency_ms`     INT          NOT NULL DEFAULT 0      COMMENT '耗时（毫秒）',
    `created_at`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (`id`),
    KEY `idx_run_step` (`run_id`, `step_no`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = 'Agent 步骤明细';
