package com.servicedesk.service.ai.impl;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.dto.request.ai.AgentChatRequest;
import com.servicedesk.dto.request.ai.AgentConfirmRequest;
import com.servicedesk.entity.AgentRun;
import com.servicedesk.entity.AgentStep;
import com.servicedesk.entity.enums.AgentRunStatus;
import com.servicedesk.entity.enums.AgentStepStatus;
import com.servicedesk.entity.enums.AgentStepType;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.service.ai.AgentService;
import com.servicedesk.service.ai.agent.AgentConcurrencyGuard;
import com.servicedesk.service.ai.agent.AgentConfirmTokenStore;
import com.servicedesk.service.ai.agent.AgentConfirmTokenStore.ConfirmTokenRecord;
import com.servicedesk.service.ai.agent.AgentQuotaGuard;
import com.servicedesk.service.ai.agent.AgentRunner;
import com.servicedesk.service.ai.agent.tool.AgentToolContext;
import com.servicedesk.service.ai.agent.tool.AgentToolRegistry;
import com.servicedesk.service.ai.agent.tool.AgentToolResult;
import com.servicedesk.service.support.QueryPreprocessor;
import com.servicedesk.service.support.QueryPreprocessor.PreprocessResult;
import com.servicedesk.vo.AgentChatVO;
import com.servicedesk.vo.AgentConfirmVO;
import com.servicedesk.vo.AgentRunVO;
import com.servicedesk.vo.AgentStepVO;
import com.servicedesk.vo.CitationVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Agent 工作模式服务实现（AI-03，接口 7.4 / 7.5 / 7.6，只读直执 + 写操作确认 + 轨迹查询）。
 *
 * <p>
 * 属于业务实现层，只做准入、闸门、确认流转与落库编排：并发锁交给 {@link AgentConcurrencyGuard}，
 * 日配额交给 {@link AgentQuotaGuard}，领域门控与改写交给共用的 {@link QueryPreprocessor}，
 * ReAct 循环交给 {@link AgentRunner}，确认令牌交给 {@link AgentConfirmTokenStore}，
 * 写工具派发交给 {@link AgentToolRegistry}，运行与步骤落库交给 {@link AgentRunRecorder}。
 * 不写工具实现、不直接调用模型网关。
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
@Service
@RequiredArgsConstructor
public class AgentServiceImpl implements AgentService {

    /** 领域外或无意义目标的固定拒答文案，不调用编排模型与工具 */
    private static final String REFUSAL_ANSWER = "抱歉，我只能协助处理与售后服务、设备报修和工单相关的问题。";

    /** 用户取消待确认写操作后的回答 */
    private static final String CANCEL_ANSWER = "已取消执行";

    /** 用户取消待确认写操作的原因摘要，写入 {@code agent_run.error_message} */
    private static final String CANCEL_REASON = "用户取消执行";

    /** 单用户并发闸门，同一用户同一时刻只允许一次进行中的运行 */
    private final AgentConcurrencyGuard agentConcurrencyGuard;

    /** 日 token 配额闸门 */
    private final AgentQuotaGuard agentQuotaGuard;

    /** 共用问题预处理器，领域门控 + 书面化改写 */
    private final QueryPreprocessor queryPreprocessor;

    /** 运行与步骤落库记录器，独立事务旁路写入 */
    private final AgentRunRecorder agentRunRecorder;

    /** 写操作确认令牌存储，负责令牌消费与同参数幂等占位 */
    private final AgentConfirmTokenStore agentConfirmTokenStore;

    /** 工具注册表，确认后派发写工具并复用角色校验 */
    private final AgentToolRegistry agentToolRegistry;

    /** 有界 ReAct 编排器 */
    private final AgentRunner agentRunner;

    /** AI 配置，提供目标长度上限 */
    private final AiProperties aiProperties;

    /** JSON 序列化器，用于解析运行引用与步骤入参的落库 JSON 文本 */
    private final ObjectMapper objectMapper;

    @Override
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

