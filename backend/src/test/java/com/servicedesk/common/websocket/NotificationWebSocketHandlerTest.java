package com.servicedesk.common.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.time.Clock;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 私信实时通知处理器的单元测试。
 *
 * <p>
 * 属于实时基础设施测试。重点守：PING 回 PONG、其他载荷忽略、单用户连接上限、
 * 按用户推送与连接注销。
 * </p>
 */
class NotificationWebSocketHandlerTest {

  /** 用户 ID。 */
  private static final Long USER_ID = 2L;

  /** 被测处理器。 */
  private NotificationWebSocketHandler handler;

  /**
   * 每个用例前重建处理器。
   */
  @BeforeEach
  void setUp() {
    handler = new NotificationWebSocketHandler(new ObjectMapper(), Clock.systemDefaultZone());
  }

  @Test
  @DisplayName("心跳：收到 PING 回复 PONG，其他载荷忽略")
  void shouldReplyPongOnlyForPing() throws Exception {
    WebSocketSession session = buildSession("session-1");
    handler.afterConnectionEstablished(session);

    handler.handleTextMessage(session, new TextMessage("{\"type\":\"PING\"}"));
    ArgumentCaptor<TextMessage> captor = ArgumentCaptor.forClass(TextMessage.class);
    verify(session).sendMessage(captor.capture());
    assertThat(captor.getValue().getPayload()).isEqualTo("{\"type\":\"PONG\"}");

    handler.handleTextMessage(session, new TextMessage("{\"type\":\"MESSAGE\"}"));
    handler.handleTextMessage(session, new TextMessage("not-json"));
    verify(session, times(1)).sendMessage(any());
  }

  @Test
  @DisplayName("连接上限：同一用户第 6 条连接建立时关闭最旧连接")
  void shouldCloseOldestWhenExceedingLimit() throws Exception {
    WebSocketSession oldest = buildSession("session-oldest");
    handler.afterConnectionEstablished(oldest);
    for (int index = 0; index < 4; index++) {
      handler.afterConnectionEstablished(buildSession("session-" + index));
    }

    handler.afterConnectionEstablished(buildSession("session-newest"));

    verify(oldest).close(CloseStatus.POLICY_VIOLATION);
  }

  @Test
  @DisplayName("按用户推送：事件只发给该用户的全部连接")
  void shouldSendToAllConnectionsOfUser() throws Exception {
    WebSocketSession first = buildSession("session-1");
    WebSocketSession second = buildSession("session-2");
    handler.afterConnectionEstablished(first);
    handler.afterConnectionEstablished(second);

    handler.sendToUser(USER_ID, Map.of("type", "MESSAGE", "conversationId", 31));

    ArgumentCaptor<TextMessage> captor = ArgumentCaptor.forClass(TextMessage.class);
    verify(first).sendMessage(captor.capture());
    verify(second).sendMessage(captor.capture());
    assertThat(captor.getAllValues())
        .allSatisfy(message -> assertThat(message.getPayload()).contains("\"MESSAGE\""));
  }

  @Test
  @DisplayName("连接注销后不再接收推送")
  void shouldNotSendAfterConnectionClosed() throws Exception {
    WebSocketSession session = buildSession("session-1");
    handler.afterConnectionEstablished(session);
    handler.afterConnectionClosed(session, CloseStatus.NORMAL);

    handler.sendToUser(USER_ID, Map.of("type", "MESSAGE"));

    verify(session, never()).sendMessage(any());
  }

  @Test
  @DisplayName("关闭用户连接：全部连接被关闭且不再推送")
  void shouldCloseAllUserSessions() throws Exception {
    WebSocketSession first = buildSession("session-1");
    WebSocketSession second = buildSession("session-2");
    handler.afterConnectionEstablished(first);
    handler.afterConnectionEstablished(second);

    handler.closeUserSessions(USER_ID);

    verify(first).close(CloseStatus.NORMAL);
    verify(second).close(CloseStatus.NORMAL);
    verify(first, never()).sendMessage(any());
    verify(second, never()).sendMessage(any());
  }

  /**
   * 构造指定用户的可写连接。
   *
   * @param sessionId 连接 ID
   * @return 连接替身
   */
  private WebSocketSession buildSession(String sessionId) {
    WebSocketSession target = mock(WebSocketSession.class);
    when(target.getId()).thenReturn(sessionId);
    when(target.isOpen()).thenReturn(true);
    when(target.getAttributes())
        .thenReturn(new HashMap<>(Map.of(NotificationWebSocketHandler.ATTRIBUTE_USER_ID, USER_ID)));
    return target;
  }
}
