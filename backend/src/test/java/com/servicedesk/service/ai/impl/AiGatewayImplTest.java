package com.servicedesk.service.ai.impl;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicedesk.common.api.AiAgentMessage;
import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiChatResult;
import com.servicedesk.common.api.AiToolCall;
import com.servicedesk.common.api.AiToolChatResult;
import com.servicedesk.common.api.AiToolSpec;
import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.entity.enums.AiScene;
import com.servicedesk.service.ai.AiGateway.StreamCallbacks;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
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
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * AI 网关单元测试：不启动 Spring 上下文，不访问真实模型与数据库。
 *
 * <p>
 * 用 Mockito 替身覆盖 S0 的六条分支：Key 未配置、入参为空、成功计量、调用超时、
 * 上游异常、线程池拒绝。断言只针对对外契约（状态码、文案、出入参），
 * 不验证内部方法调用顺序。
 * </p>
 *
 * <p>
 * 超时用例故意把分类场景压到 100ms、让替身睡 2 秒，验证 {@code Future.get(timeout)}
 * 真的按场景截断，而不是依赖模型自带读超时。
 * </p>
 */
class AiGatewayImplTest {

    /** 分类场景超时，压到 100ms 让超时用例快速结束。 */
    private static final Duration CLASSIFY_TIMEOUT = Duration.ofMillis(100);

    /** 固定 traceId，便于断言结果回传。 */
    private static final String TRACE_ID = "trace-classify-001";

    /** 文本模型替身。 */
    private ChatModel chatModel;

    /** 流式文本模型替身。 */
    private StreamingChatModel streamingChatModel;

    /** 向量模型替身，视觉与文本用例都不触发调用。 */
    private EmbeddingModel embeddingModel;

    /** 计量记录器替身。 */
    private LlmCallRecorder llmCallRecorder;

    /** 真实线程池，超时用例必须有真实线程才能复现。 */
    private ExecutorService executor;

    /** 真实流式超时调度器，超时用例必须有真实调度线程才能复现。 */
    private ScheduledExecutorService streamScheduler;

    /** 图片输入守卫替身，默认返回空列表，视觉用例按需打桩。 */
    private ImageUrlGuard imageUrlGuard;

    /** 被测网关。 */
    private AiGatewayImpl gateway;

    /** 各用例复用的调用上下文。 */
    private AiCallContext context;

    /**
     * 组装被测对象：配置与替身，线程池用真实实现。
     */
    @BeforeEach
    void setUp() {
        chatModel = mock(ChatModel.class);
        streamingChatModel = mock(StreamingChatModel.class);
        embeddingModel = mock(EmbeddingModel.class);
        llmCallRecorder = mock(LlmCallRecorder.class);
        imageUrlGuard = mock(ImageUrlGuard.class);
        executor = Executors.newFixedThreadPool(2);
        streamScheduler = Executors.newSingleThreadScheduledExecutor();
        gateway = new AiGatewayImpl(properties("test-key"), chatModel, streamingChatModel, embeddingModel,
                llmCallRecorder, executor, streamScheduler, imageUrlGuard, new ObjectMapper());
        context = new AiCallContext(AiScene.CLASSIFY, 1L, TRACE_ID);
    }

    /**
     * 关闭线程池，避免超时用例残留的睡线程影响后续用例。
     */
    @AfterEach
    void tearDown() {
        executor.shutdownNow();
        streamScheduler.shutdownNow();
        TenantContext.clear();
    }

    /**
     * Key 为空时必须在发请求前失败，且不写计量。
     */
    @Test
    @DisplayName("未配置 Key：返回 503 且不调用模型")
    void shouldRejectWhenKeyMissing() {
        AiGatewayImpl gatewayWithoutKey =
                new AiGatewayImpl(properties(""), chatModel, streamingChatModel, embeddingModel, llmCallRecorder,
                        executor, streamScheduler, imageUrlGuard, new ObjectMapper());

        assertThatThrownBy(() -> gatewayWithoutKey.chat(context, "你是工单分类助手", "空压机运行异响"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(503);
                    assertThat(e.getMessage()).contains("未配置");
                });
        verifyNoInteractions(chatModel, llmCallRecorder);
    }

