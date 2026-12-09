package com.servicedesk.service;

import com.servicedesk.dto.request.conversation.ConversationMessageSendRequest;
import com.servicedesk.vo.ConversationMessageVO;

/**
 * 私信会话服务（F-06 / F-07）。
 *
 * <p>
 * 属于业务接口层。事务边界在实现类；Controller 只负责参数绑定与响应包装。
 * </p>
 */
public interface ConversationService {

    /**
     * 向指定会话发送一条文本或图片消息。
     *
     * @param conversationId 会话 ID
     * @param request        发送入参
     * @return 已落库的消息
     * @throws com.servicedesk.common.exception.BusinessException
     *         非参与方 404；只读 409；载荷非法 400
     */
    ConversationMessageVO send(Long conversationId, ConversationMessageSendRequest request);

    /**
     * 通过工单入口发送消息，对应接口文档 3.5。
     *
     * @param ticketId 工单 ID
     * @param request  发送入参
     * @return 已落库的消息
     * @throws com.servicedesk.common.exception.BusinessException
     *         工单不存在或非对话双方 404；终态/未派单 409；载荷非法 400
     */
    ConversationMessageVO sendByTicket(Long ticketId, ConversationMessageSendRequest request);
}
