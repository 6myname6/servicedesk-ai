package com.servicedesk.service.ai.agent;

import java.util.Objects;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Component;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.dto.request.ai.AgentConfirmRequest;
import com.servicedesk.entity.AgentRun;
import com.servicedesk.entity.enums.AgentRunStatus;
import com.servicedesk.entity.enums.AgentStepStatus;
import com.servicedesk.entity.enums.AgentStepType;
import com.servicedesk.service.ai.AgentService;
import com.servicedesk.service.ai.agent.AgentConfirmTokenStore.ConfirmTokenRecord;
import com.servicedesk.service.ai.agent.tool.AgentToolContext;
import com.servicedesk.service.ai.agent.tool.AgentToolRegistry;
import com.servicedesk.service.ai.agent.tool.AgentToolResult;
import com.servicedesk.service.ai.impl.AgentRunRecorder;
import com.servicedesk.vo.AgentConfirmVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Agent 写操作确认执行组件：消费一次性确认令牌，执行或取消待确认写操作并回写终态。
 *
 * <p>
 * 属于 AI 编排层的确认流转组件，承接 {@link AgentService#confirm(AgentConfirmRequest)} 的全部流程。
 * 判定顺序固定：运行存在且属于当前用户（否则统一 404）→ 原子消费并校验令牌
 * （过期/已用/参数被篡改 409，他人令牌 404）→ {@code approved=false} 条件更新为
 * {@code FAILED} 且不写业务数据；{@code approved=true} 条件抢占运行、做同参数幂等占位、
 * 在服务端身份上下文执行写工具，追加 {@code TOOL} 步骤并写入终态。
 * 本类不加数据库事务：写工具自身事务在 {@code TicketService} 内，运行落库走独立事务。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentConfirmExecutor {

    /** 用户取消待确认写操作后的回答 */
    private static final String CANCEL_ANSWER = "已取消执行";

    /** 用户取消待确认写操作的原因摘要，写入 {@code agent_run.error_message} */
    private static final String CANCEL_REASON = "用户取消执行";

    /** 运行与步骤落库记录器，独立事务旁路写入 */
    private final AgentRunRecorder agentRunRecorder;

    /** 写操作确认令牌存储，负责令牌消费与同参数幂等占位 */
    private final AgentConfirmTokenStore agentConfirmTokenStore;

    /** 工具注册表，确认后派发写工具并复用角色校验 */
    private final AgentToolRegistry agentToolRegistry;

    /**
     * 确认或取消待执行的写操作。
     *
     * @param request 确认入参，runId、confirmToken、approved 均必填
     * @return 运行 ID、终态与执行结果或取消说明
     * @throws BusinessException 未登录 401、参数非法 400、运行不存在或他人令牌 404、
     *                           重复/并发/过期/篡改 409、Redis 不可用 503
     */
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

    /**
     * 计算从起始纳秒到现在的毫秒数。
     *
     * @param startNanos 起始纳秒
     * @return 耗时毫秒
     */
    private long elapsedMs(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }
}
