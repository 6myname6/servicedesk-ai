package com.servicedesk.service.support;

import java.time.Clock;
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
 * 对话模式长期记忆写入组件。
 *
 * <p>
 * 属于 service.support 的复用组件。职责边界：把一轮有引用支撑的问答摘要化为一条记忆，
 * 经 {@link AiGateway#embed} 向量化后写入 Qdrant {@code ai_memory}，并执行单用户上限淘汰；
 * 不负责召回、不负责清空、不负责会话历史。
 * </p>
 *
 * <p>
 * 调用约束：仅在回答完整结束且 {@code noAnswer=false} 时，由流式问答的异步收尾任务调用，
 * 调用线程必须已恢复租户上下文；写入失败只记日志、不向上抛异常，日志不打印记忆正文。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagMemoryWriter {

    /** 单条记忆摘要最大长度，控制召回注入的上下文体积。 */
    private static final int CONTENT_MAX_LENGTH = 500;

    /** AI 网关，只用于把记忆摘要向量化。 */
    private final AiGateway aiGateway;

    /** 长期记忆向量存储，封装 Qdrant 写入与淘汰。 */
    private final QdrantMemoryStore qdrantMemoryStore;

    /** AI 配置，取单用户记忆条数上限。 */
    private final AiProperties aiProperties;

    /** 系统时钟，取记忆创建时间（Unix 秒），禁止无参 now。 */
    private final Clock clock;

    /**
     * 写入一条长期记忆并执行单用户上限淘汰。
     *
     * <p>
     * 摘要内容为「问题 + 回答要点」，超长按 500 字截断；任何失败只记 warn 日志，不影响本次回答。
     * </p>
     *
     * @param userId          当前用户 ID
     * @param sessionId       来源会话 ID
     * @param sourceMessageId 来源消息 ID（助手消息主键），可空
     * @param question        用户问题原文
     * @param answer          助手回答正文
     */
    public void write(Long userId, String sessionId, Long sourceMessageId, String question, String answer) {
        try {
            Long tenantId = TenantContext.getRequiredId();
            String content = buildContent(question, answer);
            AiEmbeddingResult embedding = aiGateway.embed(
                    AiCallContext.of(AiScene.EMBEDDING, userId), List.of(content));
            float[] denseVector = embedding.vectors().get(0);
            long now = clock.instant().getEpochSecond();
            qdrantMemoryStore.save(new QdrantMemoryStore.MemoryWrite(
                    tenantId, userId, sessionId, sourceMessageId, content, denseVector, now));
            AiProperties.Memory memory = aiProperties.memory();
            qdrantMemoryStore.evictOldest(tenantId, userId, memory.maxEntries());
        } catch (Exception e) {
            // 记忆是旁路能力：写入失败只记日志，不影响本次回答；日志不打印记忆正文
            log.warn("长期记忆写入失败，不影响本次回答，sessionId={}, error={}", sessionId,
                    e.getClass().getSimpleName());
        }
    }

    /**
     * 构造记忆摘要：问题 + 回答要点，按上限截断。
     *
     * @param question 问题原文
     * @param answer   回答正文
     * @return 不超过 500 字的记忆摘要
     */
    private String buildContent(String question, String answer) {
        String normalizedQuestion = question == null ? "" : question.strip();
        String normalizedAnswer = answer == null ? "" : answer.strip();
        String content = "问题：" + normalizedQuestion + "\n回答要点：" + normalizedAnswer;
        return content.length() <= CONTENT_MAX_LENGTH ? content : content.substring(0, CONTENT_MAX_LENGTH);
    }
}