    @Override
    public AgentConfirmVO confirm(AgentConfirmRequest request) {
        LoginUser operator = UserContext.getRequired();
        Long tenantId = TenantContext.getRequiredId();
        AgentRun run = agentRunRecorder.findRun(request.getRunId());
        if (run == null || !Objects.equals(run.getUserId(), operator.id())) {
            // 不存在、跨租户与非发起人统一 404，不泄露运行存在性
            throw new BusinessException(404, "运行不存在");
        }
        ConfirmTokenRecord record = agentConfirmTokenStore.consumeForConfirm(request.getConfirmToken(),
                request.getRunId(), operator.id(), tenantId);
        if (!Boolean.TRUE.equals(request.getApproved())) {
            boolean cancelled = agentRunRecorder.cancelPendingRun(run.getId(), CANCEL_ANSWER, CANCEL_REASON);
            if (!cancelled) {
                throw new BusinessException(409, "该待确认操作已执行或已取消");
            }
            log.info("Agent待确认操作已取消，runId={}，operatorId={}", run.getId(), operator.id());
            return AgentConfirmVO.builder().runId(run.getId()).status(AgentRunStatus.FAILED.name())
                    .answer(CANCEL_ANSWER).build();
        }
        if (!agentRunRecorder.claimConfirmExecution(run.getId())) {
            throw new BusinessException(409, "该待确认操作已执行或已取消");
        }
        int existingSteps = run.getStepCount() == null ? 0 : run.getStepCount();
        int existingTokens = run.getTotalTokens() == null ? 0 : run.getTotalTokens();
        long existingLatency = run.getLatencyMs() == null ? 0L : run.getLatencyMs();
        String citationsJson = run.getCitations() == null ? "[]" : run.getCitations();
        long startNanos = System.nanoTime();
        boolean marked;
        try {
            marked = agentConfirmTokenStore.tryMarkExecuted(tenantId, operator.id(), record.toolName(),
                    record.argsHash());
        } catch (RuntimeException e) {
            long latency = existingLatency + elapsedMs(startNanos);
            String reason = e instanceof BusinessException businessException ? businessException.getMessage()
                    : "确认流程暂不可用，请稍后重试";
            agentRunRecorder.finishRun(run.getId(), AgentRunStatus.FAILED, reason, citationsJson, existingSteps,
                    existingTokens, latency, reason);
            throw e;
        }
        if (!marked) {
            String reason = "相同操作已执行，请勿重复提交";
            agentRunRecorder.finishRun(run.getId(), AgentRunStatus.FAILED, reason, citationsJson, existingSteps,
                    existingTokens, existingLatency + elapsedMs(startNanos), reason);
            throw new BusinessException(409, reason);
        }
        int stepNo = existingSteps + 1;
        AgentToolContext toolContext = new AgentToolContext(tenantId, run.getId(), stepNo, operator);
        long toolStart = System.nanoTime();
        AgentToolResult result = agentToolRegistry.execute(record.toolName(), toolContext, record.args());
        long toolLatency = elapsedMs(toolStart);
        String argumentsJson = record.args() == null ? "{}" : record.args().toString();
        agentRunRecorder.appendStep(run.getId(), stepNo, AgentStepType.TOOL, record.toolName(), argumentsJson,
                result.summary(), result.status(), toolLatency);
        boolean success = result.status() == AgentStepStatus.OK;
        AgentRunStatus finalStatus = success ? AgentRunStatus.SUCCESS : AgentRunStatus.FAILED;
        String answer = result.summary() == null || result.summary().isBlank()
                ? (success ? "操作已执行" : "操作执行失败，请稍后重试")
                : result.summary();
        String errorMessage = success ? null : answer;
        agentRunRecorder.finishRun(run.getId(), finalStatus, answer, citationsJson, stepNo, existingTokens,
                existingLatency + elapsedMs(startNanos), errorMessage);
        log.info("Agent待确认操作执行完成，runId={}，tool={}，status={}，stepNo={}，latencyMs={}", run.getId(),
                record.toolName(), finalStatus, stepNo, toolLatency);
        return AgentConfirmVO.builder().runId(run.getId()).status(finalStatus.name()).answer(answer).build();
    }

