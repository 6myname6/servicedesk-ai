package com.servicedesk.service;

import com.servicedesk.common.api.PageResult;
import com.servicedesk.dto.request.conversation.ConversationMessageQueryRequest;
import com.servicedesk.dto.request.conversation.ConversationQueryRequest;
import com.servicedesk.vo.ContactVO;
import com.servicedesk.vo.ConversationMessageVO;
import com.servicedesk.vo.ConversationVO;

import java.util.List;

/**
 * 私信查询服务（F-06 / F-07），对应接口文档 3.6、3.8、3.9、3.11。
 *
 * <p>
 * 属于业务接口层，只读。所有方法都只返回当前用户参与的会话与消息，
 * 非参与方统一 404，不做「管理员可见全部」的例外。
 * </p>
 */
public interface ConversationQueryService {

    /**
     * 查询当前用户的会话列表。
     *
     * @param query 分页参数
     * @return 按最后消息时间倒序的会话分页
     */
    PageResult<ConversationVO> pageConversations(ConversationQueryRequest query);

    /**
     * 按会话 ID 查询消息。
     *
     * @param conversationId 会话 ID
     * @param query          分页参数
     * @return 按发送时间倒序的消息分页
     * @throws com.servicedesk.common.exception.BusinessException 会话不存在或非参与方 404
     */
    PageResult<ConversationMessageVO> pageMessages(Long conversationId,
            ConversationMessageQueryRequest query);

    /**
     * 按工单入口查询消息。
     *
     * @param ticketId 工单 ID
     * @param query    分页参数
     * @return 消息分页；未派单或尚无会话时为空分页
     * @throws com.servicedesk.common.exception.BusinessException 工单不存在或非对话双方 404
     */
    PageResult<ConversationMessageVO> pageTicketMessages(Long ticketId,
            ConversationMessageQueryRequest query);

    /**
     * 查询当前用户可发起私信的对象。
     *
     * @return 可联系人列表，按角色关系白名单生成；无联系人时为空列表
     */
    List<ContactVO> listContacts();
}
