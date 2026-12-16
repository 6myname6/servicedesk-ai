package com.servicedesk.service.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;

/**
 * 问答会话存储的集成测试，走真实 Redis（本地 db0）。
 *
 * <p>
 * 不启动 Spring 上下文，手工建连接，避免应用内的定时任务干扰。
 * 会话 ID 用随机 UUID，结束后按 key 逐个删除，不依赖实例 flush。
 * </p>
 */
class RagConversationStoreTest {

    /** 会话 key 前缀，与实现约定一致 */
    private static final String KEY_PREFIX = "ai:rag:conv:";

    /** 用例租户 ID，会话 key 必须带租户段 */
    private static final Long TENANT_ID = 1L;

    /** 会话有效期秒数 */
    private static final long TTL_SECONDS = 30L * 60;

    /** 本用例独占的 Redis 连接 */
    private LettuceConnectionFactory connectionFactory;

    /** 与生产同款的字符串模板 */
    private StringRedisTemplate redis;

    /** 被测会话存储 */
    private RagConversationStore store;

    /** 当前用例的会话 ID，每个用例独立，避免互相污染 */
    private String conversationId;

    /** 当前用例的登录用户 ID */
    private static final Long USER_ID = 9001L;

    /**
     * 连接本地 Redis 并组装被测对象。
     */
    @BeforeEach
    void setUp() {
        connectionFactory = new LettuceConnectionFactory("127.0.0.1", 6379);
        connectionFactory.setDatabase(0);
        connectionFactory.setPassword(System.getenv().getOrDefault("REDIS_PASSWORD", "123456"));
        connectionFactory.afterPropertiesSet();
        redis = new StringRedisTemplate(connectionFactory);
        redis.afterPropertiesSet();
        store = new RagConversationStore(redis);
        conversationId = UUID.randomUUID().toString();
        TenantContext.set(TENANT_ID, "TENANT", "t1");
    }

    /**
     * 删除本次用例写入的键并释放连接。
     */
    @AfterEach
    void tearDown() {
        redis.delete(KEY_PREFIX + TENANT_ID + ':' + USER_ID + ':' + conversationId);
        redis.delete(KEY_PREFIX + TENANT_ID + ':' + 9002L + ':' + conversationId);
        TenantContext.clear();
        connectionFactory.destroy();
    }

    /**
     * 会话不存在：统一 404，与越权不可区分。
     */
    @Test
    @DisplayName("会话：未写入的 conversationId 返回 404")
    void shouldRejectUnknownConversation() {
        assertThatThrownBy(() -> store.requireRounds(USER_ID, conversationId))
                .isInstanceOf(BusinessException.class)
                .hasMessage("会话不存在或已过期");
    }

    /**
     * 写入一轮后可读回原文，TTL 为 30 分钟。
     */
    @Test
    @DisplayName("会话：追加一轮后可读回且 TTL 为 30 分钟")
    void shouldReadBackAppendedRound() {
        store.appendRound(USER_ID, conversationId, "P1 的响应时限？", "30 分钟内首次响应。");

        List<String> rounds = store.requireRounds(USER_ID, conversationId);
        assertThat(rounds).containsExactly("Q: P1 的响应时限？\nA: 30 分钟内首次响应。");
        Long ttl = redis.getExpire(KEY_PREFIX + TENANT_ID + ':' + USER_ID + ':' + conversationId);
        assertThat(ttl).isNotNull().isPositive().isLessThanOrEqualTo(TTL_SECONDS);
    }

    /**
     * 同一 conversationId 换租户查不到：租户段隔离，统一 404。
     */
    @Test
    @DisplayName("会话：同一 conversationId 其他租户不可见")
    void shouldIsolateConversationByTenant() {
        store.appendRound(USER_ID, conversationId, "问题", "答案");
        TenantContext.set(2L, "TENANT", "t2");

        assertThatThrownBy(() -> store.requireRounds(USER_ID, conversationId))
                .isInstanceOf(BusinessException.class)
                .hasMessage("会话不存在或已过期");
    }

    /**
     * 超过 10 轮只保留最近 10 轮，最早的一轮被丢弃。
     */
    @Test
    @DisplayName("会话：超过 10 轮只保留最近 10 轮")
    void shouldKeepLatestTenRounds() {
        for (int i = 1; i <= 12; i++) {
            store.appendRound(USER_ID, conversationId, "问题" + i, "答案" + i);
        }

        List<String> rounds = store.requireRounds(USER_ID, conversationId);
        assertThat(rounds).hasSize(10);
        assertThat(rounds.get(0)).startsWith("Q: 问题3");
        assertThat(store.extractLastQuestion(rounds)).isEqualTo("问题12");
    }

    /**
     * 上一轮问题取最后一条的 {@code Q: } 段，无历史时返回空串。
     */
    @Test
    @DisplayName("会话：提取上一轮问题，无历史返回空串")
    void shouldExtractLastQuestion() {
        assertThat(store.extractLastQuestion(List.of())).isEmpty();
        assertThat(store.extractLastQuestion(List.of("Q: 第一问\nA: 第一答", "Q: 第二问\nA: 第二答")))
                .isEqualTo("第二问");
    }

    /**
     * 同一个 conversationId 换个用户查不到：越权与不存在统一 404。
     */
    @Test
    @DisplayName("会话：同一 conversationId 其他用户不可见")
    void shouldIsolateConversationByUser() {
        store.appendRound(USER_ID, conversationId, "问题", "答案");

        assertThatThrownBy(() -> store.requireRounds(9002L, conversationId))
                .isInstanceOf(BusinessException.class)
                .hasMessage("会话不存在或已过期");
    }
}
