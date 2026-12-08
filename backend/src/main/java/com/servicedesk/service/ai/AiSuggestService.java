package com.servicedesk.service.ai;

import com.servicedesk.vo.AiSuggestVO;

/**
 * 工单知识推荐服务（AI-02，接口 7.2）。
 *
 * <p>
 * 负责「工单 → 检索 → 生成建议」的编排，检索链本身由
 * {@code KbRetriever} 复用给知识库问答（7.3）。
 * </p>
 */
public interface AiSuggestService {

    /**
     * 按工单内容生成带引用的知识建议。
     *
     * @param ticketId 工单 ID
     * @param topK     引用条数，null 表示用默认值；合法区间 1-10
     * @return 建议正文、引用列表与无命中标记；无命中时不调用模型
     * @throws com.servicedesk.common.exception.BusinessException
     *         未登录 401、越权或不存在 404、topK 越界 400、AI 不可用 503
     */
    AiSuggestVO suggest(Long ticketId, Integer topK);
}
