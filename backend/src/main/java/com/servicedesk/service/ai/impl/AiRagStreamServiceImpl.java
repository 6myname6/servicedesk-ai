package com.servicedesk.service.ai.impl;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.dto.request.ai.AiRagChatRequest;
import com.servicedesk.entity.enums.AiScene;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.service.ai.AiRagStreamService;
import com.servicedesk.service.support.KbRetriever;
import com.servicedesk.service.support.QueryPreprocessor;
import com.servicedesk.service.support.QueryPreprocessor.PreprocessResult;
import com.servicedesk.service.support.RagChatHistoryStore;
import com.servicedesk.service.support.RagConversationStore;
import com.servicedesk.service.support.RagMemoryRecaller;
import com.servicedesk.service.support.RagMemoryWriter;
import com.servicedesk.vo.CitationVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 对话模式流式知识问答实现（AI-02，接口 7.7）。
 *
 * <p>
 * 属于业务实现层，只做编排：预处理交给 {@link QueryPreprocessor}，记忆召回交给
 * {@link RagMemoryRecaller}，检索交给 {@link KbRetriever}，提示词交给 {@link RagPromptLoader}，
 * 模型流交给 {@link AiGateway#chatStream}，历史与记忆写入交给 {@link RagChatHistoryStore} 与
 * {@link RagMemoryWriter}。
 * </p>
 *
 * <p>
 * 线程与上下文约束：
 * </p>
 * <ul>
 * <li>Controller 线程抓取 {@link LoginUser} 与 {@link TenantContext} 快照，流式线程内显式设置并在
 * {@code finally} 清理，禁止依赖 ThreadLocal 自动继承；</li>
 * <li>参数校验与会话归属校验在返回 {@link SseEmitter} 之前同步完成，仍可返回普通 4xx / 503；
 * 返回发射器之后的任何失败都走 {@code error} 事件，不再改变 HTTP 状态码；</li>
 * <li>事件顺序固定为 {@code citations → delta*} → {@code done}；预处理短路仍按该顺序推送，
 * 不检索、不调主模型、不写历史与记忆；</li>
 * <li>回答完整结束后先同步写 Redis 短期会话轮次（含无命中与短路），再异步写 MySQL 会话历史与长期记忆；
 * 断流保留已收内容但不写历史。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiRagStreamServiceImpl implements AiRagStreamService {

    /** 默认引用条数，与接口文档 7.7 一致。 */
    private static final int DEFAULT_TOP_K = 5;

    /** 引用条数上限，越界直接 400，不静默截断。 */
    private static final int MAX_TOP_K = 10;

    /** SSE 事件名：引用列表，先于正文推送。 */
    private static final String EVENT_CITATIONS = "citations";

    /** SSE 事件名：正文增量。 */
    private static final String EVENT_DELTA = "delta";

    /** SSE 事件名：正常结束。 */
    private static final String EVENT_DONE = "done";

    /** SSE 事件名：失败。 */
    private static final String EVENT_ERROR = "error";

    /** 无命中且模型返回空答案时的兜底话术，与 rag.md 拒答口径一致。 */
    private static final String NO_ANSWER_FALLBACK = "知识库暂未收录相关内容，建议转人工处理。";

    /** 有引用但模型返回空答案时的兜底话术，保证 answer 非空。 */
    private static final String EMPTY_ANSWER_FALLBACK = "已找到相关资料，请参考下方引用。";

    /** SSE 默认超时，配置缺失时的兜底值。 */
    private static final long DEFAULT_STREAM_TIMEOUT_MS = 70_000L;

    /** 问题预处理器，负责领域门控与书面化改写。 */
    private final QueryPreprocessor queryPreprocessor;

    /** 知识检索链，负责 Qdrant 混合检索。 */
    private final KbRetriever kbRetriever;

    /** 问答场景提示词组装器。 */
    private final RagPromptLoader ragPromptLoader;

    /** Redis 短期会话存储。 */
    private final RagConversationStore ragConversationStore;

    /** 长期记忆召回组件。 */
    private final RagMemoryRecaller ragMemoryRecaller;

    /** 长期记忆写入组件。 */
    private final RagMemoryWriter ragMemoryWriter;

    /** 历史会话与消息存储。 */
    private final RagChatHistoryStore ragChatHistoryStore;

    /** AI 网关，负责流式调用、超时与计量。 */
    private final AiGateway aiGateway;

    /** AI 配置，取 SSE 超时。 */
    private final AiProperties aiProperties;

    /** 流式问答专用线程池，承载事件推送与异步收尾任务。 */
    private final ExecutorService aiStreamExecutor;

    /**
     * 发起一次流式问答：同步校验后创建发射器并提交到流式线程池。
     *
     * @param request 问答入参
     * @return SSE 发射器
     * @throws BusinessException 未登录 401、问题为空 400、topK 越界 400、
     *                            会话不存在 / 过期 / 不属于本人 404、线程池已满 503
     */
    @Override
    public SseEmitter stream(AiRagChatRequest request) {
        LoginUser operator = UserContext.getRequired();
        String question = normalizeQuestion(request.getQuestion());
        int topK = normalizeTopK(request.getTopK());
        // 先抓取租户快照：流式线程不继承请求线程的 ThreadLocal
        Long tenantId = TenantContext.getRequiredId();
        String tenantType = TenantContext.getType();
        String tenantCode = TenantContext.getCode();
        String conversationId = request.getConversationId();
        List<String> rounds;
        if (conversationId == null || conversationId.isBlank()) {
            conversationId = ragConversationStore.generateConversationId();
            rounds = List.of();
        } else {
            rounds = ragConversationStore.requireRounds(operator.id(), conversationId);
        }
        SseEmitter emitter = createEmitter();
        StreamContext context = new StreamContext(emitter, operator, tenantId, tenantType, tenantCode,
                conversationId, question, rounds, topK);
        try {
            aiStreamExecutor.execute(() -> runStream(context));
        } catch (RejectedExecutionException e) {
            log.warn("流式问答线程池已满，operatorId={}", operator.id());
            throw new BusinessException(503, "AI 服务繁忙，请稍后重试");
        }
        return emitter;
    }

    /**
     * 创建 SSE 发射器，超时与 {@code ai.stream.timeout} 对齐。
     *
     * @return SSE 发射器
     */
    protected SseEmitter createEmitter() {
        return new SseEmitter(streamTimeoutMs());
    }

    /**
     * 流式线程入口：设置用户与租户上下文，执行编排并在结束时清理。
     *
     * @param ctx 流式任务上下文
     */
    private void runStream(StreamContext ctx) {
        UserContext.set(ctx.operator());
        TenantContext.set(ctx.tenantId(), ctx.tenantType(), ctx.tenantCode());
        AtomicBoolean broken = new AtomicBoolean(false);
        try {
            doStream(ctx, broken);
        } catch (BusinessException e) {
            log.warn("流式问答业务异常，conversationId={}, code={}", ctx.conversationId(), e.getCode());
            sendEvent(ctx.emitter(), broken, EVENT_ERROR, Map.of("code", e.getCode(), "message", e.getMessage()));
        } catch (Exception e) {
            log.error("流式问答异常，conversationId={}", ctx.conversationId(), e);
            sendEvent(ctx.emitter(), broken, EVENT_ERROR, Map.of("code", 500, "message", "服务端错误"));
        } finally {
            completeQuietly(ctx.emitter());
            UserContext.clear();
            TenantContext.clear();
        }
    }

    /**
     * 流式编排主流程：预处理 →（领域内）记忆召回与混合检索 → 推送引用 → 流式生成 → 收尾。
     *
     * <p>
     * 预处理判定领域外或无检索意义时，不做知识库检索与记忆召回，直接调用主模型生成委婉拒答，
     * 引用为空、{@code noAnswer=true}，只写 Redis 短期会话轮次便于后续追问，不写 MySQL 历史会话与长期记忆。
     * </p>
     *
     * @param ctx    流式任务上下文
     * @param broken 客户端断流标记
     */
    private void doStream(StreamContext ctx, AtomicBoolean broken) {
        // ① 预处理：区分领域内问题与领域外/无意义问题
        PreprocessResult preprocessResult = queryPreprocessor.preprocess(ctx.question(), ctx.rounds());
        boolean shortCircuit = !preprocessResult.relevant();
        List<CitationVO> citations;
        boolean noAnswer;
        String systemPrompt;
        String userPrompt;
        if (shortCircuit) {
            // 不经过 RAG 检索与记忆召回，使用专用拒答提示词直接调主模型委婉拒答（禁止回答无关问题本身）
            log.info("流式问答预处理判定领域外，跳检索直接调主模型委婉拒答，conversationId={}", ctx.conversationId());
            citations = List.of();
            noAnswer = true;
            // 只有明确询问上文对话内容时才携带历史，避免无关问题被模型复述上一轮问题
            List<String> refusalRounds = QueryPreprocessor.isHistoryQuestion(ctx.question())
                    ? ctx.rounds()
                    : List.of();
            systemPrompt = ragPromptLoader.refusalSystem();
            userPrompt = ragPromptLoader.refusalUser(refusalRounds, ctx.question());
        } else {
            // ② 记忆召回：内部已降级，失败返回空列表，不注入空片段
            List<String> memories = ragMemoryRecaller.recall(ctx.operator().id(), ctx.question());
            // ③ 知识检索：检索词用改写结果；fail-open 时回退为「上一轮问题 + 当前问题」拼接
            String lastQuestion = ragConversationStore.extractLastQuestion(ctx.rounds());
            String retrievalQuery = resolveRetrievalQuery(ctx.question(), lastQuestion, preprocessResult.rewritten());
            citations = kbRetriever.retrieve(retrievalQuery, ctx.topK());
            noAnswer = citations.isEmpty();
            List<String> promptRounds = new ArrayList<>(memories.size() + ctx.rounds().size());
            promptRounds.addAll(memories);
            promptRounds.addAll(ctx.rounds());
            systemPrompt = ragPromptLoader.system();
            userPrompt = ragPromptLoader.user(promptRounds, citations, ctx.question());
        }

        // ④ 先推引用事件，再流式推正文；引用是结构化数据，不混入 token 流
        sendEvent(ctx.emitter(), broken, EVENT_CITATIONS, citationsPayload(citations, noAnswer));
        if (broken.get()) {
            return;
        }

        // ⑤ 流式调模型：提示词【当前问题】仍用用户原话
        StringBuilder answer = new StringBuilder();
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<BusinessException> errorRef = new AtomicReference<>();
        AiGateway.StreamCallbacks callbacks = new AiGateway.StreamCallbacks() {
            @Override
            public void onDelta(String text) {
                if (broken.get()) {
                    return;
                }
                answer.append(text);
                if (!sendEvent(ctx.emitter(), broken, EVENT_DELTA, Map.of("text", text))) {
                    broken.set(true);
                }
            }

            @Override
            public void onComplete() {
                finished.countDown();
            }

            @Override
            public void onError(BusinessException error) {
                errorRef.set(error);
                finished.countDown();
            }
        };
        aiGateway.chatStream(AiCallContext.of(AiScene.RAG, ctx.operator().id()), systemPrompt, userPrompt,
                callbacks);
        try {
            if (!finished.await(streamTimeoutMs(), TimeUnit.MILLISECONDS)) {
                sendEvent(ctx.emitter(), broken, EVENT_ERROR,
                        Map.of("code", 503, "message", "AI响应超时，请稍后重试"));
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sendEvent(ctx.emitter(), broken, EVENT_ERROR,
                    Map.of("code", 503, "message", "AI调用被中断，请稍后重试"));
            return;
        }
        BusinessException error = errorRef.get();
        if (error != null) {
            log.warn("流式问答模型调用失败，conversationId={}, code={}", ctx.conversationId(), error.getCode());
            sendEvent(ctx.emitter(), broken, EVENT_ERROR,
                    Map.of("code", error.getCode(), "message", error.getMessage()));
            return;
        }
        if (broken.get()) {
            // 断流：已收内容由前端保留，本轮不写历史与记忆
            log.info("流式问答客户端断开，本轮不写历史，conversationId={}", ctx.conversationId());
            return;
        }
        String finalAnswer = answer.toString().strip();
        if (finalAnswer.isEmpty()) {
            finalAnswer = noAnswer ? NO_ANSWER_FALLBACK : EMPTY_ANSWER_FALLBACK;
            sendEvent(ctx.emitter(), broken, EVENT_DELTA, Map.of("text", finalAnswer));
            if (broken.get()) {
                return;
            }
        }
        // ⑥ 正常结束：先落 Redis 短期会话轮次（含无命中与短路，保证追问能引用上文），
        // 再推 done；命中/无命中的 MySQL 历史与长期记忆异步落库，短路不写 MySQL 历史与长期记忆
        ragConversationStore.appendRound(ctx.operator().id(), ctx.conversationId(), ctx.question(), finalAnswer);
        if (shortCircuit) {
            sendEvent(ctx.emitter(), broken, EVENT_DONE,
                    Map.of("conversationId", ctx.conversationId(), "noAnswer", true));
            return;
        }
        sendEvent(ctx.emitter(), broken, EVENT_DONE,
                Map.of("conversationId", ctx.conversationId(), "noAnswer", noAnswer));
        if (broken.get()) {
            return;
        }
        archiveAsync(ctx, finalAnswer, citations, noAnswer);
    }

    /**
     * 异步落库：会话历史与长期记忆。
     *
     * <p>
     * 长期记忆仅在命中知识库（{@code noAnswer=false}）时写入；会话历史记录每轮完整问答，
     * {@code no_answer} 按命中情况写入。任务提交侧显式传递租户与用户上下文，执行线程内设置并清理。
     * Redis 短期会话已在推送 done 前同步写入，避免前端立即追问时被误判为会话过期。
     * </p>
     *
     * @param ctx       流式任务上下文
     * @param answer    最终回答正文
     * @param citations 引用列表
     * @param noAnswer  是否无命中
     */
    private void archiveAsync(StreamContext ctx, String answer, List<CitationVO> citations, boolean noAnswer) {
        LoginUser operator = ctx.operator();
        try {
            aiStreamExecutor.execute(() -> {
                UserContext.set(operator);
                TenantContext.set(ctx.tenantId(), ctx.tenantType(), ctx.tenantCode());
                try {
                    Long assistantMessageId = null;
                    try {
                        assistantMessageId = ragChatHistoryStore.appendRound(operator.id(), ctx.conversationId(),
                                ctx.question(), answer, citations, noAnswer);
                    } catch (Exception e) {
                        log.warn("对话历史落库失败，conversationId={}, error={}", ctx.conversationId(),
                                e.getClass().getSimpleName());
                    }
                    if (!noAnswer) {
                        ragMemoryWriter.write(operator.id(), ctx.conversationId(), assistantMessageId, ctx.question(),
                                answer);
                    }
                } catch (Exception e) {
                    log.warn("对话模式收尾任务失败，conversationId={}, error={}", ctx.conversationId(),
                            e.getClass().getSimpleName());
                } finally {
                    UserContext.clear();
                    TenantContext.clear();
                }
            });
        } catch (RejectedExecutionException e) {
            log.warn("对话模式收尾任务被拒绝，conversationId={}", ctx.conversationId());
        }
    }

    /**
     * 发送一条 SSE 事件；发送失败视为客户端断流并置位标记。
     *
     * @param emitter SSE 发射器
     * @param broken  断流标记
     * @param event   事件名
     * @param payload 事件数据，JSON 序列化
     * @return true 表示发送成功
     */
    private boolean sendEvent(SseEmitter emitter, AtomicBoolean broken, String event, Object payload) {
        if (broken.get()) {
            return false;
        }
        try {
            emitter.send(SseEmitter.event().name(event).data(payload, MediaType.APPLICATION_JSON));
            return true;
        } catch (Exception e) {
            broken.set(true);
            log.info("SSE 事件发送失败，按客户端断开处理，event={}, error={}", event, e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 构造 citations 事件数据。
     *
     * @param citations 引用列表
     * @param noAnswer  是否无命中
     * @return 含 citations 与 noAnswer 的数据对象
     */
    private Map<String, Object> citationsPayload(List<CitationVO> citations, boolean noAnswer) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("citations", citations);
        payload.put("noAnswer", noAnswer);
        return payload;
    }

    /**
     * 解析检索词：改写结果可用时直接使用，否则回退为「上一轮问题 + 当前问题」拼接。
     *
     * @param question     当前问题原文
     * @param lastQuestion 上一轮问题，可为 null
     * @param rewritten    预处理改写结果，可为 null
     * @return 用于知识检索的查询文本
     */
    private String resolveRetrievalQuery(String question, String lastQuestion, String rewritten) {
        boolean rewriteUsable = rewritten != null && !rewritten.isBlank() && !rewritten.equals(question);
        if (rewriteUsable) {
            return rewritten;
        }
        String last = lastQuestion == null ? "" : lastQuestion;
        return last.isEmpty() ? question : last + "\n" + question;
    }

    /**
     * 规整问题：去首尾空白，空值返回 400。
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
     * 校验并归一化 topK，越界返回 400 而不是静默截断。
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
     * 取 SSE 超时毫秒数，配置缺失时使用 70s 兜底。
     *
     * @return 超时毫秒数
     */
    private long streamTimeoutMs() {
        if (aiProperties.stream() == null || aiProperties.stream().timeout() == null) {
            return DEFAULT_STREAM_TIMEOUT_MS;
        }
        return aiProperties.stream().timeout().toMillis();
    }

    /**
     * 完成发射器，忽略重复完成或连接已关闭的异常。
     *
     * @param emitter SSE 发射器
     */
    private void completeQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception e) {
            log.debug("SSE 完成时连接已关闭，error={}", e.getClass().getSimpleName());
        }
    }

    /**
     * 一次流式问答的线程上下文快照。
     *
     * @param emitter        SSE 发射器
     * @param operator       登录用户快照
     * @param tenantId       租户 ID 快照
     * @param tenantType     租户类型快照
     * @param tenantCode     企业编码快照
     * @param conversationId 会话 ID
     * @param question       用户问题原文
     * @param rounds         Redis 短期会话历史轮次
     * @param topK           引用条数
     */
    private record StreamContext(
            SseEmitter emitter,
            LoginUser operator,
            Long tenantId,
            String tenantType,
            String tenantCode,
            String conversationId,
            String question,
            List<String> rounds,
            int topK) {
    }
}
