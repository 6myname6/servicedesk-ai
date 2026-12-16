package com.servicedesk.service.support;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 知识库问答会话存储（接口 7.3）。
 *
 * <p>
 * 属于 service.support 的复用组件：只负责「按用户读写最近 10 轮问答」，
 * 不判问题合法性、不拼提示词、不调用模型。
 * </p>
 *
 * <p>
 * key 里带租户与 userId：越权拿到的 conversationId 在本租户、本用户命名空间下根本不存在，
 * 因此「查不到」与「不属于本人」落成同一个 404，不泄露会话是否存在。
 * </p>
 *
 * <p>
 * Redis 是会话的唯一存储，不做 MySQL 落库：会话只活 30 分钟，建表反而要额外维护清理任务。
 * Redis 不可用时读失败降级为单轮问答、写失败只记 warn，都不阻断本次回答。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagConversationStore {

    /** key 前缀，与其他 Redis 命名空间隔离 */
    private static final String KEY_PREFIX = "ai:rag:conv:";

    /** 单会话保留轮数，与开发文档 7.5 一致 */
    private static final int MAX_ROUNDS = 10;

    /** 会话有效期，每轮问答续期 */
    private static final Duration CONVERSATION_TTL = Duration.ofMinutes(30);

    /** 一轮问答的格式前缀，仅用于取回上一轮问题 */
    private static final String QUESTION_PREFIX = "Q: ";

    /** 答案分隔符，与 {@link #QUESTION_PREFIX} 共同构成不可歧义的轮次格式 */
    private static final String ANSWER_SEPARATOR = "\nA: ";

    /** 会话不存在或已过期的统一提示，越权同样返回这句 */
    private static final String CONVERSATION_MISSING = "会话不存在或已过期";

    /** Redis 字符串模板，只存文本 */
    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 读取会话最近 10 轮问答。
     *
     * <p>
     * 先用 {@code hasKey} 判存在：{@code range} 对不存在的 key 返回空列表，
     * 不判存在就无法把「会话过期」和「会话为空」区分开。
     * </p>
     *
     * @param userId         登录用户 ID
     * @param conversationId 会话 ID
     * @return 按时间正序的轮次文本；Redis 不可用时为空列表
     * @throws BusinessException 会话不存在、已过期或不属于本人时抛出 404
     */
    public List<String> requireRounds(Long userId, String conversationId) {
        String key = buildKey(userId, conversationId);
        try {
            if (!Boolean.TRUE.equals(stringRedisTemplate.hasKey(key))) {
                throw new BusinessException(404, CONVERSATION_MISSING);
            }
            List<String> rounds = stringRedisTemplate.opsForList().range(key, 0, -1);
            return rounds == null ? List.of() : rounds;
        } catch (BusinessException e) {
            // 必须原样上抛：否则会被下面的降级 catch 吞成「无历史 + 200」，越权测试会失真
            throw e;
        } catch (Exception e) {
            log.warn("问答会话读取失败，本次按单轮问答处理，conversationId={}", conversationId, e);
            return List.of();
        }
    }

    /**
     * 生成新会话 ID。
     *
     * @return UUID 字符串
     */
    public String generateConversationId() {
        return UUID.randomUUID().toString();
    }

    /**
     * 追加一轮问答并把有效期续到 30 分钟。
     *
     * <p>
     * 先 {@code rightPush} 再 {@code trim}，最后 {@code expire}：
     * 轮次顺序追加，超过 10 轮丢最早的一轮，与「保留最近 10 轮」口径一一对应；
     * 续期放最后，避免写入失败留下一个空的活 key。
     * </p>
     *
     * @param userId         登录用户 ID
     * @param conversationId 会话 ID
     * @param question       本轮问题
     * @param answer         本轮答案
     */
    public void appendRound(Long userId, String conversationId, String question, String answer) {
        String key = buildKey(userId, conversationId);
        String round = QUESTION_PREFIX + question + ANSWER_SEPARATOR + answer;
        try {
            stringRedisTemplate.opsForList().rightPush(key, round);
            stringRedisTemplate.opsForList().trim(key, -MAX_ROUNDS, -1);
            stringRedisTemplate.expire(key, CONVERSATION_TTL);
        } catch (Exception e) {
            // 会话写不进去只影响下一轮是否带得上文，本轮答案照常返回，因此不向上抛
            log.warn("问答会话写入失败，本轮答案照常返回，conversationId={}", conversationId, e);
        }
    }

    /**
     * 从最近一轮里提取用户问题，用于拼检索语句。
     *
     * <p>
     * 轮次格式由本类独占写入（{@code Q: ...\nA: ...}），因此可以安全地按固定前缀截取；
     * 这里解析的是我们自己的存储格式，不是模型输出。
     * </p>
     *
     * @param rounds 历史轮次，按时间正序
     * @return 上一轮问题；无历史时返回空串
     */
    public String extractLastQuestion(List<String> rounds) {
        if (rounds.isEmpty()) {
            return "";
        }
        String last = rounds.get(rounds.size() - 1);
        int end = last.indexOf(ANSWER_SEPARATOR);
        String question = end < 0 ? last : last.substring(0, end);
        return question.startsWith(QUESTION_PREFIX)
                ? question.substring(QUESTION_PREFIX.length())
                : question;
    }

    /**
     * 拼 Redis key：{@code ai:rag:conv:{tenantId}:{userId}:{conversationId}}。
     *
     * @param userId         登录用户 ID
     * @param conversationId 会话 ID
     * @return 完整 key
     */
    private String buildKey(Long userId, String conversationId) {
        return KEY_PREFIX + TenantContext.getRequiredId() + ':' + userId + ':' + conversationId;
    }
}
