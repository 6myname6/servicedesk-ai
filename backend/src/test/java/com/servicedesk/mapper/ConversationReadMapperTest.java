package com.servicedesk.mapper;

import com.servicedesk.support.TenantTestSupport;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.ConversationMessage;
import com.servicedesk.entity.ConversationRead;
import com.servicedesk.entity.enums.ConversationType;
import com.servicedesk.entity.enums.MessageType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 会话已读游标 Mapper 的集成测试。
 *
 * <p>
 * 属于持久化层测试：启动完整上下文，走真实 MySQL，依赖 {@code @Transactional} 回滚。
 * 重点守三件事：游标只前进、重复调用幂等、未读筛选排除自己消息与无消息会话。
 * </p>
 */
@SpringBootTest
@Transactional
class ConversationReadMapperTest extends TenantTestSupport {

  /** 参与方 A，每个用例独立生成，避免命中库中既有会话。 */
  private Long userA;

  /** 参与方 B，每个用例独立生成。 */
  private Long userB;

  /** 会话 Mapper。 */
  @Autowired
  private ConversationMapper conversationMapper;

  /** 消息 Mapper。 */
  @Autowired
  private ConversationMessageMapper messageMapper;

  /** 已读游标 Mapper。 */
  @Autowired
  private ConversationReadMapper conversationReadMapper;

  /**
   * 每个用例使用独立的用户 ID，避免命中库中既有会话的未读数据。
   */
  @BeforeEach
  void setUp() {
    long base = System.nanoTime();
    userA = base;
    userB = base + 1;
  }

  @Test
  @DisplayName("游标推进：首次插入、前进有效、回退不覆盖、重复调用幂等")
  void shouldAdvanceCursorMonotonically() {
    Conversation conversation = buildConversation(LocalDateTime.of(2026, 12, 14, 10, 0));
    conversationMapper.insert(conversation);
    ConversationMessage first = insertMessage(conversation.getId(), userB, "第一条");
    ConversationMessage second = insertMessage(conversation.getId(), userB, "第二条");

    int inserted = conversationReadMapper.upsertLastReadMessageId(
        conversation.getId(), userA, first.getId());
    assertThat(inserted).isEqualTo(1);
    assertThat(cursorOf(conversation.getId())).isEqualTo(first.getId());

    conversationReadMapper.upsertLastReadMessageId(conversation.getId(), userA, second.getId());
    assertThat(cursorOf(conversation.getId())).isEqualTo(second.getId());

    conversationReadMapper.upsertLastReadMessageId(conversation.getId(), userA, first.getId());
    assertThat(cursorOf(conversation.getId())).isEqualTo(second.getId());

    conversationReadMapper.upsertLastReadMessageId(conversation.getId(), userA, second.getId());
    assertThat(cursorOf(conversation.getId())).isEqualTo(second.getId());
    assertThat(countRows(conversation.getId())).isEqualTo(1);
  }

  @Test
  @DisplayName("未读筛选：只统计他人消息，自己消息与无消息会话不返回")
  void shouldSelectOnlyConversationsWithOthersMessages() {
    Conversation withOthers = buildConversation(LocalDateTime.of(2026, 12, 14, 10, 0));
    Conversation onlyMine = buildConversation(LocalDateTime.of(2026, 12, 14, 11, 0));
    Conversation empty = buildConversation(null);
    conversationMapper.insert(withOthers);
    conversationMapper.insert(onlyMine);
    conversationMapper.insert(empty);

    ConversationMessage otherMessage = insertMessage(withOthers.getId(), userB, "对方消息");
    insertMessage(onlyMine.getId(), userA, "自己的消息");
    // empty 会话不插消息，last_message_at 为 null

    List<Long> unread = conversationReadMapper.selectUnreadConversationIds(userA);

    assertThat(unread).containsExactly(withOthers.getId());

    conversationReadMapper.upsertLastReadMessageId(withOthers.getId(), userA, otherMessage.getId());

    assertThat(conversationReadMapper.selectUnreadConversationIds(userA)).isEmpty();
  }

  @Test
  @DisplayName("未读排序：按最后消息时间倒序返回会话 ID")
  void shouldOrderUnreadByLastMessageAtDesc() {
    Conversation earlier = buildConversation(LocalDateTime.of(2026, 12, 14, 9, 0));
    Conversation later = buildConversation(LocalDateTime.of(2026, 12, 14, 12, 0));
    conversationMapper.insert(earlier);
    conversationMapper.insert(later);
    insertMessage(earlier.getId(), userB, "早");
    insertMessage(later.getId(), userB, "晚");

    List<Long> unread = conversationReadMapper.selectUnreadConversationIds(userA);

    assertThat(unread).containsExactly(later.getId(), earlier.getId());
  }

  /**
   * 构造会话，唯一键用纳秒避免与库中数据冲突。
   *
   * @param lastMessageAt 最后消息时间，可为 null
   * @return 未落库的会话
   */
  private Conversation buildConversation(LocalDateTime lastMessageAt) {
    Conversation conversation = new Conversation();
    conversation.setType(ConversationType.TICKET.name());
    conversation.setConversationKey("T:9" + System.nanoTime() + ":" + userB);
    conversation.setTicketId(999L);
    conversation.setTicketAssigneeId(userB);
    conversation.setParticipantAId(userA);
    conversation.setParticipantBId(userB);
    conversation.setLastMessageAt(lastMessageAt);
    conversation.setCreatedAt(LocalDateTime.of(2026, 12, 14, 8, 0));
    return conversation;
  }

  /**
   * 插入一条消息。
   *
   * @param conversationId 会话 ID
   * @param senderId       发送者 ID
   * @param content        正文
   * @return 插入后的消息
   */
  private ConversationMessage insertMessage(Long conversationId, Long senderId, String content) {
    ConversationMessage message = new ConversationMessage();
    message.setType(MessageType.TEXT.name());
    message.setConversationId(conversationId);
    message.setSenderId(senderId);
    message.setContent(content);
    message.setCreatedAt(LocalDateTime.of(2026, 12, 14, 10, 30));
    messageMapper.insert(message);
    return message;
  }

  /**
   * 查询当前用户在该会话的游标。
   *
   * @param conversationId 会话 ID
   * @return 已读消息 ID
   */
  private Long cursorOf(Long conversationId) {
    ConversationRead read = conversationReadMapper.selectOne(
        Wrappers.<ConversationRead>lambdaQuery()
            .eq(ConversationRead::getConversationId, conversationId)
            .eq(ConversationRead::getUserId, userA));
    return read == null ? null : read.getLastReadMessageId();
  }

  /**
   * 统计指定会话在游标表中的行数。
   *
   * @param conversationId 会话 ID
   * @return 行数
   */
  private long countRows(Long conversationId) {
    return conversationReadMapper.selectCount(
        Wrappers.<ConversationRead>lambdaQuery()
            .eq(ConversationRead::getConversationId, conversationId));
  }
}
