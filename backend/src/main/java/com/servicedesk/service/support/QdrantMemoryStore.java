package com.servicedesk.service.support;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

import org.springframework.stereotype.Component;

import com.servicedesk.common.config.QdrantProperties;
import com.servicedesk.common.exception.BusinessException;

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
import io.qdrant.client.grpc.Points.PointId;
import io.qdrant.client.grpc.Points.PointStruct;
import io.qdrant.client.grpc.Points.QueryPoints;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import io.qdrant.client.grpc.Points.ScoredPoint;
import io.qdrant.client.grpc.Points.ScrollPoints;
import io.qdrant.client.grpc.Points.ScrollResponse;
import io.qdrant.client.grpc.Points.Vector;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 长期记忆向量存储：封装 Qdrant {@code ai_memory} collection 的写入、召回、清空与淘汰。
 *
 * <p>
 * 属于检索支撑组件。与 {@link QdrantKbStore} 同一套约束：过滤条件在 Store 内强制拼接
 * {@code tenant_id + user_id}，任何情况下不得召回他人或他租户的记忆；调用失败统一转 503，
 * 由上层决定降级。每条记忆一个随机 UUID point，按 {@code created_at} 淘汰最旧。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class QdrantMemoryStore {

    /** dense 向量名称，与 collection 配置一致。 */
    private static final String DENSE_VECTOR = "dense";

    /** payload：所属租户。 */
    private static final String PAYLOAD_TENANT_ID = "tenant_id";

    /** payload：所属用户。 */
    private static final String PAYLOAD_USER_ID = "user_id";

    /** payload：来源会话 ID。 */
    private static final String PAYLOAD_SESSION_ID = "session_id";

    /** payload：来源消息 ID。 */
    private static final String PAYLOAD_SOURCE_MESSAGE_ID = "source_message_id";

    /** payload：记忆摘要正文。 */
    private static final String PAYLOAD_CONTENT = "content";

    /** payload：创建时间（Unix 秒）。 */
    private static final String PAYLOAD_CREATED_AT = "created_at";

    /** Qdrant 客户端。 */
    private final QdrantClient qdrantClient;

    /** Qdrant 配置，提供 collection 名称与调用超时。 */
    private final QdrantProperties qdrantProperties;

    /**
     * 写入一条长期记忆，point id 随机生成。
     *
     * @param entry 待写入记忆
     * @throws BusinessException Qdrant 不可用或调用失败时抛出 503
     */
    public void save(MemoryWrite entry) {
        Map<String, Vector> vectors = Map.of(DENSE_VECTOR, VectorFactory.vector(toFloatList(entry.denseVector())));
        PointStruct.Builder builder = PointStruct.newBuilder()
                .setId(PointIdFactory.id(UUID.randomUUID()))
                .setVectors(VectorsFactory.namedVectors(vectors))
                .putPayload(PAYLOAD_TENANT_ID, ValueFactory.value(entry.tenantId()))
                .putPayload(PAYLOAD_USER_ID, ValueFactory.value(entry.userId()))
                .putPayload(PAYLOAD_CONTENT, ValueFactory.value(entry.content()))
                .putPayload(PAYLOAD_CREATED_AT, ValueFactory.value(entry.createdAtEpochSeconds()));
        if (entry.sessionId() != null) {
            builder.putPayload(PAYLOAD_SESSION_ID, ValueFactory.value(entry.sessionId()));
        }
        if (entry.sourceMessageId() != null) {
            builder.putPayload(PAYLOAD_SOURCE_MESSAGE_ID, ValueFactory.value(entry.sourceMessageId()));
        }
        await(qdrantClient.upsertAsync(collection(), List.of(builder.build()), timeout()), "写入长期记忆");
    }

    /**
     * 按租户与用户召回长期记忆，低于阈值不返回。
     *
     * @param tenantId       当前租户 ID
     * @param userId         当前用户 ID
     * @param queryVector    查询向量，1024 维
     * @param topK           召回条数
     * @param scoreThreshold 余弦相似度下限
     * @return 命中的记忆，按相似度倒序
     * @throws BusinessException Qdrant 不可用或调用失败时抛出 503
     */
    public List<MemoryHit> search(Long tenantId, Long userId, float[] queryVector, int topK, double scoreThreshold) {
        QueryPoints request = QueryPoints.newBuilder()
                .setCollectionName(collection())
                .setUsing(DENSE_VECTOR)
                .setQuery(QueryFactory.nearest(toFloatList(queryVector)))
                .setFilter(userFilter(tenantId, userId))
                .setScoreThreshold((float) scoreThreshold)
                .setLimit(topK)
                .setWithPayload(WithPayloadSelectorFactory.enable(true))
                .build();
        List<ScoredPoint> points = await(qdrantClient.queryAsync(request, timeout()), "召回长期记忆");
        List<MemoryHit> hits = new ArrayList<>(points.size());
        for (ScoredPoint point : points) {
            hits.add(new MemoryHit(point.getId().getUuid(), stringOrEmpty(point, PAYLOAD_CONTENT),
                    point.getScore(), longOrZero(point, PAYLOAD_CREATED_AT)));
        }
        return hits;
    }

    /**
     * 清空某用户在指定租户下的全部长期记忆，不影响历史会话与消息记录。
     *
     * @param tenantId 当前租户 ID
     * @param userId   当前用户 ID
     * @throws BusinessException Qdrant 不可用或调用失败时抛出 503
     */
    public void clearByUser(Long tenantId, Long userId) {
        await(qdrantClient.deleteAsync(collection(), userFilter(tenantId, userId), timeout()), "清空长期记忆");
    }

    /**
     * 统计某用户在指定租户下的记忆条数。
     *
     * @param tenantId 当前租户 ID
     * @param userId   当前用户 ID
     * @return 记忆条数
     * @throws BusinessException Qdrant 不可用或调用失败时抛出 503
     */
    public long countByUser(Long tenantId, Long userId) {
        Long count = await(qdrantClient.countAsync(collection(), userFilter(tenantId, userId), true, timeout()),
                "统计长期记忆");
        return count == null ? 0L : count;
    }

    /**
     * 超出单用户上限时按 {@code created_at} 淘汰最旧条目。
     *
     * <p>
     * 单用户记忆量受上限约束（默认 500 条），先统计再扫描出该用户的全部 point 在内存中排序，
     * 只删除超出的最旧条目；扫描与删除都带 {@code tenant_id + user_id} 过滤。
     * </p>
     *
     * @param tenantId   当前租户 ID
     * @param userId     当前用户 ID
     * @param maxEntries 单用户记忆条数上限
     * @throws BusinessException Qdrant 不可用或调用失败时抛出 503
     */
    public void evictOldest(Long tenantId, Long userId, int maxEntries) {
        long count = countByUser(tenantId, userId);
        if (count <= maxEntries) {
            return;
        }
        int excess = (int) (count - maxEntries);
        ScrollResponse response = await(qdrantClient.scrollAsync(ScrollPoints.newBuilder()
                .setCollectionName(collection())
                .setFilter(userFilter(tenantId, userId))
                .setLimit((int) count)
                .setWithPayload(WithPayloadSelectorFactory.include(List.of(PAYLOAD_CREATED_AT)))
                .build(), timeout()), "扫描长期记忆");
        List<RetrievedPoint> points = new ArrayList<>(response.getResultList());
        points.sort(Comparator.comparingLong(point -> longOrZero(point, PAYLOAD_CREATED_AT)));
        List<PointId> ids = points.stream().limit(excess).map(RetrievedPoint::getId).toList();
        if (!ids.isEmpty()) {
            await(qdrantClient.deleteAsync(collection(), ids, timeout()), "淘汰长期记忆");
        }
    }

    /**
     * 构造「租户 + 用户」过滤条件，所有读写入口强制携带。
     *
     * @param tenantId 租户 ID
     * @param userId   用户 ID
     * @return Qdrant filter
     */
    private Filter userFilter(Long tenantId, Long userId) {
        return Filter.newBuilder()
                .addMust(ConditionFactory.match(PAYLOAD_TENANT_ID, tenantId))
                .addMust(ConditionFactory.match(PAYLOAD_USER_ID, userId))
                .build();
    }

    /**
     * 取 ScoredPoint payload 中的整型值，缺失按 0 处理。
     *
     * @param point Qdrant 命中结果
     * @param key   payload 字段名
     * @return 整型值；缺失返回 0
     */
    private long longOrZero(ScoredPoint point, String key) {
        Value value = point.getPayloadMap().get(key);
        return value == null ? 0L : value.getIntegerValue();
    }

    /**
     * 取 ScoredPoint payload 中的字符串值，缺失返回空串。
     *
     * @param point Qdrant 命中结果
     * @param key   payload 字段名
     * @return 字符串值；缺失返回空串
     */
    private String stringOrEmpty(ScoredPoint point, String key) {
        Value value = point.getPayloadMap().get(key);
        return value == null ? "" : value.getStringValue();
    }

    /**
     * 取 RetrievedPoint payload 中的整型值，缺失按 0 处理。
     *
     * @param point Qdrant 扫描结果
     * @param key   payload 字段名
     * @return 整型值；缺失返回 0
     */
    private long longOrZero(RetrievedPoint point, String key) {
        Value value = point.getPayloadMap().get(key);
        return value == null ? 0L : value.getIntegerValue();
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
     * 取长期记忆 collection 名称。
     *
     * @return collection 名称
     */
    private String collection() {
        return qdrantProperties.collection().aiMemory();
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
     * 待写入的长期记忆条目。
     *
     * @param tenantId              所属租户 ID
     * @param userId                所属用户 ID
     * @param sessionId             来源会话 ID，可空
     * @param sourceMessageId       来源消息 ID，可空
     * @param content               记忆摘要正文
     * @param denseVector           1024 维 dense 向量
     * @param createdAtEpochSeconds 创建时间（Unix 秒）
     */
    public record MemoryWrite(
            Long tenantId,
            Long userId,
            String sessionId,
            Long sourceMessageId,
            String content,
            float[] denseVector,
            long createdAtEpochSeconds) {
    }

    /**
     * 召回命中的长期记忆。
     *
     * @param id                     Qdrant point UUID
     * @param content                记忆摘要正文
     * @param score                  余弦相似度
     * @param createdAtEpochSeconds  创建时间（Unix 秒）
     */
    public record MemoryHit(String id, String content, double score, long createdAtEpochSeconds) {
    }
}
