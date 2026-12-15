package com.servicedesk.security;

import com.servicedesk.common.config.WsProperties;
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
 * 属于鉴权基础设施层。票据存 Redis，值为 {@code userId}，TTL 与接口文档 3.15 一致；
 * 握手时用 {@code GETDEL} 原子消费，保证同一票据只能使用一次，过期、已使用或不存在
 * 一律按未授权处理。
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

  /** Redis 模板。 */
  private final StringRedisTemplate stringRedisTemplate;

  /** WebSocket 配置，提供票据有效期。 */
  private final WsProperties wsProperties;

  /**
   * 为指定用户签发一张一次性票据。
   *
   * @param userId 登录用户 ID
   * @return 票据原文
   */
  public String issue(Long userId) {
    String ticket = TICKET_PREFIX + UUID.randomUUID().toString().replace("-", "");
    stringRedisTemplate.opsForValue().set(
        key(ticket), String.valueOf(userId), wsProperties.ticketTtlSeconds(), TimeUnit.SECONDS);
    log.info("签发 WebSocket 票据, userId={}", userId);
    return ticket;
  }

  /**
   * 消费票据并返回绑定的用户 ID。
   *
   * @param ticket 票据原文，允许为空
   * @return 用户 ID；票据缺失、过期、已使用或格式非法时返回 null
   */
  public Long consume(String ticket) {
    if (ticket == null || ticket.isBlank()) {
      return null;
    }
    String userId = stringRedisTemplate.opsForValue().getAndDelete(key(ticket));
    if (userId == null) {
      return null;
    }
    try {
      return Long.valueOf(userId);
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
