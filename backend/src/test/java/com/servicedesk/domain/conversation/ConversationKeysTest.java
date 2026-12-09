package com.servicedesk.domain.conversation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 会话唯一键生成规则的单元测试。
 *
 * <p>
 * 属于领域层测试。守两条契约：工单键包含接单工程师快照；直聊键与谁先发起无关。
 * </p>
 */
class ConversationKeysTest {

  @Test
  @DisplayName("工单键：包含工单与接单工程师")
  void shouldBuildTicketKey() {
    assertThat(ConversationKeys.ofTicket(101L, 2L)).isEqualTo("T:101:2");
  }

  @Test
  @DisplayName("直聊键：按用户 ID 升序，双方发起得到同一个键")
  void shouldBuildSameDirectKeyRegardlessOfOrder() {
    assertThat(ConversationKeys.ofDirect(2L, 3L)).isEqualTo("D:2:3");
    assertThat(ConversationKeys.ofDirect(3L, 2L)).isEqualTo("D:2:3");
  }

  @Test
  @DisplayName("缺少 ID：快速失败，不生成半截键")
  void shouldRejectNullIds() {
    assertThatThrownBy(() -> ConversationKeys.ofTicket(null, 2L))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> ConversationKeys.ofDirect(2L, null))
        .isInstanceOf(NullPointerException.class);
  }
}
