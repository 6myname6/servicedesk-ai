-- =============================================================
-- V14 私信：conversation_read 会话已读游标
-- 依据：docs/数据库设计.md 4.17 / 5 索引设计，开发文档 7.23.5
-- 说明：外键一律为逻辑外键，不建物理 FK（见 数据库设计.md 第 1 节）
-- 口径：每个「会话 + 用户」一条记录；游标只前进不后退，0 表示从未读过
-- =============================================================

CREATE TABLE IF NOT EXISTS `conversation_read` (
    `id`                   BIGINT   NOT NULL AUTO_INCREMENT COMMENT '主键',
    `conversation_id`      BIGINT   NOT NULL                COMMENT '会话 ID，逻辑外键 conversation.id',
    `user_id`              BIGINT   NOT NULL                COMMENT '已读用户 ID，逻辑外键 sys_user.id',
    `last_read_message_id` BIGINT   NOT NULL DEFAULT 0      COMMENT '已读到的消息 ID，0 表示从未读过',
    `created_at`           DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updated_at`           DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_conversation_user` (`conversation_id`, `user_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = '会话已读游标';
