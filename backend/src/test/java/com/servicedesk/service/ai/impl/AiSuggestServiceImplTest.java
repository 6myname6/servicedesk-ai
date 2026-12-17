package com.servicedesk.service.ai.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiChatResult;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.domain.ticket.TicketScope;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.service.support.KbRetriever;
import com.servicedesk.service.support.TicketAccessGuard;
import com.servicedesk.service.support.TicketScopeResolver;
import com.servicedesk.vo.AiSuggestVO;
import com.servicedesk.vo.CitationVO;

/**
 * 工单知识推荐服务测试。
 *
 * <p>
 * 属于业务单测：权限、检索、模型与提示词全部用替身，只验证编排顺序与降级口径。
 * 提示词内容由 {@code SuggestPromptLoaderTest} 覆盖，检索存储由 {@code QdrantKbStoreTest} 覆盖。
 * </p>
 */
class AiSuggestServiceImplTest {

    /** 工单访问守卫替身 */
    private TicketAccessGuard ticketAccessGuard;

    /** 数据范围解析器替身 */
    private TicketScopeResolver ticketScopeResolver;

    /** 检索链替身 */
    private KbRetriever kbRetriever;

    /** AI 网关替身 */
    private AiGateway aiGateway;

    /** 提示词组装器替身 */
    private SuggestPromptLoader suggestPromptLoader;

    /** 被测服务 */
    private AiSuggestServiceImpl service;

    /**
     * 组装被测对象并设置默认打桩：管理范围、固定提示词。
     */
    @BeforeEach
    void setUp() {
        ticketAccessGuard = mock(TicketAccessGuard.class);
        ticketScopeResolver = mock(TicketScopeResolver.class);
        kbRetriever = mock(KbRetriever.class);
        aiGateway = mock(AiGateway.class);
        suggestPromptLoader = mock(SuggestPromptLoader.class);
        service = new AiSuggestServiceImpl(ticketAccessGuard, ticketScopeResolver, kbRetriever,
                aiGateway, suggestPromptLoader);

        UserContext.set(new LoginUser(7L, "rep1", "报修人", "REPORTER", null));
        when(ticketScopeResolver.resolve(any())).thenReturn(TicketScope.of(Role.ADMIN, 7L, List.of()));
        when(ticketAccessGuard.requireVisible(eq(1L), any(), any())).thenReturn(ticket());
        when(suggestPromptLoader.system()).thenReturn("SYSTEM");
        when(suggestPromptLoader.user(any(), anyList())).thenReturn("USER");
    }

    /**
     * 清理线程上下文，避免登录身份串到其他用例。
     */
    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    /**
     * 无命中：返回拒答话术，且不组装提示词、不调用模型。
     */
    @Test
    @DisplayName("推荐：无命中时返回 noAnswer，不调用模型")
    void shouldReturnNoAnswerWithoutCallingModel() {
        when(kbRetriever.retrieve(anyString(), eq(5))).thenReturn(List.of());

        AiSuggestVO result = service.suggest(1L, null);

        assertThat(result.getNoAnswer()).isTrue();
        assertThat(result.getAnswer()).isEqualTo("知识库暂未收录相关内容，建议转人工处理。");
        assertThat(result.getCitations()).isEmpty();
        verifyNoInteractions(aiGateway);
        verifyNoInteractions(suggestPromptLoader);
    }

