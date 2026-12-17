package com.servicedesk.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import io.qdrant.client.grpc.Collections.CreateCollection;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.Modifier;
import io.qdrant.client.grpc.Collections.SparseVectorParams;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Collections.VectorsConfig;

/**
 * Qdrant collection 初始化器集成测试：跑真实 Qdrant，验证幂等创建与维度校验。
 *
 * <p>
 * 守住三件事：重复初始化不报错、两个 collection 的 dense 维度与 payload 索引正确创建、
 * 已存在 collection 的 dense 维度与配置不一致时启动失败。
 * </p>
 */
@SpringBootTest
class QdrantCollectionInitializerTest {

    /** 初始化器。 */
    @Autowired
    private QdrantCollectionInitializer initializer;

    /** Qdrant 客户端，用于直接查询 collection 信息。 */
    @Autowired
    private QdrantClient qdrantClient;

    /** Qdrant 配置，提供真实 collection 名称与超时。 */
    @Autowired
    private QdrantProperties qdrantProperties;

    /** AI 配置，提供期望的 embedding 维度。 */
    @Autowired
    private AiProperties aiProperties;

    /**
     * 重复调用 initialize 保持幂等，两个 collection 的向量配置与 payload 索引齐全。
     *
     * @throws Exception Qdrant 调用异常
     */
    @Test
    @DisplayName("初始化：幂等创建两个 collection、稀疏向量与 payload 索引")
    void shouldInitializeIdempotently() throws Exception {
        initializer.initialize();
        initializer.initialize();

        String kbChunk = qdrantProperties.collection().kbChunk();
        String aiMemory = qdrantProperties.collection().aiMemory();
        assertThat(qdrantClient.collectionExistsAsync(kbChunk).get()).isTrue();
        assertThat(qdrantClient.collectionExistsAsync(aiMemory).get()).isTrue();

        CollectionInfo kbInfo = qdrantClient.getCollectionInfoAsync(kbChunk).get();
        VectorParams dense = kbInfo.getConfig().getParams().getVectorsConfig().getParamsMap().getMapMap()
                .get("dense");
        assertThat(dense).isNotNull();
        assertThat(dense.getSize()).isEqualTo(aiProperties.embedding().dimensions().longValue());
        assertThat(dense.getDistance()).isEqualTo(Distance.Cosine);
        Map<String, SparseVectorParams> sparseMap = kbInfo.getConfig().getParams().getSparseVectorsConfig()
                .getMapMap();
        assertThat(sparseMap).containsKey("bm25");
        assertThat(sparseMap.get("bm25").getModifier()).isEqualTo(Modifier.Idf);
        assertThat(kbInfo.getPayloadSchemaMap()).containsKeys("tenant_id", "article_id", "is_active");

        CollectionInfo memoryInfo = qdrantClient.getCollectionInfoAsync(aiMemory).get();
        VectorParams memoryDense = memoryInfo.getConfig().getParams().getVectorsConfig().getParamsMap().getMapMap()
                .get("dense");
        assertThat(memoryDense).isNotNull();
        assertThat(memoryDense.getSize()).isEqualTo(aiProperties.embedding().dimensions().longValue());
        assertThat(memoryInfo.getPayloadSchemaMap()).containsKeys("tenant_id", "user_id", "created_at");
    }

    /**
     * 已存在 collection 的 dense 维度与配置不一致时必须抛出异常让启动失败。
     *
     * @throws Exception Qdrant 调用异常
     */
    @Test
    @DisplayName("初始化：dense 维度不一致时抛出异常")
    void shouldFailWhenDimensionMismatch() throws Exception {
        String tempCollection = "kb_chunk_dim_mismatch_test";
        deleteCollectionIfExists(tempCollection);
        try {
            qdrantClient.createCollectionAsync(CreateCollection.newBuilder()
                    .setCollectionName(tempCollection)
                    .setVectorsConfig(VectorsConfig.newBuilder()
                            .setParams(VectorParams.newBuilder().setSize(8).setDistance(Distance.Cosine).build())
                            .build())
                    .build()).get();
            QdrantProperties mismatchProperties = new QdrantProperties(qdrantProperties.host(),
                    qdrantProperties.port(), qdrantProperties.apiKey(), qdrantProperties.timeout(),
                    new QdrantProperties.Collection(tempCollection, qdrantProperties.collection().aiMemory()));
            QdrantCollectionInitializer mismatchInitializer = new QdrantCollectionInitializer(qdrantClient,
                    mismatchProperties, aiProperties);

            assertThatThrownBy(mismatchInitializer::initialize).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("维度");
        } finally {
            deleteCollectionIfExists(tempCollection);
        }
    }

    /**
     * 临时 collection 存在时才删除，避免不存在时 Qdrant 抛异常掩盖用例断言。
     *
     * @param collection collection 名称
     * @throws Exception Qdrant 调用异常
     */
    private void deleteCollectionIfExists(String collection) throws Exception {
        if (Boolean.TRUE.equals(qdrantClient.collectionExistsAsync(collection).get())) {
            qdrantClient.deleteCollectionAsync(collection).get();
        }
    }
}
