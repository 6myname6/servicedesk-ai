package com.servicedesk.service.impl;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.domain.conversation.ConversationFacts;
import com.servicedesk.dto.request.conversation.ConversationReadRequest;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.ConversationMessage;
import com.servicedesk.entity.enums.ConversationType;
import com.servicedesk.mapper.ConversationMessageMapper;
import com.servicedesk.mapper.ConversationReadMapper;
import com.servicedesk.service.support.conversation.ConversationAccessGuard;
import com.servicedesk.service.support.conversation.ConversationNotificationPublisher;
import com.servicedesk.vo.UnreadSummaryVO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 私信未读服务的单元测试。
 *
 * <p>
 * 属于业务实现层测试，用 Mockito 隔离守卫、Mapper 与推送器。
 * 按失败原因分组：非参与方 404 不写库、消息不属于会话 400 不写库、
 * 汇总口径正确、只读会话仍可标记已读。
 * </p>
 */
@ExtendWith(MockitoExtension.class)
class ConversationUnreadServiceImplTest {

  /** 当前用户 ID。 */
  private static final Long OPERATOR_ID = 2L;

  /** 对方用户 ID。 */
  private static final Long PEER_ID = 5L;

  /** 会话 ID。 */
  private static final Long CONVERSATION_ID = 31L;

  /** 另一会话 ID。 */
  private static final Long OTHER_CONVERSATION_ID = 32L;

  /** 消息 ID。 */
  private static final Long MESSAGE_ID = 701L;

  /** 会话访问守卫替身。 */
  @Mock
  private ConversationAccessGuard accessGuard;

  /** 已读游标 Mapper 替身。 */
  @Mock
  private ConversationReadMapper conversationReadMapper;

  /** 消息 Mapper 替身。 */
  @Mock
  private ConversationMessageMapper conversationMessageMapper;

  /** 实时事件发布器替身。 */
  @Mock
  private ConversationNotificationPublisher notificationPublisher;

  /** 被测服务。 */
  private ConversationUnreadServiceImpl service;

  /**
   * 每个用例前重建服务并写入登录态。
   */
  @BeforeEach
  void setUp() {
    service = new ConversationUnreadServiceImpl(accessGuard, conversationReadMapper,
        conversationMessageMapper, notificationPublisher);
    UserContext.set(new LoginUser(OPERATOR_ID, "eng1", "张工", "ENGINEER", 1L));
  }

  /**
   * 每个用例后清理登录态。
   */
  @AfterEach
  void tearDown() {
    UserContext.clear();
  }

  @Test
  @DisplayName("未读汇总：存在未读时返回会话 ID 列表，无未读时 hasUnread=false")
  void shouldAssembleUnreadSummary() {
    when(conversationReadMapper.selectUnreadConversationIds(OPERATOR_ID))
        .thenReturn(List.of(CONVERSATION_ID, OTHER_CONVERSATION_ID));

    UnreadSummaryVO summary = service.getUnreadSummary();

    assertThat(summary.isHasUnread()).isTrue();
    assertThat(summary.getConversationIds())
        .containsExactly(CONVERSATION_ID, OTHER_CONVERSATION_ID);

    when(conversationReadMapper.selectUnreadConversationIds(OPERATOR_ID)).thenReturn(List.of());
    UnreadSummaryVO empty = service.getUnreadSummary();

    assertThat(empty.isHasUnread()).isFalse();
    assertThat(empty.getConversationIds()).isEmpty();
  }

  @Test
  @DisplayName("标记已读：非参与方 404，不读消息、不写游标、不推送")
  void shouldRejectNonParticipant() {
    when(accessGuard.requireParticipant(CONVERSATION_ID, UserContext.getRequired()))
        .thenThrow(new BusinessException(404, "会话不存在"));

    BusinessException error = catchThrowableOfType(
        () -> service.markRead(CONVERSATION_ID, readRequest(MESSAGE_ID)),
        BusinessException.class);

    assertThat(error.getCode()).isEqualTo(404);
    verifyNoInteractions(conversationMessageMapper);
    verifyNoInteractions(conversationReadMapper);
    verifyNoInteractions(notificationPublisher);
  }

