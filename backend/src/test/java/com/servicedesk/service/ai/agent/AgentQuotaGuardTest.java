package com.servicedesk.service.ai.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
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
 * Agent 日配额闸门集成测试：走真实 Redis，验证累加、TTL、超额 429 与用户隔离；
 * 另用替身验证 Redis 不可用时 fail-closed 503 与脏数据口径。
 */
@SpringBootTest
class AgentQuotaGuardTest {

    /** 用例租户 ID。 */
    private static final long TENANT_ID = 9102L;

    /** 主用例用户 ID。 */
    private static final long USER_ID = 8301L;

    /** 隔离用例用户 ID。 */
    private static final long OTHER_USER_ID = 8302L;

    /** 日配额键日期格式，与实现约定一致。 */
    private static final DateTimeFormatter DAY_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** 被测日配额闸门。 */
    @Autowired
    private AgentQuotaGuard agentQuotaGuard;

    /** Redis 模板，用于核对计数、TTL 与清理用例数据。 */
    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    /** 真实 AI 配置，提供日配额上限。 */
    @Autowired
    private AiProperties aiProperties;

    /** 业务时钟，用于拼接与实现一致的日期键后缀。 */
    @Autowired
    private Clock clock;

    /**
     * 写入租户与用户上下文，并清理用例键。
     */
    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT_ID, "TENANT", "t1");
        UserContext.set(new LoginUser(USER_ID, "agent_ut", "测试用户", "ENGINEER", null));
        stringRedisTemplate.delete(quotaKey(USER_ID));
        stringRedisTemplate.delete(quotaKey(OTHER_USER_ID));
    }

    /**
     * 清理用例键与上下文。
     */
    @AfterEach
    void tearDown() {
        stringRedisTemplate.delete(quotaKey(USER_ID));
        stringRedisTemplate.delete(quotaKey(OTHER_USER_ID));
        UserContext.clear();
        TenantContext.clear();
    }

    /**
     * 未产生消耗时入口校验放行。
     */
    @Test
    @DisplayName("校验：当日无消耗时放行")
    void shouldPassWhenNoUsage() {
        assertThatCode(() -> agentQuotaGuard.checkQuota()).doesNotThrowAnyException();
    }

    /**
     * 累加 token：多次调用累计相加，键 TTL 落在次日零点后 1 天区间。
     */
    @Test
    @DisplayName("累加：多次 addTokens 累计，TTL 至次日零点后 1 天")
    void shouldAccumulateTokensWithTtl() {
        agentQuotaGuard.addTokens(1000);
        agentQuotaGuard.addTokens(500);

        assertThat(stringRedisTemplate.opsForValue().get(quotaKey(USER_ID))).isEqualTo("1500");
        Long ttl = stringRedisTemplate.getExpire(quotaKey(USER_ID), TimeUnit.SECONDS);
        assertThat(ttl).isNotNull().isBetween(86400L, 172800L);
    }

    /**
     * 达到日配额后入口校验抛 429，并给出可读提示。
     */
    @Test
    @DisplayName("超额：达到日配额抛 429")
    void shouldRejectWith429WhenQuotaExhausted() {
        agentQuotaGuard.addTokens(aiProperties.agent().dailyTokenLimit());

        assertThatThrownBy(() -> agentQuotaGuard.checkQuota())
                .isInstanceOf(BusinessException.class)
                .hasMessage("今日 AI 额度已用完，请明天再试或联系管理员")
                .extracting("code")
                .isEqualTo(429);
    }

    /**
     * 配额按用户隔离：一个用户用尽额度不影响另一个用户。
     */
    @Test
    @DisplayName("隔离：不同用户的日配额互不影响")
    void shouldIsolateQuotaByUser() {
        agentQuotaGuard.addTokens(aiProperties.agent().dailyTokenLimit());
        UserContext.set(new LoginUser(OTHER_USER_ID, "agent_ut2", "测试用户2", "ENGINEER", null));

        assertThatCode(() -> agentQuotaGuard.checkQuota()).doesNotThrowAnyException();
    }

    /**
     * 非数字脏数据按 0 处理，不把接口拖成 500。
     */
    @Test
    @DisplayName("脏数据：非数字计数按 0 处理并放行")
    void shouldTreatDirtyValueAsZero() {
        stringRedisTemplate.opsForValue().set(quotaKey(USER_ID), "not-a-number");

        assertThatCode(() -> agentQuotaGuard.checkQuota()).doesNotThrowAnyException();
    }

    /**
     * Redis 不可用时入口校验必须 fail-closed 返回 503。
     */
    @Test
    @DisplayName("Redis 不可用：fail-closed 返回 503")
    void shouldFailClosedWith503WhenRedisUnavailable() {
        StringRedisTemplate brokenTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOperations = mock(ValueOperations.class);
        when(brokenTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(anyString())).thenThrow(new RedisConnectionFailureException("redis down"));
        AgentQuotaGuard brokenGuard = new AgentQuotaGuard(brokenTemplate, aiProperties, clock);

        assertThatThrownBy(brokenGuard::checkQuota)
                .isInstanceOf(BusinessException.class)
                .hasMessage("AI 服务繁忙，请稍后重试")
                .extracting("code")
                .isEqualTo(503);
    }

    /**
     * 拼接与实现一致的日配额键，日期取注入时钟的业务时区当天。
     *
     * @param userId 用户 ID
     * @return Redis 键
     */
    private String quotaKey(long userId) {
        return "agent:quota:" + TENANT_ID + ":" + userId + ":"
                + LocalDate.now(clock).format(DAY_FORMATTER);
    }
}