    /**
     * 空输入是参数问题，返回 400，不能落到模型那里。
     */
    @Test
    @DisplayName("空输入：返回 400 且不调用模型")
    void shouldRejectBlankUserPrompt() {
        assertThatThrownBy(() -> gateway.chat(context, "你是工单分类助手", "   "))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(400);
                    assertThat(e.getMessage()).contains("不能为空");
                });
        verifyNoInteractions(chatModel, llmCallRecorder);
    }

    /**
     * 成功路径：文本、模型名、双 token、traceId 原样回传，并写一条成功计量。
     */
    @Test
    @DisplayName("成功调用：返回内容与 token 并写入成功计量")
    void shouldReturnResultAndRecordSuccess() {
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(response("建议先断电检查轴承间隙", 120, 45));

        AiChatResult result = gateway.chat(context, "你是工单分类助手", "空压机运行异响");

        assertThat(result.text()).isEqualTo("建议先断电检查轴承间隙");
        assertThat(result.model()).isEqualTo("qwen-plus");
        assertThat(result.promptTokens()).isEqualTo(120);
        assertThat(result.completionTokens()).isEqualTo(45);
        assertThat(result.traceId()).isEqualTo(TRACE_ID);
        assertThat(result.latencyMs()).isGreaterThanOrEqualTo(0L);
        verify(llmCallRecorder).recordSuccess(context, "qwen-plus", 120, 45, result.latencyMs());
    }

    /**
     * 系统提示与用户输入必须分角色传递，不能拼成一个字符串。
     */
    @Test
    @DisplayName("消息组装：system 与 user 分角色传递")
    void shouldSendSystemAndUserMessagesSeparately() {
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(response("ok", 1, 1));

        gateway.chat(context, "你是工单分类助手", "空压机运行异响");

        ArgumentCaptor<ChatRequest> captor = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatModel).chat(captor.capture());
        List<ChatMessage> messages = captor.getValue().messages();
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0)).isInstanceOf(SystemMessage.class);
        assertThat(messages.get(1)).isInstanceOf(UserMessage.class);
    }

    /**
     * 供应商可能不返回 usage，此时 token 计为 0，不能因为拆箱抛 NPE。
     */
    @Test
    @DisplayName("缺少 usage：token 按 0 计，不影响返回")
    void shouldTreatMissingUsageAsZeroTokens() {
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(
                ChatResponse.builder().aiMessage(AiMessage.from("ok")).modelName("qwen-plus").build());

        AiChatResult result = gateway.chat(context, "你是工单分类助手", "空压机运行异响");

        assertThat(result.promptTokens()).isZero();
        assertThat(result.completionTokens()).isZero();
        verify(llmCallRecorder).recordSuccess(context, "qwen-plus", 0, 0, result.latencyMs());
    }

    /**
     * 超过场景超时必须立即返回 503，不能等模型自己超时，同时补一条失败计量。
     */
    @Test
    @DisplayName("调用超时：超过场景时限返回 503 并记录失败")
    void shouldReturn503WhenTimeout() {
        when(chatModel.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
            Thread.sleep(2_000L);
            return response("迟到的结果", 10, 5);
        });

        assertThatThrownBy(() -> gateway.chat(context, "你是工单分类助手", "空压机运行异响"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(503);
                    assertThat(e.getMessage()).contains("超时");
                });
        verify(llmCallRecorder).recordFailure(eq(context), eq("qwen-plus"), anyLong(), contains("超时"));
    }

    /**
     * 问答必须走独立的 rag 超时档：suggest 档仍为 10 秒，超过 rag 时限也要立即 503。
     */
    @Test
    @DisplayName("问答超时：按独立 rag 档截断，不复用 suggest 档")
    void shouldTimeoutByRagLimit() {
        AiGatewayImpl ragGateway = new AiGatewayImpl(properties("test-key", Duration.ofMillis(100)),
                chatModel, streamingChatModel, embeddingModel, llmCallRecorder, executor, streamScheduler,
                imageUrlGuard, new ObjectMapper());
        AiCallContext ragContext = new AiCallContext(AiScene.RAG, 1L, "trace-rag-001");
        when(chatModel.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
            Thread.sleep(2_000L);
            return response("迟到的答案", 10, 5);
        });

        assertThatThrownBy(() -> ragGateway.chat(ragContext, "你是知识库问答助手", "P1 响应时限是多少"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(503);
                    assertThat(e.getMessage()).contains("超时");
                });
        verify(llmCallRecorder).recordFailure(eq(ragContext), eq("qwen-plus"), anyLong(), contains("超时"));
    }

    /**
     * 上游异常（如 429、连接重置）不能把原始异常透给前端，统一翻成 503 可读文案。
     */
    @Test
    @DisplayName("上游异常：统一映射为 503 且不泄露原始异常信息")
    void shouldReturn503WhenUpstreamFails() {
        when(chatModel.chat(any(ChatRequest.class))).thenThrow(new RuntimeException("429 Too Many Requests"));

        assertThatThrownBy(() -> gateway.chat(context, "你是工单分类助手", "空压机运行异响"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(503);
                    assertThat(e.getMessage()).isEqualTo("AI 服务暂时不可用，请稍后重试");
                });
        verify(llmCallRecorder).recordFailure(eq(context), eq("qwen-plus"), anyLong(), anyString());
    }

    /**
     * 线程池已关闭或队列已满时快速失败，不让请求排队等 30 秒。
     */
    @Test
    @DisplayName("线程池拒绝：返回 503 AI 服务繁忙")
    void shouldReturn503WhenExecutorRejected() {
        ExecutorService closedExecutor = Executors.newSingleThreadExecutor();
        closedExecutor.shutdown();
        AiGatewayImpl gatewayWithClosedExecutor =
                new AiGatewayImpl(properties("test-key"), chatModel, streamingChatModel, embeddingModel,
                        llmCallRecorder, closedExecutor, streamScheduler, imageUrlGuard, new ObjectMapper());

        assertThatThrownBy(() -> gatewayWithClosedExecutor.chat(context, "你是工单分类助手", "空压机运行异响"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(503);
                    assertThat(e.getMessage()).contains("繁忙");
                });
        verify(llmCallRecorder).recordFailure(eq(context), eq("qwen-plus"), anyLong(), contains("繁忙"));
    }

    /**
     * 图片全部不可用时不能报错，应退回文本模型，保证 AI 失败不阻塞建单。
     */
    @Test
    @DisplayName("无可用图片：退回文本模型且不携带图片内容")
    void shouldFallbackToTextModelWhenNoAccessibleImage() {
        when(imageUrlGuard.filterAccessible(any())).thenReturn(List.of());
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(response("建议手动补充信息", 10, 5));

        AiChatResult result = gateway.chatWithImages(context, "你是工单分类助手", "空压机运行异响",
                List.of("https://evil.example.com/a.png"));

        assertThat(result.text()).isEqualTo("建议手动补充信息");
        ArgumentCaptor<ChatRequest> captor = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatModel).chat(captor.capture());
        assertThat(captor.getValue().modelName()).isNull();
        UserMessage userMessage = (UserMessage) captor.getValue().messages().get(1);
        assertThat(userMessage.contents()).hasSize(1);
        assertThat(userMessage.contents().get(0)).isInstanceOf(TextContent.class);
    }

    /**
     * 有可用图片时按请求切到视觉模型，消息里同时带文本与图片内容。
     */
    @Test
    @DisplayName("有可用图片：切视觉模型并携带图片内容")
    void shouldUseVisionModelWithImageContent() {
        String imageUrl = "https://servicedesk-ai-1510952277.cos.ap-guangzhou.myqcloud.com/ticket/202611/a.png";
        when(imageUrlGuard.filterAccessible(any())).thenReturn(List.of(imageUrl));
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(response("疑似轴承磨损", 200, 60));

        AiChatResult result = gateway.chatWithImages(context, "你是工单分类助手", "空压机运行异响",
                List.of(imageUrl));

        assertThat(result.text()).isEqualTo("疑似轴承磨损");
        ArgumentCaptor<ChatRequest> captor = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatModel).chat(captor.capture());
        assertThat(captor.getValue().modelName()).isEqualTo("qwen-vl-plus");
        assertThat(captor.getValue().temperature()).isEqualTo(0.2);
        UserMessage userMessage = (UserMessage) captor.getValue().messages().get(1);
        assertThat(userMessage.contents()).hasSize(2);
        assertThat(userMessage.contents().get(0)).isInstanceOf(TextContent.class);
        assertThat(userMessage.contents().get(1)).isInstanceOf(ImageContent.class);
    }

    /**
     * 流式成功：分段回调、完成回调与成功计量，token 与同步口径一致。
     */
    @Test
    @DisplayName("流式成功：分段输出、完成回调并写入成功计量")
    void shouldStreamDeltasAndRecordSuccess() {
        doAnswer(invocation -> {
            StreamingChatResponseHandler handler = invocation.getArgument(1);
            handler.onPartialResponse("先断电检查轴承间隙，");
            handler.onPartialResponse("再检查皮带张紧度。");
            handler.onCompleteResponse(response("先断电检查轴承间隙，再检查皮带张紧度。", 100, 30));
            return null;
        }).when(streamingChatModel).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
        StreamCallbacks callbacks = mock(StreamCallbacks.class);
        AiCallContext streamContext = new AiCallContext(AiScene.RAG, 1L, "trace-stream-001");

        gateway.chatStream(streamContext, "你是知识库问答助手", "空压机异响怎么排查", callbacks);

        verify(callbacks).onDelta("先断电检查轴承间隙，");
        verify(callbacks).onDelta("再检查皮带张紧度。");
        verify(callbacks).onComplete();
        verify(llmCallRecorder).recordSuccess(eq(streamContext), eq("qwen-plus"), eq(100), eq(30), anyLong());
    }

    /**
     * 流式未配置 Key：同步返回 503，不调用模型与计量。
     */
    @Test
    @DisplayName("流式未配置 Key：同步返回 503")
    void shouldRejectStreamWhenKeyMissing() {
        AiGatewayImpl gatewayWithoutKey = new AiGatewayImpl(properties(""), chatModel, streamingChatModel,
                embeddingModel, llmCallRecorder, executor, streamScheduler, imageUrlGuard, new ObjectMapper());
        StreamCallbacks callbacks = mock(StreamCallbacks.class);

        assertThatThrownBy(() -> gatewayWithoutKey.chatStream(context, "system", "问题", callbacks))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(503));
        verifyNoInteractions(streamingChatModel, llmCallRecorder, callbacks);
    }

    /**
     * 供应商未返回 usage：token 按 0 记录，不中断完成回调。
     */
    @Test
    @DisplayName("流式缺少 usage：token 记 0 并正常完成")
    void shouldTreatMissingStreamUsageAsZeroTokens() {
        doAnswer(invocation -> {
            StreamingChatResponseHandler handler = invocation.getArgument(1);
            handler.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("ok"))
                    .modelName("qwen-plus").build());
            return null;
        }).when(streamingChatModel).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
        StreamCallbacks callbacks = mock(StreamCallbacks.class);

        gateway.chatStream(context, "system", "问题", callbacks);

        verify(callbacks).onComplete();
        verify(llmCallRecorder).recordSuccess(eq(context), eq("qwen-plus"), eq(0), eq(0), anyLong());
    }

    /**
     * 上游失败：统一映射 503 回调并记录失败计量。
     */
    @Test
    @DisplayName("流式上游异常：回调 503 并记录失败计量")
    void shouldCallback503WhenStreamUpstreamFails() {
        doAnswer(invocation -> {
            StreamingChatResponseHandler handler = invocation.getArgument(1);
            handler.onError(new RuntimeException("429 Too Many Requests"));
            return null;
        }).when(streamingChatModel).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
        StreamCallbacks callbacks = mock(StreamCallbacks.class);

        gateway.chatStream(context, "system", "问题", callbacks);

        ArgumentCaptor<BusinessException> errorCaptor = ArgumentCaptor.forClass(BusinessException.class);
        verify(callbacks).onError(errorCaptor.capture());
        assertThat(errorCaptor.getValue().getCode()).isEqualTo(503);
        verify(llmCallRecorder).recordFailure(eq(context), eq("qwen-plus"), anyLong(), anyString());
    }

    /**
     * 流式超时：按场景超时档截断，取消上游流并回调 503，记录失败计量。
     */
    @Test
    @DisplayName("流式超时：按场景档取消并回调 503")
    void shouldTimeoutStreamBySceneLimit() {
        AiGatewayImpl ragGateway = new AiGatewayImpl(properties("test-key", Duration.ofMillis(100)), chatModel,
                streamingChatModel, embeddingModel, llmCallRecorder, executor, streamScheduler, imageUrlGuard, new ObjectMapper());
        StreamingHandle handle = mock(StreamingHandle.class);
        doAnswer(invocation -> {
            StreamingChatResponseHandler handler = invocation.getArgument(1);
            handler.onPartialResponse(new PartialResponse("迟到"), new PartialResponseContext(handle));
            return null;
        }).when(streamingChatModel).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
        StreamCallbacks callbacks = mock(StreamCallbacks.class);
        AiCallContext ragContext = new AiCallContext(AiScene.RAG, 1L, "trace-stream-timeout");

        ragGateway.chatStream(ragContext, "system", "问题", callbacks);

        ArgumentCaptor<BusinessException> errorCaptor = ArgumentCaptor.forClass(BusinessException.class);
        verify(callbacks, timeout(2_000)).onError(errorCaptor.capture());
        assertThat(errorCaptor.getValue().getCode()).isEqualTo(503);
        assertThat(errorCaptor.getValue().getMessage()).contains("超时");
        verify(handle).cancel();
        verify(llmCallRecorder).recordFailure(eq(ragContext), eq("qwen-plus"), anyLong(), contains("超时"));
    }

    /**
     * 计量回调线程没有请求上下文：流式完成时恢复调用方租户快照，保证 llm_call.tenant_id 正确。
     */
    @Test
    @DisplayName("流式计量：回调线程恢复调用方租户上下文")
    void shouldRestoreTenantContextWhenMeteringStream() throws Exception {
        TenantContext.set(99L, "TENANT", "t-tenant");
        AtomicReference<StreamingChatResponseHandler> handlerRef = new AtomicReference<>();
        doAnswer(invocation -> {
            handlerRef.set(invocation.getArgument(1));
            return null;
        }).when(streamingChatModel).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
        AtomicLong meteredTenant = new AtomicLong(-1L);
        doAnswer(invocation -> {
            meteredTenant.set(TenantContext.get() == null ? -1L : TenantContext.get());
            return null;
        }).when(llmCallRecorder).recordSuccess(any(), anyString(), anyInt(), anyInt(), anyLong());
        StreamCallbacks callbacks = mock(StreamCallbacks.class);

        gateway.chatStream(context, "system", "问题", callbacks);
        Thread callbackThread = new Thread(() -> handlerRef.get().onCompleteResponse(response("ok", 10, 5)));
        callbackThread.start();
        callbackThread.join(2_000);

        verify(callbacks, timeout(2_000)).onComplete();
        assertThat(meteredTenant.get()).isEqualTo(99L);
        assertThat(TenantContext.get()).isEqualTo(99L);
    }

    /**
     * 带工具调用：消息与工具定义正确映射，模型返回的工具调用请求映射回自有契约并落计量。
     */
    @Test
    @DisplayName("带工具调用：消息与工具定义透传，工具调用请求正确回传")
    void shouldMapMessagesToolsAndToolCalls() {
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("call_1")
                .name("get_device")
                .arguments("{\"serialNo\":\"SN-2024-001\"}")
                .build();
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(ChatResponse.builder()
                .aiMessage(AiMessage.from("", List.of(request)))
                .modelName("qwen-plus")
                .tokenUsage(new TokenUsage(150, 30))
                .finishReason(FinishReason.TOOL_EXECUTION)
                .build());
        AiCallContext agentContext = new AiCallContext(AiScene.AGENT, 1L, "agent:7001:1");
        List<AiAgentMessage> messages = List.of(
                AiAgentMessage.user("查一下 SN-2024-001 过保没"),
                AiAgentMessage.assistant(null, List.of(new AiToolCall("call_0", "search_knowledge",
                        "{\"query\":\"保修\"}"))),
                AiAgentMessage.tool("call_0", "search_knowledge", "未找到相关手册"));
        List<AiToolSpec> tools = List.of(new AiToolSpec("get_device", "按序列号查询设备",
                "{\"type\":\"object\",\"properties\":{\"serialNo\":{\"type\":\"string\"}},"
                        + "\"required\":[\"serialNo\"]}"));

        AiToolChatResult result = gateway.chatWithTools(agentContext, "你是售后助手", messages, tools);

        ArgumentCaptor<ChatRequest> captor = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatModel).chat(captor.capture());
        ChatRequest sent = captor.getValue();
        assertThat(sent.messages()).hasSize(4);
        assertThat(sent.messages().get(0)).isInstanceOf(SystemMessage.class);
        assertThat(sent.messages().get(1)).isInstanceOf(UserMessage.class);
        assertThat(sent.messages().get(2)).isInstanceOf(AiMessage.class);
        assertThat(((AiMessage) sent.messages().get(2)).toolExecutionRequests()).hasSize(1);
        assertThat(sent.messages().get(3)).isInstanceOf(ToolExecutionResultMessage.class);
        assertThat(sent.toolSpecifications()).hasSize(1);
        assertThat(sent.toolSpecifications().get(0).name()).isEqualTo("get_device");
        assertThat(result.text()).isEmpty();
        assertThat(result.toolCalls()).containsExactly(
                new AiToolCall("call_1", "get_device", "{\"serialNo\":\"SN-2024-001\"}"));
        assertThat(result.finishReason()).isEqualTo("TOOL_EXECUTION");
        assertThat(result.promptTokens()).isEqualTo(150);
        assertThat(result.completionTokens()).isEqualTo(30);
        assertThat(result.traceId()).isEqualTo("agent:7001:1");
        verify(llmCallRecorder).recordSuccess(agentContext, "qwen-plus", 150, 30, result.latencyMs());
    }

    /**
     * 带工具调用：空消息是参数问题，返回 400 且不调用模型。
     */
    @Test
    @DisplayName("带工具调用：空消息返回 400 且不调用模型")
    void shouldRejectBlankToolMessages() {
        assertThatThrownBy(() -> gateway.chatWithTools(context, "system", List.of(), List.of()))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(400);
                    assertThat(e.getMessage()).contains("不能为空");
                });
        verifyNoInteractions(chatModel, llmCallRecorder);
    }

    /**
     * 带工具调用：未配置 Key 时与普通对话一致返回 503，不调用模型。
     */
    @Test
    @DisplayName("带工具调用：未配置 Key 返回 503")
    void shouldRejectToolChatWhenKeyMissing() {
        AiGatewayImpl gatewayWithoutKey = new AiGatewayImpl(properties(""), chatModel, streamingChatModel,
                embeddingModel, llmCallRecorder, executor, streamScheduler, imageUrlGuard, new ObjectMapper());

        assertThatThrownBy(() -> gatewayWithoutKey.chatWithTools(context, "system",
                List.of(AiAgentMessage.user("查设备")), List.of()))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(503));
        verifyNoInteractions(chatModel, llmCallRecorder);
    }

    /**
     * 构造一份 AI 配置，只关心 Key 与分类超时，其余取默认值。
     *
     * @param apiKey API Key，空串表示未配置
     * @return AI 配置
     */
    private AiProperties properties(String apiKey) {
        return properties(apiKey, Duration.ofSeconds(60));
    }

    /**
     * 构造一份 AI 配置，允许覆盖问答超时档。
     *
     * @param apiKey     API Key，空串表示未配置
     * @param ragTimeout 问答场景超时
     * @return AI 配置
     */
    private AiProperties properties(String apiKey, Duration ragTimeout) {
        String baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";
        return new AiProperties(
                new AiProperties.Chat(baseUrl, apiKey, "qwen-plus", 0.2,
                        Duration.ofSeconds(30), 0, false),
                new AiProperties.Vision("qwen-vl-plus", 0.2, Duration.ofSeconds(30)),
                new AiProperties.Embedding(baseUrl, apiKey, "text-embedding-v4", 1024,
                        Duration.ofSeconds(30), 0, 10, false),
                new AiProperties.Rag(20, 0.65),
                new AiProperties.Memory(3, 0.6, 500),
                new AiProperties.Stream(Duration.ofSeconds(70)),
                new AiProperties.Timeout(CLASSIFY_TIMEOUT, Duration.ofSeconds(60), ragTimeout,
                        Duration.ofSeconds(60), Duration.ofSeconds(4)),
                new AiProperties.Classify(0.65),
                new AiProperties.Agent(5, Duration.ofSeconds(60), 12000, 2, 200000,
                        Duration.ofMinutes(5), 2000, 800, 10));
    }

    /**
     * 构造一个带 token 用量的模型响应。
     *
     * @param text             输出文本
     * @param promptTokens     输入 token
     * @param completionTokens 输出 token
     * @return 模型响应
     */
    private ChatResponse response(String text, int promptTokens, int completionTokens) {
        return ChatResponse.builder()
                .aiMessage(AiMessage.from(text))
                .modelName("qwen-plus")
                .tokenUsage(new TokenUsage(promptTokens, completionTokens))
                .build();
    }
}
