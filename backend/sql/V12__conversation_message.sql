-- =============================================================
-- V12 私信：conversation、conversation_message
-- 依据：docs/数据库设计.md 4.15 / 4.16 / 5 索引设计
-- 说明：外键一律为逻辑外键，不建物理 FK（见 数据库设计.md 第 1 节）
-- 顺序：conversation 先建，conversation_message.conversation_id 逻辑引用 conversation.id
-- 变更：RC-007 统一会话模型，替代原 ticket_message 设计；V11 已被 AI 知识库占用
-- =============================================================

CREATE TABLE IF NOT EXISTS `conversation` (
    `id`                 BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    `type`               VARCHAR(16) NOT NULL                COMMENT '会话类型：TICKET 工单私信 / DIRECT 组织直聊',
    `conversation_key`   VARCHAR(64) NOT NULL                COMMENT '唯一键：T:{ticketId}:{assigneeId} 或 D:{minUserId}:{maxUserId}',
    `ticket_id`          BIGINT      NULL     DEFAULT NULL   COMMENT '工单 ID，逻辑外键 ticket.id；组织直聊为 NULL',
    `ticket_assignee_id` BIGINT      NULL     DEFAULT NULL   COMMENT '工单私信的接单工程师快照，逻辑外键 sys_user.id',
    `participant_a_id`   BIGINT      NOT NULL                COMMENT '参与方 A（较小用户 ID），逻辑外键 sys_user.id',
    `participant_b_id`   BIGINT      NOT NULL                COMMENT '参与方 B（较大用户 ID），逻辑外键 sys_user.id',
    `last_message_at`    DATETIME    NULL     DEFAULT NULL   COMMENT '最后一条消息时间，用于会话列表排序',
    `created_at`         DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updated_at`         DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_conversation_key` (`conversation_key`),
    KEY `idx_participant_a` (`participant_a_id`, `last_message_at`),
    KEY `idx_participant_b` (`participant_b_id`, `last_message_at`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = '私信会话';

CREATE TABLE IF NOT EXISTS `conversation_message` (
    `id`              BIGINT   NOT NULL AUTO_INCREMENT COMMENT '主键',
    `conversation_id` BIGINT   NOT NULL                COMMENT '会话 ID，逻辑外键 conversation.id',
    `sender_id`       BIGINT   NOT NULL                COMMENT '发送者 ID，逻辑外键 sys_user.id',
    `content`         TEXT     NOT NULL                COMMENT '消息正文，去空白后 1-1000 字',
    `created_at`      DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '发送时间',
    PRIMARY KEY (`id`),
    KEY `idx_conversation_created` (`conversation_id`, `created_at`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = '会话消息';
