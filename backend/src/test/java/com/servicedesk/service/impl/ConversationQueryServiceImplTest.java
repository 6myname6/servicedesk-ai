package com.servicedesk.service.impl;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.servicedesk.common.api.PageResult;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.domain.conversation.ConversationFacts;
import com.servicedesk.dto.request.conversation.ConversationMessageQueryRequest;
import com.servicedesk.dto.request.conversation.ConversationQueryRequest;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.ConversationMessage;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Team;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.ConversationType;
import com.servicedesk.entity.enums.MessageType;
import com.servicedesk.entity.enums.TicketStatus;
import com.servicedesk.mapper.ConversationMapper;
import com.servicedesk.mapper.ConversationMessageMapper;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TeamMapper;
import com.servicedesk.mapper.TicketMapper;
import com.servicedesk.service.support.conversation.ConversationAccessGuard;
import com.servicedesk.service.support.conversation.ConversationAssembler;
import com.servicedesk.service.support.conversation.ConversationFactsLoader;
import com.servicedesk.service.support.conversation.ConversationWriter;
import com.servicedesk.vo.ContactVO;
import com.servicedesk.vo.ConversationMessageVO;
import com.servicedesk.vo.ConversationVO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.apache.ibatis.builder.MapperBuilderAssistant;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 私信查询服务的单元测试。
 *
 * <p>
 * 属于业务实现层测试。按失败原因分组：非参与方 404、未派单空分页、
 * 会话列表装配、报修人可联系人生成。
 * </p>
 */
@ExtendWith(MockitoExtension.class)
class ConversationQueryServiceImplTest {

  /** 当前用户 ID。 */
  private static final Long OPERATOR_ID = 2L;

  /** 对方用户 ID。 */
  private static final Long PEER_ID = 5L;

  /** 会话 ID。 */
  private static final Long CONVERSATION_ID = 31L;

  /** 工单 ID。 */
  private static final Long TICKET_ID = 101L;

  /** 访问守卫替身。 */
  @Mock
  private ConversationAccessGuard accessGuard;

  /** 会话 Mapper 替身。 */
  @Mock
  private ConversationMapper conversationMapper;

  /** 消息 Mapper 替身。 */
  @Mock
  private ConversationMessageMapper messageMapper;

  /** 会话创建器替身。 */
  @Mock
  private ConversationWriter conversationWriter;

  /** 事实加载器替身。 */
  @Mock
  private ConversationFactsLoader factsLoader;

  /** 工单 Mapper 替身。 */
  @Mock
  private TicketMapper ticketMapper;

  /** 用户 Mapper 替身。 */
  @Mock
  private SysUserMapper sysUserMapper;

  /** 团队 Mapper 替身。 */
  @Mock
  private TeamMapper teamMapper;

  /** 被测服务。 */
  private ConversationQueryServiceImpl service;

  /**
   * 初始化 LambdaQueryWrapper 依赖的实体表缓存。
   *
   * <p>纯单测没有 Spring 上下文，服务内部构建的 Lambda 条件需要提前注册表元数据。</p>
   */
  @BeforeAll
  static void initTableInfo() {
    MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
    TableInfoHelper.initTableInfo(assistant, Conversation.class);
    TableInfoHelper.initTableInfo(assistant, ConversationMessage.class);
    TableInfoHelper.initTableInfo(assistant, Ticket.class);
    TableInfoHelper.initTableInfo(assistant, SysUser.class);
    TableInfoHelper.initTableInfo(assistant, Team.class);
  }

  /**
   * 每个用例前重建服务并写入登录态。
   */
  @BeforeEach
  void setUp() {
    service = new ConversationQueryServiceImpl(accessGuard, conversationMapper, messageMapper,
        conversationWriter, factsLoader, new ConversationAssembler(), ticketMapper,
        sysUserMapper, teamMapper);
    UserContext.set(new LoginUser(OPERATOR_ID, "rep1", "李报修", "REPORTER", null));
  }

  /**
   * 每个用例后清理登录态。
   */
  @AfterEach
  void tearDown() {
    UserContext.clear();
  }

