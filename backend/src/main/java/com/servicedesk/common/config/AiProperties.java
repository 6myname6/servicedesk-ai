package com.servicedesk.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * AI 模型配置，对应 {@code application.yml} 的 {@code ai} 前缀。
 *
 * <p>
 * 属于公共配置层。通过启动类的 {@code @ConfigurationPropertiesScan} 注册，不需要额外注解。
 * 所有 {@code api-key} 都允许为空：为空时应用照常启动，由调用层在真正发请求前返回 503，
 * 这样本地没有百炼 Key 时仍能跑集成测试，也不会因为缺一个外部账号导致整机起不来。
 * </p>
 *
 * <p>
 * 模型名、维度、超时全部配置化，不在代码里写死。切换供应商时只改 {@code base-url} 与模型名，
 * 前提是供应商兼容 OpenAI 的 {@code /chat/completions} 与 {@code /embeddings} 协议。
 * </p>
 *
 * @param chat      文本模型，分类、摘要、推荐、Agent 默认都用它
 * @param vision    视觉模型，{@code imageUrls} 非空时使用，复用 {@code chat} 的连接与 Key
 * @param embedding 向量模型，维度必须为 1024，与 Qdrant dense 向量维度绑定
 * @param rag       知识检索参数
 * @param memory    长期记忆参数
 * @param stream    对话模式流式问答参数
 * @param timeout   各业务场景的调用超时，实际拦截在调用层，不依赖模型自带的读超时
 * @param classify  分类场景参数
 * @param agent     Agent 工作模式编排限制与确认令牌参数
 */
