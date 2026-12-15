package com.servicedesk.service;

import com.servicedesk.dto.request.conversation.ConversationReadRequest;
import com.servicedesk.vo.UnreadSummaryVO;

/**
 * 私信未读服务，对应接口文档 3.13 与 3.14。
 *
 * <p>
 * 属于业务接口层。未读由已读游标派生，不存未读计数；标记已读只允许会话参与方，
 * 只读会话同样可以清除红点（开发文档 7.23.5）。
 * </p>
 */
public interface ConversationUnreadService {

  /**
   * 查询当前用户的未读汇总。
   *
   * @return 是否存在未读与存在未读的会话 ID
   */
  UnreadSummaryVO getUnreadSummary();

  /**
   * 将会话已读游标推进到客户端实际看到的最后一条消息。
   *
   * @param conversationId 会话 ID
   * @param request        已读入参
   * @throws com.servicedesk.common.exception.BusinessException
   *         非参与方 404；消息不属于该会话 400
   */
  void markRead(Long conversationId, ConversationReadRequest request);
}
