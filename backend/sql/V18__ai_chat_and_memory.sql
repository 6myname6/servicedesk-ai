-- =============================================================
-- V18 对话模式：ai_chat_session / ai_chat_message
-- 依据：docs/数据库设计.md 4.18 / 4.19 / 5 索引设计
-- 说明：
--   1. 长期记忆 ai_memory 存于 Qdrant，不在本脚本；
--   2. tenant_id、user_id、session_id 均为逻辑外键，不建物理 FK，写入前由业务层显式校验；
--   3. 消息只在流式回答完整结束后追加写入，断流不落半截回答；
--   4. 字段与枚举取值以开发文档 12.1 为准。
-- =============================================================

CREATE TABLE IF NOT EXISTS `ai_chat_session` (
    `id`              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `tenant_id`       BIGINT       NOT NULL                COMMENT '所属租户，逻辑外键 tenant.id',
    `user_id`         BIGINT       NOT NULL                COMMENT '发起用户，逻辑外键 sys_user.id',
    `conversation_id` VARCHAR(64)  NOT NULL                COMMENT '会话 ID，与 Redis 短期会话 key 对齐；租户内唯一',
    `title`           VARCHAR(128) NULL     DEFAULT NULL   COMMENT '会话标题，取首条问题摘要',
    `message_count`   INT          NOT NULL DEFAULT 0      COMMENT '消息条数',
    `last_active_at`  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '最后活跃时间，用于列表排序',
    `created_at`      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updated_at`      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_tenant_conversation_id` (`tenant_id`, `conversation_id`),
    KEY `idx_tenant_user_active` (`tenant_id`, `user_id`, `last_active_at`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = '对话模式历史会话';

CREATE TABLE IF NOT EXISTS `ai_chat_message` (
    `id`         BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    `tenant_id`  BIGINT      NOT NULL                COMMENT '所属租户，逻辑外键 tenant.id',
    `session_id` BIGINT      NOT NULL                COMMENT '所属会话，逻辑外键 ai_chat_session.id',
    `role`       VARCHAR(16) NOT NULL                COMMENT '角色：USER/ASSISTANT',
    `content`    TEXT        NOT NULL                COMMENT '消息正文',
    `citations`  JSON        NULL                    COMMENT '引用列表 JSON（与接口 A.14 一致）；用户消息为 NULL',
    `no_answer`  TINYINT(1)  NOT NULL DEFAULT 0      COMMENT '该轮是否知识库无命中：0 否 / 1 是；无命中不写入长期记忆',
    `created_at` DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (`id`),
    KEY `idx_tenant_session_created` (`tenant_id`, `session_id`, `created_at`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = '对话模式会话消息';
