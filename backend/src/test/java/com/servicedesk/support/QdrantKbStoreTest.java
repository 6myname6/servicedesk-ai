package com.servicedesk.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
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
 * 知识分块向量存储集成测试：跑真实 Qdrant，不使用内存替身。
 *
 * <p>
 * 守住五件事：重复写入同一文章同一块序号幂等、按文章删除干净、
 * 向量召回按余弦相似度排序并过滤阈值、BM25 关键词召回命中中文块、
 * 两路召回都严格按租户过滤。
 * </p>
 */
@SpringBootTest
class QdrantKbStoreTest {

    /** 租户 A 的 ID。 */
    private static final long TENANT_ID = 990401L;

    /** 租户 B 的 ID。 */
    private static final long OTHER_TENANT_ID = 990402L;

    /** 租户 A 的文章 ID。 */
    private static final long ARTICLE_ID = 990411L;

    /** 租户 B 的文章 ID。 */
    private static final long OTHER_ARTICLE_ID = 990412L;

    /** 与 collection dense 向量维度一致。 */
    private static final int DIMENSIONS = 1024;

    /** 固定创建时间，避免用例依赖系统时钟。 */
    private static final long CREATED_AT = 1_700_000_000L;

    /** 被测存储。 */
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
     * 重复写入同一文章同一块序号不产生重复 point，按文章删除后计数归零。
     */
    @Test
    @DisplayName("写入与删除：重复写入幂等，按文章删除干净")
    void shouldUpsertIdempotentlyAndDeleteByArticle() {
        List<ChunkWrite> chunks = List.of(
                chunk(TENANT_ID, ARTICLE_ID, 1, "第一章 安装", "空压机安装步骤", uniformVector(0.1F)),
                chunk(TENANT_ID, ARTICLE_ID, 2, "第二章 配置", "空压机参数配置", uniformVector(0.2F)));

        qdrantKbStore.upsertBatch(chunks);
        assertThat(qdrantKbStore.countByArticle(TENANT_ID, ARTICLE_ID)).isEqualTo(2);

        qdrantKbStore.upsertBatch(chunks);
        assertThat(qdrantKbStore.countByArticle(TENANT_ID, ARTICLE_ID)).isEqualTo(2);

        qdrantKbStore.deleteByArticle(TENANT_ID, ARTICLE_ID);
        assertThat(qdrantKbStore.countByArticle(TENANT_ID, ARTICLE_ID)).isZero();
    }

    /**
     * 向量召回按余弦相似度倒序，低于阈值的块不返回，且 payload 回填完整。
     */
    @Test
    @DisplayName("向量召回：按相似度排序并过滤阈值")
    void shouldSearchDenseOrderedBySimilarity() {
        qdrantKbStore.upsertBatch(List.of(
                chunk(TENANT_ID, ARTICLE_ID, 1, "轴承检查", "空压机轴承间隙超标时应更换轴承", uniformVector(0.1F)),
                chunk(TENANT_ID, ARTICLE_ID, 2, "卡纸处理", "打印机卡纸时先取出纸张", orthogonalVector())));

        List<KbChunkHit> hits = qdrantKbStore.searchDense(TENANT_ID, uniformVector(0.1F), 0.65, 20);

        assertThat(hits).isNotEmpty();
        assertThat(hits.get(0).getChunkNo()).isEqualTo(1);
        assertThat(hits.get(0).getArticleId()).isEqualTo(ARTICLE_ID);
        assertThat(hits.get(0).getHeading()).isEqualTo("轴承检查");
        assertThat(hits.get(0).getContent()).contains("空压机轴承间隙");
        assertThat(hits.get(0).getId()).isNotBlank();
        assertThat(hits.get(0).getScore()).isGreaterThan(0.99);
        assertThat(hits).noneMatch(hit -> hit.getChunkNo() == 2);
    }

