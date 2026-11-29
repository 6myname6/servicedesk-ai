package com.servicedesk.common.config;

import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 空 Key 启动测试：验证没有配置百炼 Key 时应用仍能启动。
 *
 * <p>
 * 用独立上下文覆盖 {@code ai.chat.api-key} 与 {@code ai.embedding.api-key} 为空，
 * 断言 {@link AiProperties#configured()} 为 false 且模型 Bean 已装配；
 * 真正的 503 由调用层负责，不在配置层抛异常。
 * </p>
 */
@SpringBootTest(properties = {"ai.chat.api-key=", "ai.embedding.api-key="})
class AiModelConfigBlankKeyTest {

  /** AI 配置，Key 应为空。 */
  @Autowired
  private AiProperties properties;

  /** 文本模型，Key 为空时也应存在，只是调用会失败。 */
  @Autowired
  private ChatModel chatModel;

  /**
   * Key 为空时上下文仍能加载，configured() 返回 false。
   */
  @Test
  @DisplayName("模型配置：Key 为空时应用仍启动，configured() 为 false")
  void shouldStartWithoutKey() {
    assertThat(properties.configured()).isFalse();
    assertThat(chatModel).isNotNull();
  }
}
