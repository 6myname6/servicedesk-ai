package com.servicedesk.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.servicedesk.service.support.QdrantMemoryStore;
import com.servicedesk.service.support.QdrantMemoryStore.MemoryHit;
import com.servicedesk.service.support.QdrantMemoryStore.MemoryWrite;

/**
 * 长期记忆向量存储集成测试：跑真实 Qdrant，不使用内存替身。
 *
 * <p>
 * 守住四件事：写入后按相似度阈值召回、租户与用户双重隔离、清空只影响当前用户、
 * 超出单用户上限时按 {@code created_at} 淘汰最旧条目。
 * </p>
 */
@SpringBootTest
class QdrantMemoryStoreTest {

    /** 租户 A 的 ID。 */
    private static final long TENANT_A = 990501L;

    /** 租户 B 的 ID。 */
    private static final long TENANT_B = 990502L;

    /** 用户 A 的 ID。 */
    private static final long USER_A = 990511L;

    /** 用户 B 的 ID。 */
    private static final long USER_B = 990512L;

    /** 与 collection dense 向量维度一致。 */
    private static final int DIMENSIONS = 1024;

    /** 被测存储。 */
    @Autowired
    private QdrantMemoryStore qdrantMemoryStore;

    /**
     * 清理用例写入的四个「租户 + 用户」组合，Qdrant 不参与用例事务回滚。
     */
    @AfterEach
    void cleanUp() {
        qdrantMemoryStore.clearByUser(TENANT_A, USER_A);
        qdrantMemoryStore.clearByUser(TENANT_A, USER_B);
        qdrantMemoryStore.clearByUser(TENANT_B, USER_A);
        qdrantMemoryStore.clearByUser(TENANT_B, USER_B);
    }

    /**
     * 写入后可召回；查询向量正交时余弦相似度为 0，低于阈值不返回。
     */
    @Test
    @DisplayName("写入与召回：按相似度阈值过滤")
    void shouldSaveAndSearchWithThreshold() {
        qdrantMemoryStore.save(memory(TENANT_A, USER_A, "空压机异响：先检查轴承间隙", 1_700_000_100L, uniformVector(0.1F)));

        List<MemoryHit> hits = qdrantMemoryStore.search(TENANT_A, USER_A, uniformVector(0.1F), 3, 0.6);
        List<MemoryHit> filtered = qdrantMemoryStore.search(TENANT_A, USER_A, orthogonalVector(), 3, 0.6);

        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).content()).isEqualTo("空压机异响：先检查轴承间隙");
        assertThat(hits.get(0).score()).isGreaterThan(0.99);
        assertThat(filtered).isEmpty();
    }

    /**
     * 记忆按租户与用户双重隔离：换租户或换用户都召回不到。
     */
    @Test
    @DisplayName("隔离：租户或用户不同都召回不到记忆")
    void shouldIsolateByTenantAndUser() {
        qdrantMemoryStore.save(memory(TENANT_A, USER_A, "用户 A 的专属记忆", 1_700_000_100L, uniformVector(0.1F)));

        assertThat(qdrantMemoryStore.search(TENANT_A, USER_A, uniformVector(0.1F), 3, 0.6)).hasSize(1);
        assertThat(qdrantMemoryStore.search(TENANT_B, USER_A, uniformVector(0.1F), 3, 0.6)).isEmpty();
        assertThat(qdrantMemoryStore.search(TENANT_A, USER_B, uniformVector(0.1F), 3, 0.6)).isEmpty();
    }

    /**
     * 清空只删除当前用户的记忆，不影响同租户其他用户。
     */
    @Test
    @DisplayName("清空：只删除当前用户的记忆")
    void shouldClearOnlyCurrentUser() {
        qdrantMemoryStore.save(memory(TENANT_A, USER_A, "用户 A 的记忆", 1_700_000_100L, uniformVector(0.1F)));
        qdrantMemoryStore.save(memory(TENANT_A, USER_B, "用户 B 的记忆", 1_700_000_100L, uniformVector(0.1F)));

        qdrantMemoryStore.clearByUser(TENANT_A, USER_A);

        assertThat(qdrantMemoryStore.countByUser(TENANT_A, USER_A)).isZero();
        assertThat(qdrantMemoryStore.countByUser(TENANT_A, USER_B)).isEqualTo(1);
    }

    /**
     * 超出单用户上限时按 created_at 淘汰最旧条目。
     */
    @Test
    @DisplayName("淘汰：超出上限时删除最旧的记忆")
    void shouldEvictOldestWhenExceedLimit() {
        qdrantMemoryStore.save(memory(TENANT_A, USER_A, "old", 1_000L, uniformVector(0.1F)));
        qdrantMemoryStore.save(memory(TENANT_A, USER_A, "mid", 2_000L, uniformVector(0.1F)));
        qdrantMemoryStore.save(memory(TENANT_A, USER_A, "new", 3_000L, uniformVector(0.1F)));

        qdrantMemoryStore.evictOldest(TENANT_A, USER_A, 2);

        List<MemoryHit> hits = qdrantMemoryStore.search(TENANT_A, USER_A, uniformVector(0.1F), 10, 0.6);
        assertThat(qdrantMemoryStore.countByUser(TENANT_A, USER_A)).isEqualTo(2);
        assertThat(hits).extracting(MemoryHit::content).containsExactlyInAnyOrder("mid", "new");
    }

    /**
     * 构造一条待写入记忆。
     *
     * @param tenantId  所属租户 ID
     * @param userId    所属用户 ID
     * @param content   记忆摘要
     * @param createdAt 创建时间（Unix 秒）
     * @param dense     1024 维 dense 向量
     * @return 待写入记忆
     */
    private MemoryWrite memory(long tenantId, long userId, String content, long createdAt, float[] dense) {
        return new MemoryWrite(tenantId, userId, "conv-test", 1L, content, dense, createdAt);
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
