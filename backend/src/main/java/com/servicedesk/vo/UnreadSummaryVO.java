package com.servicedesk.vo;

import lombok.Builder;
import lombok.Getter;

import java.util.List;

/**
 * 未读汇总视图，对应接口文档 3.13 与附录 A.26。
 *
 * <p>
 * 属于接口出参层。只表达「是否存在未读」与「哪些会话存在未读」，
 * 不返回未读条数；前端据此展示侧栏红点与会话项红点，不展示数字。
 * </p>
 */
@Getter
@Builder
public class UnreadSummaryVO {

  /** 是否存在未读消息，侧栏「消息」红点依据。 */
  private final boolean hasUnread;

  /** 存在未读的会话 ID，按最后消息时间倒序。 */
  private final List<Long> conversationIds;
}
