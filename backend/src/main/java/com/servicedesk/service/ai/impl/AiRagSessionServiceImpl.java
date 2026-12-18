package com.servicedesk.service.ai.impl;

import java.util.List;

import org.springframework.stereotype.Service;

import com.servicedesk.common.api.PageResult;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.service.ai.AiRagSessionService;
import com.servicedesk.service.support.QdrantMemoryStore;
import com.servicedesk.service.support.RagChatHistoryStore;
import com.servicedesk.vo.ChatMessageVO;
import com.servicedesk.vo.ChatSessionVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 对话模式历史会话与长期记忆管理实现（接口 7.8 / 7.9 / 7.10）。
 *
 * <p>
 * 属于业务实现层：分页参数校验在本类完成，会话与消息读写交给 {@link RagChatHistoryStore}，
 * 清空记忆交给 {@link QdrantMemoryStore} 按 {@code tenant_id + user_id} 过滤删除。
 * 所有入口的 userId 均从 {@link UserContext} 取，不接受调用方传入，避免越权。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiRagSessionServiceImpl implements AiRagSessionService {

    /** 默认页码。 */
    private static final int DEFAULT_PAGE = 1;

    /** 默认每页条数，与接口文档 7.8 一致。 */
    private static final int DEFAULT_SIZE = 10;

    /** 每页条数上限，与项目分页上限一致。 */
    private static final int MAX_SIZE = 100;

    /** 历史会话与消息存储。 */
    private final RagChatHistoryStore ragChatHistoryStore;

    /** 长期记忆向量存储，用于清空当前用户记忆。 */
    private final QdrantMemoryStore qdrantMemoryStore;

    @Override
    public PageResult<ChatSessionVO> listSessions(Integer page, Integer size) {
        int pageNum = page == null ? DEFAULT_PAGE : page;
        int pageSize = size == null ? DEFAULT_SIZE : size;
        if (pageNum < 1) {
            throw new BusinessException(400, "页码不能小于 1");
        }
        if (pageSize < 1) {
            throw new BusinessException(400, "每页条数不能小于 1");
        }
        if (pageSize > MAX_SIZE) {
            throw new BusinessException(400, "每页条数不能超过 100");
        }
        return ragChatHistoryStore.listSessions(UserContext.getUserId(), pageNum, pageSize);
    }

    @Override
    public List<ChatMessageVO> listMessages(String conversationId) {
        return ragChatHistoryStore.listMessages(UserContext.getUserId(), conversationId);
    }

    @Override
    public void clearMemory() {
        Long tenantId = TenantContext.getRequiredId();
        Long userId = UserContext.getUserId();
        qdrantMemoryStore.clearByUser(tenantId, userId);
        log.info("用户清空长期记忆，userId={}", userId);
    }
}
