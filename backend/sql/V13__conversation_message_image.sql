-- =============================================================
-- V13 私信图片：conversation_message 增加消息类型与图片地址
-- 依据：docs/数据库设计.md 4.16 / 开发文档 7.23.2（RC-008）
-- 说明：V12 已执行，按「已执行脚本不再改」新增本脚本；
--       TEXT 只写 content，IMAGE 只写 image_url，互斥由业务层校验
-- =============================================================

ALTER TABLE `conversation_message`
    ADD COLUMN `type` VARCHAR(16) NOT NULL DEFAULT 'TEXT' COMMENT '消息类型：TEXT 文本 / IMAGE 图片' AFTER `id`,
    ADD COLUMN `image_url` VARCHAR(512) NULL DEFAULT NULL COMMENT '图片 COS 公网 URL，仅 IMAGE 消息有值' AFTER `content`,
    MODIFY COLUMN `content` TEXT NULL COMMENT '文本正文，TEXT 消息去空白后 1-1000 字；IMAGE 消息为 NULL';
