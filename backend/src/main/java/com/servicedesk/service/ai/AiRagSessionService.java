package com.servicedesk.service.ai;

import java.util.List;

import com.servicedesk.common.api.PageResult;
import com.servicedesk.vo.ChatMessageVO;
import com.servicedesk.vo.ChatSessionVO;

/**
 * 对话模式历史会话与长期记忆管理业务接口（接口 7.8 / 7.9 / 7.10）。
 *
 * <p>
 * 属于业务接口层。只操作当前登录用户的会话与记忆，越权与不存在统一 404；
 * 清空记忆只删除 Qdrant {@code ai_memory} 中当前用户条目，不影响历史会话与消息。
 * </p>
 */
public interface AiRagSessionService {

    /**
     * 分页查询当前用户的历史会话，按最后活跃时间倒序。
     *
     * @param page 页码，null 按 1 处理，小于 1 返回 400
     * @param size 每页条数，null 按 10 处理，合法区间 1-100，越界返回 400
     * @return 会话分页结果
     * @throws com.servicedesk.common.exception.BusinessException 未登录 401、分页参数越界 400
     */
    PageResult<ChatSessionVO> listSessions(Integer page, Integer size);

    /**
     * 查询指定会话的全部消息，按时间正序。
     *
     * @param conversationId 会话 ID
     * @return 消息列表
     * @throws com.servicedesk.common.exception.BusinessException 未登录 401、
     *                                                            会话不存在或不属于本人 404
     */
    List<ChatMessageVO> listMessages(String conversationId);

    /**
     * 清空当前用户的长期记忆，不影响历史会话与消息。
     *
     * @throws com.servicedesk.common.exception.BusinessException 未登录 401、向量服务不可用 503
     */
    void clearMemory();
}
