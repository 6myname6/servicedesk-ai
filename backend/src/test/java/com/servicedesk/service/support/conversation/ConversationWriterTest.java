package com.servicedesk.service.support.conversation;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Ticket;
import com.servicedesk.mapper.ConversationMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 会话创建器的单元测试。
 *
 * <p>
 * 属于业务支撑层测试。守四件事：已有会话复用、工单键含接单快照、
 * 直聊键与发起顺序无关、唯一键冲突后重查。
 * </p>
 */
@ExtendWith(MockitoExtension.class)
class ConversationWriterTest {

  /** 固定时钟。 */
  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.parse("2026-12-09T10:00:00Z"), ZoneId.of("Asia/Shanghai"));

  /** 会话 Mapper 替身。 */
  @Mock
  private ConversationMapper conversationMapper;

  /** 被测创建器。 */
  private ConversationWriter writer;

  /**
   * 初始化 MyBatis-Plus 表元数据。
   *
   * <p>{@code LambdaQueryWrapper} 在构建条件时依赖实体表缓存，纯单测没有 Spring 上下文，
   * 必须显式初始化一次，否则抛「can not find lambda cache」。</p>
   */
  @BeforeAll
  static void initTableInfo() {
    TableInfoHelper.initTableInfo(
        new MapperBuilderAssistant(new MybatisConfiguration(), ""), Conversation.class);
  }

  /**
   * 每个用例前重建创建器。
   */
  @BeforeEach
  void setUp() {
    writer = new ConversationWriter(conversationMapper, FIXED_CLOCK);
  }

  @Test
  @DisplayName("已有会话：直接复用，不插入")
  void shouldReuseExistingConversation() {
    Conversation existing = new Conversation();
    existing.setId(31L);
    when(conversationMapper.selectOne(any())).thenReturn(existing);

    Conversation result = writer.getOrCreateTicket(buildTicket(2L));

    assertThat(result).isSameAs(existing);
    verify(conversationMapper, org.mockito.Mockito.never()).insert(any(Conversation.class));
  }

  @Test
  @DisplayName("工单会话：键含接单快照，参与方按 ID 升序")
  void shouldCreateTicketConversation() {
    when(conversationMapper.selectOne(any())).thenReturn(null);
    doAnswer(invocation -> {
      Conversation conversation = invocation.getArgument(0);
      conversation.setId(31L);
      return 1;
    }).when(conversationMapper).insert(any(Conversation.class));

    Conversation result = writer.getOrCreateTicket(buildTicket(2L));

    assertThat(result.getConversationKey()).isEqualTo("T:101:2");
    assertThat(result.getType()).isEqualTo("TICKET");
    assertThat(result.getParticipantAId()).isEqualTo(2L);
    assertThat(result.getParticipantBId()).isEqualTo(5L);
    assertThat(result.getTicketAssigneeId()).isEqualTo(2L);
  }

  @Test
  @DisplayName("直聊会话：双方顺序不同仍落同一个键")
  void shouldCreateDirectConversationWithSortedParticipants() {
    when(conversationMapper.selectOne(any())).thenReturn(null);
    doAnswer(invocation -> {
      Conversation conversation = invocation.getArgument(0);
      conversation.setId(45L);
      return 1;
    }).when(conversationMapper).insert(any(Conversation.class));

    Conversation result = writer.getOrCreateDirect(buildUser(5L), buildUser(2L));

    assertThat(result.getConversationKey()).isEqualTo("D:2:5");
    assertThat(result.getParticipantAId()).isEqualTo(2L);
    assertThat(result.getParticipantBId()).isEqualTo(5L);
    assertThat(result.getTicketId()).isNull();
    assertThat(result.getTicketAssigneeId()).isNull();
  }

  @Test
  @DisplayName("并发冲突：捕获唯一键异常后重查并复用")
  void shouldReloadAfterDuplicateKey() {
    Conversation existing = new Conversation();
    existing.setId(31L);
    when(conversationMapper.selectOne(any())).thenReturn(null, existing);
    when(conversationMapper.insert(any(Conversation.class)))
        .thenThrow(new DuplicateKeyException("uk_conversation_key"));

    Conversation result = writer.getOrCreateTicket(buildTicket(2L));

    assertThat(result).isSameAs(existing);
  }

  /**
   * 构造已派单工单。
   *
   * @param assigneeId 接单工程师 ID
   * @return 工单实体
   */
  private Ticket buildTicket(Long assigneeId) {
    Ticket ticket = new Ticket();
    ticket.setId(101L);
    ticket.setReporterId(5L);
    ticket.setAssigneeId(assigneeId);
    ticket.setStatus("ASSIGNED");
    return ticket;
  }

  /**
   * 构造账号。
   *
   * @param id 用户 ID
   * @return 账号实体
   */
  private SysUser buildUser(Long id) {
    SysUser user = new SysUser();
    user.setId(id);
    user.setStatus(1);
    return user;
  }
}
