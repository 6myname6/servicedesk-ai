package com.servicedesk.common.config;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实模型连通性烟测，默认跳过，不参与 {@code mvn test} 的常规回归。
 *
 * <p>
 * 验证三件事：Key 与 base-url 可用、qwen-plus 能返回文本、
 * text-embedding-v4 返回的向量维度确实是 1024（与 {@code kb_chunk} 对齐）。
 * 需要外网与真实 Key，因此用环境变量显式开启：
 * </p>
 *
 * <pre>{@code
 * AI_LIVE_TEST=true mvn -Dtest=AiModelLiveSmokeTest test
 * }</pre>
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "AI_LIVE_TEST", matches = "true")
class AiModelLiveSmokeTest {

  /** 文本模型。 */
  @Autowired
  private ChatModel chatModel;

  /** 向量模型。 */
  @Autowired
  private EmbeddingModel embeddingModel;

  /**
   * 调用一次文本模型与一次向量模型，断言返回非空且维度为 1024。
   */
  @Test
  @DisplayName("真实调用：文本模型可用，向量维度为 1024")
  void shouldCallRealModels() {
    String answer = chatModel.chat("只回复两个字：收到");
    assertThat(answer).isNotBlank();

    Response<Embedding> response = embeddingModel.embed("空压机开机后金属摩擦异响");
    assertThat(response.content().dimension()).isEqualTo(1024);
  }
}