@ConfigurationProperties(prefix = "ai")
public record AiProperties(
    Chat chat,
    Vision vision,
    Embedding embedding,
    Rag rag,
    Memory memory,
    Stream stream,
    Timeout timeout,
    Classify classify,
    Agent agent) {

  /**
   * 文本模型配置。
   *
   * @param baseUrl     OpenAI 兼容端点，百炼为
   *                    {@code https://dashscope.aliyuncs.com/compatible-mode/v1}
   * @param apiKey      API Key，生产环境用环境变量注入，禁止写进仓库
   * @param model       模型名，默认 qwen-plus
   * @param temperature 采样温度，分类场景取低值保证稳定
   * @param timeout     模型级读超时，与场景超时统一为一分钟，避免底层先于场景层超时
   * @param maxRetries  自动重试次数，默认 0，重试策略统一放在调用层，避免超时被放大
   * @param logRequests 是否打印请求体，默认 false，避免 prompt 与业务数据进日志
   */
  public record Chat(
      String baseUrl,
      String apiKey,
      String model,
      Double temperature,
      Duration timeout,
      Integer maxRetries,
      boolean logRequests) {
  }

  /**
   * 视觉模型配置，连接参数与 Key 复用 {@link Chat}，只覆盖模型名与采样参数。
   *
   * @param model       模型名，默认 qwen-vl-plus
   * @param temperature 采样温度
   * @param timeout     模型级读超时，带图请求通常比纯文本慢
   */
  public record Vision(String model, Double temperature, Duration timeout) {
  }

  /**
   * Embedding 模型配置。
   *
   * @param baseUrl     OpenAI 兼容端点，通常与 {@link Chat} 相同
   * @param apiKey      API Key
   * @param model       模型名，默认 text-embedding-v4
   * @param dimensions  向量维度，必须为 1024，与 {@code kb_chunk.embedding vector(1024)} 对齐
   * @param timeout     模型级读超时
   * @param maxRetries  自动重试次数，默认 0
   * @param batchSize   单次请求最多文本条数，百炼 text-embedding-v4 上限为 10
   * @param logRequests 是否打印请求体，默认 false
   */
  public record Embedding(
      String baseUrl,
      String apiKey,
      String model,
      Integer dimensions,
      Duration timeout,
      Integer maxRetries,
      Integer batchSize,
      boolean logRequests) {
  }

  /**
   * 知识检索配置，对应 {@code application.yml} 的 {@code ai.rag}。
   *
   * @param recallSize     单路召回条数，向量与关键词共用，默认 20
   * @param scoreThreshold 向量余弦相似度下限，低于该值不参与排序，默认 0.65
   */
  public record Rag(int recallSize, double scoreThreshold) {
  }

  /**
   * 长期记忆配置，对应 {@code application.yml} 的 {@code ai.memory}。
   *
   * @param topK           召回条数，默认 3
   * @param scoreThreshold 记忆向量余弦相似度下限，低于不注入，默认 0.6
   * @param maxEntries     单用户记忆条数上限，超出按时间淘汰最旧，默认 500
   */
  public record Memory(int topK, double scoreThreshold, int maxEntries) {
  }

  /**
   * 对话模式流式问答配置，对应 {@code application.yml} 的 {@code ai.stream}。
   *
   * @param timeout SSE 超时时间，默认 70s，前端等待上限与之对齐
   */
  public record Stream(Duration timeout) {
  }

  /**
   * 业务场景超时，单位由 yml 的 {@code 60s} 这类写法给出。
   *
   * <p>
   * 常规场景统一为一分钟：多轮问答与带图分类偶发几十秒，分档过细会让正常回答被误判超时；
   * {@code preprocess} 单独固定为 4 秒：非流式调用需等完整 JSON 返回，2 秒容易频繁超时导致门控与改写失效；
   * 超时仍由业务层 fail-open 按原文继续，避免预处理阻塞主链路。
   * 字段按场景拆开，后续需要收紧或放宽时只改配置，不动调用层。
   * </p>
   *
   * @param classify   分类 60s
   * @param suggest    知识推荐 60s
   * @param rag        知识库问答 60s
   * @param agentStep  Agent 单步 20s
   * @param preprocess 问题预处理 4s（fail-open）
   */
  public record Timeout(Duration classify, Duration suggest, Duration rag, Duration agentStep,
      Duration preprocess) {
  }

  /**
   * 分类场景参数。
   *
   * @param confidenceThreshold 置信度阈值，低于该值返回 {@code needReview=true}，默认 0.65
   */
  public record Classify(double confidenceThreshold) {
  }

  /**
   * Agent 工作模式编排限制与确认令牌参数，对应 {@code application.yml} 的 {@code ai.agent}。
   *
   * <p>
   * 所有硬限制集中配置，不散落在编排类常量里：调整阈值只改配置，不动代码；
   * 单步超时仍由 {@link Timeout#agentStep()} 控制。
   * </p>
   *
   * @param maxSteps               单次运行最多步数，默认 5，LLM 与 TOOL 步骤均计入
   * @param wallClock              单次运行从受理起的墙钟上限，默认 60s
   * @param maxTokens              单次运行累计 token 上限，默认 12000
   * @param consecutiveFailureLimit 连续失败步骤达到该值立即终止，默认 2
   * @param dailyTokenLimit        单用户自然日 token 消耗配额，默认 200000
   * @param confirmTtl             写操作确认令牌有效期，默认 5m
   * @param maxGoalLength          目标描述最大长度，默认 2000
   * @param toolResultMaxLength    工具结果回填模型前的摘要长度上限，默认 800
   * @param maxToolTopK            知识检索工具允许的最大 topK，默认 10
   */
  public record Agent(
      int maxSteps,
      Duration wallClock,
      int maxTokens,
      int consecutiveFailureLimit,
      int dailyTokenLimit,
      Duration confirmTtl,
      int maxGoalLength,
      int toolResultMaxLength,
      int maxToolTopK) {
  }

  /**
   * 判断是否配置了可用的 API Key。
   *
   * @return true 表示 Key 非空白，可以真正发起模型调用
   */
  public boolean configured() {
    return chat != null && chat.apiKey() != null && !chat.apiKey().isBlank();
  }
}
