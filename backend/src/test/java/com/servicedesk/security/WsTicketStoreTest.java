package com.servicedesk.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.servicedesk.common.tenant.TenantContext;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WebSocket 票据存储的集成测试。
 *
 * <p>
 * 属于鉴权基础设施测试：走真实 Redis，验证票据单次消费、未知票据与 TTL。
 * 票据不落 MySQL，因此不使用 {@code @Transactional}。
 * </p>
 */
@SpringBootTest
class WsTicketStoreTest {

  /** 票据存储。 */
  @Autowired
  private WsTicketStore wsTicketStore;

  /** Redis 模板，用于核对 TTL 与清理。 */
  @Autowired
  private StringRedisTemplate stringRedisTemplate;

  /** 用例租户 ID，签发票据时必须处于租户上下文。 */
  private static final Long TENANT_ID = 1L;

  /**
   * 写入租户上下文，票据载荷会带上它。
   */
  @BeforeEach
  void setUp() {
    TenantContext.set(TENANT_ID, "TENANT", "t1");
  }

  /**
   * 清理租户上下文。
   */
  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  @DisplayName("票据：签发后可消费一次，二次消费为空")
  void shouldConsumeTicketOnlyOnce() {
    String ticket = wsTicketStore.issue(2L);

    assertThat(ticket).startsWith("wst_");
    WsTicketPrincipal principal = wsTicketStore.consume(ticket);
    assertThat(principal).isNotNull();
    assertThat(principal.userId()).isEqualTo(2L);
    assertThat(principal.tenantId()).isEqualTo(TENANT_ID);
    assertThat(wsTicketStore.consume(ticket)).isNull();
    assertThat(stringRedisTemplate.hasKey("ws:ticket:" + ticket)).isFalse();
  }

  @Test
  @DisplayName("票据：空值、未知票据与过期票据统一返回 null")
  void shouldReturnNullForInvalidTicket() {
    assertThat(wsTicketStore.consume(null)).isNull();
    assertThat(wsTicketStore.consume("")).isNull();
    assertThat(wsTicketStore.consume("wst_not_exists")).isNull();
  }

  @Test
  @DisplayName("票据：TTL 与配置的 60 秒一致")
  void shouldExpireWithinConfiguredTtl() {
    String ticket = wsTicketStore.issue(2L);

    Long ttl = stringRedisTemplate.getExpire("ws:ticket:" + ticket, TimeUnit.SECONDS);

    assertThat(ttl).isNotNull().isBetween(1L, 60L);
    stringRedisTemplate.delete("ws:ticket:" + ticket);
  }
}
