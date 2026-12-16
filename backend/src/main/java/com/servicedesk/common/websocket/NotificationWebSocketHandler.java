package com.servicedesk.common.websocket;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicedesk.common.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.time.Clock;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * 私信实时通知通道，对应接口文档 3.16。
 *
 * <p>
 * 属于实时基础设施层。只做三件事：按用户维护连接、响应心跳、按用户推送事件，
 * 不承载消息正文，也不做业务判断（开发文档 7.23.6）。
 * </p>
 *
 * <p>
 * 连接表放在进程内存，本期单实例部署；单用户最多 5 条，超出关闭最旧一条，
 * 避免标签页失控导致连接泄漏。服务端只接受 {@code PING}，其他载荷忽略。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class NotificationWebSocketHandler extends TextWebSocketHandler {

  /** 握手成功后写入会话属性的用户 ID 键名。 */
  public static final String ATTRIBUTE_USER_ID = "userId";

  /** 握手成功后写入会话属性的租户 ID 键名，推送前用于比对。 */
  public static final String ATTRIBUTE_TENANT_ID = "tenantId";

  /** 单用户允许的最大连接数。 */
  private static final int MAX_CONNECTIONS_PER_USER = 5;

  /** 单帧最大字节数。 */
  private static final int MAX_TEXT_MESSAGE_BUFFER_SIZE = 4096;

  /** 空闲关闭阈值（毫秒）。 */
  private static final long MAX_IDLE_MILLIS = 90_000L;

  /** 心跳类型。 */
  private static final String TYPE_PING = "PING";

  /** 心跳应答类型。 */
  private static final String TYPE_PONG = "PONG";

  /** 用户 ID 到连接的映射，值为按建立时间排序的队列。 */
  private final Map<Long, Deque<WebSocketSession>> sessions = new ConcurrentHashMap<>();

  /** 连接 ID 到最后活动时间（毫秒）的映射，用于空闲关闭。 */
  private final Map<String, Long> lastActivity = new ConcurrentHashMap<>();

  /** JSON 序列化器。 */
  private final ObjectMapper objectMapper;

  /** 业务时钟，用于空闲判定。 */
  private final Clock clock;

  /**
   * 连接建立后登记会话，超过上限时关闭最旧连接。
   *
   * @param session 当前连接
   */
  @Override
  public void afterConnectionEstablished(WebSocketSession session) {
    Long userId = userIdOf(session);
    Long tenantId = tenantIdOf(session);
    if (userId == null || tenantId == null) {
      log.warn("WebSocket 连接缺少用户或租户标识，直接关闭, sessionId={}", session.getId());
      closeQuietly(session, CloseStatus.NOT_ACCEPTABLE);
      return;
    }
    session.setTextMessageSizeLimit(MAX_TEXT_MESSAGE_BUFFER_SIZE);
    Deque<WebSocketSession> connections =
        sessions.computeIfAbsent(userId, key -> new ConcurrentLinkedDeque<>());
    connections.addLast(session);
    lastActivity.put(session.getId(), clock.millis());
    while (connections.size() > MAX_CONNECTIONS_PER_USER) {
      WebSocketSession oldest = connections.pollFirst();
      if (oldest != null) {
        lastActivity.remove(oldest.getId());
        closeQuietly(oldest, CloseStatus.POLICY_VIOLATION);
      }
    }
    log.info("WebSocket 连接建立, userId={}, tenantId={}, connections={}", userId, tenantId, connections.size());
  }

  /**
   * 处理客户端文本帧：只响应心跳，其他载荷忽略。
   *
   * @param session 当前连接
   * @param message 文本帧
   */
  @Override
  protected void handleTextMessage(WebSocketSession session, TextMessage message) {
    lastActivity.put(session.getId(), clock.millis());
    if (!isPing(message.getPayload())) {
      return;
    }
    Map<String, Object> pong = Map.of("type", TYPE_PONG);
    sendPayload(session, pong);
  }

  /**
   * 向指定用户的全部连接推送事件。
   *
   * @param userId  接收用户 ID
   * @param payload 事件载荷，序列化为 JSON 文本帧
   */
  public void sendToUser(Long userId, Object payload) {
    Deque<WebSocketSession> connections = sessions.get(userId);
    if (connections == null || connections.isEmpty()) {
      return;
    }
    String json;
    try {
      json = objectMapper.writeValueAsString(payload);
    } catch (Exception e) {
      log.warn("WebSocket 事件序列化失败, userId={}", userId, e);
      return;
    }
    // 推送前比对租户：用户 ID 全局唯一，但票据可能签发于租户上下文缺失时，多一层防御
    Long currentTenantId = TenantContext.get();
    connections.forEach(session -> {
      if (currentTenantId != null && !currentTenantId.equals(tenantIdOf(session))) {
        log.warn("WebSocket 推送被跳过：租户不匹配, userId={}, sessionId={}", userId, session.getId());
        return;
      }
      sendJson(session, json);
    });
  }

  /**
   * 关闭指定用户的全部连接，供单点登录「后登录顶掉先登录」时调用。
   *
   * @param userId 用户 ID
   */
  public void closeUserSessions(Long userId) {
    Deque<WebSocketSession> connections = sessions.remove(userId);
    if (connections == null) {
      return;
    }
    connections.forEach(session -> closeQuietly(session, CloseStatus.NORMAL));
    log.info("关闭用户全部 WebSocket 连接, userId={}, connections={}", userId, connections.size());
  }

  /**
   * 连接关闭后移除登记。
   *
   * @param session 当前连接
   * @param status  关闭状态
   */
  @Override
  public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
    removeSession(session);
  }

  /**
   * 传输异常时关闭并移除连接。
   *
   * @param session 当前连接
   * @param exception 异常
   */
  @Override
  public void handleTransportError(WebSocketSession session, Throwable exception) {
    log.warn("WebSocket 传输异常, sessionId={}", session.getId(), exception);
    closeQuietly(session, CloseStatus.SERVER_ERROR);
    removeSession(session);
  }

  /**
   * 判断文本帧是否为心跳。
   *
   * @param payload 文本帧
   * @return true 表示 {@code type=PING}
   */
  private boolean isPing(String payload) {
    try {
      JsonNode node = objectMapper.readTree(payload);
      return node != null && TYPE_PING.equals(node.path("type").asText());
    } catch (Exception e) {
      return false;
    }
  }

  /**
   * 序列化并发送任意载荷。
   *
   * @param session 目标连接
   * @param payload 载荷
   */
  private void sendPayload(WebSocketSession session, Object payload) {
    try {
      sendJson(session, objectMapper.writeValueAsString(payload));
    } catch (Exception e) {
      log.warn("WebSocket 心跳序列化失败, sessionId={}", session.getId(), e);
    }
  }

  /**
   * 发送 JSON 文本帧，发送失败时关闭连接。
   *
   * <p>
   * {@link WebSocketSession} 不保证并发写安全，这里对单条会话加锁，
   * 避免多个业务线程同时推送导致帧交错。
   * </p>
   *
   * @param session 目标连接
   * @param json    JSON 文本
   */
  private void sendJson(WebSocketSession session, String json) {
    if (!session.isOpen()) {
      removeSession(session);
      return;
    }
    try {
      synchronized (session) {
        session.sendMessage(new TextMessage(json));
      }
    } catch (IOException e) {
      log.warn("WebSocket 推送失败，关闭连接, sessionId={}", session.getId(), e);
      closeQuietly(session, CloseStatus.SERVER_ERROR);
      removeSession(session);
    }
  }

  /**
   * 从会话中取握手阶段写入的用户 ID。
   *
   * @param session 当前连接
   * @return 用户 ID，缺失时返回 null
   */
  private Long userIdOf(WebSocketSession session) {
    Object value = session.getAttributes().get(ATTRIBUTE_USER_ID);
    return value instanceof Long userId ? userId : null;
  }

  /**
   * 从会话中取握手阶段写入的租户 ID。
   *
   * @param session 当前连接
   * @return 租户 ID，缺失时返回 null
   */
  private Long tenantIdOf(WebSocketSession session) {
    Object value = session.getAttributes().get(ATTRIBUTE_TENANT_ID);
    return value instanceof Long tenantId ? tenantId : null;
  }

  /**
   * 定时关闭空闲连接，替代容器级空闲超时。
   *
   * <p>
   * 客户端每 25 秒发送 {@code PING}，超过 90 秒没有任何帧的连接会被关闭；
   * 每 30 秒扫描一次，避免为每条连接单独设定时器。
   * </p>
   */
  @Scheduled(fixedDelay = 30_000L)
  public void closeIdleSessions() {
    long now = clock.millis();
    sessions.forEach((userId, connections) -> {
      List.copyOf(connections).forEach(session -> {
        Long last = lastActivity.get(session.getId());
        if (last != null && now - last > MAX_IDLE_MILLIS) {
          log.info("关闭空闲 WebSocket 连接, userId={}, sessionId={}", userId, session.getId());
          closeQuietly(session, CloseStatus.SESSION_NOT_RELIABLE);
          removeSession(session);
        }
      });
    });
  }

  /**
   * 从用户连接表中移除指定会话。
   *
   * @param session 当前连接
   */
  private void removeSession(WebSocketSession session) {
    lastActivity.remove(session.getId());
    sessions.forEach((userId, connections) -> {
      if (connections.remove(session) && connections.isEmpty()) {
        sessions.remove(userId, connections);
      }
    });
  }

  /**
   * 静默关闭连接，异常只记日志。
   *
   * @param session 目标连接
   * @param status  关闭状态
   */
  private void closeQuietly(WebSocketSession session, CloseStatus status) {
    if (!session.isOpen()) {
      return;
    }
    try {
      session.close(status);
    } catch (IOException e) {
      log.debug("关闭 WebSocket 连接失败, sessionId={}", session.getId(), e);
    }
  }
}
