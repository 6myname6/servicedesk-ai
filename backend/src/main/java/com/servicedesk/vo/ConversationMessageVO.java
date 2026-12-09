package com.servicedesk.vo;

import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 会话消息视图，对应接口文档附录 A.21。
 *
 * <p>
 * 属于接口出参层。工单私信（3.5 / 3.6）与会话消息（3.9 / 3.10）共用本结构；
 * {@code ticketId} 在 DIRECT 会话中为 null。正文原样返回，保留换行。
 * </p>
 */
@Getter
@Builder
public class ConversationMessageVO {

  /** 消息 ID。 */
  private final Long id;

  /** 会话 ID。 */
  private final Long conversationId;

  /** 工单 ID；DIRECT 会话为 null。 */
  private final Long ticketId;

  /** 发送者 ID。 */
  private final Long senderId;

  /** 发送者显示名，账号停用或删除时为 null。 */
  private final String senderName;

  /** 消息类型：TEXT / IMAGE。 */
  private final String type;

  /** 文本正文，保留换行；IMAGE 消息为 null。 */
  private final String content;

  /** 图片 COS URL；TEXT 消息为 null。 */
  private final String imageUrl;

  /** 发送时间。 */
  private final LocalDateTime createdAt;
}
