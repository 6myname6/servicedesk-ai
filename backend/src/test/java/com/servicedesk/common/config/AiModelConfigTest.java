package com.servicedesk.common.config;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AI 模型装配测试，只验证配置绑定与 Bean 存在，不发起真实网络请求。
 *
 * <p>
 * 属于配置层测试。真实调用放在后续的 {@code AiGateway} 烟测里，
 * 这里如果连外网，会让本地无 Key 或断网时整条测试链失败。
 * </p>
 */
@SpringBootTest
class AiModelConfigTest {

  /** AI 配置，验证 yml 绑定结果。 */
  @Autowired
  private AiProperties properties;

  /** 文本模型，按类型注入应拿到 {@code @Primary} 的 chatModel。 */
  @Autowired
  private ChatModel chatModel;

  /** 向量模型。 */
  @Autowired
  private EmbeddingModel embeddingModel;

  /**
   * 校验模型名、维度、超时与阈值按 yml 绑定，且两个 Bean 都可注入。
   *
   * <p>
   * 视觉模型按请求切 modelName，不再单独建 Bean，因此这里只断言配置项存在。
   * </p>
   */
  @Test
  @DisplayName("模型配置：文本 / 向量按 yml 绑定且 Bean 可用，视觉只校验配置")
  void shouldBindModels() {
    assertThat(properties.chat().baseUrl()).isNotBlank();
    assertThat(properties.chat().model()).isEqualTo("qwen-plus");
    assertThat(properties.chat().temperature()).isEqualTo(0.2);
    assertThat(properties.chat().timeout()).isEqualTo(Duration.ofSeconds(60));
    assertThat(properties.vision().model()).isEqualTo("qwen-vl-plus");
    assertThat(properties.embedding().model()).isEqualTo("text-embedding-v4");
    assertThat(properties.embedding().dimensions()).isEqualTo(1024);
    assertThat(properties.embedding().batchSize()).isEqualTo(10);
    assertThat(properties.timeout().classify()).isEqualTo(Duration.ofSeconds(60));
    assertThat(properties.timeout().suggest()).isEqualTo(Duration.ofSeconds(60));
    assertThat(properties.timeout().rag()).isEqualTo(Duration.ofSeconds(60));
    assertThat(properties.timeout().agentStep()).isEqualTo(Duration.ofSeconds(60));
    assertThat(properties.classify().confidenceThreshold()).isEqualTo(0.65);

    assertThat(chatModel).isNotNull();
    assertThat(embeddingModel).isNotNull();
  }
}
