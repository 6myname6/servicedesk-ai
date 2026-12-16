package com.servicedesk.mapper;

import com.servicedesk.support.TenantTestSupport;

import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.ConversationMessage;
import com.servicedesk.entity.enums.ConversationType;
import com.servicedesk.entity.enums.MessageType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 会话消息 Mapper 的集成测试。
 *
 * <p>
 * 属于持久化层测试：启动完整上下文，走真实 MySQL，依赖 {@code @Transactional} 回滚。
 * 重点守「批量取每个会话最后一条消息」的自定义 SQL，避免会话列表逐条查询。
 * </p>
 */
@SpringBootTest
@Transactional
class ConversationMessageMapperTest extends TenantTestSupport {

  /** 会话 Mapper。 */
  @Autowired
  private ConversationMapper conversationMapper;

  /** 消息 Mapper。 */
  @Autowired
  private ConversationMessageMapper messageMapper;

  @Test
  @DisplayName("批量取最后一条：每个会话只返回 id 最大的消息")
  void shouldReturnLastMessagePerConversation() {
    Conversation conversation = buildConversation();
    conversationMapper.insert(conversation);

    ConversationMessage first = buildMessage(conversation.getId(), "第一条");
    ConversationMessage last = buildMessage(conversation.getId(), "最后一条");
    messageMapper.insert(first);
    messageMapper.insert(last);

    List<ConversationMessage> result =
        messageMapper.selectLastByConversationIds(List.of(conversation.getId()));

    assertThat(result).hasSize(1);
    assertThat(result.get(0).getId()).isEqualTo(last.getId());
    assertThat(result.get(0).getContent()).isEqualTo("最后一条");
  }

  @Test
  @DisplayName("批量取最后一条：多个会话互不影响")
  void shouldReturnLastMessageForEachConversation() {
    Conversation firstConversation = buildConversation();
    Conversation secondConversation = buildConversation();
    conversationMapper.insert(firstConversation);
    conversationMapper.insert(secondConversation);

    messageMapper.insert(buildMessage(firstConversation.getId(), "A1"));
    ConversationMessage firstLast = buildMessage(firstConversation.getId(), "A2");
    messageMapper.insert(firstLast);
    ConversationMessage secondLast = buildMessage(secondConversation.getId(), "B1");
    messageMapper.insert(secondLast);

    List<ConversationMessage> result = messageMapper.selectLastByConversationIds(
        List.of(firstConversation.getId(), secondConversation.getId()));

    assertThat(result).hasSize(2);
    assertThat(result).extracting(ConversationMessage::getContent)
        .containsExactlyInAnyOrder("A2", "B1");
  }

  /**
   * 构造会话，唯一键用纳秒避免与库中数据冲突。
   *
   * @return 未落库的会话
   */
  private Conversation buildConversation() {
    Conversation conversation = new Conversation();
    conversation.setType(ConversationType.TICKET.name());
    conversation.setConversationKey("T:9" + System.nanoTime() + ":2");
    conversation.setTicketId(999L);
    conversation.setTicketAssigneeId(2L);
    conversation.setParticipantAId(2L);
    conversation.setParticipantBId(5L);
    conversation.setCreatedAt(LocalDateTime.now());
    return conversation;
  }

  /**
   * 构造消息。
   *
   * @param conversationId 会话 ID
   * @param content        正文
   * @return 未落库的消息
   */
  private ConversationMessage buildMessage(Long conversationId, String content) {
    ConversationMessage message = new ConversationMessage();
    message.setType(MessageType.TEXT.name());
    message.setConversationId(conversationId);
    message.setSenderId(2L);
    message.setContent(content);
    message.setCreatedAt(LocalDateTime.now());
    return message;
  }
}
