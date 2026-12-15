package com.servicedesk.service.impl;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.domain.conversation.ConversationFacts;
import com.servicedesk.dto.request.conversation.ConversationMessageSendRequest;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.ConversationMessage;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.ConversationType;
import com.servicedesk.entity.enums.MessageType;
import com.servicedesk.entity.enums.TicketStatus;
import com.servicedesk.mapper.ConversationMapper;
import com.servicedesk.mapper.ConversationMessageMapper;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TicketMapper;
import com.servicedesk.service.support.conversation.ConversationAccessGuard;
import com.servicedesk.service.support.conversation.ConversationMessageValidator;
import com.servicedesk.service.support.conversation.ConversationNotificationPublisher;
import com.servicedesk.service.support.conversation.ConversationPayload;
import com.servicedesk.service.support.conversation.ConversationWriter;
import com.servicedesk.vo.ConversationMessageVO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 会话发送服务的单元测试。
 *
 * <p>
 * 属于业务实现层测试，用 Mockito 隔离守卫、校验器与 Mapper。按失败原因分组：
 * 404/409 不落库、400 不落库、成功时字段完整且时间来自固定 Clock。
 * </p>
 */
@ExtendWith(MockitoExtension.class)
class ConversationServiceImplTest {

  /** 会话 ID。 */
  private static final Long CONVERSATION_ID = 31L;

  /** 工单 ID。 */
  private static final Long TICKET_ID = 101L;

  /** 当前用户 ID。 */
  private static final Long OPERATOR_ID = 2L;

