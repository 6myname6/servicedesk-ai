package com.servicedesk.vo;

import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 会话视图，对应接口文档附录 A.23。
 *
 * <p>
 * 属于接口出参层。会话列表（3.8）与发起组织直聊（3.12）共用本结构：
 * 新建直聊时 {@code lastMessage} 为 null，列表接口只返回已有消息的会话。
 * </p>
 *
 * <p>
 * {@code readonly} 由服务端按当前关系派生（工单终态、接单人与快照不一致、
 * 任一方停用或关系解除），不落库，前端据此禁用输入框（开发文档 7.23.3）。
 * </p>
 */
@Getter
@Builder
public class ConversationVO {

  /** 会话 ID。 */
  private final Long id;

  /** 会话类型：TICKET / DIRECT。 */
  private final String type;

  /** 对方用户 ID。 */
  private final Long peerId;

  /** 对方显示名。 */
  private final String peerName;

  /** 对方角色：REPORTER / ENGINEER / SUPERVISOR / ADMIN。 */
  private final String peerRole;

  /** 工单 ID；DIRECT 会话为 null。 */
  private final Long ticketId;

  /** 工单号；DIRECT 会话为 null。 */
  private final String ticketNo;

  /** 最后一条消息；新建会话为 null。 */
  private final LastMessageBrief lastMessage;

  /** 是否只读；只读会话可读历史但不能发送。 */
  private final boolean readonly;

  /** 最后消息时间，用于列表排序；无消息为 null。 */
  private final LocalDateTime lastMessageAt;

  /**
   * 最后一条消息摘要。
   *
   * @param content   消息正文
   * @param senderId  发送者 ID
   * @param createdAt 发送时间
   */
  public record LastMessageBrief(String content, Long senderId, LocalDateTime createdAt) {
  }
}
