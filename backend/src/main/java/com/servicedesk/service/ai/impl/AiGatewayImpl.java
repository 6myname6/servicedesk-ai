package com.servicedesk.service.ai.impl;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import org.springframework.stereotype.Service;

import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiChatResult;
import com.servicedesk.common.api.AiEmbeddingResult;
import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.service.ai.AiGateway;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingRequest;
import dev.langchain4j.model.embedding.response.EmbeddingResponse;
import dev.langchain4j.model.output.TokenUsage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * AI 网关实现：业务侧唯一接触模型的入口。
 *
 * <p>
 * 职责边界：只做「安全调用 + 计量」，不理解业务。分类口径、Prompt、JSON 解析、阈值判断
 * 都属于场景编排层，不放在这里。
 * </p>
 *
 * <p>
 * 三条硬约定：
 * </p>
 * <ul>
 * <li>Key 未配置、超时、上游异常统一映射为 503，业务层只需按「AI 暂不可用」降级；</li>
 * <li>任何一次调用都写 {@code llm_call}，且计量失败不影响主流程；</li>
 * <li>超时按 {@link com.servicedesk.entity.enums.AiScene} 分档，不依赖模型自带的读超时。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiGatewayImpl implements AiGateway {

    /** AI 配置：Key 是否可用、模型名、各场景超时。 */
    private final AiProperties aiProperties;

    /** 文本模型；容器里有两个 ChatModel Bean，由配置类的 {@code @Primary} 命中文本模型。 */
    private final ChatModel chatModel;

    /** 向量模型；容器里只有一个 EmbeddingModel Bean，按类型直接注入。 */
    private final EmbeddingModel embeddingModel;

    /** 调用计量，独立事务写入，写入失败只告警，不影响主流程。 */
    private final LlmCallRecorder llmCallRecorder;

    /** AI 调用专用线程池，用于施加场景级超时。 */
    private final ExecutorService aiCallExecutor;

    /** 视觉输入守卫：图片白名单与 HEAD 预检，不可用的图片按无图处理。 */
    private final ImageUrlGuard imageUrlGuard;

    /**
     * 文本对话：分类、摘要、推荐、Agent 的单步都走这一个方法。
     *
     * @param context      调用上下文，提供 scene / userId / traceId
     * @param systemPrompt 系统提示词，承载角色与输出约束
     * @param userPrompt   用户输入，只作为数据传入，不拼进系统提示词
     * @return 模型输出文本、模型名、双 token 与耗时
     */
    @Override
    public AiChatResult chat(AiCallContext context, String systemPrompt, String userPrompt) {
        if (!aiProperties.configured()) {
            throw new BusinessException(503, "AI 服务未配置，请联系管理员");
        }
        if (userPrompt == null || userPrompt.isBlank()) {
            throw new BusinessException(400, "输入不能为空");
        }
        // system 定规则、user 只提供数据，分角色传递可降低提示词注入风险
        List<ChatMessage> messages = List.of(
                SystemMessage.from(systemPrompt),
                UserMessage.from(userPrompt));
        ChatRequest request = ChatRequest.builder().messages(messages).build();
        return callChat(context, aiProperties.chat().model(), request);
    }

    /**
     * 带图片的对话：图片以 URL 形式透传给视觉模型，由供应商拉取。
     *
     * <p>
     * 图片先经 {@link ImageUrlGuard} 白名单与 HEAD 预检，不可用的单张直接丢弃；
     * 全部不可用时退回纯文本模型，保证「AI 失败不阻塞建单」。
     * </p>
     *
     * @param context      调用上下文，scene 应为 {@code CLASSIFY}
     * @param systemPrompt 系统提示词
     * @param userPrompt   用户输入
     * @param imageUrls    本系统存储的图片地址，最多 5 张
     * @return 模型输出与计量信息
     */
    @Override
    public AiChatResult chatWithImages(AiCallContext context, String systemPrompt, String userPrompt,
            List<String> imageUrls) {
        if (!aiProperties.configured()) {
            throw new BusinessException(503, "AI服务未配置，请联系管理员");
        }
        if (userPrompt == null || userPrompt.isBlank()) {
            throw new BusinessException(400, "输入不能为空");
        }
        List<String> accessible = imageUrlGuard.filterAccessible(imageUrls);
        if (accessible.isEmpty()) {
            // 没有一张可用图片时退回文本模型，避免为坏地址付一次视觉调用
            return chat(context, systemPrompt, userPrompt);
        }
        List<Content> contents = new ArrayList<>(accessible.size() + 1);
        contents.add(TextContent.from(userPrompt));
        accessible.forEach(url -> contents.add(ImageContent.from(url)));
        AiProperties.Vision vision = aiProperties.vision();
        // 视觉与文本同供应商、同 Key、同 baseUrl，因此复用同一个客户端，按请求切模型名
        ChatRequest request = ChatRequest.builder()
                .modelName(vision.model())
                .temperature(vision.temperature())
                .messages(SystemMessage.from(systemPrompt), UserMessage.from(contents))
                .build();
        return callChat(context, vision.model(), request);
    }

    @Override
    public AiEmbeddingResult embed(AiCallContext context, List<String> texts) {
        if (!aiProperties.configured()) {
            throw new BusinessException(503, "AI服务未配置，请联系管理员");
        }
        if (texts == null || texts.isEmpty()) {
            throw new BusinessException(400, "待向量化文本不能为空");
        }
        if (texts.stream().anyMatch(text -> text == null || text.isBlank())) {
            throw new BusinessException(400, "带向量化文本不能包含空内容");
        }
        AiProperties.Embedding embedding = aiProperties.embedding();
        int batchSize = embedding.batchSize() == null || embedding.batchSize() <= 0 ? 10 : embedding.batchSize();
        long startTime = System.nanoTime();
        List<float[]> vectors = new ArrayList<>(texts.size());
        int promptTokens = 0;
        try {
            for (int from = 0; from < texts.size(); from += batchSize) {
                List<String> batch = texts.subList(from, Math.min(from + batchSize, texts.size()));
                EmbeddingRequest request = EmbeddingRequest.builder()
                        .modelName(embedding.model())
                        .dimensions(embedding.dimensions())
                        .inputs(batch.toArray(String[]::new))
                        .build();
                long batchStart = System.nanoTime();
                // 复用invoke：EMBEDDING场景已映射到10s 超时，失败统一503
                EmbeddingResponse response = invoke(context, () -> embeddingModel.embed(request));
                long batchLatency = elapsedMs(batchStart);
                TokenUsage usage = response.tokenUsage();
                int batchTokens = usage == null || usage.inputTokenCount() == null ? 0 : usage.inputTokenCount();
                promptTokens += batchTokens;
                String responseModel = response.modelName() == null ? embedding.model() : response.modelName();
                llmCallRecorder.recordSuccess(context, responseModel, batchTokens, 0, batchLatency);
                for (Embedding item : response.embeddings()) {
                    float[] vector = item.vector();
                    if (vector.length != embedding.dimensions()) {
                        throw new BusinessException(503, "向量维度与知识库不一致，请联系管理员");
                    }
                    vectors.add(vector);
                }
            }
            if (vectors.size() != texts.size()) {
                throw new BusinessException(503, "向量数量与文本数量不一致，请联系管理员");
            }
            return new AiEmbeddingResult(vectors, embedding.model(), promptTokens, elapsedMs(startTime),
                    context.traceId());

        } catch (BusinessException e) {
            llmCallRecorder.recordFailure(context, embedding.model(), elapsedMs(startTime), e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            llmCallRecorder.recordFailure(context, embedding.model(), elapsedMs(startTime), e.getMessage());
            log.error("AI向量化未知异常，traceId={}", context.traceId(), e);
            throw new BusinessException(503, "AI 服务暂时不可用，请稍后重试");
        }
    }

    /**
     * 执行一次模型对话并落计量。
     *
     * @param context 调用上下文
     * @param model   本次使用的模型名，仅用于失败记录
     * @param request 已组装好的请求，文本与视觉共用
     * @return 统一的对话结果
     */
    private AiChatResult callChat(AiCallContext context, String model, ChatRequest request) {
        long startTime = System.nanoTime();
        try {
            ChatResponse response = invoke(context, () -> chatModel.chat(request));
            long latencyMs = elapsedMs(startTime);
            TokenUsage usage = response.tokenUsage();
            // 供应商可能不返回 usage，计数为空时按 0 计，避免拆箱 NPE
            int promptTokens = usage == null || usage.inputTokenCount() == null ? 0 : usage.inputTokenCount();
            int completionTokens = usage == null || usage.outputTokenCount() == null ? 0 : usage.outputTokenCount();
            llmCallRecorder.recordSuccess(context, response.modelName(), promptTokens, completionTokens, latencyMs);
            return new AiChatResult(response.aiMessage().text(), response.modelName(),
                    promptTokens, completionTokens, latencyMs, context.traceId());
        } catch (BusinessException e) {
            // invoke 已按具体原因打过 warn，这里只补失败计量，避免同一故障打两遍日志
            llmCallRecorder.recordFailure(context, model, elapsedMs(startTime), e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            llmCallRecorder.recordFailure(context, model, elapsedMs(startTime), e.getMessage());
            // 占位符之后必须带 Throwable，否则堆栈不会出现在日志里
            log.error("AI调用未知异常 traceId={}, scene={}", context.traceId(), context.scene(), e);
            throw new BusinessException(503, "AI 服务暂时不可用，请稍后重试");
        }
    }

    /**
     * 计算从起始纳秒到现在的毫秒数。
     *
     * @param startTime 起始时间戳，由 {@link System#nanoTime()} 取得
     * @return 耗时毫秒
     */
    private long elapsedMs(long startTime) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startTime);
    }

    /**
     * 提交到线程池并按场景超时等待结果，把各类失败统一映射为 503。
     *
     * @param context 调用上下文，提供 scene 与 traceId
     * @param call    真正的模型调用
     * @param <T>     返回类型，chat 与 embedding 共用
     * @return 模型返回结果
     */
    private <T> T invoke(AiCallContext context, Supplier<T> call) {
        AiProperties.Timeout timeout = aiProperties.timeout();
        Duration timeOut = switch (context.scene()) {
            case CLASSIFY -> timeout.classify();
            case SUGGEST, EMBEDDING -> timeout.suggest();
            // 问答保留独立字段，当前与其余场景同为 60s，后续可单独调整
            case RAG -> timeout.rag();
            // 问题预处理固定 4s 档，超时由业务层 fail-open 按原文放行
            case PREPROCESS -> timeout.preprocess();
            // NL2SQL / SUMMARY 本期不接入网关，取最大档，避免误配后立刻超时
            case AGENT, NL2SQL, SUMMARY -> timeout.agentStep();
        };
        Future<T> future;
        try {
            future = aiCallExecutor.submit(call::get);
        } catch (RejectedExecutionException e) {
            log.warn("AI线程池已满，traceId={}, scene={}", context.traceId(), context.scene());
            throw new BusinessException(503, "AI 服务繁忙，请稍后重试");
        }
        try {
            return future.get(timeOut.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            log.warn("AI调用超时，traceId={}, scene={}, timeout={}ms", context.traceId(), context.scene(),
                    timeOut.toMillis());
            throw new BusinessException(503, "AI响应超时，请稍后重试");
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new BusinessException(503, "AI调用被中断，请稍后重试");
        } catch (ExecutionException e) {
            log.warn("AI 上游调用失败 traceId={}, scene={}", context.traceId(), context.scene(), e.getCause());
            throw new BusinessException(503, "AI 服务暂时不可用，请稍后重试");
        }
    }
}
