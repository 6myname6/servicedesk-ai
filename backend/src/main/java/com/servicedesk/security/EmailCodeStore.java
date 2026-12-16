package com.servicedesk.security;

import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import com.servicedesk.common.utils.RedisAtomicCounter;
import com.servicedesk.entity.enums.EmailCodeScene;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 邮箱验证码存储，负责验证码的写入、原子校验消费与发送冷却占位。
 *
 * <p>
 * 属于鉴权基础设施层，只做缓存读写，不查库、不发信、不判断业务规则。
 * 所有键都带场景、租户与邮箱：
 * </p>
 *
 * <ul>
 * <li>场景隔离：注册码与登录码各存一份，互相不能顶替；</li>
 * <li>租户隔离：同一邮箱在两个租户各有一个账号时互不覆盖、互不吃掉配额；</li>
 * <li>不落库：验证码 5 分钟即失效，没有持久化价值，也避免明文验证码进数据库备份。</li>
 * </ul>
 *
 * <p>
 * 校验与消费必须一次 Lua 完成。若拆成「先 GET 比对、再 DEL」，两个并发请求可能同时读到
 * 同一个验证码并都判定成功，违反「单次使用」；Lua 在 Redis 端原子执行，天然互斥。
 * </p>
 *
 * <p>
 * 本类不做异常降级：Redis 不可用时异常向上抛出，由业务层按 fail-closed 返回 503，
 * 避免「缓存挂了却放行」的安全缺口。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EmailCodeStore {

  /** 验证码键前缀，完整格式 {@code auth:emailCode:code:{scene}:{tenantId}:{email}}。 */
  private static final String CODE_KEY_PREFIX = "auth:emailCode:code:";

  /** 错误次数键前缀，与验证码同租户、同场景、同邮箱一一对应。 */
  private static final String FAIL_KEY_PREFIX = "auth:emailCode:fail:";

  /** 发送冷却键前缀，完整格式 {@code auth:emailCode:cooldown:{tenantId}:{email}}。 */
  private static final String COOLDOWN_KEY_PREFIX = "auth:emailCode:cooldown:";

  /** 小时配额键前缀，完整格式 {@code auth:emailCode:hour:{tenantId}:{email}:{yyyyMMddHH}}。 */
  private static final String HOUR_KEY_PREFIX = "auth:emailCode:hour:";

  /** 天配额键前缀，完整格式 {@code auth:emailCode:day:{tenantId}:{email}:{yyyyMMdd}}。 */
  private static final String DAY_KEY_PREFIX = "auth:emailCode:day:";

  /** 小时配额窗口长度（秒）。 */
  private static final long HOUR_WINDOW_SECONDS = 3600L;

  /** 小时键的日期格式，与业务时区一致。 */
  private static final DateTimeFormatter HOUR_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMddHH");

  /** 天键的日期格式，与业务时区一致。 */
  private static final DateTimeFormatter DAY_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd");

  /** 校验成功返回值。 */
  public static final int RESULT_OK = 1;

  /** 校验失败返回值：验证码存在但不匹配。 */
  public static final int RESULT_MISMATCH = 0;

  /** 校验失败返回值：验证码不存在（未发送、已过期、已使用或已作废）。 */
  public static final int RESULT_ABSENT = -1;

  /**
   * 校验并消费验证码的脚本。
   *
   * <p>
   * KEYS[1] 为验证码键、KEYS[2] 为错误次数键；ARGV[1] 为待校验验证码、
   * ARGV[2] 为错误次数窗口（秒）、ARGV[3] 为允许的最大错误次数。
   * 匹配成功时同时删除验证码与错误次数，保证单次使用；错误次数只在键首次创建时设置过期，
   * 构成固定窗口，避免持续输错把窗口无限续期。
   * </p>
   */
  private static final RedisScript<Long> VERIFY_SCRIPT = new DefaultRedisScript<>(
      "local code = redis.call('get', KEYS[1])\n"
          + "if not code then return -1 end\n"
          + "if code ~= ARGV[1] then\n"
          + "  local fails = redis.call('incr', KEYS[2])\n"
          + "  if fails == 1 then redis.call('expire', KEYS[2], tonumber(ARGV[2])) end\n"
          + "  if fails >= tonumber(ARGV[3]) then\n"
          + "    redis.call('del', KEYS[1])\n"
          + "    redis.call('del', KEYS[2])\n"
          + "  end\n"
          + "  return 0\n"
          + "end\n"
          + "redis.call('del', KEYS[1])\n"
          + "redis.call('del', KEYS[2])\n"
          + "return 1",
      Long.class);

  /**
   * 回退配额计数的脚本：值为空或已不大于 0 时不做任何事，避免出现负数计数。
   *
   * <p>
   * 投递失败需要把刚加上的配额还回去；若直接 {@code DECR}，并发回退可能把计数减成负数，
   * 之后要很久才能重新撞到上限，等于配额被悄悄放大。
   * </p>
   */
  private static final RedisScript<Long> DECREMENT_SCRIPT = new DefaultRedisScript<>(
      "local current = redis.call('get', KEYS[1])\n"
          + "if not current or tonumber(current) <= 0 then return 0 end\n"
          + "return redis.call('decr', KEYS[1])",
      Long.class);

  /** Redis 模板。 */
  private final StringRedisTemplate stringRedisTemplate;

  /** 验证码配置，提供有效期、冷却时间与最大错误次数。 */
  private final EmailCodeProperties emailCodeProperties;

  /** 原子计数器，提供「自增 + 首次设置 TTL」原语，用于小时与天两个固定窗口。 */
  private final RedisAtomicCounter redisAtomicCounter;

  /** 业务时钟，用于生成小时/天窗口的键后缀与到次日零点的 TTL。 */
  private final Clock clock;

  /**
   * 写入一次新验证码，并清空该场景此前的错误次数。
   *
   * <p>
   * 重发即重置尝试次数：上一个码的错误次数不应连累新码，否则用户重发后仍会被立刻作废。
   * </p>
   *
   * @param scene    使用场景
   * @param tenantId 租户 ID
   * @param email    归一化后的邮箱
   * @param code     6 位数字验证码
   */
  public void save(EmailCodeScene scene, Long tenantId, String email, String code) {
    Duration ttl = Duration.ofSeconds(emailCodeProperties.expireSeconds());
    stringRedisTemplate.opsForValue().set(codeKey(scene, tenantId, email), code, ttl);
    stringRedisTemplate.delete(failKey(scene, tenantId, email));
  }

  /**
   * 原子校验并消费验证码。
   *
   * @param scene    使用场景
   * @param tenantId 租户 ID
   * @param email    归一化后的邮箱
   * @param code     待校验验证码
   * @return {@link #RESULT_OK} 校验通过且已删除；{@link #RESULT_MISMATCH} 不匹配（错误次数已累加）；
   *         {@link #RESULT_ABSENT} 不存在或已失效
   */
  public int tryConsume(EmailCodeScene scene, Long tenantId, String email, String code) {
    Long result = stringRedisTemplate.execute(
        VERIFY_SCRIPT,
        List.of(codeKey(scene, tenantId, email), failKey(scene, tenantId, email)),
        code,
        String.valueOf(emailCodeProperties.expireSeconds()),
        String.valueOf(emailCodeProperties.maxVerifyAttempts()));
    return result == null ? RESULT_ABSENT : result.intValue();
  }

  /**
   * 抢占发送冷却，60 秒内同一邮箱只有第一次能成功。
   *
   * <p>
   * 用 {@code SET NX EX} 而不是「先查再写」：并发双击时先查再写会让两个请求都通过，
   * 用户一次点击收到两封邮件，也绕过频控。Redis 不可用时异常向上抛出，由业务层转 503。
   * </p>
   *
   * @param tenantId 租户 ID
   * @param email    归一化后的邮箱
   * @return true 表示抢到冷却位，可以继续发送；false 表示仍在冷却期
   */
  public boolean claimCooldown(Long tenantId, String email) {
    Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(
        cooldownKey(tenantId, email),
        "1",
        Duration.ofSeconds(emailCodeProperties.cooldownSeconds()));
    return Boolean.TRUE.equals(acquired);
  }

  /**
   * 释放发送冷却，投递失败时调用，让用户可以立即重试。
   *
   * <p>
   * 失败只记日志：冷却键最长 60 秒后自然过期，残留只会让用户多等一会儿，
   * 不应因此把「邮件没发出去」升级成 500。
   * </p>
   *
   * @param tenantId 租户 ID
   * @param email    归一化后的邮箱
   */
  public void releaseCooldown(Long tenantId, String email) {
    try {
      stringRedisTemplate.delete(cooldownKey(tenantId, email));
    } catch (RuntimeException e) {
      log.warn("释放邮箱验证码冷却失败, tenantId={}, 原因={}", tenantId, e.getMessage());
    }
  }

  /**
   * 读取当前小时已发送次数。
   *
   * @param tenantId 租户 ID
   * @param email    归一化后的邮箱
   * @return 已发送次数；键不存在或数据异常时返回 0
   */
  public long countHourly(Long tenantId, String email) {
    return readCount(hourKey(tenantId, email));
  }

  /**
   * 读取当天已发送次数。
   *
   * @param tenantId 租户 ID
   * @param email    归一化后的邮箱
   * @return 已发送次数；键不存在或数据异常时返回 0
   */
  public long countDaily(Long tenantId, String email) {
    return readCount(dayKey(tenantId, email));
  }

  /**
   * 累加小时配额，TTL 固定一小时，窗口到期计数自然归零。
   *
   * @param tenantId 租户 ID
   * @param email    归一化后的邮箱
   */
  public void increaseHourly(Long tenantId, String email) {
    redisAtomicCounter.incrWithTtl(hourKey(tenantId, email), HOUR_WINDOW_SECONDS);
  }

  /**
   * 累加天配额，TTL 到次日零点，跨天后由新日期的键从 0 开始计数。
   *
   * @param tenantId 租户 ID
   * @param email    归一化后的邮箱
   */
  public void increaseDaily(Long tenantId, String email) {
    redisAtomicCounter.incrWithTtl(dayKey(tenantId, email), secondsUntilTomorrow());
  }

  /**
   * 回退一次小时配额，投递失败时调用。
   *
   * @param tenantId 租户 ID
   * @param email    归一化后的邮箱
   */
  public void decreaseHourly(Long tenantId, String email) {
    stringRedisTemplate.execute(DECREMENT_SCRIPT, List.of(hourKey(tenantId, email)));
  }

  /**
   * 回退一次天配额，投递失败时调用。
   *
   * @param tenantId 租户 ID
   * @param email    归一化后的邮箱
   */
  public void decreaseDaily(Long tenantId, String email) {
    stringRedisTemplate.execute(DECREMENT_SCRIPT, List.of(dayKey(tenantId, email)));
  }

  /**
   * 拼接验证码键。
   *
   * @param scene    使用场景
   * @param tenantId 租户 ID
   * @param email    归一化后的邮箱
   * @return Redis 键
   */
  private String codeKey(EmailCodeScene scene, Long tenantId, String email) {
    return CODE_KEY_PREFIX + scene.name() + ":" + tenantId + ":" + email;
  }

  /**
   * 拼接错误次数键。
   *
   * @param scene    使用场景
   * @param tenantId 租户 ID
   * @param email    归一化后的邮箱
   * @return Redis 键
   */
  private String failKey(EmailCodeScene scene, Long tenantId, String email) {
    return FAIL_KEY_PREFIX + scene.name() + ":" + tenantId + ":" + email;
  }

  /**
   * 拼接发送冷却键。
   *
   * @param tenantId 租户 ID
   * @param email    归一化后的邮箱
   * @return Redis 键
   */
  private String cooldownKey(Long tenantId, String email) {
    return COOLDOWN_KEY_PREFIX + tenantId + ":" + email;
  }

  /**
   * 拼接小时配额键，后缀为业务时区的 {@code yyyyMMddHH}。
   *
   * @param tenantId 租户 ID
   * @param email    归一化后的邮箱
   * @return Redis 键
   */
  private String hourKey(Long tenantId, String email) {
    return HOUR_KEY_PREFIX + tenantId + ":" + email + ":"
        + ZonedDateTime.now(clock).format(HOUR_FORMATTER);
  }

  /**
   * 拼接天配额键，后缀为业务时区的 {@code yyyyMMdd}。
   *
   * @param tenantId 租户 ID
   * @param email    归一化后的邮箱
   * @return Redis 键
   */
  private String dayKey(Long tenantId, String email) {
    return DAY_KEY_PREFIX + tenantId + ":" + email + ":"
        + ZonedDateTime.now(clock).format(DAY_FORMATTER);
  }

  /**
   * 读取配额计数，键不存在或数据不是数字时按 0 处理。
   *
   * <p>
   * 脏数据主动删除：计数被外部写成非数字时，若一直按 0 处理而不清理，
   * 这个键会永远占位并掩盖真实的发送次数。
   * </p>
   *
   * @param key 计数键
   * @return 当前计数
   */
  private long readCount(String key) {
    String value = stringRedisTemplate.opsForValue().get(key);
    if (value == null) {
      return 0;
    }
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException e) {
      log.warn("邮箱验证码配额计数为脏数据，已清除, key={}", key);
      stringRedisTemplate.delete(key);
      return 0;
    }
  }

  /**
   * 计算当前时刻到次日零点的秒数，作为天配额键的 TTL。
   *
   * <p>
   * 用注入的 {@link Clock} 而不是系统时钟：跨天是配额最关键的边界，
   * 测试需要固定时间点验证「次日重新计数」，同时也避免 JVM 时区与业务时区不一致。
   * </p>
   *
   * @return 距次日零点的秒数，至少为 1
   */
  private long secondsUntilTomorrow() {
    ZonedDateTime now = ZonedDateTime.now(clock);
    ZonedDateTime tomorrow = now.toLocalDate().plusDays(1).atStartOfDay(now.getZone());
    return Math.max(1, Duration.between(now, tomorrow).getSeconds());
  }
}
