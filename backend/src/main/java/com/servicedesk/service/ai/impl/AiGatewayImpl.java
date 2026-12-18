package com.servicedesk.service.ai.impl;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.servicedesk.common.api.AiAgentMessage;
import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiChatResult;
import com.servicedesk.common.api.AiEmbeddingResult;
import com.servicedesk.common.api.AiToolCall;
import com.servicedesk.common.api.AiToolChatResult;
import com.servicedesk.common.api.AiToolSpec;
import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.entity.enums.AiScene;
import com.servicedesk.service.ai.AiGateway;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.chat.response.StreamingHandle;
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

    /** 流式文本模型；容器里只有这一个 StreamingChatModel Bean，按类型直接注入。 */
    private final StreamingChatModel streamingChatModel;

    /** 向量模型；容器里只有一个 EmbeddingModel Bean，按类型直接注入。 */
    private final EmbeddingModel embeddingModel;

    /** 调用计量，独立事务写入，写入失败只告警，不影响主流程。 */
    private final LlmCallRecorder llmCallRecorder;

    /** AI 调用专用线程池，用于施加场景级超时。 */
    private final ExecutorService aiCallExecutor;

    /** 流式调用超时调度器，按场景超时触发取消与失败回调。 */
    private final ScheduledExecutorService aiStreamScheduler;

    /** 视觉输入守卫：图片白名单与 HEAD 预检，不可用的图片按无图处理。 */
    private final ImageUrlGuard imageUrlGuard;

    /** JSON 解析器：把工具参数 Schema 文本组装成模型 SDK 的工具定义。 */
    private final ObjectMapper objectMapper;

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

    /**
     * 带工具定义的文本对话：Agent 工作模式单步编排使用。
     *
     * <p>
     * 与同步 {@link #chat(AiCallContext, String, String)} 共用文本模型、AGENT 场景超时与
     * {@code llm_call} 计量；把自有消息契约转换为模型 SDK 消息，把工具定义 JSON Schema
     * 组装为 {@link ToolSpecification}，并把响应中的工具调用请求映射回自有契约。
     * </p>
     *
     * @param context      调用上下文，scene 应为 {@code AGENT}
     * @param systemPrompt 系统提示词，为空时不追加
     * @param messages     多轮消息，不能为空
     * @param tools        暴露给模型的工具定义，可为空
     * @return 模型正文、工具调用请求与计量信息
     */
    @Override
    public AiToolChatResult chatWithTools(AiCallContext context, String systemPrompt,
            List<AiAgentMessage> messages, List<AiToolSpec> tools) {
        if (!aiProperties.configured()) {
            throw new BusinessException(503, "AI 服务未配置，请联系管理员");
        }
        if (messages == null || messages.isEmpty()) {
            throw new BusinessException(400, "输入不能为空");
        }
        List<ChatMessage> chatMessages = new ArrayList<>(messages.size() + 1);
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            chatMessages.add(SystemMessage.from(systemPrompt));
        }
        for (AiAgentMessage message : messages) {
            chatMessages.add(toChatMessage(message));
        }
        ChatRequest.Builder requestBuilder = ChatRequest.builder().messages(chatMessages);
        if (tools != null && !tools.isEmpty()) {
            requestBuilder.toolSpecifications(tools.stream().map(this::toToolSpecification).toList());
        }
        return callToolChat(context, aiProperties.chat().model(), requestBuilder.build());
    }

    /**
     * 流式文本对话：对话模式流式问答使用，回调分段输出并落计量。
     *
     * <p>
     * 与同步调用共用场景超时分档：超时由独立调度器触发，取消上游流并回调
     * {@link StreamCallbacks#onError}；上游异常同样映射为 503。回调可能运行在模型 HTTP
     * 线程或超时调度线程上，计量写入前会显式恢复调用时的租户上下文，保证
     * {@code llm_call.tenant_id} 与同步口径一致。
     * </p>
     *
     * @param context      调用上下文，scene 决定超时分档
     * @param systemPrompt 系统提示词
     * @param userPrompt   用户输入，只作为数据传入
     * @param callbacks    流式回调，不能为空
     * @throws BusinessException 未配置 503、入参为空 400
     */
    @Override
    public void chatStream(AiCallContext context, String systemPrompt, String userPrompt, StreamCallbacks callbacks) {
        if (!aiProperties.configured()) {
            throw new BusinessException(503, "AI 服务未配置，请联系管理员");
        }
        if (userPrompt == null || userPrompt.isBlank()) {
            throw new BusinessException(400, "输入不能为空");
        }
        if (callbacks == null) {
            throw new IllegalArgumentException("流式回调不能为空");
        }
        List<ChatMessage> messages = List.of(
                SystemMessage.from(systemPrompt),
                UserMessage.from(userPrompt));
        ChatRequest request = ChatRequest.builder().messages(messages).build();
        String model = aiProperties.chat().model();
        long startTime = System.nanoTime();
        Duration timeOut = resolveTimeout(context.scene());
        // 回调线程没有请求上下文：先抓租户快照，计量写入时恢复，避免 llm_call.tenant_id 丢失
        Long tenantId = TenantContext.get();
        String tenantType = TenantContext.getType();
        String tenantCode = TenantContext.getCode();
        AtomicBoolean settled = new AtomicBoolean(false);
        AtomicReference<StreamingHandle> streamingHandle = new AtomicReference<>();

        ScheduledFuture<?> timeoutTask = aiStreamScheduler.schedule(() -> {
            if (!settled.compareAndSet(false, true)) {
                return;
            }
            StreamingHandle handle = streamingHandle.get();
            if (handle != null) {
                handle.cancel();
            }
            long latencyMs = elapsedMs(startTime);
            runWithTenantContext(tenantId, tenantType, tenantCode,
                    () -> llmCallRecorder.recordFailure(context, model, latencyMs, "AI响应超时"));
            log.warn("AI流式调用超时，traceId={}, scene={}, timeout={}ms", context.traceId(), context.scene(),
                    timeOut.toMillis());
            callbacks.onError(new BusinessException(503, "AI响应超时，请稍后重试"));
        }, timeOut.toMillis(), TimeUnit.MILLISECONDS);

        StreamingChatResponseHandler handler = new StreamingChatResponseHandler() {

            @Override
            public void onPartialResponse(String partialResponse) {
                if (settled.get() || partialResponse == null || partialResponse.isEmpty()) {
                    return;
                }
                callbacks.onDelta(partialResponse);
            }

            @Override
            public void onPartialResponse(PartialResponse partialResponse, PartialResponseContext partialContext) {
                if (partialContext != null && partialContext.streamingHandle() != null) {
                    streamingHandle.set(partialContext.streamingHandle());
                }
                onPartialResponse(partialResponse == null ? null : partialResponse.text());
            }

            @Override
            public void onCompleteResponse(ChatResponse response) {
                if (!settled.compareAndSet(false, true)) {
                    return;
                }
                timeoutTask.cancel(false);
                long latencyMs = elapsedMs(startTime);
                TokenUsage usage = response == null ? null : response.tokenUsage();
                boolean usageMissing = usage == null || usage.inputTokenCount() == null
                        || usage.outputTokenCount() == null;
                // 供应商可能不返回 usage，计数为空时按 0 计并在日志标注，不因计量缺失中断回答
                int promptTokens = usage == null || usage.inputTokenCount() == null ? 0 : usage.inputTokenCount();
                int completionTokens = usage == null || usage.outputTokenCount() == null ? 0
                        : usage.outputTokenCount();
                String responseModel = response == null || response.modelName() == null ? model : response.modelName();
                if (usageMissing) {
                    log.warn("AI流式调用未返回token用量，按0记录，traceId={}, scene={}", context.traceId(),
                            context.scene());
                }
                runWithTenantContext(tenantId, tenantType, tenantCode,
                        () -> llmCallRecorder.recordSuccess(context, responseModel, promptTokens, completionTokens,
                                latencyMs));
                callbacks.onComplete();
            }

            @Override
            public void onError(Throwable error) {
                if (!settled.compareAndSet(false, true)) {
                    return;
                }
                timeoutTask.cancel(false);
                long latencyMs = elapsedMs(startTime);
                String message = error == null ? null : error.getMessage();
                runWithTenantContext(tenantId, tenantType, tenantCode,
                        () -> llmCallRecorder.recordFailure(context, model, latencyMs, message));
                log.warn("AI流式上游调用失败，traceId={}, scene={}", context.traceId(), context.scene(), error);
                callbacks.onError(new BusinessException(503, "AI服务暂时不可用，请稍后重试"));
            }
        };

        try {
            streamingChatModel.chat(request, handler);
        } catch (RuntimeException e) {
            if (settled.compareAndSet(false, true)) {
                timeoutTask.cancel(false);
                long latencyMs = elapsedMs(startTime);
                runWithTenantContext(tenantId, tenantType, tenantCode,
                        () -> llmCallRecorder.recordFailure(context, model, latencyMs, e.getMessage()));
                log.warn("AI流式调用异常，traceId={}, scene={}", context.traceId(), context.scene(), e);
                callbacks.onError(new BusinessException(503, "AI服务暂时不可用，请稍后重试"));
            }
        }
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
     * 把自有消息契约转换为模型 SDK 消息。
     *
     * <p>
     * 角色映射与字段约定见 {@link AiAgentMessage}：SYSTEM / USER 只取正文；
     * ASSISTANT 把工具调用列表映射为 {@link ToolExecutionRequest}；TOOL 需要调用 ID 与工具名，
     * 用于把结果与模型请求配对。
     * </p>
     *
     * @param message 自有消息契约，不能为空
     * @return 模型 SDK 消息
     */
    private ChatMessage toChatMessage(AiAgentMessage message) {
        String text = message.text() == null ? "" : message.text();
        return switch (message.role()) {
            case SYSTEM -> SystemMessage.from(text);
            case USER -> UserMessage.from(text);
            case ASSISTANT -> AiMessage.from(text, toToolExecutionRequests(message.toolCalls()));
            case TOOL -> ToolExecutionResultMessage.from(message.toolCallId(), message.toolName(), text);
        };
    }

    /**
     * 把自有工具调用列表转换为模型 SDK 的工具执行请求。
     *
     * @param toolCalls 工具调用列表，可为空
     * @return SDK 工具执行请求列表；无调用时为空列表
     */
    private List<ToolExecutionRequest> toToolExecutionRequests(List<AiToolCall> toolCalls) {
        if (toolCalls == null || toolCalls.isEmpty()) {
            return List.of();
        }
        return toolCalls.stream()
                .map(call -> ToolExecutionRequest.builder()
                        .id(call.id())
                        .name(call.name())
                        .arguments(call.arguments() == null || call.arguments().isBlank() ? "{}" : call.arguments())
                        .build())
                .toList();
    }

    /**
     * 把自有工具定义转换为模型 SDK 的工具定义。
     *
     * <p>
     * 模型 SDK 的 JSON 入口要求完整的 {@code {name, description, parameters}} 对象；
     * 参数 Schema 为空时按无参对象 {@code {"type":"object","properties":{}}} 处理，
     * 解析失败属于配置或契约错误，按 AI 不可用返回 503，不把内部细节暴露给用户。
     * </p>
     *
     * @param spec 工具定义，不能为空
     * @return 模型 SDK 工具定义
     */
    private ToolSpecification toToolSpecification(AiToolSpec spec) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("name", spec.name());
        root.put("description", spec.description());
        try {
            if (spec.parametersSchema() == null || spec.parametersSchema().isBlank()) {
                ObjectNode parameters = objectMapper.createObjectNode();
                parameters.put("type", "object");
                parameters.set("properties", objectMapper.createObjectNode());
                root.set("parameters", parameters);
            } else {
                root.set("parameters", objectMapper.readTree(spec.parametersSchema()));
            }
            return ToolSpecification.fromJson(objectMapper.writeValueAsString(root));
        } catch (JsonProcessingException e) {
            log.error("工具参数Schema解析失败，toolName={}", spec.name(), e);
            throw new BusinessException(503, "AI 服务暂时不可用，请稍后重试");
        }
    }

    /**
     * 执行一次带工具的模型对话并落计量。
     *
     * <p>
     * 计量、超时与失败映射口径与 {@link #callChat} 一致；区别是把响应中的工具调用请求
     * 映射回自有契约，供编排层做 Schema 校验与派发。
     * </p>
     *
     * @param context 调用上下文
     * @param model   本次使用的模型名，仅用于失败记录
     * @param request 已组装好的请求
     * @return 带工具调用信息的对话结果
     */
    private AiToolChatResult callToolChat(AiCallContext context, String model, ChatRequest request) {
        long startTime = System.nanoTime();
        try {
            ChatResponse response = invoke(context, () -> chatModel.chat(request));
            long latencyMs = elapsedMs(startTime);
            TokenUsage usage = response.tokenUsage();
            // 供应商可能不返回 usage，计数为空时按 0 计，避免拆箱 NPE
            int promptTokens = usage == null || usage.inputTokenCount() == null ? 0 : usage.inputTokenCount();
            int completionTokens = usage == null || usage.outputTokenCount() == null ? 0 : usage.outputTokenCount();
            llmCallRecorder.recordSuccess(context, response.modelName(), promptTokens, completionTokens, latencyMs);
            AiMessage aiMessage = response.aiMessage();
            String text = aiMessage == null ? null : aiMessage.text();
            List<AiToolCall> toolCalls = aiMessage == null || aiMessage.toolExecutionRequests() == null ? List.of()
                    : aiMessage.toolExecutionRequests().stream()
                            .map(item -> new AiToolCall(item.id(), item.name(), item.arguments()))
                            .toList();
            String finishReason = response.finishReason() == null ? null : response.finishReason().name();
            return new AiToolChatResult(text, toolCalls, finishReason, response.modelName(),
                    promptTokens, completionTokens, latencyMs, context.traceId());
        } catch (BusinessException e) {
            llmCallRecorder.recordFailure(context, model, elapsedMs(startTime), e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            llmCallRecorder.recordFailure(context, model, elapsedMs(startTime), e.getMessage());
            log.error("AI带工具调用未知异常 traceId={}, scene={}", context.traceId(), context.scene(), e);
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
        Duration timeOut = resolveTimeout(context.scene());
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

    /**
     * 按场景解析超时分档，同步与流式调用共用。
     *
     * @param scene 调用场景
     * @return 该场景的超时时间
     */
    private Duration resolveTimeout(AiScene scene) {
        AiProperties.Timeout timeout = aiProperties.timeout();
        return switch (scene) {
            case CLASSIFY -> timeout.classify();
            case SUGGEST, EMBEDDING -> timeout.suggest();
            // 问答保留独立字段，当前与其余场景同为 60s，后续可单独调整
            case RAG -> timeout.rag();
            // 问题预处理固定 4s 档，超时由业务层 fail-open 按原文放行
            case PREPROCESS -> timeout.preprocess();
            // NL2SQL / SUMMARY 本期不接入网关，取最大档，避免误配后立刻超时
            case AGENT, NL2SQL, SUMMARY -> timeout.agentStep();
        };
    }

    /**
     * 在调用时的租户上下文下执行回调动作，结束后恢复线程原上下文。
     *
     * <p>
     * 流式回调运行在模型 HTTP 线程或超时调度线程上，这些线程没有请求上下文；
     * 计量写入需要租户条件注入，因此必须显式恢复调用方快照。
     * </p>
     *
     * @param tenantId   调用时的租户 ID，可为 null
     * @param tenantType 租户类型
     * @param tenantCode 企业编码
     * @param action     需要租户上下文的动作
     */
    private void runWithTenantContext(Long tenantId, String tenantType, String tenantCode, Runnable action) {
        if (tenantId == null) {
            action.run();
            return;
        }
        Long previousId = TenantContext.get();
        String previousType = TenantContext.getType();
        String previousCode = TenantContext.getCode();
        TenantContext.set(tenantId, tenantType, tenantCode);
        try {
            action.run();
        } finally {
            if (previousId == null) {
                TenantContext.clear();
            } else {
                TenantContext.set(previousId, previousType, previousCode);
            }
        }
    }
}
