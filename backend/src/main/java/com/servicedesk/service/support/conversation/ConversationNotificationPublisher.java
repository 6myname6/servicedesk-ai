package com.servicedesk.service.support.conversation;

import com.servicedesk.common.websocket.NotificationWebSocketHandler;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.ConversationMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 私信实时事件发布器，对应接口文档 3.16。
 *
 * <p>
 * 属于业务支撑层。推送必须在事务提交后执行：前端收到事件会立刻拉取消息，
 * 提交前推送会读到旧数据；推送失败只记日志，不回滚消息或已读操作。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ConversationNotificationPublisher {

  /** 新消息事件类型。 */
  private static final String TYPE_MESSAGE = "MESSAGE";

  /** 已读事件类型。 */
  private static final String TYPE_READ = "READ";

  /** WebSocket 通知处理器。 */
  private final NotificationWebSocketHandler notificationWebSocketHandler;

  /**
   * 发布新私信事件，接收方为会话中与发送者相对的另一方。
   *
   * @param conversation 会话
   * @param message      已落库的消息
   */
  public void publishMessage(Conversation conversation, ConversationMessage message) {
    Long receiverId = receiverOf(conversation, message.getSenderId());
    if (receiverId == null) {
      return;
    }
    Map<String, Object> event = new LinkedHashMap<>();
    event.put("type", TYPE_MESSAGE);
    event.put("conversationId", conversation.getId());
    event.put("messageId", message.getId());
    event.put("senderId", message.getSenderId());
    event.put("createdAt", message.getCreatedAt());
    afterCommit(() -> notificationWebSocketHandler.sendToUser(receiverId, event));
  }

  /**
   * 发布已读事件，推给本人全部连接，由前端幂等清除红点。
   *
   * @param userId         已读用户 ID
   * @param conversationId 会话 ID
   * @param lastMessageId  已读到的消息 ID
   */
  public void publishRead(Long userId, Long conversationId, Long lastMessageId) {
    Map<String, Object> event = new LinkedHashMap<>();
    event.put("type", TYPE_READ);
    event.put("conversationId", conversationId);
    event.put("lastMessageId", lastMessageId);
    afterCommit(() -> notificationWebSocketHandler.sendToUser(userId, event));
  }

  /**
   * 取会话中与发送者相对的另一方。
   *
   * @param conversation 会话
   * @param senderId     发送者 ID
   * @return 接收方 ID；会话数据异常时返回 null
   */
  private Long receiverOf(Conversation conversation, Long senderId) {
    if (Objects.equals(senderId, conversation.getParticipantAId())) {
      return conversation.getParticipantBId();
    }
    if (Objects.equals(senderId, conversation.getParticipantBId())) {
      return conversation.getParticipantAId();
    }
    log.warn("发布私信事件失败：发送者不是会话参与方, conversationId={}, senderId={}",
        conversation.getId(), senderId);
    return null;
  }

  /**
   * 在事务提交后执行推送；无活动事务时立即执行。
   *
   * @param action 推送动作
   */
  private void afterCommit(Runnable action) {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void afterCommit() {
          executeQuietly(action);
        }
      });
      return;
    }
    executeQuietly(action);
  }

  /**
   * 执行推送并吞掉异常，保证不影响主业务。
   *
   * @param action 推送动作
   */
  private void executeQuietly(Runnable action) {
    try {
      action.run();
    } catch (Exception e) {
      log.warn("实时事件推送失败，不影响业务落库", e);
    }
  }
}
