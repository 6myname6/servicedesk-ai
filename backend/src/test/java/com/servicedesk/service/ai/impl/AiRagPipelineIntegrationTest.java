package com.servicedesk.service.ai.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiEmbeddingResult;
import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.dto.request.ai.AiRagChatRequest;
import com.servicedesk.entity.AiChatMessage;
import com.servicedesk.entity.AiChatSession;
import com.servicedesk.entity.LlmCall;
import com.servicedesk.mapper.AiChatMessageMapper;
import com.servicedesk.mapper.AiChatSessionMapper;
import com.servicedesk.mapper.LlmCallMapper;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.service.ai.AiGateway.StreamCallbacks;
import com.servicedesk.service.support.KbRetriever;
import com.servicedesk.service.support.QdrantMemoryStore;
import com.servicedesk.service.support.QueryPreprocessor;
import com.servicedesk.service.support.QueryPreprocessor.PreprocessResult;
import com.servicedesk.service.support.RagChatHistoryStore;
import com.servicedesk.service.support.RagConversationStore;
import com.servicedesk.service.support.RagMemoryRecaller;
import com.servicedesk.service.support.RagMemoryWriter;
import com.servicedesk.support.TenantTestSupport;
import com.servicedesk.vo.CitationVO;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.TokenUsage;

/**
 * 对话模式 RAG 链路集成测试：真实 MySQL 与 Qdrant，模型与检索用替身。
 *
 * <p>
 * 覆盖 T032 要求的三项集成口径：
 * </p>
 * <ul>
 * <li>无命中轮次不写 Qdrant {@code ai_memory}，但会话历史照常落库（{@code no_answer=true}）；</li>
 * <li>有命中轮次写入长期记忆，清空记忆后召回为 0；</li>
 * <li>预处理经真实网关调用，{@code llm_call} 记录 {@code scene=PREPROCESS} 且 {@code tenant_id} 正确。</li>
 * </ul>
 */
@SpringBootTest
class AiRagPipelineIntegrationTest extends TenantTestSupport {

    /** 当前用户 ID。 */
    private static final long USER_ID = 7701L;

    /** 与 Qdrant dense 向量维度一致。 */
    private static final int DIMENSIONS = 1024;

    /** 真实历史会话存储。 */
    @Autowired
    private RagChatHistoryStore ragChatHistoryStore;

    /** 真实长期记忆向量存储。 */
    @Autowired
    private QdrantMemoryStore qdrantMemoryStore;

    /** 真实 AI 配置。 */
    @Autowired
    private AiProperties aiProperties;

    /** 真实计量记录器。 */
    @Autowired
    private LlmCallRecorder llmCallRecorder;

    /** 真实 JSON 解析器。 */
    @Autowired
    private ObjectMapper objectMapper;

    /** 真实系统时钟。 */
    @Autowired
    private Clock clock;

    /** 会话 Mapper，用于清理测试数据。 */
    @Autowired
    private AiChatSessionMapper aiChatSessionMapper;

    /** 消息 Mapper，用于清理测试数据。 */
    @Autowired
    private AiChatMessageMapper aiChatMessageMapper;

    /** 计量 Mapper，用于断言预处理计量与清理测试数据。 */
    @Autowired
    private LlmCallMapper llmCallMapper;

    /** AI 网关替身，供记忆写入与流式问答使用。 */
    private AiGateway aiGateway;

    /** 真实长期记忆写入组件，依赖网关替身。 */
    private RagMemoryWriter ragMemoryWriter;

    /** 真实长期记忆召回组件，依赖网关替身。 */
    private RagMemoryRecaller ragMemoryRecaller;

    /** 问题预处理替身。 */
    private QueryPreprocessor queryPreprocessor;

    /** 检索链替身。 */
    private KbRetriever kbRetriever;

    /** Redis 会话存储替身。 */
    private RagConversationStore ragConversationStore;

