package com.servicedesk.service.ai.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.AgentRun;
import com.servicedesk.entity.AgentStep;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Tenant;
import com.servicedesk.mapper.AgentRunMapper;
import com.servicedesk.mapper.AgentStepMapper;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.service.ai.AgentService;
import com.servicedesk.support.TenantTestSupport;
import com.servicedesk.vo.AgentRunVO;
import com.servicedesk.vo.AgentStepVO;
import com.servicedesk.vo.CitationVO;

/**
 * 轨迹回放（US3）集成测试：真实 MySQL 装配，直接造运行与步骤记录后走服务查询。
 *
 * <p>
 * 覆盖 T038 全部口径：发起人可查、管理员可查任意用户运行、非管理员查他人运行与不存在运行
 * 返回同一 404、步骤按 {@code step_no} 正序且字段齐全、0 步短路记录可回放、跨租户不可见。
 * </p>
 */
@SpringBootTest
class AgentRunQueryIntegrationTest extends TenantTestSupport {

    /** 领域外短路的固定拒答文案，与工作模式口径一致。 */
    private static final String REFUSAL_ANSWER = "抱歉，我只能协助处理与售后服务、设备报修和工单相关的问题。";

    /** 被测 Agent 服务。 */
    @Autowired
    private AgentService agentService;

    /** 运行 Mapper，用于造数与清理。 */
    @Autowired
    private AgentRunMapper agentRunMapper;

    /** 步骤 Mapper，用于造数与清理。 */
    @Autowired
    private AgentStepMapper agentStepMapper;

    /** 用户 Mapper，用于造数与清理。 */
    @Autowired
    private SysUserMapper sysUserMapper;

    /** 主用例工程师，作为运行发起人。 */
    private SysUser operatorUser;

    /** 主用例登录用户快照。 */
    private LoginUser operator;

    /** 同租户另一工程师，用于验证他人不可见。 */
    private SysUser otherUser;

    /** 另一工程师登录用户快照。 */
    private LoginUser other;

    /** 同租户管理员，用于验证可查任意用户运行。 */
    private SysUser adminUser;

    /** 管理员登录用户快照。 */
    private LoginUser admin;

    /** 跨租户用例额外租户。 */
    private Tenant extraTenant;

    /** 跨租户用例额外租户内的用户。 */
    private SysUser extraUser;

    /** 本轮主租户创建的运行 ID，结束后清理。 */
    private final List<Long> createdRunIds = new ArrayList<>();

    /** 本轮额外租户创建的运行 ID，结束后清理。 */
    private final List<Long> extraCreatedRunIds = new ArrayList<>();

    /**
     * 造同租户三名用户（发起人、他人、管理员）并设置默认登录用户。
     */
    @BeforeEach
    void setUp() {
        String suffix = Long.toString(System.nanoTime(), 36);
        operatorUser = createUser("agent_run_it_" + suffix, "张工", "ENGINEER");
        operator = loginUser(operatorUser);
        otherUser = createUser("agent_run_other_" + suffix, "李工", "ENGINEER");
        other = loginUser(otherUser);
        adminUser = createUser("agent_run_admin_" + suffix, "王管理", "ADMIN");
        admin = loginUser(adminUser);
        UserContext.set(operator);
    }

    /**
     * 清理本轮运行、步骤、用户与额外租户数据，并清除登录上下文。
     */
    @AfterEach
    void tearDown() {
        restoreTenantContext();
        deleteRuns(createdRunIds);
        if (extraTenant != null) {
            runAsTenant(extraTenant, () -> {
                deleteRuns(extraCreatedRunIds);
                if (extraUser != null) {
                    sysUserMapper.deleteById(extraUser.getId());
                }
            });
        }
        if (operatorUser != null) {
            sysUserMapper.deleteById(operatorUser.getId());
        }
        if (otherUser != null) {
            sysUserMapper.deleteById(otherUser.getId());
        }
        if (adminUser != null) {
            sysUserMapper.deleteById(adminUser.getId());
        }
        UserContext.clear();
    }

