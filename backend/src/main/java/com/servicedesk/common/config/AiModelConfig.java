package com.servicedesk.common.config;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiEmbeddingModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.time.Duration;
import java.util.Objects;

/**
 * AI 模型装配：文本、流式文本与 Embedding 三个 Bean。
 *
 * <p>
 * 属于公共配置层。职责只有一件——把 {@link AiProperties} 变成可注入的模型实例，
 * 业务代码不允许自己 {@code new} 模型，也不允许直接读 {@code ai.*} 配置。
 * 供应商是阿里云百炼的 OpenAI 兼容端点，因此统一使用 {@code langchain4j-open-ai}。
 * </p>
 *
 * <p>
 * 视觉模型不再单独建 Bean（2026-11-30 决策）：视觉与文本同供应商、同 Key、同 baseUrl，
 * 由 {@code AiGateway} 在请求上用 {@code modelName(ai.vision.model)} 切换，避免两个
 * HttpClient 实例，也避免为 {@code @Qualifier} 引入全局 Lombok 配置。
 * 若将来视觉独立成供应商或需要单独的连接级超时，再恢复独立 Bean。
 * </p>
 *
 * <p>
 * 三个关键约束：
 * </p>
 * <ul>
 *   <li>Key 为空时仍创建 Bean，调用层发现 {@link AiProperties#configured()} 为 false 再返回 503，
 *       避免本地无 Key 时应用起不来、集成测试依赖外网；</li>
 *   <li>模型级超时取各场景最大值，场景级 8s / 10s / 30s 由调用层控制，
 *       否则一个模型实例无法同时满足三种时限；</li>
 *   <li>Embedding 维度必须是 1024，与 {@code kb_chunk.embedding vector(1024)} 一致，不一致直接启动失败，
 *       不允许带着错误维度跑起来后才发现检索全错。</li>
 * </ul>
 */
@Slf4j
@Configuration
public class AiModelConfig {

  /** 向量维度，与 PG 的 {@code kb_chunk.embedding vector(1024)} 绑定，改动必须整库重算。 */
  private static final int EMBEDDING_DIMENSIONS = 1024;

  /** 模型级默认重试次数；重试统一放调用层，避免模型自带重试把一次超时放大成三倍。 */
  private static final int DEFAULT_MAX_RETRIES = 0;

  /** 模型级读超时，取场景超时的最大值；场景级 8s / 10s 由调用层控制。 */
  private static final Duration MODEL_TIMEOUT = Duration.ofSeconds(30);

  /**
   * 文本模型，分类、摘要、推荐与 Agent 默认使用。
   *
   * @param properties AI 配置
   * @return 文本 ChatModel，标注 {@code @Primary}，按类型注入时默认取它
   */
  @Bean
  @Primary
  public ChatModel chatModel(AiProperties properties) {
    warnIfChatKeyMissing(properties);
    AiProperties.Chat chat = properties.chat();
    return buildChat(chat, chat.model(), chat.temperature(),
        Objects.requireNonNullElse(chat.timeout(), MODEL_TIMEOUT));
  }

  /**
   * 流式文本模型，对话模式流式问答（接口 7.7）使用。
   *
   * <p>
   * 与文本模型同供应商、同 Key、同模型名与采样参数，只把调用方式换成流式回调；
   * 场景超时与计量仍由 {@code AiGateway} 统一控制，这里只设置模型级读超时与重试次数。
   * </p>
   *
   * @param properties AI 配置
   * @return 流式 ChatModel
   */
  @Bean
  public StreamingChatModel streamingChatModel(AiProperties properties) {
    warnIfChatKeyMissing(properties);
    AiProperties.Chat chat = properties.chat();
    return OpenAiStreamingChatModel.builder()
        .baseUrl(chat.baseUrl())
        .apiKey(chat.apiKey())
        .modelName(chat.model())
        .temperature(chat.temperature())
        .timeout(Objects.requireNonNullElse(chat.timeout(), MODEL_TIMEOUT))
        // 流式模型不支持自动重试：一次失败重试会放大首字延迟，重试统一由前端发起
        .logRequests(chat.logRequests())
        .logResponses(false)
        .build();
  }

  /**
   * Embedding 模型，维度固定 1024。
   *
   * @param properties AI 配置
   * @return 向量模型
   * @throws IllegalStateException 配置的维度不是 1024 时抛出，阻止带错配置启动
   */
  @Bean
  public EmbeddingModel embeddingModel(AiProperties properties) {
    AiProperties.Embedding embedding = properties.embedding();
    if (!Integer.valueOf(EMBEDDING_DIMENSIONS).equals(embedding.dimensions())) {
      throw new IllegalStateException(
          "ai.embedding.dimensions 必须为 " + EMBEDDING_DIMENSIONS + "，与 kb_chunk.embedding vector(1024) 保持一致");
    }
    if (embedding.apiKey() == null || embedding.apiKey().isBlank()) {
      log.warn("ai.embedding.api-key 未配置，知识库索引与检索将返回 503");
    }
    return OpenAiEmbeddingModel.builder()
        .baseUrl(embedding.baseUrl())
        .apiKey(embedding.apiKey())
        .modelName(embedding.model())
        .dimensions(embedding.dimensions())
        .timeout(Objects.requireNonNullElse(embedding.timeout(), MODEL_TIMEOUT))
        .maxRetries(Objects.requireNonNullElse(embedding.maxRetries(), DEFAULT_MAX_RETRIES))
        .logRequests(embedding.logRequests())
        .logResponses(false)
        .build();
  }

  /**
   * 按配置构建一个 ChatModel。
   *
   * @param chat        连接配置，提供 baseUrl / apiKey / maxRetries / logRequests
   * @param model       模型名
   * @param temperature 采样温度
   * @param timeout     模型级读超时
   * @return ChatModel 实例
   */
  private static ChatModel buildChat(AiProperties.Chat chat, String model, Double temperature, Duration timeout) {
    return OpenAiChatModel.builder()
        .baseUrl(chat.baseUrl())
        .apiKey(chat.apiKey())
        .modelName(model)
        .temperature(temperature)
        .timeout(timeout)
        .maxRetries(Objects.requireNonNullElse(chat.maxRetries(), DEFAULT_MAX_RETRIES))
        .logRequests(chat.logRequests())
        .logResponses(false)
        .build();
  }

  /**
   * Key 为空时只告警，不中断启动。
   *
   * @param properties AI 配置
   */
  private static void warnIfChatKeyMissing(AiProperties properties) {
    if (!properties.configured()) {
      log.warn("ai.chat.api-key 未配置，分类/推荐/Agent 接口将统一返回 503");
    }
  }
}
