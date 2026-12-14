package com.servicedesk.security;

import java.util.List;
import java.util.concurrent.TimeUnit;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 有效登录指纹存储，为无状态 JWT 补上「同一账号同一时刻只保留一处登录」的服务端开关。
 *
 * <p>
 * 属于鉴权基础设施层。JWT 签发后在有效期内自证有效，服务端无法从 token 本身判断它
 * 是否已被后续登录顶掉，因此登录成功时把当前 token 的 SHA-256 指纹写入 Redis，
 * 鉴权时逐次比对；指纹不一致说明该 token 已被顶替。
 * </p>
 *
 * <p>
 * 只存指纹不存原文：Redis 数据一旦泄露，指纹无法直接当作 token 使用。
 * TTL 与 token 有效期一致，到期后 key 由 Redis 自然回收，不需要定时清理。
 * 校验时只读不续期，标签页持续活跃也不会延长登录态。
 * </p>
 *
 * <p>
 * 本类不做异常降级：Redis 不可用时异常向上抛出，由调用方按 fail-closed 处理，
 * 避免这里悄悄放行导致同一账号出现两处登录。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ActiveLoginStore {

    /** 有效登录指纹键前缀，与黑名单、停用标记同属 auth 命名空间但用途不同。 */
    private static final String ACTIVE_LOGIN_KEY_PREFIX = "auth:active:";

    /**
     * 登出解绑脚本：只有 Redis 中存储的指纹与待解绑指纹一致时才删除。
     *
     * <p>
     * 必须原子执行：若拆成 GET 再 DEL 两步，两步之间可能插入一次新登录的覆盖写入，
     * 旧标签页的登出就会误删刚生效的新登录态，把新端一起踢下线。
     * </p>
     */
    private static final RedisScript<Long> UNBIND_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    /** Redis 模板。 */
    private final StringRedisTemplate stringRedisTemplate;

    /** JWT 配置，提供与 token 一致的有效期。 */
    private final JwtProperties jwtProperties;

    /**
     * 绑定当前有效登录，登录成功签发 token 后调用；同账号重复登录直接覆盖旧指纹。
     *
     * @param userId 用户 ID
     * @param token  本次签发的 JWT
     */
    public void bind(Long userId, String token) {
        stringRedisTemplate.opsForValue().set(
                key(userId), fingerprint(token), jwtProperties.expireSeconds(), TimeUnit.SECONDS);
    }

    /**
     * 判断 token 是否为该账号当前唯一有效的登录态。
     *
     * <p>
     * key 不存在同样返回 false：登录态已过期、已登出或已被顶替，都应按失效处理。
     * </p>
     *
     * @param userId 用户 ID
     * @param token  本次请求携带的 JWT
     * @return true 表示该 token 未被其他登录顶掉
     */
    public boolean matches(Long userId, String token) {
        String active = stringRedisTemplate.opsForValue().get(key(userId));
        return active != null && active.equals(fingerprint(token));
    }

    /**
     * 解绑当前登录，登出时调用；仅当 Redis 中的指纹与当前 token 一致才删除。
     *
     * @param userId 用户 ID
     * @param token  当前请求携带的 JWT
     */
    public void unbind(Long userId, String token) {
        stringRedisTemplate.execute(UNBIND_SCRIPT, List.of(key(userId)), fingerprint(token));
    }

    /**
     * 拼接账号维度的 Redis 键。
     *
     * @param userId 用户 ID
     * @return Redis 键
     */
    private String key(Long userId) {
        return ACTIVE_LOGIN_KEY_PREFIX + userId;
    }

    /**
     * 计算 token 指纹，复用黑名单的哈希算法，避免两处实现产生不同结果。
     *
     * @param token JWT 原文
     * @return SHA-256 十六进制字符串
     */
    private String fingerprint(String token) {
        return TokenBlackList.sha256Hex(token);
    }
}
