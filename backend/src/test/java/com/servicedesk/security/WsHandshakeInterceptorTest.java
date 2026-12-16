package com.servicedesk.security;

import com.servicedesk.common.websocket.NotificationWebSocketHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * WebSocket 握手拦截器的单元测试。
 *
 * <p>
 * 属于鉴权基础设施测试。重点守三件事：合法票据写入用户 ID、
 * 无效票据返回 401、票据存储不可用返回 503。
 * </p>
 */
@ExtendWith(MockitoExtension.class)
class WsHandshakeInterceptorTest {

  /** 票据存储替身。 */
  @Mock
  private WsTicketStore wsTicketStore;

  /** 握手响应替身。 */
  @Mock
  private ServerHttpResponse response;

  /** 目标处理器替身。 */
  @Mock
  private WebSocketHandler webSocketHandler;

  /** 被测拦截器。 */
  private WsHandshakeInterceptor interceptor;

  /** 握手请求替身。 */
  private ServerHttpRequest request;

  /**
   * 每个用例前重建拦截器与请求。
   */
  @BeforeEach
  void setUp() {
    interceptor = new WsHandshakeInterceptor(wsTicketStore);
    request = mock(ServerHttpRequest.class);
    when(request.getURI()).thenReturn(URI.create("http://localhost/api/ws/notifications?ticket=abc"));
  }

  @Test
  @DisplayName("合法票据：握手通过并把用户 ID 写入会话属性")
  void shouldBindUserWhenTicketValid() {
    when(wsTicketStore.consume("abc")).thenReturn(new WsTicketPrincipal(2L, 9L));
    Map<String, Object> attributes = new HashMap<>();

    boolean allowed = interceptor.beforeHandshake(request, response, webSocketHandler, attributes);

    assertThat(allowed).isTrue();
    assertThat(attributes)
        .containsEntry(NotificationWebSocketHandler.ATTRIBUTE_USER_ID, 2L)
        .containsEntry(NotificationWebSocketHandler.ATTRIBUTE_TENANT_ID, 9L);
    verifyNoInteractions(response);
  }

  @Test
  @DisplayName("无效票据：握手被拒绝并返回 401")
  void shouldRejectWhenTicketInvalid() {
    when(wsTicketStore.consume("abc")).thenReturn(null);
    Map<String, Object> attributes = new HashMap<>();

    boolean allowed = interceptor.beforeHandshake(request, response, webSocketHandler, attributes);

    assertThat(allowed).isFalse();
    assertThat(attributes).isEmpty();
    verify(response).setStatusCode(HttpStatus.UNAUTHORIZED);
  }

  @Test
  @DisplayName("票据存储不可用：握手被拒绝并返回 503")
  void shouldRejectWhenRedisUnavailable() {
    when(wsTicketStore.consume("abc"))
        .thenThrow(new DataAccessResourceFailureException("redis down"));

    boolean allowed = interceptor.beforeHandshake(
        request, response, webSocketHandler, new HashMap<>());

    assertThat(allowed).isFalse();
    verify(response).setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
  }
}