    /**
     * 发起人查询完整轨迹：步骤按步序号正序，引用与入参 JSON 解析为结构化对象。
     */
    @Test
    @DisplayName("发起人查询：步骤按序且引用、入参解析完整")
    void shouldReturnOrderedTraceForInitiator() {
        String citationsJson = "[{\"articleId\":21,\"title\":\"SLA 管理办法\",\"chunkId\":\"chunk-2101\","
                + "\"heading\":\"2. 分级标准\",\"snippet\":\"P1：30 分钟响应\",\"score\":0.91}]";
        AgentRun run = insertRun("查 SN-2024-001 过保没，顺便看下 SLA", operatorUser.getId(), "SUCCESS", 2, 1830,
                4200, "SN-2024-001 型号 AC-2000，已过保。", citationsJson, null);
        // 逆序插入，验证结果按 step_no 正序返回而不是插入顺序
        insertStep(run.getId(), 2, "LLM", null, null, "生成最终回答", "OK", 1200);
        insertStep(run.getId(), 1, "TOOL", "get_device", "{\"serialNo\":\"SN-2024-001\"}", "AC-2000，已过保", "OK", 35);

        AgentRunVO vo = agentService.getRun(run.getId());

        assertThat(vo.getRunId()).isEqualTo(run.getId());
        assertThat(vo.getGoal()).isEqualTo("查 SN-2024-001 过保没，顺便看下 SLA");
        assertThat(vo.getStatus()).isEqualTo("SUCCESS");
        assertThat(vo.getStepCount()).isEqualTo(2);
        assertThat(vo.getTotalTokens()).isEqualTo(1830);
        assertThat(vo.getLatencyMs()).isEqualTo(4200);
        assertThat(vo.getAnswer()).isEqualTo("SN-2024-001 型号 AC-2000，已过保。");
        assertThat(vo.getCitations()).hasSize(1);
        CitationVO citation = vo.getCitations().get(0);
        assertThat(citation.getArticleId()).isEqualTo(21L);
        assertThat(citation.getTitle()).isEqualTo("SLA 管理办法");
        assertThat(citation.getChunkId()).isEqualTo("chunk-2101");
        assertThat(citation.getHeading()).isEqualTo("2. 分级标准");
        assertThat(citation.getSnippet()).isEqualTo("P1：30 分钟响应");
        assertThat(citation.getScore()).isEqualTo(0.91);

        assertThat(vo.getSteps()).hasSize(2);
        AgentStepVO first = vo.getSteps().get(0);
        assertThat(first.getStepNo()).isEqualTo(1);
        assertThat(first.getType()).isEqualTo("TOOL");
        assertThat(first.getToolName()).isEqualTo("get_device");
        assertThat(first.getArguments()).containsEntry("serialNo", "SN-2024-001");
        assertThat(first.getResultSummary()).isEqualTo("AC-2000，已过保");
        assertThat(first.getStatus()).isEqualTo("OK");
        assertThat(first.getLatencyMs()).isEqualTo(35);
        AgentStepVO second = vo.getSteps().get(1);
        assertThat(second.getStepNo()).isEqualTo(2);
        assertThat(second.getType()).isEqualTo("LLM");
        assertThat(second.getToolName()).isNull();
        assertThat(second.getArguments()).isEmpty();
        assertThat(second.getResultSummary()).isEqualTo("生成最终回答");
        assertThat(second.getStatus()).isEqualTo("OK");
        assertThat(second.getLatencyMs()).isEqualTo(1200);
    }

    /**
     * 管理员可查询任意用户的运行轨迹。
     */
    @Test
    @DisplayName("管理员查询：可查看他人运行完整轨迹")
    void shouldAllowAdminQueryOtherUsersRun() {
        AgentRun run = insertRun("李工的运行目标", otherUser.getId(), "SUCCESS", 1, 120, 500,
                "已完成查询", "[]", null);
        insertStep(run.getId(), 1, "TOOL", "get_ticket", "{\"ticketNo\":\"TK-1\"}", "处理中", "OK", 40);

        UserContext.set(admin);

        AgentRunVO vo = agentService.getRun(run.getId());

        assertThat(vo.getRunId()).isEqualTo(run.getId());
        assertThat(vo.getGoal()).isEqualTo("李工的运行目标");
        assertThat(vo.getAnswer()).isEqualTo("已完成查询");
        assertThat(vo.getSteps()).hasSize(1);
        assertThat(vo.getSteps().get(0).getToolName()).isEqualTo("get_ticket");
    }

    /**
     * 非管理员查询他人运行与查询不存在运行返回同一 404 文案。
     */
    @Test
    @DisplayName("越权与不存在：非管理员查他人运行与不存在运行返回同一 404")
    void shouldReturnSame404ForOtherUserAndMissingRun() {
        AgentRun run = insertRun("仅本人可见", operatorUser.getId(), "SUCCESS", 0, 0, 0, "已完成", "[]", null);

        UserContext.set(other);
        assertThatThrownBy(() -> agentService.getRun(run.getId()))
                .isInstanceOf(BusinessException.class)
                .hasMessage("运行不存在")
                .extracting("code")
                .isEqualTo(404);

        UserContext.set(operator);
        assertThatThrownBy(() -> agentService.getRun(999999999L))
                .isInstanceOf(BusinessException.class)
                .hasMessage("运行不存在")
                .extracting("code")
                .isEqualTo(404);
    }

    /**
     * 领域外短路的 0 步运行记录可回放：步骤为空数组、引用为空数组、回答为固定拒答。
     */
    @Test
    @DisplayName("0 步短路记录：可回放且步骤与引用为空")
    void shouldReplayShortCircuitZeroStepRun() {
        AgentRun run = insertRun("1+1 等于几", operatorUser.getId(), "SUCCESS", 0, 0, 0, REFUSAL_ANSWER, "[]",
                null);

        AgentRunVO vo = agentService.getRun(run.getId());

        assertThat(vo.getStatus()).isEqualTo("SUCCESS");
        assertThat(vo.getStepCount()).isZero();
        assertThat(vo.getTotalTokens()).isZero();
        assertThat(vo.getLatencyMs()).isZero();
        assertThat(vo.getAnswer()).isEqualTo(REFUSAL_ANSWER);
        assertThat(vo.getCitations()).isEmpty();
        assertThat(vo.getSteps()).isEmpty();
    }

