package com.servicedesk.service.support.conversation;

import com.servicedesk.common.websocket.NotificationWebSocketHandler;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.ConversationMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 私信实时事件发布器的单元测试。
 *
 * <p>
 * 属于业务支撑层测试。重点守：提交后推送、无事务时立即推送、
 * 接收方取会话另一方、推送异常不外抛。
 * </p>
 */
@ExtendWith(MockitoExtension.class)
class ConversationNotificationPublisherTest {

  /** 发送者 ID。 */
  private static final Long SENDER_ID = 2L;

  /** 接收者 ID。 */
  private static final Long RECEIVER_ID = 5L;

  /** 会话 ID。 */
  private static final Long CONVERSATION_ID = 31L;

  /** 通知处理器替身。 */
  @Mock
  private NotificationWebSocketHandler notificationWebSocketHandler;

  /**
   * 每个用例后清理事务同步器，避免线程复用串场。
   */
  @AfterEach
  void tearDown() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  @DisplayName("新消息：无事务时立即推给接收方，载荷不含正文")
  void shouldPublishMessageToReceiverImmediately() {
    ConversationNotificationPublisher publisher =
        new ConversationNotificationPublisher(notificationWebSocketHandler);
    Conversation conversation = buildConversation();
    ConversationMessage message = buildMessage();

    publisher.publishMessage(conversation, message);

    ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
    verify(notificationWebSocketHandler).sendToUser(eq(RECEIVER_ID), captor.capture());
    Map<?, ?> payload = (Map<?, ?>) captor.getValue();
    assertThat(payload.get("type")).isEqualTo("MESSAGE");
    assertThat(payload.get("conversationId")).isEqualTo(CONVERSATION_ID);
    assertThat(payload.get("messageId")).isEqualTo(701L);
    assertThat(payload.get("senderId")).isEqualTo(SENDER_ID);
    assertThat(payload.containsKey("content")).isFalse();
  }

  @Test
  @DisplayName("新消息：事务中注册同步器，提交后才推送")
  void shouldPublishMessageAfterCommit() {
    ConversationNotificationPublisher publisher =
        new ConversationNotificationPublisher(notificationWebSocketHandler);
    TransactionSynchronizationManager.initSynchronization();

    publisher.publishMessage(buildConversation(), buildMessage());

    verifyNoInteractions(notificationWebSocketHandler);

    TransactionSynchronizationManager.getSynchronizations()
        .forEach(TransactionSynchronization::afterCommit);

    verify(notificationWebSocketHandler).sendToUser(eq(RECEIVER_ID), any());
  }

  @Test
  @DisplayName("已读：推给本人全部连接，载荷含会话与消息 ID")
  void shouldPublishReadToSelf() {
    ConversationNotificationPublisher publisher =
        new ConversationNotificationPublisher(notificationWebSocketHandler);

    publisher.publishRead(SENDER_ID, CONVERSATION_ID, 701L);

    ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
    verify(notificationWebSocketHandler).sendToUser(eq(SENDER_ID), captor.capture());
    Map<?, ?> payload = (Map<?, ?>) captor.getValue();
    assertThat(payload.get("type")).isEqualTo("READ");
    assertThat(payload.get("conversationId")).isEqualTo(CONVERSATION_ID);
    assertThat(payload.get("lastMessageId")).isEqualTo(701L);
  }

  @Test
  @DisplayName("推送失败：异常不外抛，不影响业务")
  void shouldSwallowPushFailure() {
    ConversationNotificationPublisher publisher =
        new ConversationNotificationPublisher(notificationWebSocketHandler);
    doThrow(new RuntimeException("ws down"))
        .when(notificationWebSocketHandler).sendToUser(any(), any());

    assertThatCode(() -> publisher.publishMessage(buildConversation(), buildMessage()))
        .doesNotThrowAnyException();
  }

  @Test
  @DisplayName("发送者不是参与方：不推送")
  void shouldSkipWhenSenderNotParticipant() {
    ConversationNotificationPublisher publisher =
        new ConversationNotificationPublisher(notificationWebSocketHandler);
    ConversationMessage message = buildMessage();
    message.setSenderId(99L);

    publisher.publishMessage(buildConversation(), message);

    verify(notificationWebSocketHandler, never()).sendToUser(any(), any());
  }

  /**
   * 构造双方会话。
   *
   * @return 会话实体
   */
  private Conversation buildConversation() {
    Conversation conversation = new Conversation();
    conversation.setId(CONVERSATION_ID);
    conversation.setParticipantAId(SENDER_ID);
    conversation.setParticipantBId(RECEIVER_ID);
    return conversation;
  }

  /**
   * 构造消息。
   *
   * @return 消息实体
   */
  private ConversationMessage buildMessage() {
    ConversationMessage message = new ConversationMessage();
    message.setId(701L);
    message.setConversationId(CONVERSATION_ID);
    message.setSenderId(SENDER_ID);
    message.setCreatedAt(LocalDateTime.of(2026, 12, 14, 18, 0));
    return message;
  }
}
