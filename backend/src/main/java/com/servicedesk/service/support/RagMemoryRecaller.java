package com.servicedesk.service.support;

import java.util.List;

import org.springframework.stereotype.Component;

import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiEmbeddingResult;
import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.entity.enums.AiScene;
import com.servicedesk.service.ai.AiGateway;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 对话模式长期记忆召回组件。
 *
 * <p>
 * 属于 service.support 的复用组件。职责边界：把当前问题向量化，在 Qdrant {@code ai_memory}
 * 中按 {@code tenant_id + user_id} 隔离召回 top-k 并按阈值过滤；不负责写入、淘汰与清空。
 * </p>
 *
 * <p>
 * 降级口径：无记忆、低于阈值返回空列表；向量化或 Qdrant 异常同样降级为空列表并记 warn，
 * 不因记忆不可用阻断本次回答；日志不打印问题原文与记忆正文。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagMemoryRecaller {

    /** AI 网关，只用于把当前问题向量化。 */
    private final AiGateway aiGateway;

    /** 长期记忆向量存储，封装 Qdrant 召回。 */
    private final QdrantMemoryStore qdrantMemoryStore;

    /** AI 配置，取召回条数与相似度阈值。 */
    private final AiProperties aiProperties;

    /**
     * 召回当前用户的长期记忆。
     *
     * @param userId   当前用户 ID
     * @param question 当前问题原文
     * @return 记忆摘要列表，按相似度倒序；无记忆、低于阈值或存储异常返回空列表
     */
    public List<String> recall(Long userId, String question) {
        if (userId == null || question == null || question.isBlank()) {
            return List.of();
        }
        try {
            AiProperties.Memory memory = aiProperties.memory();
            Long tenantId = TenantContext.getRequiredId();
            AiEmbeddingResult embedding = aiGateway.embed(
                    AiCallContext.of(AiScene.EMBEDDING, userId), List.of(question));
            float[] queryVector = embedding.vectors().get(0);
            List<QdrantMemoryStore.MemoryHit> hits = qdrantMemoryStore.search(tenantId, userId, queryVector,
                    memory.topK(), memory.scoreThreshold());
            return hits.stream()
                    .map(QdrantMemoryStore.MemoryHit::content)
                    .filter(content -> content != null && !content.isBlank())
                    .toList();
        } catch (Exception e) {
            // 记忆不可用降级为无记忆，回答照常返回；日志不打印问题原文
            log.warn("长期记忆召回失败，降级为无记忆，error={}", e.getClass().getSimpleName());
            return List.of();
        }
    }
}
