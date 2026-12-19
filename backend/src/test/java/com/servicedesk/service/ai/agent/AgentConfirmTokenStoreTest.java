package com.servicedesk.service.ai.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.service.ai.agent.AgentConfirmTokenStore.ConfirmTokenRecord;

/**
 * 确认令牌存储集成测试：走真实 Redis 验证签发、TTL、原子消费、并发唯一成功与参数摘要校验；
 * 另用替身验证 Redis 不可用时 fail-closed 503。
 */
@SpringBootTest
class AgentConfirmTokenStoreTest {

    /** 用例租户 ID。 */
    private static final long TENANT_ID = 9103L;

    /** 主用例用户 ID。 */
    private static final long USER_ID = 8401L;

    /** 其他用户 ID，用于验证他人使用令牌。 */
    private static final long OTHER_USER_ID = 8402L;

    /** 业务时钟无关的固定运行 ID。 */
    private static final long RUN_ID = 7101L;

    /** 被测令牌存储。 */
    @Autowired
    private AgentConfirmTokenStore agentConfirmTokenStore;

    /** Redis 模板，用于核对令牌键、TTL 与清理用例数据。 */
    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    /** 真实 AI 配置，用于构造 Redis 异常场景的被测对象。 */
    @Autowired
    private AiProperties aiProperties;

    /** JSON 解析器，用于核对与篡改令牌内容。 */
    @Autowired
    private ObjectMapper objectMapper;

    /** 本用例签发过的令牌，结束后清理。 */
    private final List<String> issuedTokens = new ArrayList<>();

    /**
     * 写入租户与用户上下文。
     */
    @BeforeEach
    void setUp() {
        TenantContext.set(TENANT_ID, "TENANT", "t1");
        UserContext.set(new LoginUser(USER_ID, "agent_confirm_ut", "测试用户", "ENGINEER", null));
    }

    /**
     * 清理用例令牌键、幂等占位键与上下文。
     */
    @AfterEach
    void tearDown() {
        for (String token : issuedTokens) {
            stringRedisTemplate.delete("agent:confirm:" + token);
        }
        Set<String> doneKeys = stringRedisTemplate.keys("agent:confirm:done:" + TENANT_ID + ":*");
        if (doneKeys != null && !doneKeys.isEmpty()) {
            stringRedisTemplate.delete(doneKeys);
        }
        issuedTokens.clear();
        UserContext.clear();
        TenantContext.clear();
    }

    /**
     * 签发：令牌以 cf_ 开头，写入记录与 5 分钟 TTL，get 可还原完整字段。
     */
    @Test
    @DisplayName("签发与读取：cf_ 前缀、TTL 5 分钟、记录字段完整")
    void shouldIssueAndGetRecord() {
        ObjectNode args = objectMapper.createObjectNode();
        args.put("customerId", 501);
        args.put("title", "空压机异响");

        String token = issue(args);

        assertThat(token).startsWith("cf_");
        String key = "agent:confirm:" + token;
        Long ttl = stringRedisTemplate.getExpire(key, TimeUnit.SECONDS);
        assertThat(ttl).isNotNull().isBetween(240L, 300L);
        ConfirmTokenRecord record = agentConfirmTokenStore.get(token);
        assertThat(record).isNotNull();
        assertThat(record.runId()).isEqualTo(RUN_ID);
        assertThat(record.userId()).isEqualTo(USER_ID);
        assertThat(record.tenantId()).isEqualTo(TENANT_ID);
        assertThat(record.toolName()).isEqualTo("create_ticket");
        assertThat(record.argsHash()).hasSize(64);
        assertThat(record.args().get("title").asText()).isEqualTo("空压机异响");
    }

    /**
     * 消费：第一次拿到记录并删除键，第二次返回 null，不能重复使用。
     */
    @Test
    @DisplayName("一次性消费：首次成功、二次为空且键被删除")
    void shouldConsumeOnlyOnce() {
        String token = issue(defaultArgs());

        ConfirmTokenRecord first = agentConfirmTokenStore.consume(token);
        assertThat(first).isNotNull();
        assertThat(agentConfirmTokenStore.consume(token)).isNull();
        assertThat(stringRedisTemplate.hasKey("agent:confirm:" + token)).isFalse();
    }

