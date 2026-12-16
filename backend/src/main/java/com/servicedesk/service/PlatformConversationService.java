package com.servicedesk.service;

import com.servicedesk.common.api.PageResult;
import com.servicedesk.dto.request.conversation.ConversationMessageQueryRequest;
import com.servicedesk.dto.request.conversation.ConversationMessageSendRequest;
import com.servicedesk.dto.request.conversation.ConversationQueryRequest;
import com.servicedesk.dto.request.conversation.ConversationReadRequest;
import com.servicedesk.dto.request.conversation.PlatformConversationStartRequest;
import com.servicedesk.vo.ConversationMessageVO;
import com.servicedesk.vo.ConversationVO;
import com.servicedesk.vo.PlatformConversationVO;

/**
 * 平台会话服务（F-08），对应接口文档 3.17 与第 10.5 节。
 *
 * <p>
 * 属于业务接口层。平台管理员与企业联系人（租户首个管理员）一对一会话，双方都可发起：
 * 会话本体归属企业租户，企业侧在普通消息中心里读写，平台侧通过本服务跨租户读写。
 * 读写权限一律以参与方判定，非参与方统一 404，平台管理员没有「可读任意企业会话」的特权。
 * </p>
 */
public interface PlatformConversationService {

    /**
     * 分页查询当前平台管理员参与的平台会话。
     *
     * @param query 分页参数
     * @return 按最后消息时间倒序的会话分页
     */
    PageResult<PlatformConversationVO> page(ConversationQueryRequest query);

    /**
     * 平台侧发起或获取指定企业的平台会话。
     *
     * @param request 目标租户
     * @return 会话视图，重复发起返回已有会话
     * @throws com.servicedesk.common.exception.BusinessException 租户不存在或企业联系人缺失 404
     */
    PlatformConversationVO start(PlatformConversationStartRequest request);

    /**
     * 企业侧由企业联系人发起或获取平台会话。
     *
     * <p>对方固定为平台租户中 {@code id} 最小的启用平台管理员，不接受客户端指定。</p>
     *
     * @return 会话视图，重复发起返回已有会话
     * @throws com.servicedesk.common.exception.BusinessException 当前账号不是企业联系人 404；无启用平台管理员 404
     */
    ConversationVO startByTenant();

    /**
     * 查询平台会话消息。
     *
     * @param conversationId 会话 ID
     * @param query          分页参数
     * @return 按发送时间倒序的消息分页
     * @throws com.servicedesk.common.exception.BusinessException 会话不存在或非参与方 404
     */
    PageResult<ConversationMessageVO> pageMessages(Long conversationId,
            ConversationMessageQueryRequest query);

    /**
     * 向平台会话发送消息。
     *
     * @param conversationId 会话 ID
     * @param request        发送入参
     * @return 已落库的消息
     * @throws com.servicedesk.common.exception.BusinessException 非参与方 404；只读或载荷非法 409 / 400
     */
    ConversationMessageVO send(Long conversationId, ConversationMessageSendRequest request);

    /**
     * 推进平台会话的已读游标。
     *
     * @param conversationId 会话 ID
     * @param request        已读入参
     * @throws com.servicedesk.common.exception.BusinessException 非参与方 404；消息不属于该会话 400
     */
    void markRead(Long conversationId, ConversationReadRequest request);
}
