package com.servicedesk.service.support;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicedesk.common.api.PageResult;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.entity.AiChatMessage;
import com.servicedesk.entity.AiChatSession;
import com.servicedesk.mapper.AiChatMessageMapper;
import com.servicedesk.mapper.AiChatSessionMapper;
import com.servicedesk.vo.ChatMessageVO;
import com.servicedesk.vo.ChatSessionVO;
import com.servicedesk.vo.CitationVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 对话模式历史会话与消息存储（接口 7.8 / 7.9）。
 *
 * <p>
 * 属于 service.support 的复用组件。只负责「会话与消息的落库、分页查询、按会话查消息」，
 * 不判问题合法性、不拼提示词、不调用模型，也不负责长期记忆。
 * </p>
 *
 * <p>
 * 四条约束：
 * </p>
 * <ul>
 * <li>会话按 {@code (tenant_id, conversation_id)} 幂等 upsert：首次写入建会话并取首条问题摘要作标题，
 * 后续写入 {@code message_count} 原子加 2 并更新 {@code last_active_at}；并发首次写入由唯一索引兜底后重查；</li>
 * <li>每轮追加 USER 与 ASSISTANT 两条消息，{@code citations} 存 JSON，{@code no_answer} 按命中情况写入；</li>
 * <li>会话列表与消息查询只操作当前用户：非本人与不存在统一 404，不泄露会话是否存在；</li>
 * <li>租户条件由租户拦截器自动注入，本类不手写 {@code tenant_id} 查询条件。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagChatHistoryStore {

    /** 用户消息角色。 */
    private static final String ROLE_USER = "USER";

    /** 助手消息角色。 */
    private static final String ROLE_ASSISTANT = "ASSISTANT";

    /** 会话标题最大长度，与 {@code ai_chat_session.title} 列宽一致。 */
    private static final int TITLE_MAX_LENGTH = 128;

    /** 会话不存在、过期或不属于本人的统一提示，与 Redis 会话口径一致。 */
    private static final String SESSION_NOT_FOUND = "会话不存在或已过期";

    /** 会话 Mapper。 */
    private final AiChatSessionMapper aiChatSessionMapper;

    /** 消息 Mapper。 */
    private final AiChatMessageMapper aiChatMessageMapper;

    /** JSON 解析器，负责引用列表的序列化与反序列化。 */
    private final ObjectMapper objectMapper;

    /** 系统时钟，统一取当前时间，禁止无参 now。 */
    private final Clock clock;

    /**
     * 追加一轮问答：幂等 upsert 会话并写入 USER 与 ASSISTANT 两条消息。
     *
     * <p>
     * 整个落库在同一事务内：会话计数与两条消息要么都成功、要么都回滚。
     * 会话不存在时新建并取首条问题摘要作为标题；已存在但归属其他用户时按 404 拒绝。
     * </p>
     *
     * @param userId         当前用户 ID
     * @param conversationId 会话 ID
     * @param question       用户问题原文
     * @param answer         助手回答正文
     * @param citations      引用列表，可为空；为空时落库为空数组
     * @param noAnswer       该轮是否知识库无命中
     * @return 助手消息的主键，用于长期记忆的 {@code source_message_id}
     * @throws BusinessException 会话属于其他用户时抛出 404
     */
    @Transactional(rollbackFor = Exception.class)
    public Long appendRound(Long userId, String conversationId, String question, String answer,
            List<CitationVO> citations, boolean noAnswer) {
        Long tenantId = TenantContext.getRequiredId();
        LocalDateTime now = LocalDateTime.now(clock);
        AiChatSession session = findSession(conversationId);
        if (session == null) {
            session = createSession(tenantId, userId, conversationId, question, now);
        } else if (!session.getUserId().equals(userId)) {
            log.warn("对话历史写入被拒绝：会话不属于当前用户，conversationId={}", conversationId);
            throw new BusinessException(404, SESSION_NOT_FOUND);
        }
        touchSession(session.getId(), now);
        insertMessage(tenantId, session.getId(), ROLE_USER, question, null, false, now);
        return insertMessage(tenantId, session.getId(), ROLE_ASSISTANT, answer,
                serializeCitations(citations), noAnswer, now);
    }

    /**
     * 分页查询当前用户的历史会话，按最后活跃时间倒序。
     *
     * @param userId 当前用户 ID
     * @param page   页码，从 1 开始，调用方已校验范围
     * @param size   每页条数，调用方已校验 1-100
     * @return 会话分页结果
     */
    public PageResult<ChatSessionVO> listSessions(Long userId, int page, int size) {
        Page<AiChatSession> pageResult = new Page<>(page, size);
        LambdaQueryWrapper<AiChatSession> wrapper = new LambdaQueryWrapper<AiChatSession>()
                .eq(AiChatSession::getUserId, userId)
                .orderByDesc(AiChatSession::getLastActiveAt)
                .orderByDesc(AiChatSession::getId);
        aiChatSessionMapper.selectPage(pageResult, wrapper);
        return PageResult.from(pageResult, this::toSessionVO);
    }

    /**
     * 查询指定会话的全部消息，按时间正序。
     *
     * @param userId         当前用户 ID
     * @param conversationId 会话 ID
     * @return 消息列表，按创建时间与主键正序
     * @throws BusinessException 会话不存在、已过期或不属于本人时抛出 404
     */
    public List<ChatMessageVO> listMessages(Long userId, String conversationId) {
        AiChatSession session = findSession(conversationId);
        if (session == null || !session.getUserId().equals(userId)) {
            throw new BusinessException(404, SESSION_NOT_FOUND);
        }
        List<AiChatMessage> messages = aiChatMessageMapper.selectList(new LambdaQueryWrapper<AiChatMessage>()
                .eq(AiChatMessage::getSessionId, session.getId())
                .orderByAsc(AiChatMessage::getCreatedAt)
                .orderByAsc(AiChatMessage::getId));
        return messages.stream().map(this::toMessageVO).toList();
    }

    /**
     * 按会话 ID 查询会话，租户条件由拦截器自动追加。
     *
     * @param conversationId 会话 ID，可为 null
     * @return 会话实体；不存在或入参为空时返回 null
     */
    private AiChatSession findSession(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return null;
        }
        return aiChatSessionMapper.selectOne(new LambdaQueryWrapper<AiChatSession>()
                .eq(AiChatSession::getConversationId, conversationId));
    }

    /**
     * 新建会话，并发冲突时由唯一索引兜底后重查。
     *
     * @param tenantId       租户 ID
     * @param userId         用户 ID
     * @param conversationId 会话 ID
     * @param question       首条问题，用于生成标题
     * @param now            当前时间
     * @return 已落库的会话
     * @throws BusinessException 并发冲突后查到的会话属于其他用户时抛出 404
     */
    private AiChatSession createSession(Long tenantId, Long userId, String conversationId, String question,
            LocalDateTime now) {
        AiChatSession session = new AiChatSession();
        session.setTenantId(tenantId);
        session.setUserId(userId);
        session.setConversationId(conversationId);
        session.setTitle(buildTitle(question));
        session.setMessageCount(0);
        session.setLastActiveAt(now);
        session.setCreatedAt(now);
        session.setUpdatedAt(now);
        try {
            aiChatSessionMapper.insert(session);
            return session;
        } catch (DuplicateKeyException e) {
            // 并发首次写入同一会话：唯一索引兜底后重查，转为更新路径
            AiChatSession existing = findSession(conversationId);
            if (existing == null || !existing.getUserId().equals(userId)) {
                throw new BusinessException(404, SESSION_NOT_FOUND);
            }
            return existing;
        }
    }

    /**
     * 递增消息条数并更新最后活跃时间。
     *
     * <p>
     * 用 {@code message_count = message_count + 2} 原子递增，避免并发写同一会话时丢失计数。
     * </p>
     *
     * @param sessionId 会话主键
     * @param now       当前时间
     */
    private void touchSession(Long sessionId, LocalDateTime now) {
        aiChatSessionMapper.update(null, new LambdaUpdateWrapper<AiChatSession>()
                .eq(AiChatSession::getId, sessionId)
                .setSql("message_count = message_count + 2")
                .set(AiChatSession::getLastActiveAt, now));
    }

    /**
     * 插入一条会话消息。
     *
     * @param tenantId     租户 ID
     * @param sessionId    会话主键
     * @param role         角色：USER / ASSISTANT
     * @param content      消息正文
     * @param citations    引用列表 JSON，用户消息为 null
     * @param noAnswer     该轮是否无命中
     * @param createdAt    创建时间
     * @return 新消息主键
     */
    private Long insertMessage(Long tenantId, Long sessionId, String role, String content, String citations,
            boolean noAnswer, LocalDateTime createdAt) {
        AiChatMessage message = new AiChatMessage();
        message.setTenantId(tenantId);
        message.setSessionId(sessionId);
        message.setRole(role);
        message.setContent(content);
        message.setCitations(citations);
        message.setNoAnswer(noAnswer);
        message.setCreatedAt(createdAt);
        aiChatMessageMapper.insert(message);
        return message.getId();
    }

    /**
     * 生成会话标题：去空白、折叠换行后按列宽截断。
     *
     * @param question 首条问题
     * @return 不超过 128 字的标题
     */
    private String buildTitle(String question) {
        String normalized = question == null ? "" : question.strip().replaceAll("\\s+", " ");
        return normalized.length() <= TITLE_MAX_LENGTH ? normalized : normalized.substring(0, TITLE_MAX_LENGTH);
    }

    /**
     * 序列化引用列表为 JSON 字符串，失败时按空数组落库。
     *
     * @param citations 引用列表，可为 null
     * @return JSON 字符串
     */
    private String serializeCitations(List<CitationVO> citations) {
        try {
            return objectMapper.writeValueAsString(citations == null ? List.of() : citations);
        } catch (Exception e) {
            log.warn("引用列表序列化失败，按空数组落库，error={}", e.getClass().getSimpleName());
            return "[]";
        }
    }

    /**
     * 反序列化引用列表 JSON，空值或解析失败按空列表返回。
     *
     * @param json 引用 JSON
     * @return 引用列表，不会为 null
     */
    private List<CitationVO> parseCitations(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<CitationVO> citations = objectMapper.readValue(json, new TypeReference<List<CitationVO>>() {
            });
            return citations == null ? List.of() : citations;
        } catch (Exception e) {
            log.warn("会话消息引用JSON解析失败，按空列表返回，error={}", e.getClass().getSimpleName());
            return List.of();
        }
    }

    /**
     * 会话实体转响应对象。
     *
     * @param session 会话实体
     * @return 会话列表项
     */
    private ChatSessionVO toSessionVO(AiChatSession session) {
        return ChatSessionVO.builder()
                .conversationId(session.getConversationId())
                .title(session.getTitle())
                .messageCount(session.getMessageCount())
                .lastActiveAt(session.getLastActiveAt())
                .createdAt(session.getCreatedAt())
                .build();
    }

    /**
     * 消息实体转响应对象。
     *
     * @param message 消息实体
     * @return 消息视图
     */
    private ChatMessageVO toMessageVO(AiChatMessage message) {
        return ChatMessageVO.builder()
                .role(message.getRole())
                .content(message.getContent())
                .citations(parseCitations(message.getCitations()))
                .noAnswer(Boolean.TRUE.equals(message.getNoAnswer()))
                .createdAt(message.getCreatedAt())
                .build();
    }
}
