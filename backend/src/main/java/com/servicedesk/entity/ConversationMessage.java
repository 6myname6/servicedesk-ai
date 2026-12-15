package com.servicedesk.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 会话消息实体，对应表 {@code conversation_message}。
 *
 * <p>
 * 属于持久化层。字段与 {@code docs/数据库设计.md} 4.16 一一对应，
 * {@code conversation_id} / {@code sender_id} 均为逻辑外键，不建物理 FK。
 * </p>
 *
 * <p>
 * 消息只追加不修改：本表没有 {@code updated_at}，也没有更新与删除入口；
 * 撤回、编辑、删除本期均不做（开发文档 7.23.2）。
 * </p>
 */
@Data
@TableName("conversation_message")
public class ConversationMessage {

  /** 主键，数据库自增。 */
  @TableId(type = IdType.AUTO)
  private Long id;

  /** 所属租户 ID，逻辑外键 tenant.id；由租户拦截器自动注入，客户端不可写入。 */
  private Long tenantId;

  /** 消息类型：TEXT / IMAGE，取值见 {@code MessageType}。 */
  private String type;

  /** 会话 ID，逻辑外键 conversation.id。 */
  private Long conversationId;

  /** 发送者 ID，逻辑外键 sys_user.id；必须是会话参与方。 */
  private Long senderId;

  /** 文本正文，去空白后 1-1000 字，保留换行；IMAGE 消息为 null。 */
  private String content;

  /** 图片 COS 公网 URL；TEXT 消息为 null。 */
  private String imageUrl;

  /** 发送时间，由业务层用注入的 {@code Clock} 显式写入。 */
  private LocalDateTime createdAt;
}
