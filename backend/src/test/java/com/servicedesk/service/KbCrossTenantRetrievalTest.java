package com.servicedesk.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.servicedesk.entity.kb.KbChunk;
import com.servicedesk.entity.kb.KbChunkHit;
import com.servicedesk.pg.mapper.KbChunkMapper;

/**
 * 知识分块跨租户检索：真实 PostgreSQL 下，向量与关键词两路召回都不得命中其他租户。
 *
 * <p>
 * 属于集成测试。PG 会话不经过 {@code TenantLineInnerInterceptor}，
 * 租户条件只能由检索 SQL 显式带上；本类故意让两个租户写入完全相同的向量与正文，
 * 一旦漏写 {@code tenant_id = ?}，两路召回都会同时命中对方分块，用例立即失败。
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

    /** 与 {@code kb_chunk.embedding vector(1024)} 一致，维度错会被 PG 直接拒绝。 */
    private static final int DIMENSIONS = 1024;

    /** PG 分块 Mapper。 */
    @Autowired
    private KbChunkMapper kbChunkMapper;

    /**
     * 清理两个文章的分块，PG 不参与用例事务回滚。
     */
    @AfterEach
    void cleanUp() {
        kbChunkMapper.deleteByArticleId(ARTICLE_ID);
        kbChunkMapper.deleteByArticleId(OTHER_ARTICLE_ID);
    }

    /**
     * 向量召回按租户过滤：两租户向量完全相同时，各自只能召回到自己的块。
     */
    @Test
    @DisplayName("向量召回：不返回其他租户的分块")
    void shouldNotRecallOtherTenantChunksByVector() {
        KbChunk own = chunk(TENANT_ID, ARTICLE_ID);
        own.setEmbedding(vectorLiteral());
        KbChunk other = chunk(OTHER_TENANT_ID, OTHER_ARTICLE_ID);
        other.setEmbedding(vectorLiteral());
        kbChunkMapper.insertBatch(List.of(own, other));

        List<KbChunkHit> ownHits = kbChunkMapper.searchByVector(vectorLiteral(), TENANT_ID, 0.65, 20);
        List<KbChunkHit> otherHits = kbChunkMapper.searchByVector(vectorLiteral(), OTHER_TENANT_ID, 0.65, 20);

        assertThat(ownHits).extracting(KbChunkHit::getArticleId).containsOnly(ARTICLE_ID);
        assertThat(otherHits).extracting(KbChunkHit::getArticleId).containsOnly(OTHER_ARTICLE_ID);
    }

    /**
     * 关键词召回按租户过滤：两租户正文完全相同时，各自只能命中自己的块。
     */
    @Test
    @DisplayName("关键词召回：不返回其他租户的分块")
    void shouldNotRecallOtherTenantChunksByKeyword() {
        kbChunkMapper.insertBatch(List.of(chunk(TENANT_ID, ARTICLE_ID), chunk(OTHER_TENANT_ID, OTHER_ARTICLE_ID)));

        List<KbChunkHit> ownHits = kbChunkMapper.searchByKeyword("空压机轴承间隙", TENANT_ID, 20);
        List<KbChunkHit> otherHits = kbChunkMapper.searchByKeyword("空压机轴承间隙", OTHER_TENANT_ID, 20);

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
    private KbChunk chunk(long tenantId, long articleId) {
        KbChunk chunk = new KbChunk();
        chunk.setTenantId(tenantId);
        chunk.setArticleId(articleId);
        chunk.setChunkNo(1);
        chunk.setHeading("轴承检查");
        chunk.setContent("空压机轴承间隙超标时应更换轴承");
        chunk.setTokenCount(12);
        chunk.setEmbedding(vectorLiteral());
        return chunk;
    }

    /**
     * 生成 1024 维向量字面量，每个分量均为 0.1。
     *
     * @return pgvector 文本字面量
     */
    private String vectorLiteral() {
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < DIMENSIONS; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append("0.1");
        }
        return builder.append(']').toString();
    }
}
