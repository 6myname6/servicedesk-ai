package com.servicedesk.service.ai.impl;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.servicedesk.common.tenant.TenantContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 分类缓存的集成测试，走真实 Redis（本地 db0）。
 *
 * <p>
 * 不启动 Spring 上下文，手工建连接，避免应用内的其他定时任务干扰。
 * 用例只操作自己写入的键，结束后逐个删除，不依赖实例 flush。
 * </p>
 */
class ClassifyCacheTest {

  /** 缓存键前缀，与实现约定一致。 */
  private static final String KEY_PREFIX = "ai:classify:";

  /** 用例租户 ID，缓存键必须带租户段。 */
  private static final Long TENANT_ID = 1L;

  /** 24 小时的秒数。 */
  private static final long TTL_SECONDS = 24L * 60 * 60;

  /** 本用例独占的 Redis 连接。 */
  private LettuceConnectionFactory connectionFactory;

  /** 与生产同款的字符串模板。 */
  private StringRedisTemplate redis;

  /** 被测缓存。 */
  private ClassifyCache cache;

  /** 本次用例写入的键，结束时逐个清理。 */
  private final Set<String> writtenKeys = new HashSet<>();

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
    cache = new ClassifyCache(redis);
    TenantContext.set(TENANT_ID, "TENANT", "t1");
  }

  /**
   * 删除本次用例写入的键并释放连接。
   */
  @AfterEach
  void tearDown() {
    writtenKeys.forEach(redis::delete);
    writtenKeys.clear();
    TenantContext.clear();
    connectionFactory.destroy();
  }

  /**
   * 写入后能读回原文，键带统一前缀，TTL 为 24 小时。
   */
  @Test
  @DisplayName("缓存：写入后可读回且 TTL 为 24 小时")
  void shouldStoreAndRead() {
    String key = cache.buildKey("空压机异响", "金属摩擦声", "AC-2000", List.of());
    writtenKeys.add(key);

    cache.saveCachedOutput(key, "{\"category\":\"HARDWARE\"}");

    assertThat(key).startsWith(KEY_PREFIX + TENANT_ID + ":");
    assertThat(cache.findCachedOutput(key)).contains("{\"category\":\"HARDWARE\"}");
    Long ttl = redis.getExpire(key);
    assertThat(ttl).isNotNull().isPositive().isLessThanOrEqualTo(TTL_SECONDS);
  }

  /**
   * 相同输入在不同租户下必须生成不同键，避免跨租户复用分类结论。
   */
  @Test
  @DisplayName("缓存：相同输入在不同租户下生成不同键")
  void shouldIsolateKeyByTenant() {
    String tenantOneKey = cache.buildKey("空压机异响", "金属摩擦声", "AC-2000", List.of());
    TenantContext.set(2L, "TENANT", "t2");
    String tenantTwoKey = cache.buildKey("空压机异响", "金属摩擦声", "AC-2000", List.of());

    assertThat(tenantTwoKey).isNotEqualTo(tenantOneKey);
    assertThat(tenantOneKey).startsWith(KEY_PREFIX + "1:");
    assertThat(tenantTwoKey).startsWith(KEY_PREFIX + "2:");
  }

  /**
   * 同一段文字与设备生成同一个键，重复请求才能命中。
   */
  @Test
  @DisplayName("缓存：相同输入生成相同键")
  void shouldBuildStableKey() {
    String first = cache.buildKey("空压机异响", "金属摩擦声", "AC-2000", List.of());
    String second = cache.buildKey("空压机异响", "金属摩擦声", "AC-2000", List.of());

    assertThat(first).isEqualTo(second);
  }

  /**
   * 图片或设备型号变化必须换键，否则会把上一次的结论错误复用到新输入。
   */
  @Test
  @DisplayName("缓存：图片或设备不同则键不同")
  void shouldBuildDifferentKeyForDifferentInput() {
    String base = cache.buildKey("空压机异响", "金属摩擦声", "AC-2000", List.of());
    String otherDevice = cache.buildKey("空压机异响", "金属摩擦声", "AC-3000", List.of());
    String withImage = cache.buildKey("空压机异响", "金属摩擦声", "AC-2000",
        List.of("https://cos.example.com/ticket/1.jpg"));

    assertThat(base).isNotEqualTo(otherDevice);
    assertThat(base).isNotEqualTo(withImage);
  }

  /**
   * 未写入的键返回空，调用方据此回源模型。
   */
  @Test
  @DisplayName("缓存：未命中返回空")
  void shouldMissForUnknownKey() {
    String key = cache.buildKey("未缓存的标题", "未命中的描述", null, List.of());
    writtenKeys.add(key);

    assertThat(cache.findCachedOutput(key)).isEmpty();
  }
}
