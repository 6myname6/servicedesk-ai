package com.servicedesk.service.ai.agent;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Agent 日 token 配额闸门：按「租户 + 用户 + 自然日」统计模型 token 消耗。
 *
 * <p>
 * 属于 AI 编排层的判定组件。只负责 Redis 日计数的读取与累加，不创建运行记录、不关心模型结果；
 * 调用方在受理运行前调用 {@link #checkQuota()}，运行结束后调用 {@link #addTokens(int)} 记账。
 * </p>
 *
 * <p>
 * IO 与依赖：键格式 {@code agent:quota:{tenantId}:{userId}:{yyyyMMdd}}，日期由注入的
 * {@link Clock} 按 {@code Asia/Shanghai} 取当天，禁止无参 {@code LocalDate.now()}；
 * 依赖 {@link StringRedisTemplate}、{@link AiProperties#agent()} 的日配额配置与 {@link Clock}。
 * 租户与用户 ID 只取当前线程上下文，禁止依赖业务 Service。
 * </p>
 *
 * <p>
 * 两条口径：
 * </p>
 * <ul>
 * <li>入口校验 fail-closed：Redis 不可用时抛 503「AI 服务繁忙，请稍后重试」，不创建运行记录；
 * 当日累计已达到配额时抛 429「今日 AI 额度已用完，请明天再试或联系管理员」；</li>
 * <li>运行结束记账是旁路：累加失败只记 error 日志，不回滚已完成结果；下次入口校验在
 * Redis 恢复前仍会 fail-closed，不会因记账丢失放过新运行。TTL 固定到次日零点后 1 天。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentQuotaGuard {

    /** 日配额键前缀，完整格式 {@code agent:quota:{tenantId}:{userId}:{yyyyMMdd}} */
    private static final String QUOTA_KEY_PREFIX = "agent:quota:";

    /** 日期后缀格式，按业务时区取自然日 */
    private static final DateTimeFormatter DAY_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** 键过期时间在次日零点之后额外保留的天数，避免跨天临界时刻计数提前丢失 */
    private static final long TTL_EXTRA_DAYS = 1L;

    /**
     * 累加 token 并在键首次创建时设置 TTL 的 Lua 脚本。
     *
     * <p>
     * 用 EXISTS 判断是否首次创建，避免每次累加都续期；累加与设过期在一次脚本内原子完成，
     * 防止中途失败产生永不过期的配额键。
     * </p>
     */
    private static final RedisScript<Long> ADD_TOKENS_SCRIPT = new DefaultRedisScript<>(
            "local exists = redis.call('exists', KEYS[1])\n"
                    + "local count = redis.call('incrby', KEYS[1], ARGV[1])\n"
                    + "if exists == 0 then redis.call('expire', KEYS[1], ARGV[2]) end\n"
                    + "return count",
            Long.class);

    /** Redis 模板，用于读取与累加日计数 */
    private final StringRedisTemplate stringRedisTemplate;

    /** AI 配置，提供日 token 配额上限 */
    private final AiProperties aiProperties;

    /** 业务时钟，用于确定自然日与 TTL，测试可注入固定时钟 */
    private final Clock clock;

    /**
     * 校验当前用户当日 token 消耗是否仍在配额内。
     *
     * <p>
     * 只读不续期；键不存在按 0 计，脏数据按 0 处理并记 warn。
     * </p>
     *
     * @throws BusinessException 未登录 401；Redis 不可用时 fail-closed 抛 503「AI 服务繁忙，请稍后重试」；
     *                            当日累计达到配额时抛 429「今日 AI 额度已用完，请明天再试或联系管理员」
     */
    public void checkQuota() {
        Long tenantId = TenantContext.getRequiredId();
        Long userId = UserContext.getUserId();
        String key = quotaKey(tenantId, userId);
        long usedTokens;
        try {
            usedTokens = readUsedTokens(key);
        } catch (RuntimeException e) {
            log.error("Agent日配额读取失败，Redis不可用，tenantId={}，userId={}", tenantId, userId, e);
            throw new BusinessException(503, "AI 服务繁忙，请稍后重试");
        }
        int dailyLimit = aiProperties.agent().dailyTokenLimit();
        if (usedTokens >= dailyLimit) {
            log.warn("Agent日配额已用完，tenantId={}，userId={}，usedTokens={}，dailyLimit={}",
                    tenantId, userId, usedTokens, dailyLimit);
            throw new BusinessException(429, "今日 AI 额度已用完，请明天再试或联系管理员");
        }
    }

    /**
     * 累加当前用户当日消耗的 token 数。
     *
     * <p>
     * 非正数直接忽略；TTL 只在键首次创建时设置为「次日零点后 1 天」。
     * Redis 异常只记 error 日志，不向上抛，避免已完成运行因记账失败被误报为失败。
     * </p>
     *
     * @param tokens 本次运行累计消耗的 token 数
     */
    public void addTokens(int tokens) {
        if (tokens <= 0) {
            return;
        }
        Long tenantId = TenantContext.getRequiredId();
        Long userId = UserContext.getUserId();
        String key = quotaKey(tenantId, userId);
        long ttlSeconds = secondsUntilExpire();
        try {
            stringRedisTemplate.execute(ADD_TOKENS_SCRIPT, List.of(key),
                    String.valueOf(tokens), String.valueOf(ttlSeconds));
        } catch (RuntimeException e) {
            log.error("Agent日配额累加失败，tenantId={}，userId={}，tokens={}", tenantId, userId, tokens, e);
        }
    }

    /**
     * 读取当日已消耗 token 数，键不存在或脏数据按 0 处理。
     *
     * @param key 日配额键
     * @return 已消耗 token 数
     */
    private long readUsedTokens(String key) {
        String value = stringRedisTemplate.opsForValue().get(key);
        if (value == null) {
            return 0L;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            log.warn("Agent日配额计数为脏数据，按0处理，key={}", key);
            return 0L;
        }
    }

    /**
     * 拼接日配额键，日期按注入时钟的业务时区取当天。
     *
     * @param tenantId 租户 ID
     * @param userId   用户 ID
     * @return Redis 键 {@code agent:quota:{tenantId}:{userId}:{yyyyMMdd}}
     */
    private String quotaKey(Long tenantId, Long userId) {
        return QUOTA_KEY_PREFIX + tenantId + ":" + userId + ":" + LocalDate.now(clock).format(DAY_FORMATTER);
    }

    /**
     * 计算日配额键的 TTL：当前时刻到次日零点后 1 天的秒数。
     *
     * @return TTL 秒数，至少为 1
     */
    private long secondsUntilExpire() {
        ZonedDateTime now = ZonedDateTime.now(clock);
        ZonedDateTime expireAt = now.toLocalDate().plusDays(1 + TTL_EXTRA_DAYS)
                .atStartOfDay(now.getZone());
        return Math.max(1L, Duration.between(now, expireAt).getSeconds());
    }
}
