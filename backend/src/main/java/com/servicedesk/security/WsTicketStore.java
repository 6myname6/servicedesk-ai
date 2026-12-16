package com.servicedesk.security;

import com.servicedesk.common.config.WsProperties;
import com.servicedesk.common.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * WebSocket 握手票据存储。
 *
 * <p>
 * 属于鉴权基础设施层。票据存 Redis，值为 {@code userId:tenantId}，TTL 与接口文档 3.15 一致；
 * 握手时用 {@code GETDEL} 原子消费，保证同一票据只能使用一次，过期、已使用或不存在
 * 一律按未授权处理。
 * </p>
 *
 * <p>
 * 载荷必须带租户：连接表按用户 ID 归并，推送前要按租户比对，
 * 只凭用户 ID 无法判断这条连接属于哪个租户。签发时从 {@link TenantContext} 取当前租户，
 * 缺失直接拒绝，避免签出无法比对的票据。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WsTicketStore {

  /** 票据键前缀。 */
  private static final String TICKET_KEY_PREFIX = "ws:ticket:";

  /** 票据业务前缀，便于日志与排查时识别。 */
  private static final String TICKET_PREFIX = "wst_";

  /** 载荷分隔符：{@code userId:tenantId}。 */
  private static final char PAYLOAD_SEPARATOR = ':';

  /** Redis 模板。 */
  private final StringRedisTemplate stringRedisTemplate;

  /** WebSocket 配置，提供票据有效期。 */
  private final WsProperties wsProperties;

  /**
   * 为指定用户签发一张一次性票据，载荷包含当前租户。
   *
   * @param userId 登录用户 ID
   * @return 票据原文
   * @throws com.servicedesk.common.exception.BusinessException 租户上下文缺失时抛出 500
   */
  public String issue(Long userId) {
    Long tenantId = TenantContext.getRequiredId();
    String ticket = TICKET_PREFIX + UUID.randomUUID().toString().replace("-", "");
    stringRedisTemplate.opsForValue().set(
        key(ticket), userId + String.valueOf(PAYLOAD_SEPARATOR) + tenantId,
        wsProperties.ticketTtlSeconds(), TimeUnit.SECONDS);
    log.info("签发 WebSocket 票据, userId={}, tenantId={}", userId, tenantId);
    return ticket;
  }

  /**
   * 消费票据并返回绑定的用户与租户。
   *
   * @param ticket 票据原文，允许为空
   * @return 连接主体；票据缺失、过期、已使用或载荷非法时返回 null
   */
  public WsTicketPrincipal consume(String ticket) {
    if (ticket == null || ticket.isBlank()) {
      return null;
    }
    String payload = stringRedisTemplate.opsForValue().getAndDelete(key(ticket));
    if (payload == null) {
      return null;
    }
    int separator = payload.indexOf(PAYLOAD_SEPARATOR);
    if (separator <= 0 || separator == payload.length() - 1) {
      log.warn("WebSocket 票据载荷非法");
      return null;
    }
    try {
      Long userId = Long.valueOf(payload.substring(0, separator));
      Long tenantId = Long.valueOf(payload.substring(separator + 1));
      return new WsTicketPrincipal(userId, tenantId);
    } catch (NumberFormatException e) {
      log.warn("WebSocket 票据载荷非法");
      return null;
    }
  }

  /**
   * 拼接票据在 Redis 中的键。
   *
   * @param ticket 票据原文
   * @return Redis 键
   */
  private String key(String ticket) {
    return TICKET_KEY_PREFIX + ticket;
  }
}
