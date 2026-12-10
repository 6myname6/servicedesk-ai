package com.servicedesk.service.ai.impl;

import java.util.List;

import org.springframework.stereotype.Service;

import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.dto.request.ai.AiRagChatRequest;
import com.servicedesk.entity.enums.AiScene;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.service.ai.AiRagService;
import com.servicedesk.service.support.KbRetriever;
import com.servicedesk.service.support.RagConversationStore;
import com.servicedesk.vo.AiRagChatVO;
import com.servicedesk.vo.CitationVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 知识库问答实现（AI-02，接口 7.3）。
 *
 * <p>
 * 属于业务实现层，负责编排而不是自己查库：会话交给 {@link RagConversationStore}，
 * 检索交给 {@link KbRetriever}，提示词交给 {@link RagPromptLoader}，模型调用交给 {@link AiGateway}。
 * </p>
 *
 * <p>
 * 一次请求的顺序是固定的，不能调换：
 * </p>
 *
 * <ol>
 * <li>取登录人并校验问题与 topK，参数非法在检索之前就失败；</li>
 * <li>带 conversationId 时必须先验会话存在性（不存在 / 过期 / 非本人统一 404），
 * 否则非法会话会白跑一次 Embedding 与向量检索；</li>
 * <li>检索问题取「上一轮问题 + 当前问题」，解决追问省略主语时的召回问题；</li>
 * <li>无论是否命中都调用模型：无命中时由提示词约束模型区分「相关但未收录」与「与售后无关」，
 * 前者说明并建议转人工，后者委婉拒答，避免硬编码拒答把两类情况混为一谈；</li>
 * <li>无命中（{@code noAnswer=true}）不写会话，只有真正有引用支撑的轮次进历史——
 * 拒答写进历史后，下一轮模型会把「没查到」当成事实依据；</li>
 * <li>引用始终取检索结果，不解析模型输出里的编号。</li>
 * </ol>
 *
 * <p>
 * 事务边界：只读，不加 {@code @Transactional}——不写 MySQL，且链路里横跨 Redis、PG 与 HTTP，
 * 加事务只会白占连接。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiRagServiceImpl implements AiRagService {

    /** 默认引用条数，与接口文档 7.3 一致 */
    private static final int DEFAULT_TOP_K = 5;

    /** 引用条数上限，越界直接 400，不静默截断，避免前端误以为参数生效 */
    private static final int MAX_TOP_K = 10;

    /** 无命中且模型返回空答案时的兜底话术，需与 rag.md 的拒答口径保持一致 */
    private static final String NO_ANSWER = "知识库暂未收录相关内容，建议转人工处理。";

    /** 有引用但模型返回空答案时的兜底话术，保证 answer 字段非空 */
    private static final String EMPTY_ANSWER_FALLBACK = "已找到相关资料，请参考下方引用。";

    /** 会话存储，负责历史读写与 404 判定 */
    private final RagConversationStore ragConversationStore;

    /** 知识检索链，与知识推荐（7.2）共用 */
    private final KbRetriever kbRetriever;

    /** AI 网关，负责超时、降级与 llm_call 计量 */
    private final AiGateway aiGateway;

    /** 问答场景提示词组装器，负责 system 与 user 两段 */
    private final RagPromptLoader ragPromptLoader;

    /**
     * 面向知识库的多轮问答。
     *
     * @param request 问答入参，question 必填，conversationId 与 topK 可空
     * @return 会话 ID、答案、引用列表与无命中标记
     * @throws BusinessException 未登录 401、问题为空 400、topK 越界 400、
     *                            会话不存在 / 过期 / 不属于本人 404、AI 不可用 503
     */
    @Override
    public AiRagChatVO chat(AiRagChatRequest request) {
        LoginUser operator = UserContext.getRequired();
        String question = normalizeQuestion(request.getQuestion());
        int k = normalizeTopK(request.getTopK());

        // ① 会话：有 ID 必须先验存在性，否则非法会话会白跑一次检索
        String conversationId = request.getConversationId();
        List<String> rounds;
        if (conversationId == null || conversationId.isBlank()) {
            conversationId = ragConversationStore.generateConversationId();
            rounds = List.of();
        } else {
            rounds = ragConversationStore.requireRounds(operator.id(), conversationId);
        }

        // ② 检索问题 = 上一轮问题 + 当前问题：追问「那 P2 呢」也能召回
        String lastQuestion = ragConversationStore.extractLastQuestion(rounds);
        String retrievalQuery = lastQuestion.isEmpty() ? question : lastQuestion + "\n" + question;

        // ③ 检索并标记命中情况：无命中不再短路，相关性判断交给模型
        List<CitationVO> citations = kbRetriever.retrieve(retrievalQuery, k);
        boolean noAnswer = citations.isEmpty();
        if (noAnswer) {
            log.info("知识库问答无命中，转由模型委婉拒答，conversationId={}，operatorId={}",
                    conversationId, operator.id());
        }

        // ④ 无论是否有引用都调模型，引用为空时由 rag.md 约束模型拒答或引导
        String rawAnswer = aiGateway.chat(AiCallContext.of(AiScene.RAG, operator.id()),
                ragPromptLoader.system(), ragPromptLoader.user(rounds, citations, question)).context();
        String answer = normalizeAnswer(rawAnswer, conversationId, noAnswer);
        if (!noAnswer) {
            // 只有有据可依的轮次进历史：拒答写进历史，下一轮模型会把它当成事实依据
            ragConversationStore.appendRound(operator.id(), conversationId, question, answer);
        }

        return AiRagChatVO.builder()
                .conversationId(conversationId)
                .answer(answer)
                .citations(citations)
                .noAnswer(noAnswer)
                .build();
    }

    /**
     * 规整问题：去首尾空白，空值返回 400。
     *
     * <p>
     * 入参注解已经拦过 {@code @NotBlank} 与 2000 字上限，这里再判一次是为了直接调用 Service 的场景
     * （单测、其他服务）同样得到 400，而不是把空白问题带进 Embedding 与 Redis key。
     * </p>
     *
     * @param rawQuestion 原始问题，可为 null
     * @return 去空白后的问题
     * @throws BusinessException 问题为空时抛出 400
     */
    private String normalizeQuestion(String rawQuestion) {
        String question = rawQuestion == null ? "" : rawQuestion.strip();
        if (question.isEmpty()) {
            throw new BusinessException(400, "问题不能为空");
        }
        return question;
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
     * 规整模型输出：去空白，空答案按是否有引用分别降级。
     *
     * <p>
     * 接口契约要求 {@code answer} 非空；模型偶发返回空串时不能直接返回，
     * 否则前端会渲染一个只有引用的空白卡片。有引用时提示看下方资料，
     * 无引用时退回固定拒答话术，避免出现「已找到相关资料」但列表为空的自相矛盾文案。
     * </p>
     *
     * @param rawAnswer      模型原始输出，可为 null
     * @param conversationId 会话 ID，仅用于日志
     * @param noAnswer       本次是否无命中
     * @return 非空的答案正文
     */
    private String normalizeAnswer(String rawAnswer, String conversationId, boolean noAnswer) {
        String answer = rawAnswer == null ? "" : rawAnswer.strip();
        if (answer.isEmpty()) {
            log.warn("知识库问答模型返回空答案，使用兜底话术，conversationId={}，noAnswer={}", conversationId, noAnswer);
            return noAnswer ? NO_ANSWER : EMPTY_ANSWER_FALLBACK;
        }
        return answer;
    }
}