  @Test
  @DisplayName("标记已读：消息不存在或不属于该会话返回 400，不写游标、不推送")
  void shouldRejectMessageOutsideConversation() {
    when(accessGuard.requireParticipant(CONVERSATION_ID, UserContext.getRequired()))
        .thenReturn(access(false));

    when(conversationMessageMapper.selectById(MESSAGE_ID))
        .thenReturn(buildMessage(OTHER_CONVERSATION_ID));

    BusinessException wrongConversation = catchThrowableOfType(
        () -> service.markRead(CONVERSATION_ID, readRequest(MESSAGE_ID)),
        BusinessException.class);

    assertThat(wrongConversation.getCode()).isEqualTo(400);
    assertThat(wrongConversation.getMessage()).isEqualTo("消息不属于该会话");

    when(conversationMessageMapper.selectById(MESSAGE_ID)).thenReturn(null);
    BusinessException missing = catchThrowableOfType(
        () -> service.markRead(CONVERSATION_ID, readRequest(MESSAGE_ID)),
        BusinessException.class);
    assertThat(missing.getCode()).isEqualTo(400);

    verify(conversationReadMapper, never()).upsertLastReadMessageId(
        CONVERSATION_ID, OPERATOR_ID, MESSAGE_ID);
    verifyNoInteractions(notificationPublisher);
  }

  @Test
  @DisplayName("标记已读：只读会话仍可推进游标并推送 READ")
  void shouldMarkReadEvenWhenConversationReadOnly() {
    when(accessGuard.requireParticipant(CONVERSATION_ID, UserContext.getRequired()))
        .thenReturn(access(true));
    when(conversationMessageMapper.selectById(MESSAGE_ID))
        .thenReturn(buildMessage(CONVERSATION_ID));
    when(conversationReadMapper.upsertLastReadMessageId(
        CONVERSATION_ID, OPERATOR_ID, MESSAGE_ID)).thenReturn(2);

    service.markRead(CONVERSATION_ID, readRequest(MESSAGE_ID));

    verify(conversationReadMapper).upsertLastReadMessageId(
        CONVERSATION_ID, OPERATOR_ID, MESSAGE_ID);
    verify(notificationPublisher).publishRead(OPERATOR_ID, CONVERSATION_ID, MESSAGE_ID);
  }

  /**
   * 构造标记已读入参。
   *
   * @param lastMessageId 消息 ID
   * @return 入参
   */
  private ConversationReadRequest readRequest(Long lastMessageId) {
    ConversationReadRequest request = new ConversationReadRequest();
    request.setLastMessageId(lastMessageId);
    return request;
  }

  /**
   * 构造访问结果。
   *
   * @param readOnly 是否只读
   * @return 访问结果
   */
  private ConversationAccessGuard.Access access(boolean readOnly) {
    Conversation conversation = new Conversation();
    conversation.setId(CONVERSATION_ID);
    conversation.setType(ConversationType.DIRECT.name());
    conversation.setParticipantAId(OPERATOR_ID);
    conversation.setParticipantBId(PEER_ID);
    ConversationFacts facts = new ConversationFacts(ConversationType.DIRECT,
        OPERATOR_ID, PEER_ID, null, null, null, !readOnly, !readOnly);
    return new ConversationAccessGuard.Access(conversation, facts);
  }

  /**
   * 构造消息。
   *
   * @param conversationId 所属会话 ID
   * @return 消息实体
   */
  private ConversationMessage buildMessage(Long conversationId) {
    ConversationMessage message = new ConversationMessage();
    message.setId(MESSAGE_ID);
    message.setConversationId(conversationId);
    message.setSenderId(PEER_ID);
    return message;
  }
}
