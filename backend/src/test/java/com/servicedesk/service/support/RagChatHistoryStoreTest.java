package com.servicedesk.service.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.servicedesk.common.api.PageResult;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.AiChatMessage;
import com.servicedesk.entity.AiChatSession;
import com.servicedesk.mapper.AiChatMessageMapper;
import com.servicedesk.mapper.AiChatSessionMapper;
import com.servicedesk.support.TenantTestSupport;
import com.servicedesk.vo.ChatMessageVO;
import com.servicedesk.vo.ChatSessionVO;
import com.servicedesk.vo.CitationVO;

/**
 * 对话模式历史会话与消息存储集成测试（接口 7.8 / 7.9）。
 *
 * <p>
 * 启动完整上下文并走真实 MySQL，数据由用例自建并依赖 {@code @Transactional} 回滚。
 * 重点守住：会话幂等 upsert 与计数递增、标题取首条问题摘要并按列宽截断、
 * 会话列表仅本人且按最后活跃时间倒序分页、消息按时间正序、越权与不存在统一 404、
 * 引用 JSON 与 {@code no_answer} 原样回读。
 * </p>
 */
@SpringBootTest
@Transactional
class RagChatHistoryStoreTest extends TenantTestSupport {

    /** 用户 A 的 ID。 */
    private static final long USER_A = 701L;

    /** 用户 B 的 ID。 */
    private static final long USER_B = 702L;

    /** 被测存储。 */
    @Autowired
    private RagChatHistoryStore ragChatHistoryStore;

    /** 会话 Mapper，用于断言落库结果。 */
    @Autowired
    private AiChatSessionMapper aiChatSessionMapper;

    /** 消息 Mapper，用于断言落库结果。 */
    @Autowired
    private AiChatMessageMapper aiChatMessageMapper;

