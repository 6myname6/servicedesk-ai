package com.servicedesk.service.support;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiEmbeddingResult;
import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.domain.kb.RrfRanker;
import com.servicedesk.entity.enums.AiScene;
import com.servicedesk.entity.enums.KbArticleStatus;
import com.servicedesk.entity.kb.KbArticle;
import com.servicedesk.entity.kb.KbChunkHit;
import com.servicedesk.mapper.KbArticleMapper;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.vo.CitationVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 知识检索链：向量 + 关键词双路召回，RRF 融合后补文章标题，产出带引用的片段。
 *
 * <p>
 * 属于 service.support 的复用组件，被知识推荐（7.2）与知识库问答（7.3）共用。
 * 不做权限判断：调用方先确认用户能看这条工单或这个会话。
 * </p>
 *
 * <p>
 * 三条口径：阈值与召回条数全部配置化；跨库补标题只查一次；非 READY 或已删除的文章直接丢弃，
 * 避免引用到不可检索的内容。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KbRetriever {

    /** 片段截断长度，够前端展示又不至于把整块塞进响应 */
    private static final int SNIPPET_MAX_LENGTH = 120;

    /** 相似度保留的小数位对应的倍数 */
    private static final double SCORE_SCALE = 10000D;

    /** AI 网关，只用于把问题转向量 */
    private final AiGateway aiGateway;

    /** AI 配置，取检索阈值与召回条数 */
    private final AiProperties aiProperties;

    /** 知识分块向量存储，封装 Qdrant 双路召回 */
    private final QdrantKbStore qdrantKbStore;

    /** BM25 稀疏向量编码器，写入与查询共用同一分词口径 */
    private final Bm25SparseEncoder bm25SparseEncoder;

    /** 文章 Mapper，跨库补标题与状态 */
    private final KbArticleMapper kbArticleMapper;

    /**
     * 按问题检索知识片段。
     *
     * @param question 检索问题，工单场景为标题 + 描述，问答场景为用户提问
     * @param topK     最终引用条数，调用方保证在 1-10 之间
     * @return 带引用的片段，按 RRF 分数倒序；无命中返回空列表
     * @throws com.servicedesk.common.exception.BusinessException 向量服务不可用时抛出 503
     */
    public List<CitationVO> retrieve(String question, int topK) {
        if (question == null || question.isBlank()) {
            return List.of();
        }
        AiProperties.Rag rag = aiProperties.rag();
        AiEmbeddingResult embedding = aiGateway.embed(AiCallContext.of(AiScene.EMBEDDING, null), List.of(question));
        float[] queryVector = embedding.vectors().get(0);
        // Qdrant 不经过 MyBatis 租户注入器，两路召回必须显式带上同一租户，避免名额被其他租户占用
        Long tenantId = TenantContext.getRequiredId();

        List<KbChunkHit> vectorHits = qdrantKbStore.searchDense(tenantId, queryVector, rag.scoreThreshold(),
                rag.recallSize());
        List<KbChunkHit> keywordHits = qdrantKbStore.searchSparse(tenantId, bm25SparseEncoder.encode(question),
                rag.recallSize());
        List<KbChunkHit> merged = RrfRanker.merge(vectorHits, keywordHits, topK);
        if (merged.isEmpty()) {
            // 两路都没命中时必须在这里返回：空 ID 列表传给 selectBatchIds 会拼出非法的 IN () 语句
            log.info("知识检索无命中，questionLength={}", question.length());
            return List.of();
        }
        return toCitations(merged);
    }

    /**
     * 补文章标题并组装引用，丢弃状态非 READY 或已删除的文章。
     *
     * @param hits 融合后的分块，按 RRF 分数倒序
     * @return 引用列表，顺序与入参一致
     */
    private List<CitationVO> toCitations(List<KbChunkHit> hits) {
        List<Long> articleIds = hits.stream().map(KbChunkHit::getArticleId).distinct().toList();
        Map<Long, KbArticle> articles = kbArticleMapper.selectBatchIds(articleIds).stream()
                .filter(article -> KbArticleStatus.READY.name().equals(article.getStatus()))
                .collect(Collectors.toMap(KbArticle::getId, Function.identity()));
        List<CitationVO> citations = new ArrayList<>(hits.size());
        for (KbChunkHit hit : hits) {
            KbArticle article = articles.get(hit.getArticleId());
            if (article == null) {
                continue;
            }
            citations.add(CitationVO.builder()
                    .articleId(article.getId())
                    .title(article.getTitle())
                    .chunkId(hit.getId())
                    .heading(hit.getHeading())
                    .snippet(snippetOf(hit.getContent()))
                    .score(round(hit.getScore()))
                    .build());
        }
        return citations;
    }

    /**
     * 去掉块首的「文章标题 > 章节」前缀行再截断。
     *
     * <p>
     * 前缀行由 {@code KbChunker} 保证存在；标题已经在 {@code title} 字段重复展示，
     * 片段里再带一遍只会让前端看起来像重复渲染。
     * </p>
     *
     * @param content 块正文
     * @return 不超过 120 字的片段
     */
    private String snippetOf(String content) {
        if (content == null) {
            return "";
        }
        int newline = content.indexOf('\n');
        String body = newline < 0 ? content : content.substring(newline + 1);
        String text = body.strip();
        return text.length() <= SNIPPET_MAX_LENGTH ? text : text.substring(0, SNIPPET_MAX_LENGTH) + "...";
    }

    /**
     * 相似度保留四位小数，避免响应里出现 0.8739999999999999。
     *
     * @param score 原始相似度，可为 null
     * @return 四位小数的相似度；null 按 0 处理
     */
    private Double round(Double score) {
        if (score == null) {
            return 0D;
        }
        return Math.round(score * SCORE_SCALE) / SCORE_SCALE;
    }
}
