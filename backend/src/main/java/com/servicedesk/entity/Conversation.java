package com.servicedesk.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 私信会话实体，对应表 {@code conversation}。
 *
 * <p>
 * 属于持久化层。字段与 {@code docs/数据库设计.md} 4.15 一一对应，
 * {@code ticket_id} / {@code ticket_assignee_id} / {@code participant_a_id} /
 * {@code participant_b_id} 均为逻辑外键，不建物理 FK，写入前由业务层显式校验。
 * </p>
 *
 * <p>
 * 三类会话共用本表：{@code TICKET} 绑定工单与接单工程师快照，{@code DIRECT} 只记录两名参与方，
 * {@code PLATFORM} 记录平台管理员与企业联系人且归属企业租户。
 * {@link #conversationKey} 是唯一键并承载幂等：工单会话为 {@code T:{ticketId}:{assigneeId}}，
 * 直聊会话为 {@code D:{minUserId}:{maxUserId}}，平台会话为 {@code P:{minUserId}:{maxUserId}}，
 * 并发重复创建由唯一索引兜底。
 * </p>
 *
 * <p>
 * 只读状态不落库：工单终态、当前接单人与 {@link #ticketAssigneeId} 不一致、任一方停用或关系解除，
 * 都在读取时按当前关系派生（开发文档 7.23.3），避免关系变化时批量更新会话。
 * </p>
 */
@Data
@TableName("conversation")
public class Conversation {

  /** 主键，数据库自增。 */
  @TableId(type = IdType.AUTO)
  private Long id;

  /** 所属租户 ID，逻辑外键 tenant.id；由租户拦截器自动注入，客户端不可写入。 */
  private Long tenantId;

  /** 会话类型：TICKET / DIRECT / PLATFORM，取值见 {@code ConversationType}。 */
  private String type;

  /** 会话唯一键：T:{ticketId}:{assigneeId}、D:{minUserId}:{maxUserId} 或 P:{minUserId}:{maxUserId}。 */
  private String conversationKey;

  /** 工单 ID，逻辑外键 ticket.id；DIRECT / PLATFORM 会话为 null。 */
  private Long ticketId;

  /** 工单私信创建时的接单工程师快照，逻辑外键 sys_user.id；DIRECT / PLATFORM 会话为 null。 */
  private Long ticketAssigneeId;

  /** 参与方 A（较小用户 ID），逻辑外键 sys_user.id。 */
  private Long participantAId;

  /** 参与方 B（较大用户 ID），逻辑外键 sys_user.id。 */
  private Long participantBId;

  /** 最后一条消息时间，可空；用于会话列表倒序排序，发送消息时更新。 */
  private LocalDateTime lastMessageAt;

  /** 创建时间，数据库默认值填充。 */
  private LocalDateTime createdAt;

  /** 更新时间，数据库 ON UPDATE 维护。 */
  private LocalDateTime updatedAt;
}
