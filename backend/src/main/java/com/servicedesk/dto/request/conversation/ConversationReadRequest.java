package com.servicedesk.dto.request.conversation;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import lombok.Data;

/**
 * 标记会话已读入参，对应接口文档 3.14。
 *
 * <p>
 * 属于接口入参层，只做格式校验；消息是否属于该会话由业务层判定，
 * 不属于时统一返回 400（开发文档 7.23.5）。
 * </p>
 */
@Data
public class ConversationReadRequest {

  /** 已读到的消息 ID，必须属于路径中的会话。 */
  @NotNull(message = "已读消息 ID 不能为空")
  @Positive(message = "已读消息 ID 必须为正数")
  private Long lastMessageId;
}
