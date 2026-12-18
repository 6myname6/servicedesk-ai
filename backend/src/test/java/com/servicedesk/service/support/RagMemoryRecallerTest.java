package com.servicedesk.service.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiEmbeddingResult;
import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.service.support.QdrantMemoryStore.MemoryWrite;
import com.servicedesk.support.TenantTestSupport;

/**
 * 长期记忆召回集成测试：跑真实 Qdrant，AI 网关用替身返回固定向量。
 *
 * <p>
 * 守住四件事：低于相似度阈值不召回、无记忆返回空列表、按租户与用户双重隔离、
 * 清空记忆后召回为 0；另覆盖向量存储异常时降级为空列表且不向上抛异常。
 * </p>
 */
@SpringBootTest
class RagMemoryRecallerTest extends TenantTestSupport {

    /** 当前租户下的用户 A。 */
    private static final long USER_A = 880701L;

    /** 当前租户下的用户 B。 */
    private static final long USER_B = 880702L;

    /** 另一个租户的 ID，用于验证跨租户隔离；Qdrant 不校验租户存在性。 */
    private static final long OTHER_TENANT = 990701L;

    /** 与 collection dense 向量维度一致。 */
    private static final int DIMENSIONS = 1024;

    /** 被测召回组件。 */
    @Autowired
    private RagMemoryRecaller ragMemoryRecaller;

    /** 真实长期记忆向量存储，用于造数与清理。 */
    @Autowired
    private QdrantMemoryStore qdrantMemoryStore;

    /** 真实 AI 配置。 */
    @Autowired
    private AiProperties aiProperties;

    /** AI 网关替身，embed 返回用例指定的固定向量。 */
    @MockitoBean
    private AiGateway aiGateway;

    /**
     * 清理用例写入的 Qdrant 记忆条目，Qdrant 不参与用例事务回滚。
     */
    @AfterEach
    void cleanUp() {
        qdrantMemoryStore.clearByUser(testTenant().getId(), USER_A);
        qdrantMemoryStore.clearByUser(testTenant().getId(), USER_B);
        qdrantMemoryStore.clearByUser(OTHER_TENANT, USER_A);
    }

    /**
     * 相似度高于阈值时召回；正交向量相似度为 0 低于阈值时不召回。
     */
    @Test
    @DisplayName("阈值：高于阈值召回，低于阈值不召回")
    void shouldRecallOnlyWhenScoreAboveThreshold() {
        qdrantMemoryStore.save(memory(testTenant().getId(), USER_A, "空压机异响：先检查轴承间隙", uniformVector(0.1F)));
        stubEmbedding("空压机异响怎么排查", uniformVector(0.1F));

        List<String> matched = ragMemoryRecaller.recall(USER_A, "空压机异响怎么排查");
        stubEmbedding("无关问题", orthogonalVector());
        List<String> filtered = ragMemoryRecaller.recall(USER_A, "无关问题");

        assertThat(matched).containsExactly("空压机异响：先检查轴承间隙");
        assertThat(filtered).isEmpty();
    }

    /**
     * 没有任何记忆时返回空列表，不抛异常。
     */
    @Test
    @DisplayName("空记忆：返回空列表")
    void shouldReturnEmptyWhenNoMemory() {
        stubEmbedding("空压机异响怎么排查", uniformVector(0.1F));

        assertThat(ragMemoryRecaller.recall(USER_A, "空压机异响怎么排查")).isEmpty();
    }

    /**
     * 租户与用户双重隔离：换用户或换租户都召回不到。
     */
    @Test
    @DisplayName("隔离：换用户或换租户都召回不到记忆")
    void shouldIsolateByTenantAndUser() {
        Long tenantId = testTenant().getId();
        qdrantMemoryStore.save(memory(tenantId, USER_A, "用户 A 的专属记忆", uniformVector(0.1F)));
        qdrantMemoryStore.save(memory(tenantId, USER_B, "用户 B 的专属记忆", uniformVector(0.1F)));
        qdrantMemoryStore.save(memory(OTHER_TENANT, USER_A, "其他租户的记忆", uniformVector(0.1F)));
        stubEmbedding("记忆查询", uniformVector(0.1F));

        assertThat(ragMemoryRecaller.recall(USER_A, "记忆查询")).containsExactly("用户 A 的专属记忆");
        assertThat(ragMemoryRecaller.recall(USER_B, "记忆查询")).containsExactly("用户 B 的专属记忆");
    }

    /**
     * 清空当前用户记忆后召回为 0，不影响同租户其他用户。
     */
    @Test
    @DisplayName("清空记忆：当前用户召回为 0，其他用户不受影响")
    void shouldReturnEmptyAfterClearCurrentUserMemory() {
        Long tenantId = testTenant().getId();
        qdrantMemoryStore.save(memory(tenantId, USER_A, "用户 A 的记忆", uniformVector(0.1F)));
        qdrantMemoryStore.save(memory(tenantId, USER_B, "用户 B 的记忆", uniformVector(0.1F)));
        stubEmbedding("记忆查询", uniformVector(0.1F));

        qdrantMemoryStore.clearByUser(tenantId, USER_A);

        assertThat(ragMemoryRecaller.recall(USER_A, "记忆查询")).isEmpty();
        assertThat(ragMemoryRecaller.recall(USER_B, "记忆查询")).containsExactly("用户 B 的记忆");
    }

    /**
     * 向量存储异常时降级为空列表，不向上抛异常。
     */
    @Test
    @DisplayName("降级：向量存储异常返回空列表")
    void shouldDegradeToEmptyWhenStoreFails() {
        AiGateway gateway = mock(AiGateway.class);
        QdrantMemoryStore failingStore = mock(QdrantMemoryStore.class);
        when(gateway.embed(any(AiCallContext.class), any())).thenReturn(
                new AiEmbeddingResult(List.of(uniformVector(0.1F)), "text-embedding-v4", 10, 50L, "trace"));
        when(failingStore.search(anyLong(), anyLong(), any(), anyInt(), anyDouble()))
                .thenThrow(new BusinessException(503, "向量服务暂时不可用，请稍后重试"));
        RagMemoryRecaller recaller = new RagMemoryRecaller(gateway, failingStore, aiProperties);

        assertThat(recaller.recall(USER_A, "空压机异响怎么排查")).isEmpty();
    }

    /**
     * 为 AI 网关替身打桩：指定问题文本返回固定向量。
     *
     * @param question 问题文本
     * @param vector   返回的 1024 维向量
     */
    private void stubEmbedding(String question, float[] vector) {
        when(aiGateway.embed(any(AiCallContext.class), eq(List.of(question))))
                .thenReturn(new AiEmbeddingResult(List.of(vector), "text-embedding-v4", 10, 50L, "trace"));
    }

    /**
     * 构造一条待写入记忆。
     *
     * @param tenantId 租户 ID
     * @param userId   用户 ID
     * @param content  记忆内容
     * @param vector   1024 维向量
     * @return 待写入记忆
     */
    private MemoryWrite memory(long tenantId, long userId, String content, float[] vector) {
        return new MemoryWrite(tenantId, userId, "conv-test", 1L, content, vector, 1_700_000_100L);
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
     * 生成与 {@link #uniformVector(float)} 正交的向量。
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
