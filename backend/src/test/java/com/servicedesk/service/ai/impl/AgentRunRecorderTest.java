package com.servicedesk.service.ai.impl;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.entity.AgentRun;
import com.servicedesk.entity.AgentStep;
import com.servicedesk.entity.enums.AgentRunStatus;
import com.servicedesk.entity.enums.AgentStepStatus;
import com.servicedesk.entity.enums.AgentStepType;
import com.servicedesk.mapper.AgentRunMapper;
import com.servicedesk.mapper.AgentStepMapper;
import com.servicedesk.support.TenantTestSupport;

/**
 * Agent 运行记录器集成测试：跑真实 MySQL，验证运行与步骤的落库口径。
 *
 * <p>
 * 记录器使用独立事务（{@code REQUIRES_NEW}），用例事务回滚无法清理其写入，
 * 因此在 {@link #tearDown()} 中按运行 ID 手工删除运行与步骤记录。
 * </p>
 */
class AgentRunRecorderTest extends TenantTestSupport {

    /** 用例用户 ID。 */
    private static final long USER_ID = 7101L;

    /** 被测记录器。 */
    @Autowired
    private AgentRunRecorder agentRunRecorder;

    /** 运行 Mapper，用于核对落库结果与清理数据。 */
    @Autowired
    private AgentRunMapper agentRunMapper;

    /** 步骤 Mapper，用于核对落库结果与清理数据。 */
    @Autowired
    private AgentStepMapper agentStepMapper;

    /** 本轮用例创建过的运行 ID，结束后逐个清理。 */
    private final List<Long> createdRunIds = new ArrayList<>();

    /**
     * 写入当前登录用户上下文，记录器从上下文取发起人。
     */
    @BeforeEach
    void setUp() {
        UserContext.set(new LoginUser(USER_ID, "agent_ut", "测试用户", "ENGINEER", null));
    }

    /**
     * 清理本轮用例写入的步骤与运行记录，并清空用户上下文。
     */
    @AfterEach
    void tearDown() {
        for (Long runId : createdRunIds) {
            agentStepMapper.delete(Wrappers.<AgentStep>lambdaQuery().eq(AgentStep::getRunId, runId));
            agentRunMapper.deleteById(runId);
        }
        createdRunIds.clear();
        UserContext.clear();
    }

    /**
     * 创建运行：状态为 RUNNING、步数与 token 为 0，租户与发起人来自服务端上下文。
     */
    @Test
    @DisplayName("创建运行：RUNNING 初始状态与上下文身份正确落库")
    void shouldCreateRunningRunWithContextIdentity() {
        Long runId = agentRunRecorder.createRun("查一下 SN-2024-001 过保没", "conv-1001");
        createdRunIds.add(runId);

        AgentRun run = agentRunMapper.selectById(runId);
        assertThat(run).isNotNull();
        assertThat(run.getTenantId()).isEqualTo(testTenant().getId());
        assertThat(run.getUserId()).isEqualTo(USER_ID);
        assertThat(run.getGoal()).isEqualTo("查一下 SN-2024-001 过保没");
        assertThat(run.getConversationId()).isEqualTo("conv-1001");
        assertThat(run.getStatus()).isEqualTo("RUNNING");
        assertThat(run.getStepCount()).isZero();
        assertThat(run.getTotalTokens()).isZero();
        assertThat(run.getLatencyMs()).isZero();
        assertThat(run.getAnswer()).isNull();
        assertThat(run.getCitations()).isNull();
        assertThat(run.getErrorMessage()).isNull();
    }

    /**
     * 目标超过列宽时按 1024 字截断，避免触发 MySQL 1406 导致整条运行记录丢失。
     */
    @Test
    @DisplayName("创建运行：超长目标按列宽截断")
    void shouldTruncateOverlongGoal() {
        String longGoal = "目".repeat(1100);

        Long runId = agentRunRecorder.createRun(longGoal, null);
        createdRunIds.add(runId);

        AgentRun run = agentRunMapper.selectById(runId);
        assertThat(run.getGoal()).hasSize(1024);
    }

