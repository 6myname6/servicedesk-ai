package com.servicedesk.service.ai.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiChatResult;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.dto.request.ai.AiRagChatRequest;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.service.support.KbRetriever;
import com.servicedesk.service.support.RagConversationStore;
import com.servicedesk.vo.AiRagChatVO;
import com.servicedesk.vo.CitationVO;

/**
 * 知识库问答服务测试。
 *
 * <p>
 * 属于业务单测：会话、检索、模型与提示词全部用替身，只验证编排顺序与降级口径。
 * 会话读写由 {@code RagConversationStoreTest} 覆盖，提示词由 {@code RagPromptLoaderTest} 覆盖。
 * </p>
 */
class AiRagServiceImplTest {

    /** 会话存储替身 */
    private RagConversationStore ragConversationStore;

    /** 检索链替身 */
    private KbRetriever kbRetriever;

    /** AI 网关替身 */
    private AiGateway aiGateway;

    /** 提示词组装器替身 */
    private RagPromptLoader ragPromptLoader;

    /** 被测服务 */
    private AiRagServiceImpl service;

    /**
     * 组装被测对象并设置默认打桩：固定提示词与登录人。
     */
    @BeforeEach
    void setUp() {
        ragConversationStore = mock(RagConversationStore.class);
        kbRetriever = mock(KbRetriever.class);
        aiGateway = mock(AiGateway.class);
        ragPromptLoader = mock(RagPromptLoader.class);
        service = new AiRagServiceImpl(ragConversationStore, kbRetriever, aiGateway, ragPromptLoader);

        UserContext.set(new LoginUser(7L, "eng1", "工程师", "ENGINEER", null));
        when(ragPromptLoader.system()).thenReturn("SYSTEM");
        when(ragPromptLoader.user(anyList(), anyList(), anyString())).thenReturn("USER");
        // 无历史时提取结果为空串，需要显式打桩：Mockito 对未打桩的 String 返回 null
        when(ragConversationStore.extractLastQuestion(anyList())).thenReturn("");
    }

    /**
     * 清理线程上下文，避免登录身份串到其他用例。
     */
    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    /**
     * 无命中：仍然调用模型，由模型委婉拒答，且该轮不写入会话历史。
     */
    @Test
    @DisplayName("问答：无命中仍调用模型，返回委婉拒答且不写会话")
    void shouldCallModelEvenWhenNoHit() {
        when(ragConversationStore.generateConversationId()).thenReturn("conv-1");
        when(kbRetriever.retrieve(anyString(), eq(5))).thenReturn(List.of());
        when(aiGateway.chat(any(AiCallContext.class), anyString(), anyString()))
                .thenReturn(new AiChatResult("  这个问题不在知识库范围内，建议转人工处理。  ",
                        "qwen-plus", 10, 20, 100L, "trace"));

        AiRagChatVO result = service.chat(request("今天天气怎么样？", null, null));

        assertThat(result.getConversationId()).isEqualTo("conv-1");
        assertThat(result.getNoAnswer()).isTrue();
        assertThat(result.getAnswer()).isEqualTo("这个问题不在知识库范围内，建议转人工处理。");
        assertThat(result.getCitations()).isEmpty();
        verify(kbRetriever).retrieve("今天天气怎么样？", 5);
        verify(aiGateway).chat(any(AiCallContext.class), eq("SYSTEM"), eq("USER"));
        verify(ragConversationStore, never()).appendRound(any(), any(), any(), any());
    }

    /**
     * 追问：检索问题由上一轮问题与当前问题拼成，解决省略主语的召回问题。
     */
    @Test
    @DisplayName("问答：追问时检索问题带上一轮问题")
    void shouldIncludePreviousQuestionInRetrievalQuery() {
        List<String> rounds = List.of("Q: 上一问\nA: 上一答");
        when(ragConversationStore.requireRounds(7L, "conv-1")).thenReturn(rounds);
        when(ragConversationStore.extractLastQuestion(rounds)).thenReturn("上一问");
        when(kbRetriever.retrieve(anyString(), eq(5))).thenReturn(List.of());
        when(aiGateway.chat(any(AiCallContext.class), anyString(), anyString()))
                .thenReturn(new AiChatResult("拒答", "qwen-plus", 1, 1, 1L, "trace"));

        service.chat(request("当前问", "conv-1", null));

        verify(kbRetriever).retrieve("上一问\n当前问", 5);
    }

    /**
     * 无命中且模型返回空答案：退回固定拒答话术，保证 answer 非空且不写会话。
     */
    @Test
    @DisplayName("问答：无命中且模型空答案时退回固定拒答话术")
    void shouldFallbackToFixedRefusalWhenNoHitAndAnswerBlank() {
        when(ragConversationStore.generateConversationId()).thenReturn("conv-1");
        when(kbRetriever.retrieve(anyString(), eq(5))).thenReturn(List.of());
        when(aiGateway.chat(any(AiCallContext.class), anyString(), anyString()))
                .thenReturn(new AiChatResult("   ", "qwen-plus", 1, 1, 1L, "trace"));

        AiRagChatVO result = service.chat(request("无关问题", null, null));

        assertThat(result.getNoAnswer()).isTrue();
        assertThat(result.getAnswer()).isEqualTo("知识库暂未收录相关内容，建议转人工处理。");
        verify(ragConversationStore, never()).appendRound(any(), any(), any(), any());
    }