  @Test
  @DisplayName("按会话查消息：非参与方 404")
  void shouldRejectMessagesForNonParticipant() {
    when(accessGuard.requireParticipant(CONVERSATION_ID,
        new LoginUser(OPERATOR_ID, "rep1", "李报修", "REPORTER", null)))
        .thenThrow(new BusinessException(404, ConversationAccessGuard.MSG_NOT_FOUND));

    BusinessException exception = catchThrowableOfType(
        () -> service.pageMessages(CONVERSATION_ID, messageQuery()), BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(404);
    verifyNoInteractions(messageMapper);
  }

  @Test
  @DisplayName("按工单查消息：非对话双方 404")
  void shouldRejectTicketMessagesForNonParticipant() {
    when(ticketMapper.selectById(TICKET_ID))
        .thenReturn(buildTicket(TicketStatus.IN_PROGRESS, 9L, 8L));

    BusinessException exception = catchThrowableOfType(
        () -> service.pageTicketMessages(TICKET_ID, messageQuery()), BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(404);
    verifyNoInteractions(conversationWriter);
  }

  @Test
  @DisplayName("按工单查消息：未派单返回 409")
  void shouldRejectMessagesWhenTicketUnassigned() {
    when(ticketMapper.selectById(TICKET_ID))
        .thenReturn(buildTicket(TicketStatus.NEW, OPERATOR_ID, null));

    BusinessException exception = catchThrowableOfType(
        () -> service.pageTicketMessages(TICKET_ID, messageQuery()), BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(409);
    verifyNoInteractions(conversationWriter);
  }

  @Test
  @DisplayName("会话列表：装配对方、工单号与只读标记")
  void shouldAssembleConversationPage() {
    Conversation conversation = buildConversation();
    Page<Conversation> page = new Page<>(1, 20);
    page.setRecords(List.of(conversation));
    page.setTotal(1);
    ConversationFacts facts = new ConversationFacts(ConversationType.TICKET, OPERATOR_ID, PEER_ID,
        OPERATOR_ID, OPERATOR_ID, TicketStatus.IN_PROGRESS, true, true);
    ConversationMessage last = buildLastMessage();
    SysUser peer = buildUser(PEER_ID, "李报修", "REPORTER");
    Ticket ticket = buildTicket(TicketStatus.IN_PROGRESS, OPERATOR_ID, OPERATOR_ID);

    when(conversationMapper.selectPage(any(), any())).thenReturn(page);
    when(factsLoader.loadAll(List.of(conversation))).thenReturn(Map.of(CONVERSATION_ID, facts));
    when(messageMapper.selectLastByConversationIds(List.of(CONVERSATION_ID)))
        .thenReturn(List.of(last));
    when(sysUserMapper.selectByIds(any())).thenReturn(List.of(peer));
    when(ticketMapper.selectByIds(any())).thenReturn(List.of(ticket));

    PageResult<ConversationVO> result = service.pageConversations(conversationQuery());

    assertThat(result.getTotal()).isEqualTo(1);
    ConversationVO vo = result.getRecords().get(0);
    assertThat(vo.getId()).isEqualTo(CONVERSATION_ID);
    assertThat(vo.getPeerId()).isEqualTo(PEER_ID);
    assertThat(vo.getPeerName()).isEqualTo("李报修");
    assertThat(vo.getTicketNo()).isEqualTo("TK202612090001");
    assertThat(vo.isReadonly()).isFalse();
    assertThat(vo.getLastMessage().content()).isEqualTo("你好");
  }

  @Test
  @DisplayName("会话列表：只有直聊会话时按 null 工单安全装配")
  void shouldAssembleDirectConversationWithoutTicket() {
    Conversation conversation = buildConversation();
    conversation.setType(ConversationType.DIRECT.name());
    conversation.setTicketId(null);
    conversation.setTicketAssigneeId(null);
    Page<Conversation> page = new Page<>(1, 20);
    page.setRecords(List.of(conversation));
    page.setTotal(1);
    ConversationFacts facts = new ConversationFacts(ConversationType.DIRECT, OPERATOR_ID, PEER_ID,
        null, null, null, true, true);
    ConversationMessage last = buildLastMessage();
    SysUser peer = buildUser(PEER_ID, "王主管", "SUPERVISOR");

    when(conversationMapper.selectPage(any(), any())).thenReturn(page);
    when(factsLoader.loadAll(List.of(conversation))).thenReturn(Map.of(CONVERSATION_ID, facts));
    when(messageMapper.selectLastByConversationIds(List.of(CONVERSATION_ID)))
        .thenReturn(List.of(last));
    when(sysUserMapper.selectByIds(any())).thenReturn(List.of(peer));

    PageResult<ConversationVO> result = service.pageConversations(conversationQuery());

    assertThat(result.getRecords()).hasSize(1);
    ConversationVO vo = result.getRecords().get(0);
    assertThat(vo.getType()).isEqualTo(ConversationType.DIRECT.name());
    assertThat(vo.getTicketId()).isNull();
    assertThat(vo.getTicketNo()).isNull();
    assertThat(vo.getPeerName()).isEqualTo("王主管");
    verifyNoInteractions(ticketMapper);
  }

  @Test
  @DisplayName("可联系人：报修人看到未终结工单的接单工程师")
  void shouldListTicketContactForReporter() {
    Ticket ticket = buildTicket(TicketStatus.IN_PROGRESS, OPERATOR_ID, PEER_ID);
    ticket.setTicketNo("TK202612090001");
    SysUser peer = buildUser(PEER_ID, "张工", "ENGINEER");

    when(conversationMapper.selectList(any())).thenReturn(List.of());
    when(ticketMapper.selectList(any())).thenReturn(List.of(ticket));
    when(sysUserMapper.selectByIds(any())).thenReturn(List.of(peer));

    List<ContactVO> contacts = service.listContacts();

    assertThat(contacts).hasSize(1);
    ContactVO contact = contacts.get(0);
    assertThat(contact.getKind()).isEqualTo(ConversationType.TICKET.name());
    assertThat(contact.getUserId()).isEqualTo(PEER_ID);
    assertThat(contact.getTicketId()).isEqualTo(TICKET_ID);
    assertThat(contact.getConversationId()).isNull();
  }

  /**
   * 构造会话。
   *
   * @return 工单会话
   */
  private Conversation buildConversation() {
    Conversation conversation = new Conversation();
    conversation.setId(CONVERSATION_ID);
    conversation.setType(ConversationType.TICKET.name());
    conversation.setTicketId(TICKET_ID);
    conversation.setTicketAssigneeId(OPERATOR_ID);
    conversation.setParticipantAId(OPERATOR_ID);
    conversation.setParticipantBId(PEER_ID);
    conversation.setLastMessageAt(LocalDateTime.of(2026, 12, 9, 10, 0));
    return conversation;
  }

  /**
   * 构造最后一条消息。
   *
   * @return 消息实体
   */
  private ConversationMessage buildLastMessage() {
    ConversationMessage message = new ConversationMessage();
    message.setId(701L);
    message.setConversationId(CONVERSATION_ID);
    message.setSenderId(OPERATOR_ID);
    message.setType(MessageType.TEXT.name());
    message.setContent("你好");
    message.setCreatedAt(LocalDateTime.of(2026, 12, 9, 10, 0));
    return message;
  }

  /**
   * 构造工单。
   *
   * @param status     工单状态
   * @param reporterId 报修人
   * @param assigneeId 接单工程师，可为 null
   * @return 工单实体
   */
  private Ticket buildTicket(TicketStatus status, Long reporterId, Long assigneeId) {
    Ticket ticket = new Ticket();
    ticket.setId(TICKET_ID);
    ticket.setTicketNo("TK202612090001");
    ticket.setStatus(status.name());
    ticket.setReporterId(reporterId);
    ticket.setAssigneeId(assigneeId);
    return ticket;
  }

  /**
   * 构造账号。
   *
   * @param id          用户 ID
   * @param displayName 显示名
   * @param role        角色
   * @return 账号实体
   */
  private SysUser buildUser(Long id, String displayName, String role) {
    SysUser user = new SysUser();
    user.setId(id);
    user.setDisplayName(displayName);
    user.setRole(role);
    user.setStatus(1);
    return user;
  }

  /**
   * 构造消息分页入参。
   *
   * @return 分页参数
   */
  private ConversationMessageQueryRequest messageQuery() {
    ConversationMessageQueryRequest query = new ConversationMessageQueryRequest();
    query.setPage(1);
    query.setSize(20);
    return query;
  }

  /**
   * 构造会话分页入参。
   *
   * @return 分页参数
   */
  private ConversationQueryRequest conversationQuery() {
    ConversationQueryRequest query = new ConversationQueryRequest();
    query.setPage(1);
    query.setSize(20);
    return query;
  }
}