    /** 真实问答提示词组装器。 */
    @Autowired
    private RagPromptLoader ragPromptLoader;

    /**
     * 组装测试依赖并设置登录用户。
     */
    @BeforeEach
    void setUp() {
        aiGateway = mock(AiGateway.class);
        ragMemoryWriter = new RagMemoryWriter(aiGateway, qdrantMemoryStore, aiProperties, clock);
        ragMemoryRecaller = new RagMemoryRecaller(aiGateway, qdrantMemoryStore, aiProperties);
        queryPreprocessor = mock(QueryPreprocessor.class);
        kbRetriever = mock(KbRetriever.class);
        ragConversationStore = mock(RagConversationStore.class);
        when(ragConversationStore.generateConversationId()).thenReturn("conv-integration");
        when(ragConversationStore.extractLastQuestion(anyList())).thenReturn("");
        when(queryPreprocessor.preprocess(anyString(), anyList()))
                .thenReturn(new PreprocessResult(true, "空压机异响排查步骤"));
        UserContext.set(new LoginUser(USER_ID, "eng1", "工程师", "ENGINEER", null));
    }

    /**
     * 清理本用例写入的 MySQL 会话、消息、计量与 Qdrant 记忆。
     */
    @AfterEach
    void cleanUp() {
        UserContext.clear();
        if (testTenant() != null) {
            // 同步执行的流式任务在 finally 中清理了租户上下文，清理数据前先恢复
            restoreTenantContext();
            aiChatMessageMapper.delete(Wrappers.<AiChatMessage>lambdaQuery().isNotNull(AiChatMessage::getId));
            aiChatSessionMapper.delete(Wrappers.<AiChatSession>lambdaQuery().isNotNull(AiChatSession::getId));
            llmCallMapper.delete(Wrappers.<LlmCall>lambdaQuery().eq(LlmCall::getUserId, USER_ID));
            qdrantMemoryStore.clearByUser(testTenant().getId(), USER_ID);
        }
    }

    /**
     * 无命中轮次：写会话历史（no_answer=true），但不写长期记忆。
     */
    @Test
    @DisplayName("集成：无命中不写 ai_memory")
    void shouldNotWriteMemoryWhenNoHit() {
        when(kbRetriever.retrieve(anyString(), anyInt())).thenReturn(List.of());
        stubStreamSuccess("知识库暂未收录相关内容，建议转人工处理。");

        streamService().stream(chatRequest("未收录的问题"));
        restoreTenantContext();

        assertThat(qdrantMemoryStore.countByUser(testTenant().getId(), USER_ID)).isZero();
        List<com.servicedesk.vo.ChatMessageVO> messages =
                ragChatHistoryStore.listMessages(USER_ID, "conv-integration");
        assertThat(messages).hasSize(2);
        assertThat(messages.get(1).getNoAnswer()).isTrue();
    }

    /**
     * 有命中轮次：写入长期记忆，清空记忆后召回为 0，会话历史仍保留。
     */
    @Test
    @DisplayName("集成：有命中写 ai_memory，清空后召回为 0")
    void shouldWriteMemoryThenClearAndRecallZero() {
        when(kbRetriever.retrieve(anyString(), anyInt()))
                .thenReturn(List.of(citation(11L, "空压机异响排查手册")));
        when(aiGateway.embed(any(AiCallContext.class), anyList())).thenReturn(new AiEmbeddingResult(
                List.of(uniformVector()), "text-embedding-v4", 10, 50L, "trace"));
        stubStreamSuccess("先断电检查轴承间隙 [1]");
        Long tenantId = testTenant().getId();

        streamService().stream(chatRequest("空压机异响怎么排查"));
        restoreTenantContext();

        assertThat(qdrantMemoryStore.countByUser(tenantId, USER_ID)).isEqualTo(1);
        assertThat(ragMemoryRecaller.recall(USER_ID, "空压机异响怎么排查")).hasSize(1);

        qdrantMemoryStore.clearByUser(tenantId, USER_ID);

        assertThat(ragMemoryRecaller.recall(USER_ID, "空压机异响怎么排查")).isEmpty();
        assertThat(ragChatHistoryStore.listMessages(USER_ID, "conv-integration")).hasSize(2);
    }