    /**
     * 命中：把组装好的 system / user 传给网关，引用原样透传，答案去空白后返回。
     */
    @Test
    @DisplayName("推荐：命中时把工单与引用交给提示词组装器")
    void shouldDelegatePromptBuildingAndReturnAnswer() {
        List<CitationVO> citations = List.of(citation(11L, "空压机异响排查手册", "3.2 轴承检查"));
        when(kbRetriever.retrieve(anyString(), eq(5))).thenReturn(citations);
        when(aiGateway.chat(any(AiCallContext.class), anyString(), anyString()))
                .thenReturn(new AiChatResult("  建议先断电检查轴承间隙 [1]  ", "qwen-plus", 10, 20, 100L, "trace"));

        AiSuggestVO result = service.suggest(1L, null);

        assertThat(result.getNoAnswer()).isFalse();
        assertThat(result.getAnswer()).isEqualTo("建议先断电检查轴承间隙 [1]");
        assertThat(result.getCitations()).isSameAs(citations);

        ArgumentCaptor<Ticket> ticketArg = ArgumentCaptor.forClass(Ticket.class);
        ArgumentCaptor<String> userPrompt = ArgumentCaptor.forClass(String.class);
        verify(aiGateway).chat(any(AiCallContext.class), eq("SYSTEM"), userPrompt.capture());
        verify(suggestPromptLoader).user(ticketArg.capture(), eq(citations));
        assertThat(ticketArg.getValue().getTitle()).isEqualTo("空压机异响");
        assertThat(userPrompt.getValue()).isEqualTo("USER");
    }

    /**
     * 模型返回空答案时有引用但正文为空，降级为兜底话术而不是空串。
     */
    @Test
    @DisplayName("推荐：模型空答案降级为兜底话术")
    void shouldFallbackWhenModelAnswerBlank() {
        when(kbRetriever.retrieve(anyString(), eq(5))).thenReturn(List.of(citation(11L, "手册", null)));
        when(aiGateway.chat(any(AiCallContext.class), anyString(), anyString()))
                .thenReturn(new AiChatResult("   ", "qwen-plus", 1, 1, 1L, "trace"));

        AiSuggestVO result = service.suggest(1L, null);

        assertThat(result.getNoAnswer()).isFalse();
        assertThat(result.getAnswer()).isEqualTo("已找到相关资料，请参考下方引用。");
    }

    /**
     * 检索问题取标题 + 描述，设备不参与检索。
     */
    @Test
    @DisplayName("推荐：检索问题为标题加描述")
    void shouldBuildQuestionFromTitleAndDescription() {
        when(kbRetriever.retrieve(anyString(), eq(5))).thenReturn(List.of());

        service.suggest(1L, null);

        verify(kbRetriever).retrieve("空压机异响\n运行时有金属摩擦声", 5);
    }

    /**
     * topK 越界：参数非法直接 400，必须在检索与模型之前失败。
     */
    @Test
    @DisplayName("推荐：topK 越界返回 400 且不检索")
    void shouldRejectInvalidTopK() {
        assertThatThrownBy(() -> service.suggest(1L, 11))
                .isInstanceOf(BusinessException.class)
                .hasMessage("topK 取值范围为 1-10");
        verifyNoInteractions(kbRetriever);
        verifyNoInteractions(aiGateway);
        verifyNoInteractions(suggestPromptLoader);
    }

    /**
     * 越权：守卫抛出 404 后不再检索，避免越权用户消耗 Embedding 调用。
     */
    @Test
    @DisplayName("推荐：越权返回 404 且不检索")
    void shouldStopWhenTicketNotVisible() {
        when(ticketAccessGuard.requireVisible(eq(2L), any(), any()))
                .thenThrow(new BusinessException(404, "工单不存在"));

        assertThatThrownBy(() -> service.suggest(2L, 5))
                .isInstanceOf(BusinessException.class)
                .hasMessage("工单不存在");
        verifyNoInteractions(kbRetriever);
        verifyNoInteractions(aiGateway);
        verifyNoInteractions(suggestPromptLoader);
    }

    /**
     * 造一张工单，字段覆盖检索问题与提示词。
     *
     * @return 工单实体
     */
    private Ticket ticket() {
        Ticket ticket = new Ticket();
        ticket.setId(1L);
        ticket.setTitle("空压机异响");
        ticket.setDescription("运行时有金属摩擦声");
        return ticket;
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
