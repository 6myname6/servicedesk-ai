package com.servicedesk.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 会话已读游标实体，对应表 {@code conversation_read}。
 *
 * <p>
 * 属于持久化层。字段与 {@code docs/数据库设计.md} 4.17 一一对应，
 * {@code conversation_id} / {@code user_id} 均为逻辑外键，不建物理 FK。
 * </p>
 *
 * <p>
 * 只存「读到哪」不存「几条未读」：未读是派生值，计数一旦落库就会与消息表漂移，
 * 且漂移后无法自愈（开发文档 7.23.5）。
 * </p>
 */
@Data
@TableName("conversation_read")
public class ConversationRead {

  /** 主键，数据库自增。 */
  @TableId(type = IdType.AUTO)
  private Long id;

  /** 所属租户 ID，逻辑外键 tenant.id；由租户拦截器自动注入，客户端不可写入。 */
  private Long tenantId;

  /** 会话 ID，逻辑外键 conversation.id；与 user_id 组成唯一键。 */
  private Long conversationId;

  /** 已读用户 ID，逻辑外键 sys_user.id；未读只对本人有意义。 */
  private Long userId;

  /** 已读到的消息 ID；0 表示从未读过，游标只前进不后退。 */
  private Long lastReadMessageId;

  /** 创建时间，数据库默认值填充。 */
  private LocalDateTime createdAt;

  /** 更新时间，数据库 ON UPDATE 维护。 */
  private LocalDateTime updatedAt;
}
