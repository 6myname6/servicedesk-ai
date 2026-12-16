package com.servicedesk.pg.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import com.servicedesk.entity.kb.KbChunk;
import com.servicedesk.entity.kb.KbChunkHit;

/**
 * 知识分块 Mapper，绑定 PostgreSQL 会话（{@code pgSqlSessionFactory}）。
 *
 * <p>
 * 属于持久化层，只操作 PG 的 {@code kb_chunk}，禁止与 {@code com.servicedesk.mapper}
 * 下的 MySQL Mapper 混用。包路径刻意放在 {@code com.servicedesk.pg.mapper}：
 * 启动类的 {@code @MapperScan("com.servicedesk.mapper")} 是递归扫描且没有排除过滤器，
 * 放进它的子包会被抢走并绑定到 MySQL 会话，运行时表现为 {@code relation "kb_chunk" does not exist}。
 * </p>
 *
 * <p>
 * 不继承 {@code BaseMapper}：PG 侧使用原生 MyBatis 的 {@code SqlSessionFactory}
 * （没有 MyBatis-Plus 的方法注入），并且 {@code embedding} 需要 {@code CAST(... AS vector)}，
 * 手写 SQL 才能把类型转换固定在语句里，不依赖连接串的能力。
 * </p>
 */
public interface KbChunkMapper {

    /**
     * 批量写入分块。
     *
     * <p>
     * 单条 INSERT 多 VALUES，而不是循环调用：一批 10 条只走一次网络往返，
     * 且整批在一个语句里，失败时不会出现「写进去一半」的中间态。
     * </p>
     *
     * <p>
     * {@code jdbcType=VARCHAR} 必须显式写：{@code embedding} 允许为空，
     * 而 MyBatis 对 null 参数默认用 {@code JdbcType.OTHER}，驱动层无法推断类型时会直接抛错。
     * </p>
     *
     * @param chunks 分块列表，不可为空；调用方保证每批不超过 Embedding 接口的上限
     * @return 影响行数
     */
    @Insert("""
            <script>
            INSERT INTO kb_chunk(tenant_id, article_id, chunk_no, heading, content, token_count, embedding) VALUES
            <foreach collection='chunks' item='c' separator=','>
            (#{c.tenantId}, #{c.articleId}, #{c.chunkNo}, #{c.heading}, #{c.content}, #{c.tokenCount},
            CAST(#{c.embedding,jdbcType=VARCHAR} AS vector))
            </foreach>
            </script>
            """)
    int insertBatch(@Param("chunks") List<KbChunk> chunks);

    /**
     * 按文章删除全部分块。
     *
     * <p>
     * 重建「先删后写」的第一步，也是删除文章时清理 PG 的唯一入口；
     * 该操作幂等：文章没有分块时返回 0，不视为失败。
     * </p>
     *
     * @param articleId 文章 ID，跨库逻辑外键，指向 MySQL 的 {@code kb_article.id}
     * @return 删除行数
     */
    @Delete("DELETE FROM kb_chunk WHERE article_id = #{articleId}")
    int deleteByArticleId(@Param("articleId") Long articleId);

    /**
     * 统计某文章的当前分块数。
     *
     * <p>
     * 只用于测试断言与排障，业务侧的分块数以回写到 {@code kb_article.chunk_count} 的值为准，
     * 避免检索链路上多一次跨库查询。
     * </p>
     *
     * @param articleId 文章 ID
     * @return 当前块数
     */
    @Select("SELECT COUNT(*) FROM kb_chunk WHERE article_id = #{articleId}")
    int countByArticleId(@Param("articleId") Long articleId);

    /**
     * 向量召回：按余弦距离取最近的若干块，并过滤低于阈值的噪声。
     *
     * <p>
     * {@code ORDER BY embedding <=> CAST(... AS vector) LIMIT n} 是 pgvector 能走 HNSW 索引的
     * 唯一形态；把距离包进函数或子查询都会退化成全表扫描。相似度 = 1 - 余弦距离。
     * </p>
     *
     * <p>
     * {@code tenant_id} 必须显式写：PG 会话不经过 {@code TenantLineHandler}，
     * 漏写会把其他租户的分块算进召回名额。条件放在最前，先按租户过滤再排序。
     * </p>
     *
     * @param vector    查询向量字面量，1024 维
     * @param tenantId  当前租户 ID
     * @param threshold 相似度下限，低于该值不参与排序
     * @param limit     召回条数
     * @return 命中的分块，按相似度倒序
     */
    @Select("""
            SELECT id, article_id, chunk_no, heading, content, created_at,
                   1 - (embedding <=> CAST(#{vector} AS vector)) AS score
            FROM kb_chunk
            WHERE tenant_id = #{tenantId}
              AND is_active = 1
              AND embedding IS NOT NULL
              AND 1 - (embedding <=> CAST(#{vector} AS vector)) >= #{threshold}
            ORDER BY embedding <=> CAST(#{vector} AS vector)
            LIMIT #{limit}
            """)
    List<KbChunkHit> searchByVector(@Param("vector") String vector, @Param("tenantId") Long tenantId,
            @Param("threshold") double threshold, @Param("limit") int limit);

    /**
     * 关键词召回：pg_trgm 相似度排序，走 GIN 索引。
     *
     * <p>
     * {@code content % #{keyword}} 是否命中由 {@code pg_trgm.similarity_threshold} 决定，
     * 排序用的 {@code similarity} 同时作为对外分数。中文按字符三元组切分，
     * 长度不足 3 字的查询召回很弱，这是不装分词扩展的已知代价。
     * </p>
     *
     * <p>
     * {@code tenant_id} 同样必须显式写，原因见 {@link #searchByVector}。
     * </p>
     *
     * @param keyword  查询词，调用方保证非空
     * @param tenantId 当前租户 ID
     * @param limit    召回条数
     * @return 命中的分块，按相似度倒序
     */
    @Select("""
            SELECT id, article_id, chunk_no, heading, content, created_at,
                   similarity(content, #{keyword}) AS score
            FROM kb_chunk
            WHERE tenant_id = #{tenantId}
              AND is_active = 1
              AND content % #{keyword}
            ORDER BY score DESC
            LIMIT #{limit}
            """)
    List<KbChunkHit> searchByKeyword(@Param("keyword") String keyword, @Param("tenantId") Long tenantId,
            @Param("limit") int limit);
}
