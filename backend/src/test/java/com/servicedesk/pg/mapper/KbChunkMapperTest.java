package com.servicedesk.pg.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.servicedesk.entity.kb.KbChunk;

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
     * 构造一个待写入的分块，向量用统一值，只验证类型转换不关心数值语义。
     *
     * @param chunkNo 块序号，从 1 起
     * @param heading 章节标题
     * @return 待写入的分块
     */
    private KbChunk chunk(int chunkNo, String heading) {
        KbChunk chunk = new KbChunk();
        chunk.setArticleId(ARTICLE_ID);
        chunk.setChunkNo(chunkNo);
        chunk.setHeading(heading);
        chunk.setContent("示例正文内容");
        chunk.setTokenCount(12);
        chunk.setEmbedding(vectorLiteral());
        return chunk;
    }

    /**
     * 生成 pgvector 需要的文本字面量。
     *
     * @return 形如 {@code [0.01,0.01,...]} 的 1024 维向量
     */
    private String vectorLiteral() {
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < DIMENSIONS; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append("0.01");
        }
        return builder.append(']').toString();
    }
}
