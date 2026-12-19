package com.servicedesk.service.ai.agent;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Agent 单用户并发闸门：同一用户同一时刻只允许存在一次进行中的运行。
 *
 * <p>
 * 属于 AI 编排层的判定组件。只负责 Redis 锁的抢占与释放，不创建运行记录、不判断业务结果；
 * 调用方抢占失败时应拒绝本次请求并提示稍后再试，且不落任何运行档案。
 * </p>
 *
 * <p>
 * IO 与依赖：每次 {@link #tryAcquire()} 与 {@link #release(String)} 各一次 Redis 调用，
 * 依赖 {@link StringRedisTemplate} 与 {@link AiProperties#agent()} 的墙钟配置；
 * 租户与用户 ID 只取当前线程的 {@link TenantContext} 与 {@link UserContext}。
 * 禁止依赖任何业务 Service。
 * </p>
 *
 * <p>
 * 两条硬约束：
 * </p>
 * <ul>
 * <li>键格式 {@code agent:run:lock:{tenantId}:{userId}}，TTL 为整次墙钟 + 10 秒缓冲；
 * 锁值保存本次持有的随机令牌，释放时用 Lua 比较后删除，避免误删其他请求重新持有的锁；</li>
 * <li>Redis 不可用时按 fail-closed 抛 503「AI 服务繁忙，请稍后重试」，绝不静默放行；
 * 释放失败只记 warn，由 TTL 自然过期兜底，不覆盖主流程异常。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentConcurrencyGuard {

    /** 单用户并发锁键前缀，完整格式 {@code agent:run:lock:{tenantId}:{userId}} */
    private static final String LOCK_KEY_PREFIX = "agent:run:lock:";

    /** 锁 TTL 在整次墙钟之上的缓冲秒数，覆盖收尾写库与网络抖动 */
    private static final long LOCK_TTL_BUFFER_SECONDS = 10L;

    /**
     * 比较后删除脚本：仅当锁值等于本次持有令牌时才删除。
     *
     * <p>
     * 必须原子执行：若拆成 GET 再 DEL，两步之间锁可能因过期被其他请求重新获取，
     * 旧请求的释放就会误删新持有者的锁，并发闸门形同虚设。
     * </p>
     */
    private static final RedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    /** Redis 模板，用于 SETNX 与比较删除 */
    private final StringRedisTemplate stringRedisTemplate;

    /** AI 配置，提供整次墙钟时长以计算锁 TTL */
    private final AiProperties aiProperties;

    /**
     * 尝试抢占当前租户当前用户的运行锁。
     *
     * <p>
     * 使用 {@code SET NX EX} 原子抢占；返回的令牌必须在 {@code finally} 中传回
     * {@link #release(String)} 释放。抢不到表示同一用户已有进行中的运行。
     * </p>
     *
     * @return 抢占成功时返回本次持有的随机令牌；已被占用时返回 null
     * @throws BusinessException 未登录 401；Redis 不可用时 fail-closed 抛 503「AI 服务繁忙，请稍后重试」
     */
    public String tryAcquire() {
        Long tenantId = TenantContext.getRequiredId();
        Long userId = UserContext.getUserId();
        String token = UUID.randomUUID().toString();
        Duration ttl = aiProperties.agent().wallClock().plusSeconds(LOCK_TTL_BUFFER_SECONDS);
        try {
            Boolean acquired = stringRedisTemplate.opsForValue()
                    .setIfAbsent(lockKey(tenantId, userId), token, ttl);
            return Boolean.TRUE.equals(acquired) ? token : null;
        } catch (RuntimeException e) {
            log.error("Agent并发锁获取失败，Redis不可用，tenantId={}，userId={}", tenantId, userId, e);
            throw new BusinessException(503, "AI 服务繁忙，请稍后重试");
        }
    }

    /**
     * 释放本次持有的运行锁。
     *
     * <p>
     * 比较锁值等于 {@code token} 才删除；令牌为空或上下文缺失时跳过并记录 warn。
     * 依赖当前线程的租户与用户上下文，必须在清理上下文之前调用。
     * Redis 异常只记 warn，锁会由 TTL 自然过期，不向上抛异常。
     * </p>
     *
     * @param token {@link #tryAcquire()} 返回的持有令牌
     */
    public void release(String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        Long tenantId = TenantContext.get();
        LoginUser operator = UserContext.get();
        if (tenantId == null || operator == null) {
            log.warn("Agent并发锁释放跳过：租户或用户上下文缺失");
            return;
        }
        try {
            stringRedisTemplate.execute(RELEASE_SCRIPT, List.of(lockKey(tenantId, operator.id())), token);
        } catch (RuntimeException e) {
            log.warn("Agent并发锁释放失败，等待TTL自然过期，tenantId={}，userId={}", tenantId, operator.id(), e);
        }
    }

    /**
     * 拼接单用户并发锁键。
     *
     * @param tenantId 租户 ID
     * @param userId   用户 ID
     * @return Redis 键 {@code agent:run:lock:{tenantId}:{userId}}
     */
    private String lockKey(Long tenantId, Long userId) {
        return LOCK_KEY_PREFIX + tenantId + ":" + userId;
    }
}
