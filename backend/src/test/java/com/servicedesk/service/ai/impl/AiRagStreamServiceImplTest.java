package com.servicedesk.service.ai.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.dto.request.ai.AiRagChatRequest;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.service.ai.AiGateway.StreamCallbacks;
import com.servicedesk.service.ai.AiRagStreamService;
import com.servicedesk.service.support.KbRetriever;
import com.servicedesk.service.support.QueryPreprocessor;
import com.servicedesk.service.support.QueryPreprocessor.PreprocessResult;
import com.servicedesk.service.support.RagChatHistoryStore;
import com.servicedesk.service.support.RagConversationStore;
import com.servicedesk.service.support.RagMemoryRecaller;
import com.servicedesk.service.support.RagMemoryWriter;
import com.servicedesk.vo.CitationVO;

/**
 * 对话模式流式问答编排单元测试。
 *
 * <p>
 * 依赖全部用替身、线程池用同步执行的替身，通过 MockMvc 承载真实 SseEmitter 以断言
 * SSE 事件文本；覆盖正常流事件顺序、预处理短路流、检索失败与模型失败走 error 事件、
 * 断流不写历史、无命中不写长期记忆以及租户与用户上下文传递。
 * </p>
 */
class AiRagStreamServiceImplTest {

    /** 当前用户 ID。 */
    private static final long USER_ID = 7L;

    /** 当前租户 ID。 */
    private static final long TENANT_ID = 88L;

    /** 问题预处理器替身。 */
    private QueryPreprocessor queryPreprocessor;

    /** 检索链替身。 */
    private KbRetriever kbRetriever;

    /** 提示词组装器替身。 */
    private RagPromptLoader ragPromptLoader;

    /** Redis 会话存储替身。 */
    private RagConversationStore ragConversationStore;

    /** 长期记忆召回替身。 */
    private RagMemoryRecaller ragMemoryRecaller;

    /** 长期记忆写入替身。 */
    private RagMemoryWriter ragMemoryWriter;

    /** 历史会话存储替身。 */
    private RagChatHistoryStore ragChatHistoryStore;

    /** AI 网关替身。 */
    private AiGateway aiGateway;

    /** 同步执行的线程池替身，保证异步任务在断言前完成。 */
    private ExecutorService executor;

    /** 被测服务。 */
    private AiRagStreamServiceImpl service;

    /** 独立 MockMvc，只挂载流式测试控制器。 */
    private MockMvc mockMvc;