    /**
     * 跨租户运行对另一租户的管理员同样不可见，统一按不存在处理。
     */
    @Test
    @DisplayName("跨租户隔离：另一租户的管理员也查不到该运行")
    void shouldHideRunFromOtherTenantEvenForAdmin() {
        String suffix = Long.toString(System.nanoTime(), 36);
        extraTenant = insertExtraTenant("x", "ACTIVE");
        Long[] extraRunId = new Long[1];
        runAsTenant(extraTenant, () -> {
            extraUser = createUser("agent_run_extra_" + suffix, "跨租户工程师", "ENGINEER");
            AgentRun run = insertRun("另一租户的运行", extraUser.getId(), "SUCCESS", 1, 10, 100, "完成", "[]",
                    null);
            insertStep(run.getId(), 1, "LLM", null, null, "生成回答", "OK", 50);
            extraRunId[0] = run.getId();
        });
        // 跨租户运行归属额外租户，清理时切到额外租户上下文删除
        createdRunIds.remove(extraRunId[0]);
        extraCreatedRunIds.add(extraRunId[0]);

        UserContext.set(admin);

        assertThatThrownBy(() -> agentService.getRun(extraRunId[0]))
                .isInstanceOf(BusinessException.class)
                .hasMessage("运行不存在")
                .extracting("code")
                .isEqualTo(404);
    }

    /**
     * 在当前租户上下文插入一条运行记录并登记清理。
     *
     * @param goal         目标
     * @param userId       发起人 ID
     * @param status       状态
     * @param stepCount    步数
     * @param totalTokens  token 总量
     * @param latencyMs    耗时
     * @param answer       最终回答
     * @param citations    引用 JSON 文本
     * @param errorMessage 失败原因，可为 null
     * @return 已落库运行记录（含自增 ID）
     */
    private AgentRun insertRun(String goal, Long userId, String status, int stepCount, int totalTokens,
            int latencyMs, String answer, String citations, String errorMessage) {
        AgentRun run = new AgentRun();
        run.setUserId(userId);
        run.setGoal(goal);
        run.setStatus(status);
        run.setStepCount(stepCount);
        run.setTotalTokens(totalTokens);
        run.setLatencyMs(latencyMs);
        run.setAnswer(answer);
        run.setCitations(citations);
        run.setErrorMessage(errorMessage);
        agentRunMapper.insert(run);
        createdRunIds.add(run.getId());
        return run;
    }

    /**
     * 在当前租户上下文插入一条步骤记录。
     *
     * @param runId         所属运行 ID
     * @param stepNo        步序号
     * @param type          步骤类型
     * @param toolName      工具名，可为 null
     * @param arguments     入参 JSON 文本，可为 null
     * @param resultSummary 结果摘要
     * @param status        步骤状态
     * @param latencyMs     耗时
     */
    private void insertStep(Long runId, int stepNo, String type, String toolName, String arguments,
            String resultSummary, String status, int latencyMs) {
        AgentStep step = new AgentStep();
        step.setRunId(runId);
        step.setStepNo(stepNo);
        step.setType(type);
        step.setToolName(toolName);
        step.setArguments(arguments);
        step.setResultSummary(resultSummary);
        step.setStatus(status);
        step.setLatencyMs(latencyMs);
        agentStepMapper.insert(step);
    }

    /**
     * 删除指定运行及其步骤记录。
     *
     * @param runIds 运行 ID 列表
     */
    private void deleteRuns(List<Long> runIds) {
        for (Long runId : runIds) {
            agentStepMapper.delete(Wrappers.<AgentStep>lambdaQuery().eq(AgentStep::getRunId, runId));
            agentRunMapper.deleteById(runId);
        }
        runIds.clear();
    }

    /**
     * 插入用例用户。
     *
     * @param username    登录名
     * @param displayName 显示名
     * @param role        角色
     * @return 已落库用户
     */
    private SysUser createUser(String username, String displayName, String role) {
        SysUser user = new SysUser();
        user.setUsername(username);
        user.setPasswordHash("x");
        user.setDisplayName(displayName);
        user.setRole(role);
        user.setStatus(1);
        sysUserMapper.insert(user);
        return user;
    }

    /**
     * 把用户实体转换成登录用户快照。
     *
     * @param user 用户实体
     * @return 登录用户快照
     */
    private LoginUser loginUser(SysUser user) {
        return new LoginUser(user.getId(), user.getUsername(), user.getDisplayName(), user.getRole(),
                user.getTeamId());
    }
}