    /**
     * 首次写入：建会话并追加 USER 与 ASSISTANT 两条消息，标题取首条问题摘要。
     */
    @Test
    @DisplayName("追加一轮：建会话并写入 USER 与 ASSISTANT 两条消息")
    void shouldCreateSessionAndTwoMessagesOnFirstRound() {
        CitationVO citation = citation(11L, "空压机异响排查手册", "3.2 轴承检查");

        Long assistantMessageId = ragChatHistoryStore.appendRound(USER_A, "conv-hist-1", "空压机异响怎么排查？",
                "先断电检查轴承间隙 [1]", List.of(citation), false);

        assertThat(assistantMessageId).isNotNull();
        AiChatSession session = findSession("conv-hist-1");
        assertThat(session).isNotNull();
        assertThat(session.getUserId()).isEqualTo(USER_A);
        assertThat(session.getTitle()).isEqualTo("空压机异响怎么排查？");
        assertThat(session.getMessageCount()).isEqualTo(2);
        assertThat(session.getLastActiveAt()).isNotNull();

        List<AiChatMessage> messages = aiChatMessageMapper.selectList(
                Wrappers.<AiChatMessage>lambdaQuery().eq(AiChatMessage::getSessionId, session.getId())
                        .orderByAsc(AiChatMessage::getId));
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0).getRole()).isEqualTo("USER");
        assertThat(messages.get(0).getContent()).isEqualTo("空压机异响怎么排查？");
        assertThat(messages.get(0).getCitations()).isNull();
        assertThat(messages.get(0).getNoAnswer()).isFalse();
        assertThat(messages.get(1).getRole()).isEqualTo("ASSISTANT");
        assertThat(messages.get(1).getId()).isEqualTo(assistantMessageId);
        assertThat(messages.get(1).getNoAnswer()).isFalse();
        assertThat(messages.get(1).getCitations()).contains("\"articleId\": 11").contains("3.2 轴承检查");
    }

    /**
     * 同一会话第二轮：会话不重复创建，消息数累加，标题保持首条问题不变。
     */
    @Test
    @DisplayName("追加第二轮：复用会话、消息数递增且标题不变")
    void shouldReuseSessionAndIncrementMessageCountOnNextRound() {
        ragChatHistoryStore.appendRound(USER_A, "conv-hist-2", "首条问题", "首条回答", List.of(), false);
        ragChatHistoryStore.appendRound(USER_A, "conv-hist-2", "追问问题", "追问回答", List.of(), false);

        assertThat(aiChatSessionMapper.selectCount(Wrappers.<AiChatSession>lambdaQuery()
                .eq(AiChatSession::getConversationId, "conv-hist-2"))).isEqualTo(1);
        AiChatSession session = findSession("conv-hist-2");
        assertThat(session.getMessageCount()).isEqualTo(4);
        assertThat(session.getTitle()).isEqualTo("首条问题");

        List<ChatMessageVO> messages = ragChatHistoryStore.listMessages(USER_A, "conv-hist-2");
        assertThat(messages).extracting(ChatMessageVO::getContent)
                .containsExactly("首条问题", "首条回答", "追问问题", "追问回答");
        assertThat(messages).extracting(ChatMessageVO::getRole)
                .containsExactly("USER", "ASSISTANT", "USER", "ASSISTANT");
    }

    /**
     * 标题过长时按 128 字列宽截断，折叠换行。
     */
    @Test
    @DisplayName("会话标题：超长问题按 128 字截断并折叠换行")
    void shouldTruncateLongTitle() {
        String longQuestion = "问\n".repeat(100);

        ragChatHistoryStore.appendRound(USER_A, "conv-hist-3", longQuestion, "回答", List.of(), false);

        AiChatSession session = findSession("conv-hist-3");
        assertThat(session.getTitle()).hasSize(128).doesNotContain("\n");
    }

    /**
     * 无命中轮次：消息落库带 no_answer=true，引用回读为空列表而不是 null。
     */
    @Test
    @DisplayName("无命中轮次：no_answer=true 且引用回读为空列表")
    void shouldPersistNoAnswerFlagAndReadCitationsAsEmptyList() {
        ragChatHistoryStore.appendRound(USER_A, "conv-hist-4", "未收录的问题", "知识库暂未收录相关内容",
                List.of(), true);

        List<ChatMessageVO> messages = ragChatHistoryStore.listMessages(USER_A, "conv-hist-4");

        assertThat(messages).hasSize(2);
        assertThat(messages.get(0).getCitations()).isEmpty();
        assertThat(messages.get(0).getNoAnswer()).isFalse();
        assertThat(messages.get(1).getCitations()).isEmpty();
        assertThat(messages.get(1).getNoAnswer()).isTrue();
    }

    /**
     * 会话列表：仅返回本人会话，按最后活跃时间倒序并支持分页。
     */
    @Test
    @DisplayName("会话列表：仅本人、倒序与分页")
    void shouldListOnlyOwnSessionsWithPagination() {
        ragChatHistoryStore.appendRound(USER_A, "conv-a-1", "A 会话一", "答", List.of(), false);
        ragChatHistoryStore.appendRound(USER_A, "conv-a-2", "A 会话二", "答", List.of(), false);
        ragChatHistoryStore.appendRound(USER_A, "conv-a-3", "A 会话三", "答", List.of(), false);
        ragChatHistoryStore.appendRound(USER_B, "conv-b-1", "B 会话一", "答", List.of(), false);

        PageResult<ChatSessionVO> firstPage = ragChatHistoryStore.listSessions(USER_A, 1, 2);
        PageResult<ChatSessionVO> secondPage = ragChatHistoryStore.listSessions(USER_A, 2, 2);
        PageResult<ChatSessionVO> userBPage = ragChatHistoryStore.listSessions(USER_B, 1, 10);

        assertThat(firstPage.getTotal()).isEqualTo(3);
        assertThat(firstPage.getRecords()).hasSize(2);
        assertThat(secondPage.getRecords()).hasSize(1);
        assertThat(firstPage.getRecords()).extracting(ChatSessionVO::getConversationId)
                .doesNotContain("conv-b-1");
        assertThat(userBPage.getRecords()).extracting(ChatSessionVO::getConversationId)
                .containsExactly("conv-b-1");
        assertThat(firstPage.getRecords().get(0).getMessageCount()).isEqualTo(2);
        assertThat(firstPage.getRecords().get(0).getCreatedAt()).isNotNull();
    }

    /**
     * 消息查询：会话不存在或不属于本人统一 404。
     */
    @Test
    @DisplayName("消息查询：不存在或越权统一 404")
    void shouldRejectMissingOrOtherUserSessionWith404() {
        ragChatHistoryStore.appendRound(USER_A, "conv-a-private", "私密问题", "私密回答", List.of(), false);

        assertThatThrownBy(() -> ragChatHistoryStore.listMessages(USER_B, "conv-a-private"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
        assertThatThrownBy(() -> ragChatHistoryStore.listMessages(USER_A, "conv-not-exist"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
    }

    /**
     * 向其他用户的会话追加消息：按 404 拒绝，不污染他人会话。
     */
    @Test
    @DisplayName("追加消息：会话属于其他用户时拒绝写入")
    void shouldRejectAppendingToOtherUserSession() {
        ragChatHistoryStore.appendRound(USER_A, "conv-a-owned", "问题", "回答", List.of(), false);

        assertThatThrownBy(() -> ragChatHistoryStore.appendRound(USER_B, "conv-a-owned", "伪造问题", "伪造回答",
                List.of(), false))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
        assertThat(ragChatHistoryStore.listMessages(USER_A, "conv-a-owned")).hasSize(2);
    }

    /**
     * 按会话 ID 查询当前租户内的会话。
     *
     * @param conversationId 会话 ID
     * @return 会话实体，不存在时为 null
     */
    private AiChatSession findSession(String conversationId) {
        return aiChatSessionMapper.selectOne(Wrappers.<AiChatSession>lambdaQuery()
                .eq(AiChatSession::getConversationId, conversationId));
    }

    /**
     * 造一条引用。
     *
     * @param articleId 文章 ID
     * @param title     文章标题
     * @param heading   章节标题
     * @return 引用对象
     */
    private CitationVO citation(Long articleId, String title, String heading) {
        return CitationVO.builder()
                .articleId(articleId)
                .title(title)
                .chunkId("chunk-" + articleId)
                .heading(heading)
                .snippet("片段内容")
                .score(0.87)
                .build();
    }
}
