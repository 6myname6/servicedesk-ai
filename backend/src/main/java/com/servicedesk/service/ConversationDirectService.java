package com.servicedesk.service;

import com.servicedesk.dto.request.conversation.ConversationDirectRequest;
import com.servicedesk.vo.ConversationVO;

/**
 * 组织直聊服务（F-07），对应接口文档 3.12。
 *
 * <p>
 * 属于业务接口层。只负责「发起或获取」一对一直聊会话，
 * 关系白名单与停用判定在实现类完成。
 * </p>
 */
public interface ConversationDirectService {

    /**
     * 与白名单内的对象发起或获取直聊会话。
     *
     * @param request 发起入参，含目标用户 ID
     * @return 会话视图；已存在时返回原会话
     * @throws com.servicedesk.common.exception.BusinessException
     *         联系自己 400；目标不在白名单或不存在 404
     */
    ConversationVO startDirect(ConversationDirectRequest request);
}
