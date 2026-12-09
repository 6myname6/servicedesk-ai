package com.servicedesk.service.ai;

import com.servicedesk.dto.request.ai.AiRagChatRequest;
import com.servicedesk.vo.AiRagChatVO;

/**
 * 知识库问答业务接口（AI-02，接口 7.3）。
 *
 * <p>
 * 属于业务接口层。只负责编排：会话读写交给 {@code RagConversationStore}，
 * 检索交给 {@code KbRetriever}，提示词交给 {@code RagPromptLoader}，模型调用交给 {@code AiGateway}。
 * 无命中直接拒答且不调用模型；Redis 不可用时降级为单轮问答。
 * </p>
 */
public interface AiRagService {

    /**
     * 面向知识库的多轮问答，返回答案与引用。
     *
     * @param request 问答入参，question 必填，conversationId 与 topK 可空
     * @return 会话 ID、答案、引用列表与无命中标记
     * @throws com.servicedesk.common.exception.BusinessException 未登录 401、
     *                                                            问题为空或超长 400、
     *                                                            topK 越界 400、
     *                                                            会话不存在 / 过期 / 不属于本人 404、
     *                                                            AI 不可用 503
     */
    AiRagChatVO chat(AiRagChatRequest request);
}
