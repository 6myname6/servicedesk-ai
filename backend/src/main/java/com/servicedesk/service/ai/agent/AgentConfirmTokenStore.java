package com.servicedesk.service.ai.agent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Agent 写操作确认令牌存储：负责确认令牌的签发、读取、一次性原子消费与取消。
 *
 * <p>
 * 属于 AI 编排层的令牌组件。令牌以 {@code cf_} 为前缀，Redis 中保存 JSON
 * {@code {runId, userId, tenantId, toolName, argsHash, args}}，TTL 取
 * {@code ai.agent.confirm-ttl}（默认 5 分钟）；绑定发起人与入参摘要，防止他人使用或参数被篡改。
 * </p>
 *
 * <p>
 * 两条硬约束：
 * </p>
 * <ul>
 * <li>消费必须用 Lua 脚本在 Redis 端完成 {@code GET + DEL}，保证同一令牌被并发提交时只有一个请求
 * 能拿到记录，其余一律拒绝；</li>
 * <li>Redis 不可用时 fail-closed 抛 503「AI 服务繁忙，请稍后重试」，绝不静默放行或放行写操作。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentConfirmTokenStore {

    /** 令牌键前缀，完整格式 {@code agent:confirm:{token}}；键内不含用户，便于区分过期与越权 */
    private static final String KEY_PREFIX = "agent:confirm:";

    /** 令牌前缀，与接口文档样例 {@code cf_9f2c1a7b} 一致 */
    private static final String TOKEN_PREFIX = "cf_";

    /** 同参数幂等占位键前缀，完整格式 {@code agent:confirm:done:{tenantId}:{userId}:{toolName}:{argsHash}} */
    private static final String EXECUTED_KEY_PREFIX = "agent:confirm:done:";

    /** 原子读取并删除令牌的 Lua 脚本：GET 与 DEL 必须在 Redis 端一次完成 */
    private static final RedisScript<String> CONSUME_SCRIPT = new DefaultRedisScript<>(
            "local value = redis.call('get', KEYS[1])\n"
                    + "if value then redis.call('del', KEYS[1]) end\n"
                    + "return value",
            String.class);

    /** Redis 模板，用于令牌读写与原子消费 */
    private final StringRedisTemplate stringRedisTemplate;

    /** JSON 解析器，用于序列化令牌记录与参数摘要 */
    private final ObjectMapper objectMapper;

    /** AI 配置，提供确认令牌有效期 */
    private final AiProperties aiProperties;

    /**
     * 确认令牌内容：服务端签发的写操作待确认快照。
     *
     * @param runId    所属运行 ID
     * @param userId   发起人 ID
     * @param tenantId 所属租户 ID
     * @param toolName 写工具名
     * @param argsHash 归一化入参的 SHA-256 摘要
     * @param args     归一化后的入参 JSON，已丢弃模型传入的身份字段
     */
    public record ConfirmTokenRecord(Long runId, Long userId, Long tenantId, String toolName, String argsHash,
            JsonNode args) {
    }

    /**
     * 签发一次性确认令牌。
     *
     * <p>
     * 租户与用户只取当前线程上下文，不信任调用方或模型参数；入参先深拷贝并按键名排序计算
     * SHA-256 摘要，再与记录一起写入 Redis，TTL 取配置的确认令牌有效期。
     * </p>
     *
     * @param runId    所属运行 ID，不能为空
     * @param toolName 写工具名，不能为空
     * @param arguments 归一化后的入参 JSON，可为 null（按空对象处理）
     * @return 以 {@code cf_} 开头的确认令牌
     * @throws BusinessException 租户或用户上下文缺失时抛出 401/500；Redis 不可用时 fail-closed 抛 503
     */
    public String issue(Long runId, String toolName, JsonNode arguments) {
        Objects.requireNonNull(runId, "运行 ID 不能为空");
        Objects.requireNonNull(toolName, "工具名不能为空");
        Long tenantId = TenantContext.getRequiredId();
        Long userId = UserContext.getUserId();
        JsonNode argsNode = arguments == null || arguments.isNull() ? objectMapper.createObjectNode()
                : arguments.deepCopy();
        ConfirmTokenRecord record = new ConfirmTokenRecord(runId, userId, tenantId, toolName, hashArgs(argsNode),
                argsNode);
        String token = TOKEN_PREFIX + UUID.randomUUID().toString().replace("-", "");
        String value;
        try {
            value = objectMapper.writeValueAsString(record);
        } catch (JsonProcessingException e) {
            log.error("Agent确认令牌序列化失败，runId={}，toolName={}", runId, toolName, e);
            throw new BusinessException(500, "确认令牌签发失败，请稍后重试");
        }
        Duration ttl = aiProperties.agent().confirmTtl();
        try {
            stringRedisTemplate.opsForValue().set(tokenKey(token), value, ttl);
        } catch (RuntimeException e) {
            log.error("Agent确认令牌写入失败，Redis不可用，runId={}，toolName={}", runId, toolName, e);
            throw serviceUnavailable();
        }
        return token;
    }

    /**
     * 读取确认令牌记录，不删除。
     *
     * @param token 确认令牌，可为 null 或空白
     * @return 令牌记录；不存在、已过期或 JSON 损坏时返回 null
     * @throws BusinessException Redis 不可用时 fail-closed 抛 503
     */
    public ConfirmTokenRecord get(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        String value;
        try {
            value = stringRedisTemplate.opsForValue().get(tokenKey(token));
        } catch (RuntimeException e) {
            log.error("Agent确认令牌读取失败，Redis不可用", e);
            throw serviceUnavailable();
        }
        return parseRecord(token, value);
    }

    /**
     * 原子消费确认令牌：读取并删除记录，同一令牌并发提交时只成功一次。
     *
     * @param token 确认令牌，可为 null 或空白
     * @return 令牌记录；不存在、已被使用或 JSON 损坏时返回 null
     * @throws BusinessException Redis 不可用时 fail-closed 抛 503
     */
    public ConfirmTokenRecord consume(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        String value;
        try {
            value = stringRedisTemplate.execute(CONSUME_SCRIPT, List.of(tokenKey(token)));
        } catch (RuntimeException e) {
            log.error("Agent确认令牌消费失败，Redis不可用", e);
            throw serviceUnavailable();
        }
        return parseRecord(token, value);
    }

    /**
     * 取消确认令牌：直接删除 Redis 键，重复删除不报错。
     *
     * @param token 确认令牌，可为 null 或空白（直接忽略）
     * @throws BusinessException Redis 不可用时 fail-closed 抛 503
     */
    public void cancel(String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        try {
            stringRedisTemplate.delete(tokenKey(token));
        } catch (RuntimeException e) {
            log.error("Agent确认令牌取消失败，Redis不可用", e);
            throw serviceUnavailable();
        }
    }

    /**
     * 消费确认令牌并校验绑定关系。
     *
     * <p>
     * 判定顺序固定：令牌不存在或已使用返回 409；令牌归属的租户或用户与当前操作者不一致返回
     * 404「运行不存在」，不泄露存在性；令牌所属运行与请求 runId 不一致、或入参与摘要不一致
     * 返回 409。校验不通过时令牌已被消费，避免被反复试探。
     * </p>
     *
     * @param token    确认令牌
     * @param runId    请求中的运行 ID
     * @param userId   当前登录用户 ID
     * @param tenantId 当前租户 ID
     * @return 校验通过的令牌记录
     * @throws BusinessException 409 凭证失效/不匹配/被篡改；404 他人令牌；503 Redis 不可用
     */
    public ConfirmTokenRecord consumeForConfirm(String token, Long runId, Long userId, Long tenantId) {
        ConfirmTokenRecord record = consume(token);
        if (record == null) {
            throw new BusinessException(409, "确认凭证已失效或已使用，请重新发起");
        }
        if (!Objects.equals(record.tenantId(), tenantId) || !Objects.equals(record.userId(), userId)) {
            throw new BusinessException(404, "运行不存在");
        }
        if (!Objects.equals(record.runId(), runId)) {
            throw new BusinessException(409, "确认凭证与当前操作不匹配，请重新发起");
        }
        if (!Objects.equals(record.argsHash(), hashArgs(record.args()))) {
            throw new BusinessException(409, "确认内容已被篡改，请重新发起");
        }
        return record;
    }

    /**
     * 占位标记「租户 + 用户 + 工具 + 参数摘要」已执行过，防止同参数新凭证重复写库。
     *
     * <p>
     * 使用 {@code SET NX} 原子抢占，TTL 与确认令牌有效期一致（默认 5 分钟）：
     * 既覆盖用户重复发起与刷新重试窗口，又不至于永久阻止用户后续合法创建同参数工单。
     * 失败后不删除占位，宁可拒绝同参数重试也不冒重复写入风险。
     * </p>
     *
     * @param tenantId 租户 ID
     * @param userId   用户 ID
     * @param toolName 工具名
     * @param argsHash 参数 SHA-256 摘要
     * @return true 表示首次占位成功；false 表示同参数操作已执行过
     * @throws BusinessException Redis 不可用时 fail-closed 抛 503
     */
    public boolean tryMarkExecuted(Long tenantId, Long userId, String toolName, String argsHash) {
        String key = EXECUTED_KEY_PREFIX + tenantId + ":" + userId + ":" + toolName + ":" + argsHash;
        try {
            Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(key, "1",
                    aiProperties.agent().confirmTtl());
            return Boolean.TRUE.equals(acquired);
        } catch (RuntimeException e) {
            log.error("Agent同参数幂等占位失败，Redis不可用，tenantId={}，userId={}，toolName={}", tenantId, userId,
                    toolName, e);
            throw serviceUnavailable();
        }
    }

    /**
     * 拼接令牌键。
     *
     * @param token 令牌
     * @return Redis 键 {@code agent:confirm:{token}}
     */
    private String tokenKey(String token) {
        return KEY_PREFIX + token;
    }

    /**
     * 反序列化令牌记录；非法 JSON 记 warn 并按无效令牌返回 null，避免脏数据把接口拖成 500。
     *
     * @param token 令牌，仅用于日志定位
     * @param value Redis 中的 JSON 文本，可为 null
     * @return 令牌记录；文本为空或解析失败时返回 null
     */
    private ConfirmTokenRecord parseRecord(String token, String value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.readValue(value, ConfirmTokenRecord.class);
        } catch (JsonProcessingException e) {
            log.warn("Agent确认令牌内容非法，按失效处理，tokenPrefix={}", token == null ? "" : token.substring(0,
                    Math.min(token.length(), 8)), e);
            return null;
        }
    }

    /**
     * 计算入参摘要：按键名递归排序后序列化，再做 SHA-256 十六进制编码。
     *
     * <p>
     * 必须先规范化字段顺序，否则同一入参仅因 JSON 字段顺序不同就会得到不同摘要，误判为被篡改。
     * </p>
     *
     * @param arguments 入参 JSON，不能为 null
     * @return 64 位小写十六进制摘要
     */
    private String hashArgs(JsonNode arguments) {
        String canonical = canonicalJson(arguments);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("当前运行环境缺少 SHA-256 算法", e);
        }
    }

    /**
     * 把 JSON 节点序列化为键名有序的规范文本。
     *
     * @param node JSON 节点，不能为 null
     * @return 规范文本：对象按键名升序，数组保持原顺序
     */
    private String canonicalJson(JsonNode node) {
        if (node == null || node.isNull()) {
            return "null";
        }
        if (node.isObject()) {
            List<String> fieldNames = new ArrayList<>();
            node.fieldNames().forEachRemaining(fieldNames::add);
            Collections.sort(fieldNames);
            StringBuilder builder = new StringBuilder("{");
            for (int i = 0; i < fieldNames.size(); i++) {
                if (i > 0) {
                    builder.append(',');
                }
                String fieldName = fieldNames.get(i);
                builder.append(JsonNodeFactory.instance.textNode(fieldName).toString()).append(':')
                        .append(canonicalJson(node.get(fieldName)));
            }
            return builder.append('}').toString();
        }
        if (node.isArray()) {
            StringBuilder builder = new StringBuilder("[");
            for (int i = 0; i < node.size(); i++) {
                if (i > 0) {
                    builder.append(',');
                }
                builder.append(canonicalJson(node.get(i)));
            }
            return builder.append(']').toString();
        }
        return node.toString();
    }

    /**
     * 构造 Redis 不可用时的统一业务异常。
     *
     * @return 503 业务异常
     */
    private BusinessException serviceUnavailable() {
        return new BusinessException(503, "AI 服务繁忙，请稍后重试");
    }
}
