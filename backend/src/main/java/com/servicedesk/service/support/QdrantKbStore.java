package com.servicedesk.service.support;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

import org.springframework.stereotype.Component;

import com.servicedesk.common.config.QdrantProperties;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.kb.KbChunkHit;

import io.qdrant.client.ConditionFactory;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QueryFactory;
import io.qdrant.client.ValueFactory;
import io.qdrant.client.VectorFactory;
import io.qdrant.client.VectorsFactory;
import io.qdrant.client.WithPayloadSelectorFactory;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.Filter;
import io.qdrant.client.grpc.Points.PointStruct;
import io.qdrant.client.grpc.Points.QueryPoints;
import io.qdrant.client.grpc.Points.ScoredPoint;
import io.qdrant.client.grpc.Points.Vector;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 知识分块向量存储：封装 Qdrant {@code kb_chunk} collection 的写入、删除与双路召回。
 *
 * <p>
 * 属于检索支撑组件。业务层只通过本类访问 Qdrant，不直接持有 {@code QdrantClient}。
 * 三条硬约束：
 * </p>
 *
 * <ul>
 * <li><b>租户过滤在 Store 内强制拼接</b>：{@code tenant_id} 与 {@code is_active = 1}
 * 由本类统一写入 filter，调用方无法绕过，避免跨租户召回；</li>
 * <li><b>写入幂等</b>：point id 由 {@code tenantId:articleId:chunkNo} 派生 UUID v5，
 * 重复索引同一文章只会覆盖同一条 point，不产生重复分块；</li>
 * <li><b>失败统一 503</b>：Qdrant 超时或异常映射为 {@code BusinessException(503)}，
 * 由上层决定降级或回写 FAILED。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class QdrantKbStore {

    /** dense 向量名称，写入与查询共用。 */
    private static final String DENSE_VECTOR = "dense";

    /** BM25 稀疏向量名称，写入与查询共用。 */
    private static final String BM25_VECTOR = "bm25";

    /** payload：所属租户。 */
    private static final String PAYLOAD_TENANT_ID = "tenant_id";

    /** payload：文章 ID。 */
    private static final String PAYLOAD_ARTICLE_ID = "article_id";

    /** payload：块序号。 */
    private static final String PAYLOAD_CHUNK_NO = "chunk_no";

    /** payload：章节标题。 */
    private static final String PAYLOAD_HEADING = "heading";

    /** payload：块正文。 */
    private static final String PAYLOAD_CONTENT = "content";

    /** payload：估算 token 数。 */
    private static final String PAYLOAD_TOKEN_COUNT = "token_count";

    /** payload：是否参与检索。 */
    private static final String PAYLOAD_IS_ACTIVE = "is_active";

    /** payload：创建时间（Unix 秒）。 */
    private static final String PAYLOAD_CREATED_AT = "created_at";

    /** 业务时区，与 TimeConfig 保持一致。 */
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    /** UUID v5 命名空间，固定为 DNS 命名空间，保证 point id 跨进程稳定。 */
    private static final UUID POINT_NAMESPACE = UUID.fromString("6ba7b810-9dad-11d1-80b4-00c04fd430c8");

    /** 命名空间字节，避免每次派生重复转换。 */
    private static final byte[] POINT_NAMESPACE_BYTES = namespaceBytes();

    /** Qdrant 客户端。 */
    private final QdrantClient qdrantClient;

    /** Qdrant 配置，提供 collection 名称与调用超时。 */
    private final QdrantProperties qdrantProperties;

    /**
     * 批量写入分块：同一文章同一块序号覆盖写入，天然幂等。
     *
     * @param chunks 待写入分块，可为空；为空时直接返回
     * @throws BusinessException Qdrant 不可用或调用失败时抛出 503
     */
    public void upsertBatch(List<ChunkWrite> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return;
        }
        List<PointStruct> points = new ArrayList<>(chunks.size());
        for (ChunkWrite chunk : chunks) {
            points.add(toPoint(chunk));
        }
        await(qdrantClient.upsertAsync(collection(), points, timeout()), "写入知识分块");
    }

    /**
     * 按文章删除全部分块，filter 同时带 {@code tenant_id} 与 {@code article_id}。
     *
     * @param tenantId  所属租户 ID
     * @param articleId 文章 ID
     * @throws BusinessException Qdrant 不可用或调用失败时抛出 503
     */
    public void deleteByArticle(Long tenantId, Long articleId) {
        await(qdrantClient.deleteAsync(collection(), articleFilter(tenantId, articleId), timeout()), "删除知识分块");
    }

    /**
     * 统计某文章的当前分块数，只用于测试断言与排障。
     *
     * @param tenantId  所属租户 ID
     * @param articleId 文章 ID
     * @return 当前块数
     * @throws BusinessException Qdrant 不可用或调用失败时抛出 503
     */
    public long countByArticle(Long tenantId, Long articleId) {
        Long count = await(qdrantClient.countAsync(collection(), articleFilter(tenantId, articleId), true, timeout()),
                "统计知识分块");
        return count == null ? 0L : count;
    }

    /**
     * 向量召回：按 dense 余弦相似度取最近的若干块，低于阈值不返回。
     *
     * @param tenantId    当前租户 ID
     * @param queryVector 查询向量，1024 维
     * @param threshold   余弦相似度下限
     * @param limit       召回条数
     * @return 命中的分块，按相似度倒序；score 为余弦相似度
     * @throws BusinessException Qdrant 不可用或调用失败时抛出 503
     */
    public List<KbChunkHit> searchDense(Long tenantId, float[] queryVector, double threshold, int limit) {
        QueryPoints request = QueryPoints.newBuilder()
                .setCollectionName(collection())
                .setUsing(DENSE_VECTOR)
                .setQuery(QueryFactory.nearest(toFloatList(queryVector)))
                .setFilter(activeFilter(tenantId))
                .setScoreThreshold((float) threshold)
                .setLimit(limit)
                .setWithPayload(WithPayloadSelectorFactory.enable(true))
                .build();
        List<ScoredPoint> points = await(qdrantClient.queryAsync(request, timeout()), "向量召回知识分块");
        return toHits(points);
    }

    /**
     * 关键词召回：按 BM25 稀疏向量检索，空稀疏向量直接返回空列表。
     *
     * @param tenantId 当前租户 ID
     * @param sparse   查询稀疏向量，由 {@link Bm25SparseEncoder} 生成
     * @param limit    召回条数
     * @return 命中的分块，按 BM25 分数倒序
     * @throws BusinessException Qdrant 不可用或调用失败时抛出 503
     */
    public List<KbChunkHit> searchSparse(Long tenantId, Bm25SparseEncoder.SparseVector sparse, int limit) {
        if (sparse == null || sparse.isEmpty()) {
            return List.of();
        }
        QueryPoints request = QueryPoints.newBuilder()
                .setCollectionName(collection())
                .setUsing(BM25_VECTOR)
                .setQuery(QueryFactory.nearest(sparse.values(), sparse.indices()))
                .setFilter(activeFilter(tenantId))
                .setLimit(limit)
                .setWithPayload(WithPayloadSelectorFactory.enable(true))
                .build();
        List<ScoredPoint> points = await(qdrantClient.queryAsync(request, timeout()), "关键词召回知识分块");
        return toHits(points);
    }

    /**
     * 把待写入分块转换为 Qdrant point：确定性 UUID v5 + dense/BM25 双向量 + payload。
     *
     * @param chunk 待写入分块
     * @return Qdrant point
     */
    private PointStruct toPoint(ChunkWrite chunk) {
        Map<String, Vector> vectors = new HashMap<>();
        vectors.put(DENSE_VECTOR, VectorFactory.vector(toFloatList(chunk.denseVector())));
        if (chunk.sparseVector() != null && !chunk.sparseVector().isEmpty()) {
            vectors.put(BM25_VECTOR,
                    VectorFactory.vector(chunk.sparseVector().values(), chunk.sparseVector().indices()));
        }
        PointStruct.Builder builder = PointStruct.newBuilder()
                .setId(PointIdFactory.id(UUID.fromString(pointId(chunk.tenantId(), chunk.articleId(), chunk.chunkNo()))))
                .setVectors(VectorsFactory.namedVectors(vectors))
                .putPayload(PAYLOAD_TENANT_ID, ValueFactory.value(chunk.tenantId()))
                .putPayload(PAYLOAD_ARTICLE_ID, ValueFactory.value(chunk.articleId()))
                .putPayload(PAYLOAD_CHUNK_NO, ValueFactory.value((long) chunk.chunkNo()))
                .putPayload(PAYLOAD_CONTENT, ValueFactory.value(chunk.content()))
                .putPayload(PAYLOAD_TOKEN_COUNT, ValueFactory.value((long) chunk.tokenCount()))
                .putPayload(PAYLOAD_IS_ACTIVE, ValueFactory.value((long) chunk.isActive()))
                .putPayload(PAYLOAD_CREATED_AT, ValueFactory.value(chunk.createdAtEpochSeconds()));
        if (chunk.heading() != null) {
            builder.putPayload(PAYLOAD_HEADING, ValueFactory.value(chunk.heading()));
        }
        return builder.build();
    }

    /**
     * 把命中的 Qdrant point 转为检索结果 DTO。
     *
     * @param points Qdrant 命中结果
     * @return 分块命中列表，顺序与入参一致
     */
    private List<KbChunkHit> toHits(List<ScoredPoint> points) {
        List<KbChunkHit> hits = new ArrayList<>(points.size());
        for (ScoredPoint point : points) {
            KbChunkHit hit = new KbChunkHit();
            hit.setId(point.getId().getUuid());
            hit.setArticleId(longOrZero(point, PAYLOAD_ARTICLE_ID));
            hit.setChunkNo((int) longOrZero(point, PAYLOAD_CHUNK_NO));
            hit.setHeading(stringOrNull(point, PAYLOAD_HEADING));
            hit.setContent(stringOrNull(point, PAYLOAD_CONTENT));
            hit.setScore((double) point.getScore());
            Long createdAt = longOrNull(point, PAYLOAD_CREATED_AT);
            hit.setCreatedAt(createdAt == null ? null
                    : LocalDateTime.ofInstant(Instant.ofEpochSecond(createdAt), BUSINESS_ZONE));
            hits.add(hit);
        }
        return hits;
    }

    /**
     * 构造「租户 + 文章」过滤条件，用于删除与统计。
     *
     * @param tenantId  租户 ID
     * @param articleId 文章 ID
     * @return Qdrant filter
     */
    private Filter articleFilter(Long tenantId, Long articleId) {
        return Filter.newBuilder()
                .addMust(ConditionFactory.match(PAYLOAD_TENANT_ID, tenantId))
                .addMust(ConditionFactory.match(PAYLOAD_ARTICLE_ID, articleId))
                .build();
    }

    /**
     * 构造可检索过滤条件：租户一致且 {@code is_active = 1}。
     *
     * @param tenantId 租户 ID
     * @return Qdrant filter
     */
    private Filter activeFilter(Long tenantId) {
        return Filter.newBuilder()
                .addMust(ConditionFactory.match(PAYLOAD_TENANT_ID, tenantId))
                .addMust(ConditionFactory.match(PAYLOAD_IS_ACTIVE, 1L))
                .build();
    }

    /**
     * 由租户、文章与块序号派生确定性 UUID v5。
     *
     * @param tenantId  租户 ID
     * @param articleId 文章 ID
     * @param chunkNo   块序号
     * @return UUID 字符串
     */
    private String pointId(Long tenantId, Long articleId, int chunkNo) {
        String name = tenantId + ":" + articleId + ":" + chunkNo;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            digest.update(POINT_NAMESPACE_BYTES);
            byte[] hash = digest.digest(name.getBytes(StandardCharsets.UTF_8));
            // 按 RFC 4122 写入版本号 5 与变体位
            hash[6] &= 0x0f;
            hash[6] |= 0x50;
            hash[8] &= 0x3f;
            hash[8] |= (byte) 0x80;
            ByteBuffer buffer = ByteBuffer.wrap(hash, 0, 16);
            return new UUID(buffer.getLong(), buffer.getLong()).toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("当前 JVM 不支持 SHA-1", e);
        }
    }

    /**
     * 取 payload 中的整型值，缺失返回 null。
     *
     * @param point Qdrant 命中结果
     * @param key   payload 字段名
     * @return 整型值；缺失返回 null
     */
    private Long longOrNull(ScoredPoint point, String key) {
        Value value = point.getPayloadMap().get(key);
        return value == null ? null : value.getIntegerValue();
    }

    /**
     * 取 payload 中的整型值，缺失按 0 处理。
     *
     * @param point Qdrant 命中结果
     * @param key   payload 字段名
     * @return 整型值；缺失返回 0
     */
    private long longOrZero(ScoredPoint point, String key) {
        Long value = longOrNull(point, key);
        return value == null ? 0L : value;
    }

    /**
     * 取 payload 中的字符串值，缺失返回 null。
     *
     * @param point Qdrant 命中结果
     * @param key   payload 字段名
     * @return 字符串值；缺失返回 null
     */
    private String stringOrNull(ScoredPoint point, String key) {
        Value value = point.getPayloadMap().get(key);
        return value == null ? null : value.getStringValue();
    }

    /**
     * float 数组转 Qdrant 客户端要求的装箱列表。
     *
     * @param vector 原始向量
     * @return 装箱后的向量列表
     */
    private List<Float> toFloatList(float[] vector) {
        List<Float> result = new ArrayList<>(vector.length);
        for (float value : vector) {
            result.add(value);
        }
        return result;
    }

    /**
     * 取知识分块 collection 名称。
     *
     * @return collection 名称
     */
    private String collection() {
        return qdrantProperties.collection().kbChunk();
    }

    /**
     * 取调用超时，未配置时使用默认 10 秒。
     *
     * @return 调用超时
     */
    private Duration timeout() {
        return qdrantProperties.timeout() == null ? Duration.ofSeconds(10) : qdrantProperties.timeout();
    }

    /**
     * 等待异步调用结果，失败统一转 503。
     *
     * @param future 异步结果
     * @param action 动作描述，用于日志
     * @param <T>    结果类型
     * @return 调用结果
     * @throws BusinessException 调用被中断或失败时抛出 503
     */
    private <T> T await(Future<T> future, String action) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(503, "向量服务暂时不可用，请稍后重试");
        } catch (ExecutionException e) {
            log.warn("Qdrant 调用失败，action={}，cause={}", action,
                    e.getCause() == null ? null : e.getCause().getMessage());
            throw new BusinessException(503, "向量服务暂时不可用，请稍后重试");
        }
    }

    /**
     * 把命名空间 UUID 转成 16 字节数组。
     *
     * @return 命名空间字节
     */
    private static byte[] namespaceBytes() {
        return ByteBuffer.allocate(16)
                .putLong(POINT_NAMESPACE.getMostSignificantBits())
                .putLong(POINT_NAMESPACE.getLeastSignificantBits())
                .array();
    }

    /**
     * 待写入的知识分块。
     *
     * @param tenantId             所属租户 ID
     * @param articleId            文章 ID
     * @param chunkNo              块序号，从 1 起
     * @param heading              章节标题，可空
     * @param content              块正文
     * @param tokenCount           估算 token 数
     * @param denseVector          1024 维 dense 向量
     * @param sparseVector         BM25 稀疏向量，可为空
     * @param isActive             是否参与检索：1 有效 / 0 失效
     * @param createdAtEpochSeconds 创建时间（Unix 秒）
     */
    public record ChunkWrite(
            Long tenantId,
            Long articleId,
            int chunkNo,
            String heading,
            String content,
            int tokenCount,
            float[] denseVector,
            Bm25SparseEncoder.SparseVector sparseVector,
            int isActive,
            long createdAtEpochSeconds) {
    }
}
