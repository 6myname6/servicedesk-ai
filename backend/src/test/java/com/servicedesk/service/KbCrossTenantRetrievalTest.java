package com.servicedesk.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.servicedesk.entity.kb.KbChunkHit;
import com.servicedesk.service.support.Bm25SparseEncoder;
import com.servicedesk.service.support.QdrantKbStore;
import com.servicedesk.service.support.QdrantKbStore.ChunkWrite;

/**
 * 知识分块跨租户检索：真实 Qdrant 下，向量与关键词两路召回都不得命中其他租户。
 *
 * <p>
 * 属于集成测试。Qdrant 不经过 {@code TenantLineInnerInterceptor}，租户条件只能由
 * {@code QdrantKbStore} 显式拼接；本类故意让两个租户写入完全相同的向量与正文，
 * 一旦漏写 {@code tenant_id} 过滤，两路召回都会同时命中对方分块，用例立即失败。
 * </p>
 */
@SpringBootTest
class KbCrossTenantRetrievalTest {

    /** 租户 A 的分块文章 ID，逻辑外键，MySQL 侧允许不存在。 */
    private static final long ARTICLE_ID = 990201L;

    /** 租户 A 的 ID。 */
    private static final long TENANT_ID = 990201L;

    /** 租户 B 的分块文章 ID。 */
    private static final long OTHER_ARTICLE_ID = 990202L;

    /** 租户 B 的 ID。 */
    private static final long OTHER_TENANT_ID = 990202L;

    /** 与 Qdrant dense 向量一致，维度错会被 Qdrant 直接拒绝。 */
    private static final int DIMENSIONS = 1024;

    /** 固定创建时间，避免用例依赖系统时钟。 */
    private static final long CREATED_AT = 1_700_000_000L;

    /** Qdrant 知识分块存储。 */
    @Autowired
    private QdrantKbStore qdrantKbStore;

    /** BM25 稀疏向量编码器。 */
    @Autowired
    private Bm25SparseEncoder bm25SparseEncoder;

    /**
     * 清理两个文章的分块，Qdrant 不参与用例事务回滚。
     */
    @AfterEach
    void cleanUp() {
        qdrantKbStore.deleteByArticle(TENANT_ID, ARTICLE_ID);
        qdrantKbStore.deleteByArticle(OTHER_TENANT_ID, OTHER_ARTICLE_ID);
    }

    /**
     * 向量召回按租户过滤：两租户向量完全相同时，各自只能召回到自己的块。
     */
    @Test
    @DisplayName("向量召回：不返回其他租户的分块")
    void shouldNotRecallOtherTenantChunksByVector() {
        qdrantKbStore.upsertBatch(List.of(chunk(TENANT_ID, ARTICLE_ID), chunk(OTHER_TENANT_ID, OTHER_ARTICLE_ID)));

        List<KbChunkHit> ownHits = qdrantKbStore.searchDense(TENANT_ID, denseVector(), 0.65, 20);
        List<KbChunkHit> otherHits = qdrantKbStore.searchDense(OTHER_TENANT_ID, denseVector(), 0.65, 20);

        assertThat(ownHits).extracting(KbChunkHit::getArticleId).containsOnly(ARTICLE_ID);
        assertThat(otherHits).extracting(KbChunkHit::getArticleId).containsOnly(OTHER_ARTICLE_ID);
    }

    /**
     * 关键词召回按租户过滤：两租户正文完全相同时，各自只能命中自己的块。
     */
    @Test
    @DisplayName("关键词召回：不返回其他租户的分块")
    void shouldNotRecallOtherTenantChunksByKeyword() {
        qdrantKbStore.upsertBatch(List.of(chunk(TENANT_ID, ARTICLE_ID), chunk(OTHER_TENANT_ID, OTHER_ARTICLE_ID)));
        Bm25SparseEncoder.SparseVector query = bm25SparseEncoder.encode("空压机轴承间隙");

        List<KbChunkHit> ownHits = qdrantKbStore.searchSparse(TENANT_ID, query, 20);
        List<KbChunkHit> otherHits = qdrantKbStore.searchSparse(OTHER_TENANT_ID, query, 20);

        assertThat(ownHits).extracting(KbChunkHit::getArticleId).containsOnly(ARTICLE_ID);
        assertThat(otherHits).extracting(KbChunkHit::getArticleId).containsOnly(OTHER_ARTICLE_ID);
    }

    /**
     * 构造同形分块：两租户的标题与正文完全相同，只有租户与文章不同。
     *
     * @param tenantId  所属租户 ID
     * @param articleId 所属文章 ID
     * @return 待写入的分块
     */
    private ChunkWrite chunk(long tenantId, long articleId) {
        String content = "空压机轴承间隙超标时应更换轴承";
        return new ChunkWrite(tenantId, articleId, 1, "轴承检查", content, 12, denseVector(),
                bm25SparseEncoder.encode(content), 1, CREATED_AT);
    }

    /**
     * 生成 1024 维 dense 向量，每个分量均为 0.1。
     *
     * @return 定长向量
     */
    private float[] denseVector() {
        float[] vector = new float[DIMENSIONS];
        java.util.Arrays.fill(vector, 0.1F);
        return vector;
    }
}
