package com.servicedesk.service.support.conversation;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.domain.conversation.ConversationFacts;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.enums.ConversationType;
import com.servicedesk.entity.enums.TicketStatus;
import com.servicedesk.mapper.ConversationMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 会话访问守卫的单元测试。
 *
 * <p>
 * 属于业务支撑层测试，用 Mockito 隔离 Mapper 与事实加载器，守三条契约：
 * 不存在与非参与方统一 404、只读 409、可写时返回可复用的 {@code Access}。
 * </p>
 */
@ExtendWith(MockitoExtension.class)
class ConversationAccessGuardTest {

  /** 会话 ID。 */
  private static final Long CONVERSATION_ID = 31L;

  /** 当前登录用户 ID。 */
  private static final Long OPERATOR_ID = 2L;

  /** 会话 Mapper 替身。 */
  @Mock
  private ConversationMapper conversationMapper;

  /** 事实加载器替身。 */
  @Mock
  private ConversationFactsLoader factsLoader;

  /** 被测守卫。 */
  @InjectMocks
  private ConversationAccessGuard guard;

  @Test
  @DisplayName("会话不存在：404，且不加载事实")
  void shouldReturn404WhenConversationMissing() {
    when(conversationMapper.selectById(CONVERSATION_ID)).thenReturn(null);

    BusinessException exception = catchThrowableOfType(
        () -> guard.requireParticipant(CONVERSATION_ID, operator()),
        BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(404);
    assertThat(exception.getMessage()).isEqualTo(ConversationAccessGuard.MSG_NOT_FOUND);
    verifyNoInteractions(factsLoader);
  }

  @Test
  @DisplayName("非参与方：404，与不存在同一提示")
  void shouldReturn404WhenNotParticipant() {
    Conversation conversation = buildConversation();
    when(conversationMapper.selectById(CONVERSATION_ID)).thenReturn(conversation);
    when(factsLoader.load(conversation)).thenReturn(ticketFacts(5L, 9L, TicketStatus.IN_PROGRESS, 5L, 5L));

    BusinessException exception = catchThrowableOfType(
        () -> guard.requireParticipant(CONVERSATION_ID, operator()),
        BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(404);
    assertThat(exception.getMessage()).isEqualTo(ConversationAccessGuard.MSG_NOT_FOUND);
  }

  @Test
  @DisplayName("只读会话：requireWritable 返回 409")
  void shouldReturn409WhenReadOnly() {
    Conversation conversation = buildConversation();
    when(conversationMapper.selectById(CONVERSATION_ID)).thenReturn(conversation);
    when(factsLoader.load(conversation))
        .thenReturn(ticketFacts(2L, 5L, TicketStatus.CLOSED, 2L, 2L));

    BusinessException exception = catchThrowableOfType(
        () -> guard.requireWritable(CONVERSATION_ID, operator()),
        BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(409);
    assertThat(exception.getMessage()).isEqualTo(ConversationAccessGuard.MSG_CLOSED);
  }

  @Test
  @DisplayName("可写会话：返回同一会话与事实")
  void shouldReturnAccessWhenWritable() {
    Conversation conversation = buildConversation();
    ConversationFacts facts = ticketFacts(2L, 5L, TicketStatus.IN_PROGRESS, 2L, 2L);
    when(conversationMapper.selectById(CONVERSATION_ID)).thenReturn(conversation);
    when(factsLoader.load(conversation)).thenReturn(facts);

    ConversationAccessGuard.Access access = guard.requireWritable(CONVERSATION_ID, operator());

    assertThat(access.conversation()).isSameAs(conversation);
    assertThat(access.facts()).isSameAs(facts);
  }

  /**
   * 构造当前登录用户。
   *
   * @return 工程师身份的登录快照
   */
  private LoginUser operator() {
    return new LoginUser(OPERATOR_ID, "eng1", "张工", "ENGINEER", 1L);
  }

  /**
   * 构造工单会话。
   *
   * @return 会话实体
   */
  private Conversation buildConversation() {
    Conversation conversation = new Conversation();
    conversation.setId(CONVERSATION_ID);
    conversation.setType(ConversationType.TICKET.name());
    conversation.setTicketId(101L);
    conversation.setTicketAssigneeId(2L);
    conversation.setParticipantAId(2L);
    conversation.setParticipantBId(5L);
    return conversation;
  }

  /**
   * 构造工单会话事实。
   *
   * @param participantA    参与方 A
   * @param participantB    参与方 B
   * @param status          工单状态
   * @param snapshot       接单工程师快照
   * @param currentAssignee 当前接单工程师
   * @return 判定事实
   */
  private ConversationFacts ticketFacts(Long participantA, Long participantB, TicketStatus status,
      Long snapshot, Long currentAssignee) {
    return new ConversationFacts(ConversationType.TICKET, participantA, participantB,
        snapshot, currentAssignee, status, true, true);
  }
}
