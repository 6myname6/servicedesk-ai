package com.servicedesk.security;

import com.servicedesk.common.websocket.NotificationWebSocketHandler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.Map;

/**
 * WebSocket 握手鉴权拦截器，对应接口文档 3.16。
 *
 * <p>
 * 属于鉴权基础设施层。握手只认一次性票据，票据由已登录请求通过 3.15 获取，
 * 消费成功后在会话属性中写入用户 ID；失败时不升级连接。
 * </p>
 *
 * <p>
 * 失败口径：票据无效、过期、已使用或缺失统一 401；Redis 不可用返回 503，
 * 与登录链路的 fail-closed 口径一致。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WsHandshakeInterceptor implements HandshakeInterceptor {

  /** 票据查询参数名。 */
  private static final String TICKET_PARAM = "ticket";

  /** 票据存储。 */
  private final WsTicketStore wsTicketStore;

  /**
   * 握手前消费票据并绑定用户。
   *
   * @param request    握手请求
   * @param response   握手响应
   * @param wsHandler  目标处理器
   * @param attributes 会话属性
   * @return true 表示允许升级为 WebSocket
   */
  @Override
  public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
      WebSocketHandler wsHandler, Map<String, Object> attributes) {
    String ticket = UriComponentsBuilder.fromUri(request.getURI())
        .build()
        .getQueryParams()
        .getFirst(TICKET_PARAM);
    try {
      WsTicketPrincipal principal = wsTicketStore.consume(ticket);
      if (principal == null) {
        log.warn("WebSocket 握手被拒绝：票据无效或已使用");
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        return false;
      }
      attributes.put(NotificationWebSocketHandler.ATTRIBUTE_USER_ID, principal.userId());
      attributes.put(NotificationWebSocketHandler.ATTRIBUTE_TENANT_ID, principal.tenantId());
      log.info("WebSocket 握手通过, userId={}, tenantId={}", principal.userId(), principal.tenantId());
      return true;
    } catch (DataAccessException e) {
      log.error("WebSocket 握手失败：票据存储不可用", e);
      response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
      return false;
    }
  }

  /**
   * 握手完成后无需额外处理。
   *
   * @param request   握手请求
   * @param response  握手响应
   * @param wsHandler 目标处理器
   * @param exception 握手异常，成功时为 null
   */
  @Override
  public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
      WebSocketHandler wsHandler, Exception exception) {
    // 无额外资源需要释放
  }
}
