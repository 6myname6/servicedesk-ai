package com.servicedesk.service.ai.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;

/**
 * Agent 并发闸门集成测试：走真实 Redis，验证抢占、释放令牌校验与 TTL；
 * 另用替身验证 Redis 不可用时 fail-closed 503。
 */
@SpringBootTest
class AgentConcurrencyGuardTest {

    /** 用例租户 ID。 */
    private static final long TENANT_ID = 9101L;

    /** 用例用户 ID。 */
    private static final long USER_ID = 8201L;

    /** 并发锁键，与实现约定逐字一致。 */
    private static final String LOCK_KEY = "agent:run:lock:" + TENANT_ID + ":" + USER_ID;

    /** 被测并发闸门。 */
    @Autowired
    private AgentConcurrencyGuard agentConcurrencyGuard;

    /** Redis 模板，用于核对锁值与 TTL 以及清理用例数据。 */
    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    /** 真实 AI 配置，用于构造替身场景下的被测对象。 */
    @Autowired
    private AiProperties aiProperties;

    /**
     * 写入租户与用户上下文，并清空可能残留的锁键。
     */
    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT_ID, "TENANT", "t1");
        UserContext.set(new LoginUser(USER_ID, "agent_ut", "测试用户", "ENGINEER", null));
        stringRedisTemplate.delete(LOCK_KEY);
    }

    /**
     * 删除用例锁键并清理上下文。
     */
    @AfterEach
    void tearDown() {
        stringRedisTemplate.delete(LOCK_KEY);
        UserContext.clear();
        TenantContext.clear();
    }

    /**
     * 抢占成功返回令牌并写入带 TTL 的锁；同一用户再次抢占返回 null。
     */
    @Test
    @DisplayName("抢占：首次成功并带 70 秒 TTL，重复抢占返回 null")
    void shouldAcquireOnceAndRejectSecondAttempt() {
        String token = agentConcurrencyGuard.tryAcquire();

        assertThat(token).isNotBlank();
        assertThat(stringRedisTemplate.opsForValue().get(LOCK_KEY)).isEqualTo(token);
        Long ttl = stringRedisTemplate.getExpire(LOCK_KEY, TimeUnit.SECONDS);
        assertThat(ttl).isNotNull().isBetween(60L, 70L);
        assertThat(agentConcurrencyGuard.tryAcquire()).isNull();
    }

    /**
     * 释放时校验令牌：错误令牌不能删除锁，正确令牌释放后可重新抢占。
     */
    @Test
    @DisplayName("释放：错误令牌不误删，正确令牌释放后可重新抢占")
    void shouldReleaseOnlyWithOwnToken() {
        String token = agentConcurrencyGuard.tryAcquire();

        agentConcurrencyGuard.release("other-token");
        assertThat(stringRedisTemplate.hasKey(LOCK_KEY)).isTrue();

        agentConcurrencyGuard.release(token);
        assertThat(stringRedisTemplate.hasKey(LOCK_KEY)).isFalse();
        assertThat(agentConcurrencyGuard.tryAcquire()).isNotBlank();
    }

    /**
     * 不同用户的锁互相独立，一个用户的锁不影响另一个用户抢占。
     */
    @Test
    @DisplayName("隔离：不同用户互不影响")
    void shouldIsolateLockByUser() {
        assertThat(agentConcurrencyGuard.tryAcquire()).isNotBlank();

        UserContext.set(new LoginUser(8202L, "agent_ut2", "测试用户2", "ENGINEER", null));
        try {
            assertThat(agentConcurrencyGuard.tryAcquire()).isNotBlank();
        } finally {
            stringRedisTemplate.delete("agent:run:lock:" + TENANT_ID + ":8202");
        }
    }

    /**
     * Redis 不可用时必须 fail-closed 返回 503，不静默放行。
     */
    @Test
    @DisplayName("Redis 不可用：fail-closed 返回 503")
    void shouldFailClosedWith503WhenRedisUnavailable() {
        StringRedisTemplate brokenTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOperations = mock(ValueOperations.class);
        when(brokenTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RedisConnectionFailureException("redis down"));
        AgentConcurrencyGuard brokenGuard = new AgentConcurrencyGuard(brokenTemplate, aiProperties);

        assertThatThrownBy(brokenGuard::tryAcquire)
                .isInstanceOf(BusinessException.class)
                .hasMessage("AI 服务繁忙，请稍后重试")
                .extracting("code")
                .isEqualTo(503);
    }
}
