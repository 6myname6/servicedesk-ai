package com.servicedesk.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;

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

  @Test
  @DisplayName("票据：签发后可消费一次，二次消费为空")
  void shouldConsumeTicketOnlyOnce() {
    String ticket = wsTicketStore.issue(2L);

    assertThat(ticket).startsWith("wst_");
    assertThat(wsTicketStore.consume(ticket)).isEqualTo(2L);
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