    /**
     * 取消：删除令牌后 get 与 consume 都拿不到记录。
     */
    @Test
    @DisplayName("取消：令牌立即失效")
    void shouldCancelToken() {
        String token = issue(defaultArgs());

        agentConfirmTokenStore.cancel(token);

        assertThat(agentConfirmTokenStore.get(token)).isNull();
        assertThat(agentConfirmTokenStore.consume(token)).isNull();
    }

    /**
     * 并发消费：两个线程同时消费同一令牌，只有一个能拿到记录。
     *
     * @throws Exception 并发执行异常
     */
    @Test
    @DisplayName("并发消费：同一令牌只成功一次")
    void shouldAllowOnlyOneConcurrentConsume() throws Exception {
        String token = issue(defaultArgs());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<ConfirmTokenRecord> first = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return agentConfirmTokenStore.consume(token);
            });
            Future<ConfirmTokenRecord> second = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return agentConfirmTokenStore.consume(token);
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<ConfirmTokenRecord> records = new ArrayList<>();
            Collections.addAll(records, first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
            assertThat(records.stream().filter(java.util.Objects::nonNull).count()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 校验消费：首次成功；再次使用与过期（键被删除）都返回 409 可读提示。
     */
    @Test
    @DisplayName("校验消费：重复使用与过期均返回 409")
    void shouldRejectUsedOrExpiredTokenWith409() {
        String token = issue(defaultArgs());
        ConfirmTokenRecord record = agentConfirmTokenStore.consumeForConfirm(token, RUN_ID, USER_ID, TENANT_ID);
        assertThat(record).isNotNull();

        assertThatThrownBy(
                () -> agentConfirmTokenStore.consumeForConfirm(token, RUN_ID, USER_ID, TENANT_ID))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("失效或已使用")
                .extracting("code")
                .isEqualTo(409);

        String expiredToken = issue(defaultArgs());
        stringRedisTemplate.delete("agent:confirm:" + expiredToken);
        assertThatThrownBy(
                () -> agentConfirmTokenStore.consumeForConfirm(expiredToken, RUN_ID, USER_ID, TENANT_ID))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("失效或已使用")
                .extracting("code")
                .isEqualTo(409);
    }

    /**
     * 他人使用：用户不一致时统一返回 404「运行不存在」。
     */
    @Test
    @DisplayName("他人令牌：返回 404 运行不存在")
    void shouldRejectOtherUsersTokenWith404() {
        String token = issue(defaultArgs());
        UserContext.set(new LoginUser(OTHER_USER_ID, "agent_confirm_other", "其他用户", "ENGINEER", null));

        assertThatThrownBy(
                () -> agentConfirmTokenStore.consumeForConfirm(token, RUN_ID, OTHER_USER_ID, TENANT_ID))
                .isInstanceOf(BusinessException.class)
                .hasMessage("运行不存在")
                .extracting("code")
                .isEqualTo(404);
    }

    /**
     * 参数篡改：Redis 中 argsHash 与 args 不一致时返回 409。
     *
     * @throws Exception JSON 处理异常
     */
    @Test
    @DisplayName("参数篡改：摘要不一致返回 409")
    void shouldRejectTamperedArgsWith409() throws Exception {
        String token = issue(defaultArgs());
        ConfirmTokenRecord record = agentConfirmTokenStore.get(token);
        ConfirmTokenRecord tampered = new ConfirmTokenRecord(record.runId(), record.userId(), record.tenantId(),
                record.toolName(), "tampered-hash", record.args());
        stringRedisTemplate.opsForValue().set("agent:confirm:" + token,
                objectMapper.writeValueAsString(tampered), Duration.ofMinutes(5));

        assertThatThrownBy(
                () -> agentConfirmTokenStore.consumeForConfirm(token, RUN_ID, USER_ID, TENANT_ID))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("篡改")
                .extracting("code")
                .isEqualTo(409);
    }

    /**
     * 字段顺序无关：同一入参以不同键顺序签发与校验仍能通过摘要校验。
     *
     * @throws Exception JSON 处理异常
     */
    @Test
    @DisplayName("摘要规范化：字段顺序不同不影响校验")
    void shouldHashArgsIndependentlyOfFieldOrder() throws Exception {
        ObjectNode args = objectMapper.createObjectNode();
        args.put("title", "空压机异响");
        args.put("customerId", 501);
        String token = issue(args);
        ConfirmTokenRecord record = agentConfirmTokenStore.get(token);
        ConfirmTokenRecord reordered = new ConfirmTokenRecord(record.runId(), record.userId(), record.tenantId(),
                record.toolName(), record.argsHash(), objectMapper.readTree("{\"customerId\":501,\"title\":\"空压机异响\"}"));
        stringRedisTemplate.opsForValue().set("agent:confirm:" + token,
                objectMapper.writeValueAsString(reordered), Duration.ofMinutes(5));

        assertThat(agentConfirmTokenStore.consumeForConfirm(token, RUN_ID, USER_ID, TENANT_ID)).isNotNull();
    }

    /**
     * 同参数幂等占位：首次成功，第二次失败，并带 5 分钟 TTL。
     */
    @Test
    @DisplayName("幂等占位：同参数首次成功、第二次失败")
    void shouldMarkExecutedOncePerArgs() {
        String argsHash = "a".repeat(64);

        assertThat(agentConfirmTokenStore.tryMarkExecuted(TENANT_ID, USER_ID, "create_ticket", argsHash)).isTrue();
        assertThat(agentConfirmTokenStore.tryMarkExecuted(TENANT_ID, USER_ID, "create_ticket", argsHash)).isFalse();
        String key = "agent:confirm:done:" + TENANT_ID + ":" + USER_ID + ":create_ticket:" + argsHash;
        Long ttl = stringRedisTemplate.getExpire(key, TimeUnit.SECONDS);
        assertThat(ttl).isNotNull().isBetween(240L, 300L);
        assertThat(agentConfirmTokenStore.tryMarkExecuted(TENANT_ID, USER_ID, "create_ticket", "b".repeat(64)))
                .isTrue();
    }

    /**
     * Redis 不可用：所有入口 fail-closed 返回 503。
     */
    @Test
    @DisplayName("Redis 不可用：fail-closed 503")
    void shouldFailClosedWith503WhenRedisUnavailable() {
        StringRedisTemplate brokenTemplate = mock(StringRedisTemplate.class);
        when(brokenTemplate.opsForValue()).thenThrow(new RedisConnectionFailureException("redis down"));
        when(brokenTemplate.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                anyList())).thenThrow(new RedisConnectionFailureException("redis down"));
        when(brokenTemplate.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                anyList(), any())).thenThrow(new RedisConnectionFailureException("redis down"));
        when(brokenTemplate.delete(anyString())).thenThrow(new RedisConnectionFailureException("redis down"));
        AgentConfirmTokenStore brokenStore = new AgentConfirmTokenStore(brokenTemplate, objectMapper, aiProperties);

        assertThatThrownBy(() -> brokenStore.issue(RUN_ID, "create_ticket", defaultArgs()))
                .isInstanceOf(BusinessException.class)
                .hasMessage("AI 服务繁忙，请稍后重试")
                .extracting("code")
                .isEqualTo(503);
        assertThatThrownBy(() -> brokenStore.get("cf_test"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("AI 服务繁忙，请稍后重试")
                .extracting("code")
                .isEqualTo(503);
        assertThatThrownBy(() -> brokenStore.consume("cf_test"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("AI 服务繁忙，请稍后重试")
                .extracting("code")
                .isEqualTo(503);
        assertThatThrownBy(() -> brokenStore.cancel("cf_test"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("AI 服务繁忙，请稍后重试")
                .extracting("code")
                .isEqualTo(503);
    }

    /**
     * 签发令牌并登记清理。
     *
     * @param args 工具入参
     * @return 令牌
     */
    private String issue(ObjectNode args) {
        String token = agentConfirmTokenStore.issue(RUN_ID, "create_ticket", args);
        issuedTokens.add(token);
        return token;
    }

    /**
     * 构造默认建单入参。
     *
     * @return 入参对象
     */
    private ObjectNode defaultArgs() {
        ObjectNode args = objectMapper.createObjectNode();
        args.put("customerId", 501);
        args.put("title", "空压机异响");
        return args;
    }
}
