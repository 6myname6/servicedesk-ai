package com.servicedesk.service.ai.impl;

import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.entity.AgentRun;
import com.servicedesk.entity.AgentStep;
import com.servicedesk.entity.enums.AgentRunStatus;
import com.servicedesk.entity.enums.AgentStepStatus;
import com.servicedesk.entity.enums.AgentStepType;
import com.servicedesk.mapper.AgentRunMapper;
import com.servicedesk.mapper.AgentStepMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Agent 运行与步骤落库记录器：把一次工作模式的运行档案与步骤明细写入
 * {@code agent_run} / {@code agent_step}。
 *
 * <p>
 * 属于 AI 模块内部的支撑组件，是轨迹回放（接口 7.6）与审计的唯一写入入口。
 * 业务代码不直接操作这两张表，统一走这里。三条约束：
 * </p>
 *
 * <ul>
 * <li><b>独立事务</b>（{@link Propagation#REQUIRES_NEW}）：落库与主流程解耦，
 * 主流程回滚不抹掉已产生的运行档案，旁路写失败也只记录 error 日志，不影响主流程返回；</li>
 * <li><b>身份只取服务端上下文</b>：租户与用户 ID 分别来自 {@link TenantContext} 与
 * {@link UserContext}，不接受模型参数或调用方伪造；</li>
 * <li><b>只存摘要</b>：不落完整 prompt 与完整工具响应；可选字段（{@code answer} /
 * {@code citations} / {@code error_message}）更新一律用 {@link LambdaUpdateWrapper#set}
 * 显式赋值，保证需要时能真正清空为 null。</li>
 * </ul>
 *
 * <p>
 * 写入前按列宽截断（目标、会话 ID、工具名、失败原因），避免超长值触发 MySQL 1406
 * 导致整条记录丢失。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentRunRecorder {

    /** 目标落库最大长度，与 {@code agent_run.goal} 的 VARCHAR(1024) 列宽一致 */
    private static final int GOAL_MAX_LENGTH = 1024;

    /** 会话 ID 落库最大长度，与 {@code agent_run.conversation_id} 的 VARCHAR(64) 列宽一致 */
    private static final int CONVERSATION_ID_MAX_LENGTH = 64;

    /** 工具名落库最大长度，与 {@code agent_step.tool_name} 的 VARCHAR(64) 列宽一致 */
    private static final int TOOL_NAME_MAX_LENGTH = 64;

    /** 失败原因落库最大长度，与 {@code agent_run.error_message} 的 VARCHAR(1024) 列宽一致 */
    private static final int ERROR_MESSAGE_MAX_LENGTH = 1024;

    /** 未调用知识检索时的空引用 JSON，与接口文档 A.16 的空数组口径一致 */
    private static final String EMPTY_CITATIONS = "[]";

    /** 运行记录 Mapper */
    private final AgentRunMapper agentRunMapper;

    /** 步骤明细 Mapper */
    private final AgentStepMapper agentStepMapper;

    /**
     * 创建一条进行中的运行记录（{@code status=RUNNING}，步数与 token 初始为 0）。
     *
     * <p>
     * 独立事务写入；写失败只记 error 日志并返回 null，不向上抛异常。
     * 租户与发起人从服务端上下文取，调用方不能指定。
     * </p>
     *
     * @param goal           用户目标原文，超长按列宽截断
     * @param conversationId 会话 ID，仅透传，可为 null
     * @return 新运行记录主键；写失败时返回 null
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Long createRun(String goal, String conversationId) {
        try {
            return insertRun(goal, conversationId, AgentRunStatus.RUNNING, null, null, null);
        } catch (Exception e) {
            log.error("agent_run创建失败，tenantId={}", TenantContext.get(), e);
            return null;
        }
    }

    /**
     * 创建一条领域外短路的 0 步运行记录。
     *
     * <p>
     * 固定口径：{@code status=SUCCESS}、{@code step_count=0}、{@code total_tokens=0}、
     * {@code latency_ms=0}、{@code citations=[]}、{@code answer} 为固定拒答文案；
     * 独立事务写入，写失败只记 error 日志并返回 null。
     * </p>
     *
     * @param goal           用户目标原文，超长按列宽截断
     * @param conversationId 会话 ID，仅透传，可为 null
     * @param answer         固定拒答文案
     * @return 新运行记录主键；写失败时返回 null
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Long createShortCircuitRun(String goal, String conversationId, String answer) {
        try {
            return insertRun(goal, conversationId, AgentRunStatus.SUCCESS, answer, EMPTY_CITATIONS, null);
        } catch (Exception e) {
            log.error("agent_run短路记录创建失败，tenantId={}", TenantContext.get(), e);
            return null;
        }
    }

    /**
     * 追加一条步骤明细。
     *
     * <p>
     * 步骤只追加不修改；独立事务写入，写失败只记 error 日志，不影响主流程。
     * {@code runId} 为空时直接跳过，避免运行创建失败后继续写孤儿步骤。
     * </p>
     *
     * @param runId         所属运行 ID，可为 null（为空时跳过）
     * @param stepNo        步序号，从 1 起
     * @param type          步骤类型：LLM / TOOL
     * @param toolName      工具名，LLM 步骤传 null；超长按列宽截断
     * @param arguments     工具入参 JSON 文本，LLM 步骤传 null
     * @param resultSummary 结果摘要或错误摘要，不落完整响应
     * @param status        步骤状态：OK / FAILED / BLOCKED
     * @param latencyMs     步骤耗时（毫秒）
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void appendStep(Long runId, int stepNo, AgentStepType type, String toolName, String arguments,
            String resultSummary, AgentStepStatus status, long latencyMs) {
        if (runId == null) {
            return;
        }
        try {
            AgentStep step = new AgentStep();
            step.setTenantId(TenantContext.getRequiredId());
            step.setRunId(runId);
            step.setStepNo(stepNo);
            step.setType(type.name());
            step.setToolName(truncate(toolName, TOOL_NAME_MAX_LENGTH));
            step.setArguments(arguments);
            step.setResultSummary(resultSummary);
            step.setStatus(status.name());
            step.setLatencyMs(clampLatency(latencyMs));
            agentStepMapper.insert(step);
        } catch (Exception e) {
            log.error("agent_step写入失败，runId={}，stepNo={}", runId, stepNo, e);
        }
    }

    /**
     * 按主键查询运行记录，租户条件由持久层租户拦截器注入。
     *
     * @param runId 运行 ID，可为 null
     * @return 运行记录；不存在或跨租户不可见时返回 null
     */
    public AgentRun findRun(Long runId) {
        if (runId == null) {
            return null;
        }
        return agentRunMapper.selectById(runId);
    }

    /**
     * 按运行 ID 正序查询步骤明细，租户条件由持久层租户拦截器注入。
     *
     * <p>
     * 供轨迹回放（接口 7.6）装配使用，step_no 唯一标识同一运行内的步骤顺序。
     * </p>
     *
     * @param runId 运行 ID，可为 null
     * @return 按 {@code step_no} 正序排列的步骤列表；runId 为空时返回空列表
     */
    public List<AgentStep> listSteps(Long runId) {
        if (runId == null) {
            return List.of();
        }
        return agentStepMapper.selectList(new LambdaQueryWrapper<AgentStep>()
                .eq(AgentStep::getRunId, runId)
                .orderByAsc(AgentStep::getStepNo));
    }

    /**
     * 确认执行前抢占运行：把状态从 {@code NEED_CONFIRM} 条件更新为 {@code RUNNING}。
     *
     * <p>
     * 条件更新是并发确认幂等的数据库兜底：同一运行同时收到多个确认时只有影响行数为 1 的
     * 请求获得执行权，其余按已处理拒绝；不新增表或列。
     * </p>
     *
     * @param runId 运行 ID，可为 null
     * @return true 表示抢占成功；false 表示运行已执行、已取消或状态不符
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean claimConfirmExecution(Long runId) {
        if (runId == null) {
            return false;
        }
        int updated = agentRunMapper.update(null, new LambdaUpdateWrapper<AgentRun>()
                .eq(AgentRun::getId, runId)
                .eq(AgentRun::getTenantId, TenantContext.getRequiredId())
                .eq(AgentRun::getStatus, AgentRunStatus.NEED_CONFIRM.name())
                .set(AgentRun::getStatus, AgentRunStatus.RUNNING.name()));
        return updated == 1;
    }

    /**
     * 取消待确认运行：把状态从 {@code NEED_CONFIRM} 条件更新为 {@code FAILED}。
     *
     * <p>
     * 与确认执行互斥：并发取消或确认时只有一方能更新成功；通过
     * {@link LambdaUpdateWrapper#set} 显式写入回答与失败原因，不修改已有引用。
     * </p>
     *
     * @param runId        运行 ID，可为 null
     * @param answer       取消后的可读回答
     * @param errorMessage 取消原因摘要
     * @return true 表示取消成功；false 表示运行已执行或状态不符
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean cancelPendingRun(Long runId, String answer, String errorMessage) {
        if (runId == null) {
            return false;
        }
        int updated = agentRunMapper.update(null, new LambdaUpdateWrapper<AgentRun>()
                .eq(AgentRun::getId, runId)
                .eq(AgentRun::getTenantId, TenantContext.getRequiredId())
                .eq(AgentRun::getStatus, AgentRunStatus.NEED_CONFIRM.name())
                .set(AgentRun::getStatus, AgentRunStatus.FAILED.name())
                .set(AgentRun::getAnswer, answer)
                .set(AgentRun::getErrorMessage, truncate(errorMessage, ERROR_MESSAGE_MAX_LENGTH)));
        return updated == 1;
    }

    /**
     * 更新运行的终态或待确认状态与汇总信息。
     *
     * <p>
     * {@code answer} / {@code citations} / {@code error_message} 为可选字段，
     * 必须通过 {@link LambdaUpdateWrapper#set} 显式赋值：{@code updateById} 会跳过 null，
     * 导致需要清空的旧值残留。独立事务写入，写失败只记 error 日志，不影响主流程。
     * {@code runId} 为空时直接跳过。
     * </p>
     *
     * @param runId        运行 ID，可为 null（为空时跳过）
     * @param status       目标状态：SUCCESS / FAILED / NEED_CONFIRM
     * @param answer       最终回答，可为 null（按 null 显式落库）
     * @param citations    引用列表 JSON 文本，可为 null（按 null 显式落库）
     * @param stepCount    实际步数
     * @param totalTokens  累计 token 总量
     * @param latencyMs    总耗时（毫秒）
     * @param errorMessage 失败原因，可为 null；超长按列宽截断
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void finishRun(Long runId, AgentRunStatus status, String answer, String citations,
            int stepCount, int totalTokens, long latencyMs, String errorMessage) {
        if (runId == null) {
            return;
        }
        try {
            agentRunMapper.update(null, new LambdaUpdateWrapper<AgentRun>()
                    .eq(AgentRun::getId, runId)
                    .set(AgentRun::getStatus, status.name())
                    .set(AgentRun::getStepCount, stepCount)
                    .set(AgentRun::getTotalTokens, totalTokens)
                    .set(AgentRun::getLatencyMs, clampLatency(latencyMs))
                    .set(AgentRun::getAnswer, answer)
                    .set(AgentRun::getCitations, citations)
                    .set(AgentRun::getErrorMessage, truncate(errorMessage, ERROR_MESSAGE_MAX_LENGTH)));
        } catch (Exception e) {
            log.error("agent_run更新失败，runId={}，status={}", runId, status, e);
        }
    }

    /**
     * 插入运行记录，租户与发起人只取当前线程上下文。
     *
     * @param goal           用户目标原文
     * @param conversationId 会话 ID
     * @param status         初始状态
     * @param answer         最终回答，非短路场景为 null
     * @param citations      引用 JSON 文本，非短路场景为 null
     * @param errorMessage   失败原因，正常创建为 null
     * @return 新运行记录主键
     */
    private Long insertRun(String goal, String conversationId, AgentRunStatus status, String answer,
            String citations, String errorMessage) {
        AgentRun run = new AgentRun();
        run.setTenantId(TenantContext.getRequiredId());
        run.setUserId(UserContext.getUserId());
        run.setConversationId(truncate(conversationId, CONVERSATION_ID_MAX_LENGTH));
        run.setGoal(truncate(goal, GOAL_MAX_LENGTH));
        run.setStatus(status.name());
        run.setStepCount(0);
        run.setTotalTokens(0);
        run.setLatencyMs(0);
        run.setAnswer(answer);
        run.setCitations(citations);
        run.setErrorMessage(truncate(errorMessage, ERROR_MESSAGE_MAX_LENGTH));
        agentRunMapper.insert(run);
        return run.getId();
    }

    /**
     * 按最大长度截断字符串，防止超长值触发 MySQL 1406 导致记录丢失。
     *
     * @param value 原始文本，可为 null
     * @param max   最大保留长度
     * @return 截断后的文本；null 原样返回
     */
    private String truncate(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }

    /**
     * 把耗时夹紧到非负 int 范围，防止 long 溢出成负数。
     *
     * @param latencyMs 原始耗时（毫秒）
     * @return 落库用耗时
     */
    private int clampLatency(long latencyMs) {
        return (int) Math.min(Math.max(latencyMs, 0L), Integer.MAX_VALUE);
    }
}