  /** 固定时钟：2026-12-09T10:00:00Z，上海时区 18:00。 */
  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.parse("2026-12-09T10:00:00Z"), ZoneId.of("Asia/Shanghai"));

  /** 访问守卫替身。 */
  @Mock
  private ConversationAccessGuard accessGuard;

  /** 校验器替身。 */
  @Mock
  private ConversationMessageValidator messageValidator;

  /** 会话 Mapper 替身。 */
  @Mock
  private ConversationMapper conversationMapper;

  /** 消息 Mapper 替身。 */
  @Mock
  private ConversationMessageMapper messageMapper;

  /** 用户 Mapper 替身。 */
  @Mock
  private SysUserMapper sysUserMapper;

  /** 工单 Mapper 替身。 */
  @Mock
  private TicketMapper ticketMapper;

  /** 会话创建器替身。 */
  @Mock
  private ConversationWriter conversationWriter;

  /** 实时事件发布器替身。 */
  @Mock
  private ConversationNotificationPublisher notificationPublisher;

  /** 被测服务。 */
  private ConversationServiceImpl service;

  /**
   * 每个用例前重建服务并写入登录态，避免线程上下文串号。
   */
  @BeforeEach
  void setUp() {
    service = new ConversationServiceImpl(accessGuard, messageValidator, conversationMapper,
        messageMapper, sysUserMapper, ticketMapper, conversationWriter, notificationPublisher,
        FIXED_CLOCK);
    UserContext.set(operator());
  }

  /**
   * 每个用例后清理登录态。
   */
  @AfterEach
  void tearDown() {
    UserContext.clear();
  }

  @Test
  @DisplayName("发送成功：消息落到当前会话，最后消息时间同事务更新")
  void shouldPersistMessageAndUpdateLastMessageAt() {
    Conversation conversation = buildConversation();
    when(accessGuard.requireWritable(CONVERSATION_ID, operator())).thenReturn(access(conversation));
    when(messageValidator.validate(any())).thenReturn(payload(MessageType.TEXT, "你好", null));
    doAnswer(invocation -> {
      ConversationMessage message = invocation.getArgument(0);
      message.setId(701L);
      return 1;
    }).when(messageMapper).insert(any(ConversationMessage.class));
    when(sysUserMapper.selectById(OPERATOR_ID)).thenReturn(buildSender("张工（库）"));

    ConversationMessageVO vo = service.send(CONVERSATION_ID, request("TEXT", "你好", null));

    verify(messageMapper).insert(org.mockito.ArgumentMatchers.<ConversationMessage>argThat(message ->
        CONVERSATION_ID.equals(message.getConversationId())
            && OPERATOR_ID.equals(message.getSenderId())
            && "TEXT".equals(message.getType())
            && "你好".equals(message.getContent())));
    verify(conversationMapper).updateById(org.mockito.ArgumentMatchers.<Conversation>argThat(patch ->
        CONVERSATION_ID.equals(patch.getId()) && patch.getLastMessageAt() != null));
    assertThat(vo.getId()).isEqualTo(701L);
    assertThat(vo.getConversationId()).isEqualTo(CONVERSATION_ID);
    assertThat(vo.getTicketId()).isEqualTo(TICKET_ID);
    assertThat(vo.getSenderName()).isEqualTo("张工（库）");
    assertThat(vo.getType()).isEqualTo(MessageType.TEXT.name());
    assertThat(vo.getCreatedAt()).isEqualTo(LocalDateTime.of(2026, 12, 9, 18, 0));
  }

  @Test
  @DisplayName("发送者账号查不到：回退到登录快照显示名")
  void shouldFallbackToTokenDisplayName() {
    when(accessGuard.requireWritable(CONVERSATION_ID, operator()))
        .thenReturn(access(buildConversation()));
    when(messageValidator.validate(any())).thenReturn(payload(MessageType.TEXT, "你好", null));
    when(sysUserMapper.selectById(OPERATOR_ID)).thenReturn(null);

    ConversationMessageVO vo = service.send(CONVERSATION_ID, request("TEXT", "你好", null));

    assertThat(vo.getSenderName()).isEqualTo("张工");
  }

  @Test
  @DisplayName("非参与方 404：不校验载荷、不落库")
  void shouldPropagateNotFound() {
    when(accessGuard.requireWritable(CONVERSATION_ID, operator()))
        .thenThrow(new BusinessException(404, ConversationAccessGuard.MSG_NOT_FOUND));

    BusinessException exception = catchThrowableOfType(
        () -> service.send(CONVERSATION_ID, request("TEXT", "你好", null)),
        BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(404);
    verifyNoInteractions(messageValidator, messageMapper, conversationMapper);
  }

  @Test
  @DisplayName("只读 409：不校验载荷、不落库")
  void shouldPropagateReadOnly() {
    when(accessGuard.requireWritable(CONVERSATION_ID, operator()))
        .thenThrow(new BusinessException(409, ConversationAccessGuard.MSG_CLOSED));

    BusinessException exception = catchThrowableOfType(
        () -> service.send(CONVERSATION_ID, request("TEXT", "你好", null)),
        BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(409);
    verifyNoInteractions(messageValidator, messageMapper, conversationMapper);
  }

  @Test
  @DisplayName("载荷 400：不落库")
  void shouldNotPersistWhenPayloadInvalid() {
    when(accessGuard.requireWritable(CONVERSATION_ID, operator()))
        .thenReturn(access(buildConversation()));
    when(messageValidator.validate(any()))
        .thenThrow(new BusinessException(400, "图片地址不合法"));

    BusinessException exception = catchThrowableOfType(
        () -> service.send(CONVERSATION_ID, request("IMAGE", null, "https://evil.example.com/a.jpg")),
        BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(400);
    verifyNoInteractions(messageMapper, conversationMapper);
  }

  @Test
  @DisplayName("工单入口：报修人发送成功，懒创建后落库")
  void shouldSendByTicketWhenReporter() {
    Ticket ticket = buildTicket(TicketStatus.IN_PROGRESS, OPERATOR_ID, 5L);
    Conversation conversation = buildTicketConversation(5L);
    when(ticketMapper.selectById(TICKET_ID)).thenReturn(ticket);
    when(messageValidator.validate(any())).thenReturn(payload(MessageType.TEXT, "你好", null));
    when(conversationWriter.getOrCreateTicket(ticket)).thenReturn(conversation);
    when(sysUserMapper.selectById(OPERATOR_ID)).thenReturn(buildSender("张工"));

    ConversationMessageVO vo = service.sendByTicket(TICKET_ID, request("TEXT", "你好", null));

    verify(conversationWriter).getOrCreateTicket(ticket);
    verify(messageMapper).insert(org.mockito.ArgumentMatchers.<ConversationMessage>argThat(message ->
        CONVERSATION_ID.equals(message.getConversationId())
            && OPERATOR_ID.equals(message.getSenderId())));
    assertThat(vo.getConversationId()).isEqualTo(CONVERSATION_ID);
    assertThat(vo.getTicketId()).isEqualTo(TICKET_ID);
  }

  @Test
  @DisplayName("工单入口：工程师也能发送")
  void shouldSendByTicketWhenAssignee() {
    Ticket ticket = buildTicket(TicketStatus.ASSIGNED, 5L, OPERATOR_ID);
    Conversation conversation = buildTicketConversation(OPERATOR_ID);
    when(ticketMapper.selectById(TICKET_ID)).thenReturn(ticket);
    when(messageValidator.validate(any())).thenReturn(payload(MessageType.TEXT, "收到", null));
    when(conversationWriter.getOrCreateTicket(ticket)).thenReturn(conversation);
    when(sysUserMapper.selectById(OPERATOR_ID)).thenReturn(buildSender("张工"));

    ConversationMessageVO vo = service.sendByTicket(TICKET_ID, request("TEXT", "收到", null));

    assertThat(vo.getConversationId()).isEqualTo(CONVERSATION_ID);
  }

  @Test
  @DisplayName("工单入口：非对话双方 404，不建会话")
  void shouldRejectTicketNonParticipant() {
    when(ticketMapper.selectById(TICKET_ID))
        .thenReturn(buildTicket(TicketStatus.IN_PROGRESS, 5L, 3L));

    BusinessException exception = catchThrowableOfType(
        () -> service.sendByTicket(TICKET_ID, request("TEXT", "你好", null)),
        BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(404);
    verifyNoInteractions(messageValidator, conversationWriter, messageMapper);
  }

  @Test
  @DisplayName("工单入口：终态 409，不建会话")
  void shouldRejectTerminalTicket() {
    when(ticketMapper.selectById(TICKET_ID))
        .thenReturn(buildTicket(TicketStatus.CLOSED, OPERATOR_ID, 5L));

    BusinessException exception = catchThrowableOfType(
        () -> service.sendByTicket(TICKET_ID, request("TEXT", "你好", null)),
        BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(409);
    verifyNoInteractions(messageValidator, conversationWriter, messageMapper);
  }

  @Test
  @DisplayName("工单入口：未派单 409，不建会话")
  void shouldRejectUnassignedTicket() {
    when(ticketMapper.selectById(TICKET_ID))
        .thenReturn(buildTicket(TicketStatus.NEW, OPERATOR_ID, null));

    BusinessException exception = catchThrowableOfType(
        () -> service.sendByTicket(TICKET_ID, request("TEXT", "你好", null)),
        BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(409);
    verifyNoInteractions(messageValidator, conversationWriter, messageMapper);
  }

  @Test
  @DisplayName("工单入口：载荷 400 时不创建空会话")
  void shouldNotCreateConversationWhenPayloadInvalid() {
    when(ticketMapper.selectById(TICKET_ID))
        .thenReturn(buildTicket(TicketStatus.IN_PROGRESS, OPERATOR_ID, 5L));
    when(messageValidator.validate(any()))
        .thenThrow(new BusinessException(400, "图片地址不合法"));

    BusinessException exception = catchThrowableOfType(
        () -> service.sendByTicket(TICKET_ID, request("IMAGE", null, "https://evil.example.com/a.jpg")),
        BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(400);
    verifyNoInteractions(conversationWriter, messageMapper);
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
   * 构造发送入参。
   *
   * @param type     消息类型
   * @param content  正文
   * @param imageUrl 图片地址
   * @return 发送入参
   */
  private ConversationMessageSendRequest request(String type, String content, String imageUrl) {
    ConversationMessageSendRequest request = new ConversationMessageSendRequest();
    request.setType(type);
    request.setContent(content);
    request.setImageUrl(imageUrl);
    return request;
  }

  /**
   * 构造校验通过的载荷。
   *
   * @param type     消息类型
   * @param content  正文
   * @param imageUrl 图片地址
   * @return 载荷
   */
  private ConversationPayload payload(MessageType type, String content,
      String imageUrl) {
    return new ConversationPayload(type, content, imageUrl);
  }

  /**
   * 构造可写会话的访问结果。
   *
   * @param conversation 会话实体
   * @return 访问结果
   */
  private ConversationAccessGuard.Access access(Conversation conversation) {
    ConversationFacts facts = new ConversationFacts(ConversationType.TICKET, OPERATOR_ID, 5L,
        OPERATOR_ID, OPERATOR_ID, TicketStatus.IN_PROGRESS, true, true);
    return new ConversationAccessGuard.Access(conversation, facts);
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
    conversation.setTicketId(TICKET_ID);
    conversation.setTicketAssigneeId(OPERATOR_ID);
    conversation.setParticipantAId(OPERATOR_ID);
    conversation.setParticipantBId(5L);
    return conversation;
  }

  /**
   * 构造发送者账号。
   *
   * @param displayName 显示名
   * @return 账号实体
   */
  private SysUser buildSender(String displayName) {
    SysUser user = new SysUser();
    user.setId(OPERATOR_ID);
    user.setDisplayName(displayName);
    user.setStatus(1);
    return user;
  }

  /**
   * 构造工单。
   *
   * @param status     工单状态
   * @param reporterId 报修人 ID
   * @param assigneeId 接单工程师 ID，可为 null
   * @return 工单实体
   */
  private Ticket buildTicket(TicketStatus status, Long reporterId, Long assigneeId) {
    Ticket ticket = new Ticket();
    ticket.setId(TICKET_ID);
    ticket.setStatus(status.name());
    ticket.setReporterId(reporterId);
    ticket.setAssigneeId(assigneeId);
    return ticket;
  }

  /**
   * 构造工单会话，参与方固定为当前用户与 5。
   *
   * @param assigneeId 接单工程师快照
   * @return 工单会话实体
   */
  private Conversation buildTicketConversation(Long assigneeId) {
    Conversation conversation = new Conversation();
    conversation.setId(CONVERSATION_ID);
    conversation.setType(ConversationType.TICKET.name());
    conversation.setTicketId(TICKET_ID);
    conversation.setTicketAssigneeId(assigneeId);
    conversation.setParticipantAId(OPERATOR_ID);
    conversation.setParticipantBId(5L);
    return conversation;
  }
}
