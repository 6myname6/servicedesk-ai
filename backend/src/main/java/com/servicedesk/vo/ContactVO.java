package com.servicedesk.vo;

import lombok.Builder;
import lombok.Getter;

/**
 * 可联系人视图，对应接口文档附录 A.24。
 *
 * <p>
 * 属于接口出参层。列表项按关系白名单生成：{@code TICKET} 项对应一张工单与当前接单工程师，
 * {@code DIRECT} 项对应一名可直聊用户，{@code PLATFORM} 项对应对接的平台管理员
 * （只有企业联系人可见）；已存在会话时回填 {@code conversationId}，
 * 前端据此决定「直接进入」还是「先建会话」（开发文档 7.23.1）。
 * </p>
 */
@Getter
@Builder
public class ContactVO {

  /** 联系人类型：TICKET / DIRECT / PLATFORM。 */
  private final String kind;

  /** 对方用户 ID。 */
  private final Long userId;

  /** 对方显示名。 */
  private final String displayName;

  /** 对方角色：REPORTER / ENGINEER / SUPERVISOR / ADMIN / PLATFORM_ADMIN。 */
  private final String role;

  /** 工单 ID；DIRECT / PLATFORM 项为 null。 */
  private final Long ticketId;

  /** 工单号；DIRECT / PLATFORM 项为 null。 */
  private final String ticketNo;

  /** 对方所属团队名；无团队为 null。 */
  private final String teamName;

  /** 已有会话 ID；未建会话为 null。 */
  private final Long conversationId;
}
