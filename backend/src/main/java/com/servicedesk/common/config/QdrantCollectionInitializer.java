package com.servicedesk.common.config;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import io.qdrant.client.grpc.Collections.CreateCollection;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.Modifier;
import io.qdrant.client.grpc.Collections.SparseVectorConfig;
import io.qdrant.client.grpc.Collections.SparseVectorParams;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Collections.VectorParamsMap;
import io.qdrant.client.grpc.Collections.VectorsConfig;
import io.qdrant.client.grpc.Points.CreateFieldIndexCollection;
import io.qdrant.client.grpc.Points.FieldType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Qdrant collection 启动初始化器。
 *
 * <p>
 * 属于公共配置层，职责只有一件：启动时幂等创建 {@code kb_chunk} 与 {@code ai_memory}
 * 两个 collection、稀疏向量配置与 payload 索引，并校验 dense 维度与
 * {@code ai.embedding.dimensions} 一致。已存在的 collection 只校验维度，不重复创建。
 * </p>
 *
 * <p>
 * Qdrant 不可用时不阻断应用启动：记录错误日志后继续，检索与记忆调用时再按依赖不可用降级；
 * 维度不一致属于配置错误，直接抛出异常让启动失败，避免带着错误维度跑起来后检索全错。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class QdrantCollectionInitializer implements ApplicationRunner {

    /** dense 向量名称，写入与查询共用。 */
    private static final String DENSE_VECTOR = "dense";

    /** BM25 稀疏向量名称，写入与查询共用。 */
    private static final String BM25_VECTOR = "bm25";

    /** Qdrant 客户端。 */
    private final QdrantClient qdrantClient;

    /** Qdrant 配置，提供 collection 名称与调用超时。 */
    private final QdrantProperties qdrantProperties;

    /** AI 配置，提供 embedding 维度作为 dense 向量维度。 */
    private final AiProperties aiProperties;

    /**
     * 启动入口：初始化失败只记日志，不阻断应用启动。
     *
     * @param args 启动参数，本初始化器不使用
     */
    @Override
    public void run(ApplicationArguments args) {
        try {
            initialize();
        } catch (RuntimeException e) {
            log.error("Qdrant 初始化失败，向量检索与长期记忆暂不可用", e);
        }
    }

    /**
     * 幂等初始化两个 collection 与 payload 索引，并校验 dense 维度。
     *
     * @throws IllegalStateException 已存在 collection 的 dense 维度与配置不一致时抛出
     */
    public void initialize() {
        Integer dimensions = aiProperties.embedding() == null ? null : aiProperties.embedding().dimensions();
        if (dimensions == null || dimensions <= 0) {
            throw new IllegalStateException("ai.embedding.dimensions 未配置，无法初始化 Qdrant collection");
        }
        ensureKbChunk(dimensions);
        ensureAiMemory(dimensions);
    }

    /**
     * 确保知识分块 collection 存在：dense 1024 维 Cosine + BM25 稀疏向量（IDF）与三个 payload 索引。
     *
     * @param dimensions dense 向量维度
     */
    private void ensureKbChunk(int dimensions) {
        String collection = qdrantProperties.collection().kbChunk();
        if (!exists(collection)) {
            CreateCollection request = CreateCollection.newBuilder()
                    .setCollectionName(collection)
                    .setVectorsConfig(VectorsConfig.newBuilder()
                            .setParamsMap(VectorParamsMap.newBuilder()
                                    .putMap(DENSE_VECTOR, VectorParams.newBuilder()
                                            .setSize(dimensions)
                                            .setDistance(Distance.Cosine)
                                            .build())
                                    .build())
                            .build())
                    .setSparseVectorsConfig(SparseVectorConfig.newBuilder()
                            .putMap(BM25_VECTOR, SparseVectorParams.newBuilder()
                                    .setModifier(Modifier.Idf)
                                    .build())
                            .build())
                    .build();
            await(qdrantClient.createCollectionAsync(request, timeout()), "创建知识分块 collection");
            log.info("Qdrant 已创建 collection，name={}，dimensions={}", collection, dimensions);
        } else {
            validateDimensions(collection, dimensions);
        }
        ensureIntegerIndex(collection, "tenant_id");
        ensureIntegerIndex(collection, "article_id");
        ensureIntegerIndex(collection, "is_active");
    }

    /**
     * 确保长期记忆 collection 存在：dense 1024 维 Cosine 与三个 payload 索引。
     *
     * @param dimensions dense 向量维度
     */
    private void ensureAiMemory(int dimensions) {
        String collection = qdrantProperties.collection().aiMemory();
        if (!exists(collection)) {
            CreateCollection request = CreateCollection.newBuilder()
                    .setCollectionName(collection)
                    .setVectorsConfig(VectorsConfig.newBuilder()
                            .setParamsMap(VectorParamsMap.newBuilder()
                                    .putMap(DENSE_VECTOR, VectorParams.newBuilder()
                                            .setSize(dimensions)
                                            .setDistance(Distance.Cosine)
                                            .build())
                                    .build())
                            .build())
                    .build();
            await(qdrantClient.createCollectionAsync(request, timeout()), "创建长期记忆 collection");
            log.info("Qdrant 已创建 collection，name={}，dimensions={}", collection, dimensions);
        } else {
            validateDimensions(collection, dimensions);
        }
        ensureIntegerIndex(collection, "tenant_id");
        ensureIntegerIndex(collection, "user_id");
        ensureIntegerIndex(collection, "created_at");
    }

    /**
     * 判断 collection 是否已存在。
     *
     * @param collection collection 名称
     * @return true 表示已存在
     */
    private boolean exists(String collection) {
        return Boolean.TRUE.equals(await(qdrantClient.collectionExistsAsync(collection, timeout()), "检查 collection"));
    }

    /**
     * 校验已存在 collection 的 dense 向量维度与配置一致，不一致直接失败。
     *
     * @param collection collection 名称
     * @param dimensions 期望维度
     * @throws IllegalStateException 维度不一致时抛出
     */
    private void validateDimensions(String collection, int dimensions) {
        CollectionInfo info = await(qdrantClient.getCollectionInfoAsync(collection, timeout()), "读取 collection 信息");
        VectorParams params = info.getConfig().getParams().getVectorsConfig().getParamsMap().getMapMap()
                .get(DENSE_VECTOR);
        if (params == null || params.getSize() != dimensions) {
            throw new IllegalStateException("Qdrant collection " + collection
                    + " 的 dense 维度与 ai.embedding.dimensions 不一致，请重建 collection");
        }
    }

    /**
     * 幂等创建整型 payload 索引，保证过滤条件走索引而不是全量扫描。
     *
     * @param collection collection 名称
     * @param field      字段名
     */
    private void ensureIntegerIndex(String collection, String field) {
        CreateFieldIndexCollection request = CreateFieldIndexCollection.newBuilder()
                .setCollectionName(collection)
                .setFieldName(field)
                .setFieldType(FieldType.FieldTypeInteger)
                .setWait(true)
                .build();
        await(qdrantClient.createPayloadIndexAsync(request, timeout()), "创建 payload 索引 " + field);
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
     * 等待异步调用结果并统一包装失败。
     *
     * @param future 异步结果
     * @param action 动作描述，用于日志
     * @param <T>    结果类型
     * @return 调用结果
     * @throws IllegalStateException 调用被中断或失败时抛出
     */
    private <T> T await(Future<T> future, String action) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Qdrant " + action + "被中断", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Qdrant " + action + "失败：" + (e.getCause() == null ? "" : e.getCause().getMessage()), e);
        }
    }
}
