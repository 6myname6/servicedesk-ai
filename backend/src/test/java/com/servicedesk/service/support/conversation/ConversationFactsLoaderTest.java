package com.servicedesk.service.support.conversation;

import com.servicedesk.domain.conversation.ConversationFacts;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.ConversationType;
import com.servicedesk.entity.enums.TicketStatus;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TeamMapper;
import com.servicedesk.mapper.TicketMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 会话事实加载器的单元测试。
 *
 * <p>
 * 属于业务支撑层测试，用 Mockito 隔离三张表，守两类契约：
 * 工单终态/改派/缺失时只读；直聊停用或关系解除时只读。
 * </p>
 */
@ExtendWith(MockitoExtension.class)
class ConversationFactsLoaderTest {

  /** 报修人用户 ID。 */
  private static final Long REPORTER_ID = 5L;

  /** 接单工程师用户 ID。 */
  private static final Long ENGINEER_ID = 2L;

  /** 另一个工程师用户 ID，用于模拟改派。 */
  private static final Long OTHER_ENGINEER_ID = 3L;

  /** 工单 ID。 */
  private static final Long TICKET_ID = 101L;

  /** 工单 Mapper 替身。 */
  @Mock
  private TicketMapper ticketMapper;

  /** 用户 Mapper 替身。 */
  @Mock
  private SysUserMapper sysUserMapper;

  /** 团队 Mapper 替身。 */
  @Mock
  private TeamMapper teamMapper;

  /** 关系判定器替身。 */
  @Mock
  private ConversationRelationResolver relationResolver;

  /** 被测加载器。 */
  @InjectMocks
  private ConversationFactsLoader factsLoader;

  @Test
  @DisplayName("工单会话：处理中且接单人未变，可写")
  void shouldBeWritableWhenTicketInProgress() {
    Conversation conversation = buildTicketConversation(ENGINEER_ID);
    when(ticketMapper.selectById(TICKET_ID))
        .thenReturn(buildTicket(TicketStatus.IN_PROGRESS, ENGINEER_ID));

    ConversationFacts facts = factsLoader.load(conversation);

    assertThat(facts.isReadOnly()).isFalse();
    assertThat(facts.includes(REPORTER_ID)).isTrue();
    assertThat(facts.includes(ENGINEER_ID)).isTrue();
  }

  @Test
  @DisplayName("工单会话：改派后只读")
  void shouldBeReadOnlyWhenTicketReassigned() {
    when(ticketMapper.selectById(TICKET_ID))
        .thenReturn(buildTicket(TicketStatus.ASSIGNED, OTHER_ENGINEER_ID));

    ConversationFacts facts = factsLoader.load(buildTicketConversation(ENGINEER_ID));

    assertThat(facts.isReadOnly()).isTrue();
  }

  @Test
  @DisplayName("工单会话：工单查不到时只读，不放行发送")
  void shouldBeReadOnlyWhenTicketMissing() {
    when(ticketMapper.selectById(TICKET_ID)).thenReturn(null);

    ConversationFacts facts = factsLoader.load(buildTicketConversation(ENGINEER_ID));

    assertThat(facts.isReadOnly()).isTrue();
    assertThat(facts.ticketStatus()).isNull();
  }

  @Test
  @DisplayName("直聊：双方启用且关系成立，可写")
  void shouldBeWritableWhenDirectRelationValid() {
    when(sysUserMapper.selectById(ENGINEER_ID)).thenReturn(buildUser(ENGINEER_ID, 1));
    when(sysUserMapper.selectById(REPORTER_ID)).thenReturn(buildUser(REPORTER_ID, 1));
    when(relationResolver.isValid(anyUser(ENGINEER_ID), anyUser(REPORTER_ID))).thenReturn(true);

    ConversationFacts facts = factsLoader.load(buildDirectConversation());

    assertThat(facts.isReadOnly()).isFalse();
  }

  @Test
  @DisplayName("直聊：任一方停用时只读，不再判关系")
  void shouldBeReadOnlyWhenDirectParticipantInactive() {
    when(sysUserMapper.selectById(ENGINEER_ID)).thenReturn(buildUser(ENGINEER_ID, 1));
    when(sysUserMapper.selectById(REPORTER_ID)).thenReturn(buildUser(REPORTER_ID, 0));

    ConversationFacts facts = factsLoader.load(buildDirectConversation());

    assertThat(facts.isReadOnly()).isTrue();
    verifyNoInteractions(relationResolver);
  }

  @Test
  @DisplayName("直聊：关系解除后只读")
  void shouldBeReadOnlyWhenDirectRelationInvalid() {
    when(sysUserMapper.selectById(ENGINEER_ID)).thenReturn(buildUser(ENGINEER_ID, 1));
    when(sysUserMapper.selectById(REPORTER_ID)).thenReturn(buildUser(REPORTER_ID, 1));
    when(relationResolver.isValid(anyUser(ENGINEER_ID), anyUser(REPORTER_ID))).thenReturn(false);

    ConversationFacts facts = factsLoader.load(buildDirectConversation());

    assertThat(facts.isReadOnly()).isTrue();
  }

  /**
   * 构造工单会话：报修人 5、接单工程师可变。
   *
   * @param snapshotAssignee 建会话时的接单工程师
   * @return 工单会话实体
   */
  private Conversation buildTicketConversation(Long snapshotAssignee) {
    Conversation conversation = new Conversation();
    conversation.setId(31L);
    conversation.setType(ConversationType.TICKET.name());
    conversation.setTicketId(TICKET_ID);
    conversation.setTicketAssigneeId(snapshotAssignee);
    conversation.setParticipantAId(ENGINEER_ID);
    conversation.setParticipantBId(REPORTER_ID);
    return conversation;
  }

  /**
   * 构造直聊会话：参与方固定为工程师 2 与报修人 5，仅用于测试事实加载。
   *
   * @return 直聊会话实体
   */
  private Conversation buildDirectConversation() {
    Conversation conversation = new Conversation();
    conversation.setId(45L);
    conversation.setType(ConversationType.DIRECT.name());
    conversation.setParticipantAId(ENGINEER_ID);
    conversation.setParticipantBId(REPORTER_ID);
    return conversation;
  }

  /**
   * 构造工单。
   *
   * @param status     工单状态
   * @param assigneeId 当前接单工程师
   * @return 工单实体
   */
  private Ticket buildTicket(TicketStatus status, Long assigneeId) {
    Ticket ticket = new Ticket();
    ticket.setId(TICKET_ID);
    ticket.setStatus(status.name());
    ticket.setReporterId(REPORTER_ID);
    ticket.setAssigneeId(assigneeId);
    return ticket;
  }

  /**
   * 构造账号。
   *
   * @param id     用户 ID
   * @param status 状态：1 启用 / 0 停用
   * @return 账号实体
   */
  private SysUser buildUser(Long id, int status) {
    SysUser user = new SysUser();
    user.setId(id);
    user.setStatus(status);
    return user;
  }

  /**
   * Mockito 参数匹配器：匹配指定 ID 的账号实体。
   *
   * <p>
   * 实体没有重写 equals，必须用属性匹配，不能直接传对象实例。
   * </p>
   *
   * @param id 期望的用户 ID
   * @return 匹配器占位对象
   */
  private SysUser anyUser(Long id) {
    return org.mockito.ArgumentMatchers.argThat(user -> user != null && id.equals(user.getId()));
  }
}
