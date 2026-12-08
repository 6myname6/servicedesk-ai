package com.servicedesk.service.ai.impl;

import java.util.List;

import org.springframework.stereotype.Service;

import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.domain.ticket.TicketScope;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.AiScene;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.service.ai.AiSuggestService;
import com.servicedesk.service.support.KbRetriever;
import com.servicedesk.service.support.TicketAccessGuard;
import com.servicedesk.service.support.TicketScopeResolver;
import com.servicedesk.vo.AiSuggestVO;
import com.servicedesk.vo.CitationVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 工单知识推荐实现（AI-02，接口 7.2）。
 *
 * <p>
 * 属于业务实现层，负责编排而不是自己查库：权限交给 {@link TicketAccessGuard}，
 * 检索交给 {@link KbRetriever}，提示词交给 {@link SuggestPromptLoader}，
 * 模型调用交给 {@link AiGateway}。
 * </p>
 *
 * <p>
 * 一次请求的顺序是固定的，不能调换：
 * </p>
 *
 * <ol>
 * <li>从 {@link UserContext} 取登录人并解析数据范围；</li>
 * <li>先判工单可见性，再做参数校验——避免越权用户通过 400/404 的差异探测工单是否存在；</li>
 * <li>检索知识片段，<b>无命中直接返回固定拒答话术，不调用模型</b>，这是「无命中不编」唯一可靠的实现；</li>
 * <li>有命中才调用模型，引用始终取检索结果，不解析模型输出里的编号。</li>
 * </ol>
 *
 * <p>
 * 事务边界：只读，不加 {@code @Transactional}——不写 MySQL，且链路里横跨 PG 与两次 HTTP，
 * 加事务只会白占连接。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiSuggestServiceImpl implements AiSuggestService {

    /** 默认引用条数，与接口文档 7.2 一致 */
    private static final int DEFAULT_TOP_K = 5;

    /** 引用条数上限，越界直接 400，不静默截断，避免前端误以为参数生效 */
    private static final int MAX_TOP_K = 10;

    /** 无命中时的固定话术，需与 suggest.md 的拒答口径保持一致 */
    private static final String NO_ANSWER = "知识库暂未收录相关内容，建议转人工处理。";

    /** 工单访问守卫，负责越权与不存在统一 404 */
    private final TicketAccessGuard ticketAccessGuard;

    /** 数据范围解析器，把登录身份翻译成工单可见范围 */
    private final TicketScopeResolver ticketScopeResolver;

    /** 知识检索链，与知识库问答（7.3）共用 */
    private final KbRetriever kbRetriever;

    /** AI 网关，负责超时、降级与 llm_call 计量 */
    private final AiGateway aiGateway;

    /** 推荐场景提示词组装器，负责 system 与 user 两段 */
    private final SuggestPromptLoader suggestPromptLoader;

    /**
     * 按工单内容生成带引用的知识建议。
     *
     * <p>
     * 检索问题取「标题 + 描述」：分类、推荐、问答三处的输入口径不完全相同，
     * 这里只用报修人自己填写的内容，不掺入团队、客户等内部字段。
     * </p>
     *
     * @param ticketId 工单 ID
     * @param topK     引用条数，null 用默认值 5，合法区间 1-10
     * @return 建议正文、引用列表与无命中标记
     * @throws BusinessException 未登录 401、越权或不存在 404、topK 越界 400、AI 不可用 503
     */
    @Override
    public AiSuggestVO suggest(Long ticketId, Integer topK) {
        LoginUser operator = UserContext.getRequired();
        TicketScope scope = ticketScopeResolver.resolve(operator);
        // 先判可见性再校验参数：反过来会让越权用户用 400 与 404 的差异确认工单存在
        Ticket ticket = ticketAccessGuard.requireVisible(ticketId, scope, operator);
        int k = normalizeTopK(topK);
        String question = buildQuestion(ticket);

        List<CitationVO> citations = kbRetriever.retrieve(question, k);
        if (citations.isEmpty()) {
            // 无命中必须在这里短路：交给模型「看着办」会把没有依据的常识写成建议
            log.info("知识推荐无命中，ticketId={}，operatorId={}", ticketId, operator.id());
            return AiSuggestVO.builder().answer(NO_ANSWER).citations(List.of()).noAnswer(true).build();
        }

        String answer = aiGateway.chat(AiCallContext.of(AiScene.SUGGEST, operator.id()),
                suggestPromptLoader.system(), suggestPromptLoader.user(ticket, citations)).context();
        return AiSuggestVO.builder()
                .answer(normalizeAnswer(answer, ticketId))
                .citations(citations)
                .noAnswer(false)
                .build();
    }

    /**
     * 拼检索问题：标题 + 描述，空值按空串处理避免拼出字面量 {@code null}。
     *
     * @param ticket 工单实体
     * @return 检索问题
     */
    private String buildQuestion(Ticket ticket) {
        return String.join("\n", nullToEmpty(ticket.getTitle()), nullToEmpty(ticket.getDescription()));
    }

    /**
     * 规整模型输出：去空白，空答案降级为兜底话术。
     *
     * <p>
     * 接口契约要求 {@code answer} 非空；模型偶发返回空串时不能直接返回，
     * 否则前端会渲染一个只有引用的空白卡片。
     * </p>
     *
     * @param rawAnswer 模型原始输出，可为 null
     * @param ticketId  工单 ID，仅用于日志
     * @return 非空的建议正文
     */
    private String normalizeAnswer(String rawAnswer, Long ticketId) {
        String answer = rawAnswer == null ? "" : rawAnswer.strip();
        if (answer.isEmpty()) {
            log.warn("知识推荐模型返回空答案，使用兜底话术，ticketId={}", ticketId);
            return "已找到相关资料，请参考下方引用。";
        }
        return answer;
    }

    /**
     * 校验并归一化 topK。
     *
     * <p>
     * 越界返回 400 而不是截断到 10：静默截断会让前端以为参数生效，
     * 排查「为什么只返回 10 条」时先怀疑检索而不是参数。
     * </p>
     *
     * @param topK 请求参数，可为 null
     * @return 实际使用的引用条数
     * @throws BusinessException 小于 1 或大于 10 时抛出 400
     */
    private int normalizeTopK(Integer topK) {
        if (topK == null) {
            return DEFAULT_TOP_K;
        }
        if (topK < 1 || topK > MAX_TOP_K) {
            throw new BusinessException(400, "topK 取值范围为 1-" + MAX_TOP_K);
        }
        return topK;
    }

    /**
     * null 转空串，避免字符串拼接出现字面量 {@code null}。
     *
     * @param value 原值
     * @return 原值或空串
     */
    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