    /**
     * 预处理计量：真实网关调用模型后写 llm_call，scene=PREPROCESS 且 tenant_id 为当前租户。
     */
    @Test
    @DisplayName("集成：预处理写 llm_call 且 scene=PREPROCESS、tenant_id 正确")
    void shouldRecordPreprocessLlmCallWithTenantId() {
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(ChatResponse.builder()
                .aiMessage(AiMessage.from("{\"relevant\": true, \"rewritten\": \"空压机异响排查步骤\"}"))
                .modelName("qwen-plus")
                .tokenUsage(new TokenUsage(12, 8))
                .build());
        ExecutorService callExecutor = Executors.newSingleThreadExecutor();
        ScheduledExecutorService streamScheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            AiGatewayImpl realGateway = new AiGatewayImpl(aiProperties, chatModel, mock(StreamingChatModel.class),
                    mock(EmbeddingModel.class), llmCallRecorder, callExecutor, streamScheduler,
                    mock(ImageUrlGuard.class), objectMapper);
            QueryPreprocessor preprocessor = new QueryPreprocessor(realGateway, new PromptLoader(), objectMapper);

            PreprocessResult result = preprocessor.preprocess("那个异响咋弄", List.of());

            assertThat(result.relevant()).isTrue();
            assertThat(result.rewritten()).isEqualTo("空压机异响排查步骤");
            List<LlmCall> calls = llmCallMapper.selectList(Wrappers.<LlmCall>lambdaQuery()
                    .eq(LlmCall::getScene, "PREPROCESS")
                    .eq(LlmCall::getUserId, USER_ID));
            assertThat(calls).hasSize(1);
            LlmCall call = calls.get(0);
            assertThat(call.getTenantId()).isEqualTo(testTenant().getId());
            assertThat(call.getStatus()).isEqualTo("OK");
            assertThat(call.getPromptTokens()).isEqualTo(12);
            assertThat(call.getCompletionTokens()).isEqualTo(8);
            assertThat(call.getTraceId()).isNotBlank();
        } finally {
            callExecutor.shutdownNow();
            streamScheduler.shutdownNow();
        }
    }

    /**
     * 构造使用真实存储与同步执行线程池的流式问答服务。
     *
     * @return 流式问答服务
     */
    private AiRagStreamServiceImpl streamService() {
        ExecutorService inlineExecutor = mock(ExecutorService.class);
        doAnswer(invocation -> {
            Runnable task = invocation.getArgument(0);
            task.run();
            return null;
        }).when(inlineExecutor).execute(any(Runnable.class));
        return new AiRagStreamServiceImpl(queryPreprocessor, kbRetriever, ragPromptLoader, ragConversationStore,
                ragMemoryRecaller, ragMemoryWriter, ragChatHistoryStore, aiGateway, aiProperties, inlineExecutor);
    }

    /**
     * 为模型流打桩：推送一段文本后正常完成。
     *
     * @param delta 文本片段
     */
    private void stubStreamSuccess(String delta) {
        doAnswer(invocation -> {
            StreamCallbacks callbacks = invocation.getArgument(3);
            callbacks.onDelta(delta);
            callbacks.onComplete();
            return null;
        }).when(aiGateway).chatStream(any(AiCallContext.class), anyString(), anyString(),
                any(StreamCallbacks.class));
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
     * 生成每个分量都相同的 1024 维向量。
     *
     * @return 定长向量
     */
    private float[] uniformVector() {
        float[] vector = new float[DIMENSIONS];
        Arrays.fill(vector, 0.1F);
        return vector;
    }
}