    /**
     * 会话不存在 / 过期 / 不属于本人：404 必须在检索之前抛出，避免白跑 Embedding。
     */
    @Test
    @DisplayName("问答：会话不存在返回 404 且不检索")
    void shouldStopWhenConversationMissing() {
        when(ragConversationStore.requireRounds(7L, "conv-x"))
                .thenThrow(new BusinessException(404, "会话不存在或已过期"));

        assertThatThrownBy(() -> service.chat(request("问题", "conv-x", null)))
                .isInstanceOf(BusinessException.class)
                .hasMessage("会话不存在或已过期");
        verifyNoInteractions(kbRetriever);
        verifyNoInteractions(aiGateway);
    }

    /**
     * topK 越界：参数非法直接 400，且不进入检索与模型。
     */
    @Test
    @DisplayName("问答：topK 越界返回 400 且不检索")
    void shouldRejectInvalidTopK() {
        assertThatThrownBy(() -> service.chat(request("问题", null, 11)))
                .isInstanceOf(BusinessException.class)
                .hasMessage("topK 取值范围为 1-10");
        verifyNoInteractions(kbRetriever);
        verifyNoInteractions(aiGateway);
        verifyNoInteractions(ragConversationStore);
    }

    /**
     * 空白问题：在会话读写之前就返回 400。
     */
    @Test
    @DisplayName("问答：空白问题返回 400 且不读写会话")
    void shouldRejectBlankQuestion() {
        assertThatThrownBy(() -> service.chat(request("   ", null, null)))
                .isInstanceOf(BusinessException.class)
                .hasMessage("问题不能为空");
        verifyNoInteractions(ragConversationStore);
        verifyNoInteractions(kbRetriever);
    }

    /**
     * 命中：把 system / user 传给网关，答案去空白后返回，并写回会话历史。
     */
    @Test
    @DisplayName("问答：命中时调用模型并写回会话")
    void shouldCallModelAndAppendRound() {
        List<CitationVO> citations = List.of(citation(21L, "SLA 管理办法", "2. 分级标准"));
        when(ragConversationStore.requireRounds(7L, "conv-1")).thenReturn(List.of());
        when(kbRetriever.retrieve(anyString(), eq(5))).thenReturn(citations);
        when(aiGateway.chat(any(AiCallContext.class), anyString(), anyString()))
                .thenReturn(new AiChatResult("  P1 要求 30 分钟响应 [1]  ", "qwen-plus", 10, 20, 100L, "trace"));

        AiRagChatVO result = service.chat(request("P1 的响应时限？", "conv-1", null));

        assertThat(result.getNoAnswer()).isFalse();
        assertThat(result.getAnswer()).isEqualTo("P1 要求 30 分钟响应 [1]");
        assertThat(result.getCitations()).isSameAs(citations);
        verify(aiGateway).chat(any(AiCallContext.class), eq("SYSTEM"), eq("USER"));
        verify(ragConversationStore).appendRound(7L, "conv-1", "P1 的响应时限？", "P1 要求 30 分钟响应 [1]");
    }

    /**
     * 模型返回空答案时降级为兜底话术，兜底话术同样写入历史，保证下一轮上下文完整。
     */
    @Test
    @DisplayName("问答：模型空答案降级为兜底话术并写入历史")
    void shouldFallbackWhenModelAnswerBlank() {
        List<CitationVO> citations = List.of(citation(21L, "SLA 管理办法", null));
        when(ragConversationStore.requireRounds(7L, "conv-1")).thenReturn(List.of());
        when(kbRetriever.retrieve(anyString(), eq(5))).thenReturn(citations);
        when(aiGateway.chat(any(AiCallContext.class), anyString(), anyString()))
                .thenReturn(new AiChatResult("   ", "qwen-plus", 1, 1, 1L, "trace"));

        AiRagChatVO result = service.chat(request("问题", "conv-1", null));

        assertThat(result.getAnswer()).isEqualTo("已找到相关资料，请参考下方引用。");
        verify(ragConversationStore).appendRound(7L, "conv-1", "问题", "已找到相关资料，请参考下方引用。");
    }

    /**
     * 造一个问答入参。
     *
     * @param question       问题
     * @param conversationId 会话 ID，可为 null
     * @param topK           引用条数，可为 null
     * @return 入参对象
     */
    private AiRagChatRequest request(String question, String conversationId, Integer topK) {
        AiRagChatRequest request = new AiRagChatRequest();
        request.setQuestion(question);
        request.setConversationId(conversationId);
        request.setTopK(topK);
        return request;
    }

    /**
     * 造一条引用。
     *
     * @param articleId 文章 ID
     * @param title     文章标题
     * @param heading   章节标题，可为 null
     * @return 引用对象
     */
    private CitationVO citation(Long articleId, String title, String heading) {
        return CitationVO.builder()
                .articleId(articleId)
                .title(title)
                .chunkId("chunk-" + (articleId * 100))
                .heading(heading)
                .snippet("片段内容")
                .score(0.87)
                .build();
    }
}