    @Override
    public AgentRunVO getRun(Long runId) {
        LoginUser operator = UserContext.getRequired();
        AgentRun run = agentRunRecorder.findRun(runId);
        boolean admin = Role.ADMIN.name().equals(operator.role());
        if (run == null || (!admin && !Objects.equals(run.getUserId(), operator.id()))) {
            // 不存在、跨租户、非管理员查他人运行统一 404，不泄露运行存在性
            throw new BusinessException(404, "运行不存在");
        }
        List<AgentStep> steps = agentRunRecorder.listSteps(run.getId());
        List<AgentStepVO> stepVOs = new ArrayList<>(steps.size());
        for (AgentStep step : steps) {
            stepVOs.add(toStepVO(step));
        }
        return AgentRunVO.builder()
                .runId(run.getId())
                .goal(run.getGoal())
                .status(run.getStatus())
                .stepCount(run.getStepCount() == null ? 0 : run.getStepCount())
                .totalTokens(run.getTotalTokens() == null ? 0 : run.getTotalTokens())
                .latencyMs(run.getLatencyMs() == null ? 0 : run.getLatencyMs())
                .answer(run.getAnswer())
                .citations(parseCitations(run.getCitations()))
                .steps(stepVOs)
                .build();
    }

    /**
     * 把步骤实体装配为步骤视图：入参 JSON 解析为对象，其余字段原样透出。
     *
     * @param step 步骤实体，不会为 null
     * @return 步骤视图
     */
    private AgentStepVO toStepVO(AgentStep step) {
        return AgentStepVO.builder()
                .stepNo(step.getStepNo())
                .type(step.getType())
                .toolName(step.getToolName())
                .arguments(parseArguments(step.getArguments()))
                .resultSummary(step.getResultSummary())
                .status(step.getStatus())
                .latencyMs(step.getLatencyMs())
                .build();
    }

    /**
     * 解析引用列表 JSON 文本，空值、非数组或解析失败按空列表返回。
     *
     * <p>
     * 逐字段用 JSON 节点构造 {@link CitationVO}，不依赖响应对象的反序列化构造器，
     * 避免解析行为随 VO 注解变化而失效。
     * </p>
     *
     * @param json 引用列表 JSON 文本，可为 null
     * @return 引用列表，不会为 null
     */
    private List<CitationVO> parseCitations(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            if (root == null || !root.isArray()) {
                return List.of();
            }
            List<CitationVO> citations = new ArrayList<>(root.size());
            for (JsonNode node : root) {
                citations.add(CitationVO.builder()
                        .articleId(node.hasNonNull("articleId") ? node.get("articleId").asLong() : null)
                        .title(node.hasNonNull("title") ? node.get("title").asText() : null)
                        .chunkId(node.hasNonNull("chunkId") ? node.get("chunkId").asText() : null)
                        .heading(node.hasNonNull("heading") ? node.get("heading").asText() : null)
                        .snippet(node.hasNonNull("snippet") ? node.get("snippet").asText() : null)
                        .score(node.hasNonNull("score") ? node.get("score").asDouble() : null)
                        .build());
            }
            return citations;
        } catch (Exception e) {
            log.warn("agent_run引用JSON解析失败，按空列表返回，error={}", e.getClass().getSimpleName());
            return List.of();
        }
    }

    /**
     * 解析工具入参 JSON 文本为对象，空值、非对象或解析失败按空对象返回。
     *
     * @param json 入参 JSON 文本，可为 null
     * @return 入参对象，不会为 null
     */
    private Map<String, Object> parseArguments(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> arguments = objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {
            });
            return arguments == null ? Map.of() : arguments;
        } catch (Exception e) {
            log.warn("agent_step入参JSON解析失败，按空对象返回，error={}", e.getClass().getSimpleName());
            return Map.of();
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
