package com.servicedesk.entity;

import java.time.LocalDateTime;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;

/**
 * 对话模式历史会话实体，对应表 {@code ai_chat_session}。
 *
 * <p>
 * 属于持久化层。字段与 {@code docs/数据库设计.md} 4.18 一一对应；
 * {@code conversation_id} 与 Redis 短期会话 key 对齐，租户内唯一，
 * 用于历史会话列表（接口 7.8）与长期记忆溯源。
 * </p>
 *
 * <p>
 * 短期多轮上下文仍以 Redis 会话为准，本表只在回答完整结束后追加写入，
 * 不参与短期会话过期与清理。
 * </p>
 */
@Data
@TableName("ai_chat_session")
public class AiChatSession {

    /** 主键，数据库自增。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属租户 ID，逻辑外键 tenant.id。 */
    private Long tenantId;

    /** 发起用户 ID，逻辑外键 sys_user.id。 */
    private Long userId;

    /** 会话 ID，与 Redis 短期会话 key 对齐；租户内唯一。 */
    private String conversationId;

    /** 会话标题，取首条问题摘要，可空。 */
    private String title;

    /** 消息条数，每轮问答递增 2（USER + ASSISTANT）。 */
    private Integer messageCount;

    /** 最后活跃时间，用于历史会话列表倒序排序。 */
    private LocalDateTime lastActiveAt;

    /** 创建时间。 */
    private LocalDateTime createdAt;

    /** 更新时间，数据库 ON UPDATE 维护。 */
    private LocalDateTime updatedAt;
}
