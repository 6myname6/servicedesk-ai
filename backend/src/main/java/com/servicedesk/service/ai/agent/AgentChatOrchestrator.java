package com.servicedesk.service.ai.agent;

import java.util.List;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Component;

import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.dto.request.ai.AgentChatRequest;
import com.servicedesk.entity.enums.AgentRunStatus;
import com.servicedesk.service.ai.AgentService;
import com.servicedesk.service.ai.impl.AgentRunRecorder;
import com.servicedesk.service.support.QueryPreprocessor;
import com.servicedesk.service.support.QueryPreprocessor.PreprocessResult;
import com.servicedesk.vo.AgentChatVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Agent 工作模式对话编排组件：准入校验、并发与配额闸门、领域门控短路、创建运行并编排执行。
 *
 * <p>
 * 属于 AI 编排层的会话入口组件，承接 {@link AgentService#chat(AgentChatRequest)} 的全部流程：
 * 并发锁交给 {@link AgentConcurrencyGuard}，日配额交给 {@link AgentQuotaGuard}，
 * 领域门控与改写交给共用的 {@link QueryPreprocessor}，ReAct 循环交给 {@link AgentRunner}，
 * 运行与步骤落库交给 {@link AgentRunRecorder}。不写工具实现、不直接调用模型网关。
 * </p>
 *
 * <p>
 * 一次请求的顺序固定，不能调换：
 * </p>
 * <ol>
 * <li>规整目标：去空白后非空且不超过 {@code ai.agent.max-goal-length}，不通过抛 400 且不加锁、不落库；</li>
 * <li>并发闸门与日配额：任一不通过直接拒绝，不产生运行记录；Redis 不可用时闸门内部 fail-closed 503；</li>
 * <li>预处理：只传目标原文；领域外或无意义目标直接创建 0 步运行记录并返回固定拒答，
 * 不调用编排模型与工具；预处理抛异常时按原文继续；</li>
 * <li>创建 {@code agent_run}（RUNNING，goal 存原始目标）后调用 {@link AgentRunner} 编排改写后的目标；</li>
 * <li>写入终态、回答、引用、步数、token 与耗时，并累加日配额消耗；</li>
 * <li>{@code finally} 释放并发锁，保证任何异常都不会留下无法过期的锁占位。</li>
 * </ol>
 *
 * <p>
 * 事务边界：编排链路横跨 Redis、MySQL 与模型 HTTP，且落库组件使用独立事务，本类不加
 * {@code @Transactional}，避免长时间占用数据库连接。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentChatOrchestrator {

    /** 领域外或无意义目标的固定拒答文案，不调用编排模型与工具 */
    private static final String REFUSAL_ANSWER = "抱歉，我只能协助处理与售后服务、设备报修和工单相关的问题。";

    /** 单用户并发闸门，同一用户同一时刻只允许一次进行中的运行 */
    private final AgentConcurrencyGuard agentConcurrencyGuard;

    /** 日 token 配额闸门 */
    private final AgentQuotaGuard agentQuotaGuard;

    /** 共用问题预处理器，领域门控 + 书面化改写 */
    private final QueryPreprocessor queryPreprocessor;

    /** 运行与步骤落库记录器，独立事务旁路写入 */
    private final AgentRunRecorder agentRunRecorder;

    /** 有界 ReAct 编排器 */
    private final AgentRunner agentRunner;

    /** AI 配置，提供目标长度上限 */
    private final AiProperties aiProperties;

    /**
     * 提交自然语言目标并发起一次工作模式运行。
     *
     * @param request 工作模式入参，message 必填且不超过 2000 字，conversationId 仅透传
     * @return 运行 ID、状态、最终回答/可读原因与知识引用
     * @throws BusinessException 未登录 401、目标为空或超长 400、并发运行或日配额耗尽 429、依赖不可用 503
     */
    public AgentChatVO chat(AgentChatRequest request) {
        LoginUser operator = UserContext.getRequired();
        String goal = normalizeGoal(request.getMessage());
        String lockToken = agentConcurrencyGuard.tryAcquire();
        if (lockToken == null) {
            log.warn("Agent运行被并发闸门拒绝，tenantId={}，userId={}", TenantContext.get(), operator.id());
            throw new BusinessException(429, "您有任务正在处理中，请稍后再试");
        }
        try {
            agentQuotaGuard.checkQuota();
            PreprocessResult preprocessResult = preprocess(goal, operator);
            if (!preprocessResult.relevant()) {
                Long runId = agentRunRecorder.createShortCircuitRun(goal, request.getConversationId(),
                        REFUSAL_ANSWER);
                if (runId == null) {
                    throw new BusinessException(503, "服务繁忙，请稍后重试");
                }
                log.info("Agent领域外短路，runId={}，operatorId={}", runId, operator.id());
                return AgentChatVO.builder()
                        .runId(runId)
                        .status(AgentRunStatus.SUCCESS.name())
                        .answer(REFUSAL_ANSWER)
                        .citations(List.of())
                        .build();
            }
            Long runId = agentRunRecorder.createRun(goal, request.getConversationId());
            if (runId == null) {
                throw new BusinessException(503, "服务繁忙，请稍后重试");
            }
            AgentRunner.TenantSnapshot tenant = new AgentRunner.TenantSnapshot(
                    TenantContext.getRequiredId(), TenantContext.getType(), TenantContext.getCode());
            long startNanos = System.nanoTime();
            AgentRunner.Outcome outcome;
            try {
                outcome = agentRunner.run(new AgentRunner.RunInput(runId, goal, preprocessResult.rewritten(),
                        operator, tenant));
            } catch (RuntimeException e) {
                // 编排层理论上不抛业务异常，兜底保证运行记录落到 FAILED 并释放锁
                log.error("Agent编排出现未预期异常，runId={}", runId, e);
                outcome = AgentRunner.Outcome.failure("AI 处理出现异常，请稍后重试", 0, 0,
                        elapsedMs(startNanos), List.of(), "[]");
            }
            agentRunRecorder.finishRun(runId, outcome.status(), outcome.answer(), outcome.citationsJson(),
                    outcome.stepCount(), outcome.totalTokens(), outcome.latencyMs(), outcome.errorMessage());
            agentQuotaGuard.addTokens(outcome.totalTokens());
            log.info("Agent运行完成，runId={}，status={}，steps={}，tokens={}，latencyMs={}", runId,
                    outcome.status(), outcome.stepCount(), outcome.totalTokens(), outcome.latencyMs());
            return AgentChatVO.builder()
                    .runId(runId)
                    .status(outcome.status().name())
                    .answer(outcome.answer())
                    .citations(outcome.citations() == null ? List.of() : outcome.citations())
                    .pendingAction(outcome.pendingAction())
                    .confirmToken(outcome.confirmToken())
                    .build();
        } finally {
            agentConcurrencyGuard.release(lockToken);
        }
    }

    /**
     * 规整目标：去首尾空白并校验非空与长度上限。
     *
     * @param rawGoal 原始目标，可为 null
     * @return 去空白后的目标
     * @throws BusinessException 空目标或超过上限时抛出 400
     */
    private String normalizeGoal(String rawGoal) {
        String goal = rawGoal == null ? "" : rawGoal.strip();
        if (goal.isEmpty()) {
            throw new BusinessException(400, "目标不能为空");
        }
        int maxLength = aiProperties.agent().maxGoalLength();
        if (goal.length() > maxLength) {
            throw new BusinessException(400, "目标不能超过 " + maxLength + " 字");
        }
        return goal;
    }

    /**
     * 调用共用预处理并做防御性兜底：任何异常、空结果或空改写均按原文放行。
     *
     * @param goal     目标原文
     * @param operator 当前登录用户，仅用于日志
     * @return 预处理结果，不会为 null
     */
    private PreprocessResult preprocess(String goal, LoginUser operator) {
        try {
            PreprocessResult result = queryPreprocessor.preprocess(goal, null);
            if (result == null) {
                return new PreprocessResult(true, goal);
            }
            if (!result.relevant()) {
                return result;
            }
            if (result.rewritten() == null || result.rewritten().isBlank()) {
                return new PreprocessResult(true, goal);
            }
            return result;
        } catch (RuntimeException e) {
            // 只记异常类型与长度，不打印用户原文，避免业务内容进日志
            log.warn("Agent预处理异常，按原文继续，operatorId={}，goalLength={}，error={}",
                    operator.id(), goal.length(), e.getClass().getSimpleName());
            return new PreprocessResult(true, goal);
        }
    }

    /**
     * 计算从起始纳秒到现在的毫秒数，仅用于兜底异常路径的总耗时。
     *
     * @param startNanos 起始纳秒
     * @return 耗时毫秒
     */
    private long elapsedMs(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }
}