    /**
     * BM25 关键词召回命中包含查询词的中文块，空稀疏向量直接返回空。
     */
    @Test
    @DisplayName("关键词召回：命中中文块，空稀疏向量返回空")
    void shouldSearchSparseByKeyword() {
        qdrantKbStore.upsertBatch(List.of(
                chunk(TENANT_ID, ARTICLE_ID, 1, "轴承检查", "空压机轴承间隙超标时应更换轴承", uniformVector(0.1F)),
                chunk(TENANT_ID, ARTICLE_ID, 2, "卡纸处理", "打印机卡纸时先取出纸张", uniformVector(0.2F))));

        List<KbChunkHit> hits = qdrantKbStore.searchSparse(TENANT_ID, bm25SparseEncoder.encode("空压机轴承间隙"), 20);

        assertThat(hits).isNotEmpty();
        assertThat(hits.get(0).getChunkNo()).isEqualTo(1);
        assertThat(hits.get(0).getArticleId()).isEqualTo(ARTICLE_ID);
        assertThat(qdrantKbStore.searchSparse(TENANT_ID, bm25SparseEncoder.encode("，。"), 20)).isEmpty();
    }

    /**
     * 两路召回都按租户过滤：两租户写入完全相同的向量与正文，各自只能召回自己的块。
     */
    @Test
    @DisplayName("租户过滤：两路召回都不返回其他租户的分块")
    void shouldFilterTenantInBothPaths() {
        String content = "空压机轴承间隙超标时应更换轴承";
        qdrantKbStore.upsertBatch(List.of(
                chunk(TENANT_ID, ARTICLE_ID, 1, "轴承检查", content, uniformVector(0.1F)),
                chunk(OTHER_TENANT_ID, OTHER_ARTICLE_ID, 1, "轴承检查", content, uniformVector(0.1F))));

        List<KbChunkHit> ownDense = qdrantKbStore.searchDense(TENANT_ID, uniformVector(0.1F), 0.65, 20);
        List<KbChunkHit> ownSparse = qdrantKbStore.searchSparse(TENANT_ID, bm25SparseEncoder.encode(content), 20);
        List<KbChunkHit> otherDense = qdrantKbStore.searchDense(OTHER_TENANT_ID, uniformVector(0.1F), 0.65, 20);
        List<KbChunkHit> otherSparse = qdrantKbStore.searchSparse(OTHER_TENANT_ID, bm25SparseEncoder.encode(content), 20);

        assertThat(ownDense).extracting(KbChunkHit::getArticleId).containsOnly(ARTICLE_ID);
        assertThat(ownSparse).extracting(KbChunkHit::getArticleId).containsOnly(ARTICLE_ID);
        assertThat(otherDense).extracting(KbChunkHit::getArticleId).containsOnly(OTHER_ARTICLE_ID);
        assertThat(otherSparse).extracting(KbChunkHit::getArticleId).containsOnly(OTHER_ARTICLE_ID);
    }

    /**
     * 构造一个待写入分块。
     *
     * @param tenantId  所属租户 ID
     * @param articleId 所属文章 ID
     * @param chunkNo   块序号
     * @param heading   章节标题
     * @param content   块正文
     * @param dense     1024 维 dense 向量
     * @return 待写入分块
     */
    private ChunkWrite chunk(long tenantId, long articleId, int chunkNo, String heading, String content,
            float[] dense) {
        return new ChunkWrite(tenantId, articleId, chunkNo, heading, content, 12, dense,
                bm25SparseEncoder.encode(content), 1, CREATED_AT);
    }

    /**
     * 生成每个分量都相同的 1024 维向量。
     *
     * @param value 分量值
     * @return 定长向量
     */
    private float[] uniformVector(float value) {
        float[] vector = new float[DIMENSIONS];
        Arrays.fill(vector, value);
        return vector;
    }

    /**
     * 生成与 {@link #uniformVector(float)} 正交的向量：前一半为正、后一半为负。
     *
     * @return 余弦相似度为 0 的 1024 维向量
     */
    private float[] orthogonalVector() {
        float[] vector = new float[DIMENSIONS];
        for (int i = 0; i < DIMENSIONS; i++) {
            vector[i] = i < DIMENSIONS / 2 ? 0.1F : -0.1F;
        }
        return vector;
    }
}
