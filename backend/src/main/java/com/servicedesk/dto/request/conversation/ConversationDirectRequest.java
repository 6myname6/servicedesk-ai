package com.servicedesk.dto.request.conversation;

import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 发起组织直聊入参，对应接口文档 3.12。
 *
 * <p>
 * 属于接口入参层，只做格式校验。目标用户是否在关系白名单内、
 * 是否本人、是否停用，全部由业务层判定（开发文档 7.23.1）。
 * </p>
 */
@Data
public class ConversationDirectRequest {

  /** 对方用户 ID，必填，逻辑外键 sys_user.id。 */
  @NotNull(message = "目标用户不能为空")
  private Long targetUserId;
}