    /**
     * 追加步骤：LLM 步骤工具名为空，TOOL 步骤保存工具名、入参 JSON 与状态。
     */
    @Test
    @DisplayName("追加步骤：LLM 与 TOOL 步骤字段按契约落库")
    void shouldAppendLlmAndToolSteps() {
        Long runId = agentRunRecorder.createRun("查询工单", null);
        createdRunIds.add(runId);

        agentRunRecorder.appendStep(runId, 1, AgentStepType.LLM, null, null, "决定调用 get_device",
                AgentStepStatus.OK, 1200L);
        agentRunRecorder.appendStep(runId, 2, AgentStepType.TOOL, "get_device", "{\"serialNo\":\"SN-2024-001\"}",
                "AC-2000，已过保", AgentStepStatus.OK, 35L);

        List<AgentStep> steps = agentStepMapper.selectList(Wrappers.<AgentStep>lambdaQuery()
                .eq(AgentStep::getRunId, runId)
                .orderByAsc(AgentStep::getStepNo));
        assertThat(steps).hasSize(2);
        AgentStep llmStep = steps.get(0);
        assertThat(llmStep.getTenantId()).isEqualTo(testTenant().getId());
        assertThat(llmStep.getStepNo()).isEqualTo(1);
        assertThat(llmStep.getType()).isEqualTo("LLM");
        assertThat(llmStep.getToolName()).isNull();
        assertThat(llmStep.getArguments()).isNull();
        assertThat(llmStep.getStatus()).isEqualTo("OK");
        assertThat(llmStep.getLatencyMs()).isEqualTo(1200);

        AgentStep toolStep = steps.get(1);
        assertThat(toolStep.getStepNo()).isEqualTo(2);
        assertThat(toolStep.getType()).isEqualTo("TOOL");
        assertThat(toolStep.getToolName()).isEqualTo("get_device");
        assertThat(toolStep.getArguments()).contains("SN-2024-001");
        assertThat(toolStep.getResultSummary()).isEqualTo("AC-2000，已过保");
        assertThat(toolStep.getStatus()).isEqualTo("OK");
        assertThat(toolStep.getLatencyMs()).isEqualTo(35);
    }

    /**
     * 结束运行：状态、步数、token、耗时、回答、引用与失败原因全部更新。
     */
    @Test
    @DisplayName("结束运行：终态与汇总字段更新成功")
    void shouldFinishRunWithSummaryFields() {
        Long runId = agentRunRecorder.createRun("查工单", null);
        createdRunIds.add(runId);

        agentRunRecorder.finishRun(runId, AgentRunStatus.SUCCESS, "工单处于处理中", "[{\"articleId\":1}]",
                3, 1830, 4200L, null);

        AgentRun run = agentRunMapper.selectById(runId);
        assertThat(run.getStatus()).isEqualTo("SUCCESS");
        assertThat(run.getStepCount()).isEqualTo(3);
        assertThat(run.getTotalTokens()).isEqualTo(1830);
        assertThat(run.getLatencyMs()).isEqualTo(4200);
        assertThat(run.getAnswer()).isEqualTo("工单处于处理中");
        // MySQL JSON 列会重排空白，按内容断言而非逐字比较
        assertThat(run.getCitations()).contains("\"articleId\"").contains("1");
        assertThat(run.getErrorMessage()).isNull();
    }

    /**
     * 可选字段必须能真正清空：再次结束时 answer 与 citations 传 null 应落库为 NULL。
     */
    @Test
    @DisplayName("结束运行：可选字段传 null 时显式清空旧值")
    void shouldClearOptionalFieldsWithExplicitSet() {
        Long runId = agentRunRecorder.createRun("查工单", null);
        createdRunIds.add(runId);
        agentRunRecorder.finishRun(runId, AgentRunStatus.SUCCESS, "旧回答", "[]", 1, 100, 1000L, "旧错误");

        agentRunRecorder.finishRun(runId, AgentRunStatus.FAILED, null, null, 2, 200, 2000L, "模型超时");

        AgentRun run = agentRunMapper.selectById(runId);
        assertThat(run.getStatus()).isEqualTo("FAILED");
        assertThat(run.getAnswer()).isNull();
        assertThat(run.getCitations()).isNull();
        assertThat(run.getErrorMessage()).isEqualTo("模型超时");
    }

    /**
     * 领域外短路：创建 SUCCESS 的 0 步记录，引用固定为空数组 JSON。
     */
    @Test
    @DisplayName("短路记录：SUCCESS、0 步、空引用与固定拒答落库")
    void shouldCreateShortCircuitRun() {
        Long runId = agentRunRecorder.createShortCircuitRun("1+1 等于几", null, "该问题不在售后服务范围内");
        createdRunIds.add(runId);

        AgentRun run = agentRunMapper.selectById(runId);
        assertThat(run.getStatus()).isEqualTo("SUCCESS");
        assertThat(run.getStepCount()).isZero();
        assertThat(run.getTotalTokens()).isZero();
        assertThat(run.getLatencyMs()).isZero();
        assertThat(run.getAnswer()).isEqualTo("该问题不在售后服务范围内");
        assertThat(run.getCitations()).isEqualTo("[]");
        assertThat(run.getErrorMessage()).isNull();
    }

    /**
     * 运行 ID 为空时追加步骤与结束运行均静默跳过，不产生孤儿记录也不抛异常。
     */
    @Test
    @DisplayName("空运行 ID：追加步骤与结束运行安全跳过")
    void shouldSkipWhenRunIdMissing() {
        agentRunRecorder.appendStep(null, 1, AgentStepType.LLM, null, null, "摘要",
                AgentStepStatus.OK, 10L);
        agentRunRecorder.finishRun(null, AgentRunStatus.FAILED, null, null, 0, 0, 0L, "失败");

        List<AgentStep> orphanSteps = agentStepMapper.selectList(Wrappers.<AgentStep>lambdaQuery()
                .isNull(AgentStep::getRunId));
        assertThat(orphanSteps).isEmpty();
    }
}