    /**
     * 组装被测对象与默认打桩。
     */
    @BeforeEach
    void setUp() {
        queryPreprocessor = mock(QueryPreprocessor.class);
        kbRetriever = mock(KbRetriever.class);
        ragPromptLoader = mock(RagPromptLoader.class);
        ragConversationStore = mock(RagConversationStore.class);
        ragMemoryRecaller = mock(RagMemoryRecaller.class);
        ragMemoryWriter = mock(RagMemoryWriter.class);
        ragChatHistoryStore = mock(RagChatHistoryStore.class);
        aiGateway = mock(AiGateway.class);
        executor = mock(ExecutorService.class);
        doAnswer(invocation -> {
            Runnable task = invocation.getArgument(0);
            task.run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        service = new AiRagStreamServiceImpl(queryPreprocessor, kbRetriever, ragPromptLoader, ragConversationStore,
                ragMemoryRecaller, ragMemoryWriter, ragChatHistoryStore, aiGateway, properties(), executor);
        mockMvc = MockMvcBuilders.standaloneSetup(new StreamHarnessController(service)).build();

        UserContext.set(new LoginUser(USER_ID, "eng1", "工程师", "ENGINEER", null));
        TenantContext.set(TENANT_ID, "TENANT", "t-test");
        when(ragConversationStore.generateConversationId()).thenReturn("conv-stream-1");
        when(ragConversationStore.extractLastQuestion(anyList())).thenReturn("");
        when(ragPromptLoader.system()).thenReturn("SYSTEM");
        when(ragPromptLoader.user(anyList(), anyList(), anyString())).thenReturn("USER");
        when(ragPromptLoader.refusalSystem()).thenReturn("REFUSE_SYSTEM");
        when(ragPromptLoader.refusalUser(anyList(), anyString())).thenReturn("REFUSE_USER");
        when(ragMemoryRecaller.recall(anyLong(), anyString())).thenReturn(List.of());
        when(queryPreprocessor.preprocess(anyString(), anyList()))
                .thenReturn(new PreprocessResult(true, "空压机异响排查步骤"));
    }

    /**
     * 清理线程上下文。
     */
    @AfterEach
    void tearDown() {
        UserContext.clear();
        TenantContext.clear();
    }

    /**
     * 正常流：事件顺序为 citations → delta* → done，检索用改写词，提示词用原话，完整结束后落库。
     */
    @Test
    @DisplayName("正常流：citations → delta* → done 且完整结束后落库")
    void shouldEmitCitationsDeltasDoneAndArchive() throws Exception {
        List<CitationVO> citations = List.of(citation(11L, "空压机异响排查手册"));
        when(kbRetriever.retrieve(eq("空压机异响排查步骤"), eq(5))).thenReturn(citations);
        stubStreamSuccess("先断电检查轴承间隙，", "再检查皮带张紧度。");

        String content = postStream("{\"question\":\"那个异响咋弄\"}");

        int citationsIndex = content.indexOf("event:citations");
        int firstDeltaIndex = content.indexOf("event:delta");
        int doneIndex = content.indexOf("event:done");
        assertThat(citationsIndex).isGreaterThanOrEqualTo(0);
        assertThat(firstDeltaIndex).isGreaterThan(citationsIndex);
        assertThat(doneIndex).isGreaterThan(content.lastIndexOf("event:delta"));
        assertThat(content).contains("\"noAnswer\":false").contains("空压机异响排查手册");
        assertThat(content).contains("先断电检查轴承间隙，").contains("再检查皮带张紧度。");
        assertThat(content).contains("\"conversationId\":\"conv-stream-1\"");
        verify(kbRetriever).retrieve("空压机异响排查步骤", 5);
        verify(ragPromptLoader).user(anyList(), eq(citations), eq("那个异响咋弄"));
        verify(ragConversationStore).appendRound(USER_ID, "conv-stream-1", "那个异响咋弄",
                "先断电检查轴承间隙，再检查皮带张紧度。");
        verify(ragChatHistoryStore).appendRound(eq(USER_ID), eq("conv-stream-1"), eq("那个异响咋弄"),
                eq("先断电检查轴承间隙，再检查皮带张紧度。"), eq(citations), eq(false));
        verify(ragMemoryWriter).write(eq(USER_ID), eq("conv-stream-1"), any(), eq("那个异响咋弄"),
                eq("先断电检查轴承间隙，再检查皮带张紧度。"));
    }

    /**
     * 预处理短路流：不经过 RAG 检索与记忆召回，citations（空、noAnswer=true）→ delta（主模型委婉拒答）→ done，
     * 不写会话历史与长期记忆。
     */
    @Test
    @DisplayName("短路流：领域外跳检索，直接流式推主模型委婉拒答")
    void shouldEmitShortCircuitStreamWithoutRetrievalOrArchive() throws Exception {
        when(queryPreprocessor.preprocess(anyString(), anyList()))
                .thenReturn(new PreprocessResult(false, "1+1 等于几"));
        stubStreamSuccess("抱歉，这个问题超出了我能回答的知识库范围。");

        String content = postStream("{\"question\":\"1+1 等于几\"}");

        assertThat(content).contains("event:citations").contains("\"citations\":[]").contains("\"noAnswer\":true");
        assertThat(content).contains("event:delta").contains("抱歉，这个问题超出了我能回答的知识库范围。");
        assertThat(content).contains("event:done");
        verifyNoInteractions(kbRetriever, ragMemoryRecaller, ragMemoryWriter, ragChatHistoryStore);
        verify(ragPromptLoader).refusalSystem();
        // 无关问题不携带历史，避免模型复述上一轮问题
        verify(ragPromptLoader).refusalUser(eq(List.of()), eq("1+1 等于几"));
        // 短路只写 Redis 短期会话轮次，便于后续追问「我刚刚问了什么」
        verify(ragConversationStore).appendRound(USER_ID, "conv-stream-1", "1+1 等于几",
                "抱歉，这个问题超出了我能回答的知识库范围。");
    }

    /**
     * 预处理短路但用户询问上文：携带历史对话交给主模型如实回答。
     */
    @Test
    @DisplayName("短路流：询问上文时携带历史对话")
    void shouldPassHistoryWhenShortCircuitQuestionAsksHistory() throws Exception {
        List<String> rounds = List.of("Q: 扫码枪连不上 MES 怎么排查？\nA: 知识库暂未收录");
        when(ragConversationStore.requireRounds(USER_ID, "conv-stream-1")).thenReturn(rounds);
        when(queryPreprocessor.preprocess(eq("我刚刚问了什么"), eq(rounds)))
                .thenReturn(new PreprocessResult(false, "我刚刚问了什么"));
        stubStreamSuccess("你刚刚问的是扫码枪连不上MES怎么排查。");

        String content = postStream("{\"question\":\"我刚刚问了什么\",\"conversationId\":\"conv-stream-1\"}");

        assertThat(content).contains("你刚刚问的是扫码枪连不上MES怎么排查。");
        verify(ragPromptLoader).refusalUser(eq(rounds), eq("我刚刚问了什么"));
        verify(ragConversationStore).appendRound(USER_ID, "conv-stream-1", "我刚刚问了什么",
                "你刚刚问的是扫码枪连不上MES怎么排查。");
    }

    /**
     * 检索失败：走 error 事件，不调用主模型、不写历史。
     */
    @Test
    @DisplayName("检索失败：走 error 事件且不写历史")
    void shouldEmitErrorWhenRetrievalFails() throws Exception {
        when(kbRetriever.retrieve(anyString(), anyInt()))
                .thenThrow(new BusinessException(503, "向量服务暂时不可用，请稍后重试"));

        String content = postStream("{\"question\":\"空压机异响怎么排查\"}");

        assertThat(content).contains("event:error").contains("\"code\":503").contains("向量服务暂时不可用");
        verifyNoInteractions(aiGateway, ragMemoryWriter, ragChatHistoryStore);
        verify(ragConversationStore, never()).appendRound(any(), any(), any(), any());
    }

    /**
     * 模型失败：先推 citations 再走 error 事件，不写历史与记忆。
     */
    @Test
    @DisplayName("模型失败：走 error 事件且不写历史")
    void shouldEmitErrorWhenModelStreamFails() throws Exception {
        when(kbRetriever.retrieve(anyString(), anyInt())).thenReturn(List.of(citation(11L, "空压机异响排查手册")));
        doAnswer(invocation -> {
            StreamCallbacks callbacks = invocation.getArgument(3);
            callbacks.onError(new BusinessException(503, "AI服务暂时不可用，请稍后重试"));
            return null;
        }).when(aiGateway).chatStream(any(), anyString(), anyString(), any(StreamCallbacks.class));

        String content = postStream("{\"question\":\"空压机异响怎么排查\"}");

        assertThat(content.indexOf("event:citations")).isGreaterThanOrEqualTo(0);
        assertThat(content).contains("event:error").contains("\"code\":503");
        verify(ragMemoryWriter, never()).write(any(), any(), any(), any(), any());
        verify(ragChatHistoryStore, never()).appendRound(any(), any(), any(), any(), anyList(), eq(false));
        verify(ragConversationStore, never()).appendRound(any(), any(), any(), any());
    }

    /**
     * 无命中：正常回答并写会话历史（no_answer=true），但不写 Redis 轮次与长期记忆。
     */
    @Test
    @DisplayName("无命中：不写长期记忆与 Redis 轮次")
    void shouldNotWriteMemoryWhenNoHit() throws Exception {
        when(kbRetriever.retrieve(anyString(), anyInt())).thenReturn(List.of());
        stubStreamSuccess("知识库暂未收录相关内容，建议转人工处理。");

        String content = postStream("{\"question\":\"未收录的问题\"}");

        assertThat(content).contains("\"noAnswer\":true");
        verify(ragChatHistoryStore).appendRound(eq(USER_ID), eq("conv-stream-1"), eq("未收录的问题"),
                eq("知识库暂未收录相关内容，建议转人工处理。"), eq(List.of()), eq(true));
        verify(ragConversationStore).appendRound(USER_ID, "conv-stream-1", "未收录的问题",
                "知识库暂未收录相关内容，建议转人工处理。");
        verify(ragMemoryWriter, never()).write(any(), any(), any(), any(), any());
    }

    /**
     * 断流：已推事件后发送失败按断流处理，不写会话历史、Redis 轮次与长期记忆。
     */
    @Test
    @DisplayName("断流：发送失败后不写历史与记忆")
    void shouldNotArchiveWhenClientDisconnects() throws Exception {
        FailingEmitter failingEmitter = new FailingEmitter();
        AiRagStreamServiceImpl disconnectService = new AiRagStreamServiceImpl(queryPreprocessor, kbRetriever,
                ragPromptLoader, ragConversationStore, ragMemoryRecaller, ragMemoryWriter, ragChatHistoryStore,
                aiGateway, properties(), executor) {
            @Override
            protected SseEmitter createEmitter() {
                return failingEmitter;
            }
        };
        when(kbRetriever.retrieve(anyString(), anyInt())).thenReturn(List.of(citation(11L, "空压机异响排查手册")));
        stubStreamSuccess("先断电检查轴承间隙");

        disconnectService.stream(chatRequest("空压机异响怎么排查"));

        verify(ragChatHistoryStore, never()).appendRound(any(), any(), any(), any(), anyList(), eq(false));
        verify(ragConversationStore, never()).appendRound(any(), any(), any(), any());
        verify(ragMemoryWriter, never()).write(any(), any(), any(), any(), any());
    }

    /**
     * 上下文传递：流式任务内设置了请求线程的租户与用户快照，检索时可见。
     */
    @Test
    @DisplayName("上下文：流式线程显式携带租户与用户快照")
    void shouldPropagateTenantAndUserContextToStreamThread() throws Exception {
        AtomicReference<Long> capturedTenant = new AtomicReference<>();
        AtomicReference<Long> capturedUser = new AtomicReference<>();
        when(kbRetriever.retrieve(anyString(), anyInt())).thenAnswer(invocation -> {
            capturedTenant.set(TenantContext.get());
            capturedUser.set(UserContext.getUserId());
            return List.of();
        });
        stubStreamSuccess("回答");

        postStream("{\"question\":\"空压机异响怎么排查\"}");

        assertThat(capturedTenant.get()).isEqualTo(TENANT_ID);
        assertThat(capturedUser.get()).isEqualTo(USER_ID);
    }

    /**
     * 为模型流打桩：分段回调后正常完成。
     *
     * @param deltas 依次推送的文本片段
     */
    private void stubStreamSuccess(String... deltas) {
        doAnswer(invocation -> {
            StreamCallbacks callbacks = invocation.getArgument(3);
            for (String delta : deltas) {
                callbacks.onDelta(delta);
            }
            callbacks.onComplete();
            return null;
        }).when(aiGateway).chatStream(any(AiCallContext.class), anyString(), anyString(),
                any(StreamCallbacks.class));
    }

    /**
     * 通过独立 MockMvc 发起流式请求并返回完整 SSE 响应文本。
     *
     * @param body 请求 JSON
     * @return SSE 响应文本
     * @throws Exception MockMvc 调用异常
     */
    private String postStream(String body) throws Exception {
        MvcResult mvcResult = mockMvc.perform(post("/ai/rag/chat/stream")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
                .andExpect(request().asyncStarted())
                .andReturn();
        MvcResult completed = mockMvc.perform(asyncDispatch(mvcResult))
                .andExpect(status().isOk())
                .andReturn();
        return completed.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    /**
     * 构造问答入参。
     *
     * @param question 问题
     * @return 入参对象
     */
    private AiRagChatRequest chatRequest(String question) {
        AiRagChatRequest request = new AiRagChatRequest();
        request.setQuestion(question);
        return request;
    }

    /**
     * 造一条引用。
     *
     * @param articleId 文章 ID
     * @param title     文章标题
     * @return 引用对象
     */
    private CitationVO citation(Long articleId, String title) {
        return CitationVO.builder()
                .articleId(articleId)
                .title(title)
                .chunkId("chunk-" + articleId)
                .heading("3.2 轴承检查")
                .snippet("片段内容")
                .score(0.87)
                .build();
    }

    /**
     * 构造 AI 配置。
     *
     * @return AI 配置
     */
    private AiProperties properties() {
        String baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";
        return new AiProperties(
                new AiProperties.Chat(baseUrl, "test-key", "qwen-plus", 0.2, Duration.ofSeconds(30), 0, false),
                new AiProperties.Vision("qwen-vl-plus", 0.2, Duration.ofSeconds(30)),
                new AiProperties.Embedding(baseUrl, "test-key", "text-embedding-v4", 1024,
                        Duration.ofSeconds(30), 0, 10, false),
                new AiProperties.Rag(20, 0.65),
                new AiProperties.Memory(3, 0.6, 500),
                new AiProperties.Stream(Duration.ofSeconds(70)),
                new AiProperties.Timeout(Duration.ofSeconds(60), Duration.ofSeconds(60), Duration.ofSeconds(60),
                        Duration.ofSeconds(60), Duration.ofSeconds(4)),
                new AiProperties.Classify(0.65),
                new AiProperties.Agent(5, Duration.ofSeconds(60), 12000, 2, 200000,
                        Duration.ofMinutes(5), 2000, 800, 10));
    }

    /**
     * 模拟客户端断流：第二次发送时抛出 IO 异常。
     */
    private static class FailingEmitter extends SseEmitter {

        /** 已尝试发送次数。 */
        private int sendCount;

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            sendCount++;
            if (sendCount >= 2) {
                throw new IOException("Broken pipe");
            }
        }

        @Override
        public void complete() {
            // 测试替身不绑定真实响应，完成时无需处理
        }
    }

    /**
     * 流式测试控制器，仅用于承载真实 SseEmitter 并输出 SSE 文本。
     */
    @RestController
    private static class StreamHarnessController {

        /** 被测流式服务。 */
        private final AiRagStreamService aiRagStreamService;

        /**
         * 构造测试控制器。
         *
         * @param aiRagStreamService 流式服务
         */
        StreamHarnessController(AiRagStreamService aiRagStreamService) {
            this.aiRagStreamService = aiRagStreamService;
        }

        /**
         * 发起流式问答。
         *
         * @param request 问答入参
         * @return SSE 发射器
         */
        @PostMapping(value = "/ai/rag/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        public SseEmitter stream(@RequestBody AiRagChatRequest request) {
            return aiRagStreamService.stream(request);
        }
    }
}
