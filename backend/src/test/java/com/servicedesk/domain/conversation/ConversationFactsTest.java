package com.servicedesk.domain.conversation;

import com.servicedesk.entity.enums.ConversationType;
import com.servicedesk.entity.enums.TicketStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ConversationFacts} 的访问判定测试。
 *
 * <p>
 * 按失败原因分三组：参与方判定、工单会话只读、直聊会话只读。
 * 只测规则真值表，不测 getter，也不启动 Spring。
 * </p>
 */
class ConversationFactsTest {

  @Test
  @DisplayName("参与方判定：双方命中，第三方与 null 不命中")
  void includesOnlyParticipants() {
    ConversationFacts facts = ticketFacts(TicketStatus.IN_PROGRESS, 2L, 2L);
    assertTrue(facts.includes(2L));
    assertTrue(facts.includes(5L));
    assertFalse(facts.includes(9L));
    assertFalse(facts.includes(null));
  }

  @Test
  @DisplayName("工单会话：处理中且接单人未变时可写")
  void ticketWritable() {
    assertFalse(ticketFacts(TicketStatus.IN_PROGRESS, 2L, 2L).isReadOnly());
  }

  @Test
  @DisplayName("工单会话：三个终态都只读")
  void ticketTerminalReadOnly() {
    assertTrue(ticketFacts(TicketStatus.CLOSED, 2L, 2L).isReadOnly());
    assertTrue(ticketFacts(TicketStatus.REJECTED, 2L, 2L).isReadOnly());
    assertTrue(ticketFacts(TicketStatus.CANCELLED, 2L, 2L).isReadOnly());
  }

  @Test
  @DisplayName("工单会话：改派、未派单或工单缺失时只读")
  void ticketAssigneeChangedReadOnly() {
    assertTrue(ticketFacts(TicketStatus.ASSIGNED, 2L, 3L).isReadOnly());
    assertTrue(ticketFacts(TicketStatus.NEW, 2L, null).isReadOnly());
    assertTrue(ticketFacts(null, 2L, 2L).isReadOnly());
  }

  @Test
  @DisplayName("直聊：双方启用且关系有效时可写")
  void directWritable() {
    assertFalse(directFacts(true, true).isReadOnly());
  }

  @Test
  @DisplayName("直聊：任一方停用或关系解除时只读")
  void directReadOnly() {
    assertTrue(directFacts(false, true).isReadOnly());
    assertTrue(directFacts(true, false).isReadOnly());
    assertTrue(directFacts(false, false).isReadOnly());
  }

  @Test
  @DisplayName("平台会话：租户启用且联系人可用时可写，否则只读")
  void platformReadOnly() {
    assertFalse(platformFacts(true).isReadOnly());
    assertTrue(platformFacts(false).isReadOnly());
  }

  /**
   * 构造工单会话事实。
   *
   * @param status   工单状态，可为 null
   * @param snapshot 建会话时的接单工程师快照
   * @param current  工单当前接单工程师
   * @return 参与方固定为 2 与 5 的工单会话事实
   */
  private ConversationFacts ticketFacts(TicketStatus status, Long snapshot, Long current) {
    return new ConversationFacts(ConversationType.TICKET, 2L, 5L,
        snapshot, current, status, true, true);
  }

  /**
   * 构造直聊会话事实。
   *
   * @param active        双方是否都启用
   * @param relationValid 关系是否仍成立
   * @return 参与方固定为 2 与 3 的直聊事实
   */
  private ConversationFacts directFacts(boolean active, boolean relationValid) {
    return new ConversationFacts(ConversationType.DIRECT, 2L, 3L,
        null, null, null, active, relationValid);
  }

  /**
   * 构造平台会话事实。
   *
   * @param active 租户启用且企业联系人可用
   * @return 参与方固定为平台管理员 1 与企业联系人 8 的平台会话事实
   */
  private ConversationFacts platformFacts(boolean active) {
    return new ConversationFacts(ConversationType.PLATFORM, 1L, 8L,
        null, null, null, active, active);
  }
}
