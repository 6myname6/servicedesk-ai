package com.servicedesk.pg.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.servicedesk.entity.kb.KbChunk;
import com.servicedesk.entity.kb.KbChunkHit;

/**
 * PG 分块表的通路测试：跑真实 PostgreSQL，不使用内存库。
 *
 * <p>
 * 守三件事，任何一件不成立都说明 S4-1 的装配有问题：
 * </p>
 *
 * <ul>
 * <li>{@code KbChunkMapper} 真的绑在 PG 会话上——绑到 MySQL 会直接
 * {@code relation "kb_chunk" does not exist}；</li>
 * <li>{@code vector(1024)} 能写能读——{@code stringtype=unspecified} 与
 * {@code CAST(... AS vector)} 缺一不可；</li>
 * <li>按文章删除干净——重建时「先删后写」依赖它。</li>
 * </ul>
 */
@SpringBootTest
class KbChunkMapperTest {

    /** 测试专用文章 ID，避开演示数据；MySQL 侧允许不存在，这是跨库逻辑外键。 */
    private static final long ARTICLE_ID = 990001L;

    /** 测试专用租户 ID，PG 侧是逻辑外键，不与 MySQL 的 tenant 表建立物理约束。 */
    private static final long TENANT_ID = 990001L;

    /** 与 {@code kb_chunk.embedding vector(1024)} 一致，维度错会被 PG 直接拒绝。 */
    private static final int DIMENSIONS = 1024;

    @Autowired
    private KbChunkMapper kbChunkMapper;

    /**
     * 每个用例后按文章清理，否则第二次运行会撞 {@code uk_article_chunk} 唯一键。
     */
    @AfterEach
    void cleanUp() {
        kbChunkMapper.deleteByArticleId(ARTICLE_ID);
    }

    /**
     * 批量插入两条带向量数据，再按文章删除。
     *
     * <p>
     * 断言只限定在本用例的 {@code article_id} 上：全表 {@code count(*)} 会被并行执行的其他用例污染。
     * </p>
     */
    @Test
    @DisplayName("kb_chunk：批量写入 1024 维向量后可按文章删干净")
    void shouldInsertBatchAndDeleteByArticle() {
        int inserted = kbChunkMapper.insertBatch(List.of(
                chunk(1, "第一章 安装"),
                chunk(2, "第二章 配置")));

        assertThat(inserted).isEqualTo(2);
        assertThat(kbChunkMapper.countByArticleId(ARTICLE_ID)).isEqualTo(2);

        assertThat(kbChunkMapper.deleteByArticleId(ARTICLE_ID)).isEqualTo(2);
        assertThat(kbChunkMapper.countByArticleId(ARTICLE_ID)).isZero();
    }

    /**
     * 向量允许为空：索引建好前可以先落块，关联不上向量只是检索不到，不是脏数据。
     *
     * <p>
     * 这条用例同时守 {@code jdbcType=VARCHAR}：漏了它，null 参数会以
     * {@code JdbcType.OTHER} 发给驱动，在 vector 转换前就报无法推断类型。
     * </p>
     */
    @Test
    @DisplayName("kb_chunk：向量为空时可落块，不触发 jdbcType 推断错误")
    void shouldAllowNullEmbedding() {
        KbChunk chunk = chunk(1, "无向量块");
        chunk.setEmbedding(null);

        kbChunkMapper.insertBatch(List.of(chunk));

        assertThat(kbChunkMapper.countByArticleId(ARTICLE_ID)).isEqualTo(1);
    }

    /**
     * 向量召回：按余弦相似度倒序，且低于阈值的块不返回。
     *
     * <p>
     * 两个向量一正一负（点积为 0，余弦相似度 0），查询取第一个向量，
     * 因此第二块必须被 0.65 阈值挡掉——这条同时守 SQL 的列名与阈值写法。
     * </p>
     */
    @Test
    @DisplayName("kb_chunk：向量召回按相似度倒序并过滤阈值")
    void shouldSearchByVectorOrderedBySimilarity() {
        KbChunk near = chunk(1, "空压机轴承");
        near.setEmbedding(vectorLiteral(0.1F));
        KbChunk far = chunk(2, "打印机卡纸");
        far.setEmbedding(orthogonalLiteral());
        kbChunkMapper.insertBatch(List.of(near, far));

        List<KbChunkHit> hits = kbChunkMapper.searchByVector(vectorLiteral(0.1F), TENANT_ID, 0.65, 20);

        assertThat(hits).isNotEmpty();
        assertThat(hits.get(0).getChunkNo()).isEqualTo(1);
        assertThat(hits.get(0).getScore()).isGreaterThan(0.99);
        assertThat(hits).noneMatch(hit -> hit.getChunkNo() == 2);
    }

    /**
     * 关键词召回：pg_trgm 相似度能命中包含查询词的中文块。
     */
    @Test
    @DisplayName("kb_chunk：关键词召回命中含查询词的中文块")
    void shouldSearchByKeyword() {
        KbChunk matched = chunk(1, "轴承检查", "空压机轴承间隙超标时应更换轴承");
        KbChunk other = chunk(2, "卡纸处理", "打印机卡纸时先取出纸张");
        kbChunkMapper.insertBatch(List.of(matched, other));

        List<KbChunkHit> hits = kbChunkMapper.searchByKeyword("空压机轴承间隙", TENANT_ID, 20);

        assertThat(hits).isNotEmpty();
        assertThat(hits.get(0).getChunkNo()).isEqualTo(1);
        assertThat(hits.get(0).getScore()).isGreaterThan(0.3);
    }

    /**
     * 构造一个待写入的分块，向量用统一值，只验证类型转换不关心数值语义。
     *
     * @param chunkNo 块序号，从 1 起
     * @param heading 章节标题
     * @return 待写入的分块
     */
    private KbChunk chunk(int chunkNo, String heading) {
        return chunk(chunkNo, heading, "示例正文内容");
    }

    /**
     * 构造一个待写入的分块，正文可指定，供关键词召回用例使用。
     *
     * @param chunkNo 块序号，从 1 起
     * @param heading 章节标题
     * @param content 块正文
     * @return 待写入的分块
     */
    private KbChunk chunk(int chunkNo, String heading, String content) {
        KbChunk chunk = new KbChunk();
        chunk.setTenantId(TENANT_ID);
        chunk.setArticleId(ARTICLE_ID);
        chunk.setChunkNo(chunkNo);
        chunk.setHeading(heading);
        chunk.setContent(content);
        chunk.setTokenCount(12);
        chunk.setEmbedding(vectorLiteral());
        return chunk;
    }

    /**
     * 生成全部由 0.01 组成的 1024 维向量字面量。
     *
     * @return pgvector 文本字面量
     */
    private String vectorLiteral() {
        return vectorLiteral(0.01F);
    }

    /**
     * 生成指定分量值的 1024 维向量字面量。
     *
     * @param value 每个分量的取值
     * @return 形如 {@code [0.01,0.01,...]} 的 1024 维向量
     */
    private String vectorLiteral(float value) {
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < DIMENSIONS; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(value);
        }
        return builder.append(']').toString();
    }

    /**
     * 生成与 {@link #vectorLiteral(float)} 正交的向量：前一半为正、后一半为负，点积为 0。
     *
     * @return 余弦相似度为 0 的 1024 维向量字面量
     */
    private String orthogonalLiteral() {
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < DIMENSIONS; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(i < DIMENSIONS / 2 ? "0.1" : "-0.1");
        }
        return builder.append(']').toString();
    }
}
