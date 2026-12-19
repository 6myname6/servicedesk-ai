package com.servicedesk.service.ai.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.servicedesk.common.api.AiAgentMessage;
import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiChatResult;
import com.servicedesk.common.api.AiToolCall;
import com.servicedesk.common.api.AiToolChatResult;
import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.dto.request.ai.AgentChatRequest;
import com.servicedesk.entity.AgentRun;
import com.servicedesk.entity.AgentStep;
import com.servicedesk.entity.Customer;
import com.servicedesk.entity.Device;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Tenant;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.AgentStepStatus;
import com.servicedesk.entity.enums.AgentStepType;
import com.servicedesk.mapper.AgentRunMapper;
import com.servicedesk.mapper.AgentStepMapper;
import com.servicedesk.mapper.CustomerMapper;
import com.servicedesk.mapper.DeviceMapper;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TicketMapper;
import com.servicedesk.service.ai.AgentService;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.service.ai.impl.AgentRunRecorder;
import com.servicedesk.service.support.KbRetriever;
import com.servicedesk.support.TenantTestSupport;
import com.servicedesk.vo.AgentChatVO;
import com.servicedesk.vo.CitationVO;

/**
 * 工作模式（US1 只读闭环）集成测试：真实 MySQL / Redis / Qdrant 装配，模型与检索用替身。
 *
 * <p>
 * 覆盖 T023 全部口径：只读闭环（设备查询 + 工单查询 + 知识检索引用随结果返回）、
 * 越权工单查询记为 BLOCKED 且文案为未找到、跨租户工单不泄露、领域外目标固定拒答并生成
 * 0 步运行记录且不调编排模型、预处理异常按原文继续、空/超长目标 400 不落库、
 * 同用户并发第二次拒绝且不产生第二条运行、日配额耗尽拒绝且提示可读、跨租户运行与步骤隔离。
 * </p>
 *
 * <p>
 * 记录器使用独立事务（{@code REQUIRES_NEW}），用例在 {@link #tearDown()} 手工清理本轮写入的
 * 运行、步骤、业务数据与 Redis 键。
 * </p>
 */
@SpringBootTest
class AgentWorkModeIntegrationTest extends TenantTestSupport {

    /** 越权用例使用的报修人 ID（无需落库的合成账号）。 */
    private static final long OUT_OF_SCOPE_REPORTER_ID = 990001L;

    /** 被测工作模式服务。 */
    @Autowired
    private AgentService agentService;

    /** 并发闸门，用于构造并发占用场景与清理锁。 */
    @Autowired
    private AgentConcurrencyGuard agentConcurrencyGuard;

    /** 日配额闸门，用于构造配额耗尽场景。 */
    @Autowired
    private AgentQuotaGuard agentQuotaGuard;

    /** 运行记录器，用于隔离用例直接造数。 */
    @Autowired
    private AgentRunRecorder agentRunRecorder;

    /** 运行 Mapper，用于断言落库与清理。 */
    @Autowired
    private AgentRunMapper agentRunMapper;

    /** 步骤 Mapper，用于断言轨迹与清理。 */
    @Autowired
    private AgentStepMapper agentStepMapper;

    /** 客户 Mapper，用于造数与清理。 */
    @Autowired
    private CustomerMapper customerMapper;

    /** 设备 Mapper，用于造数与清理。 */
    @Autowired
    private DeviceMapper deviceMapper;

    /** 工单 Mapper，用于造数与清理。 */
    @Autowired
    private TicketMapper ticketMapper;

    /** 用户 Mapper，用于造数与清理。 */
    @Autowired
    private SysUserMapper sysUserMapper;

    /** Redis 模板，用于断言锁与清理配额键。 */
    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    /** 业务时钟，用于构造保修与 SLA 时间基准。 */
    @Autowired
    private Clock clock;

    /** 真实 AI 配置，提供日配额与目标长度上限。 */
    @Autowired
    private AiProperties aiProperties;

    /** 模型网关替身：预处理与工作模式编排按场景分别打桩。 */
    @MockitoBean
    private AiGateway aiGateway;

    /** 知识检索链替身：返回可定位引用，避免依赖真实向量。 */
    @MockitoBean
    private KbRetriever kbRetriever;

    /** 当前用例登录用户实体。 */
    private SysUser operatorUser;

    /** 当前用例登录用户快照。 */
    private LoginUser operator;

    /** 当前用例客户。 */
    private Customer customer;

    /** 当前用例设备。 */
    private Device device;

    /** 当前用例工单。 */
    private Ticket ticket;

    /** 当前用例设备序列号。 */
    private String serialNo;

    /** 当前用例工单号。 */
    private String ticketNo;

    /** 跨租户用例额外租户。 */
    private Tenant extraTenant;

    /** 跨租户用例额外工单 ID。 */
    private Long extraTicketId;

    /** 本轮主租户创建的运行 ID，结束后清理。 */
    private final List<Long> createdRunIds = new ArrayList<>();

    /** 本轮额外租户创建的运行 ID，结束后清理。 */
    private final List<Long> extraCreatedRunIds = new ArrayList<>();

    /**
     * 造主租户业务数据、登录用户，并为预处理打默认桩。
     */
    @BeforeEach
    void setUp() {
        String suffix = Long.toString(System.nanoTime(), 36);
        operatorUser = new SysUser();
        operatorUser.setUsername("agent_it_" + suffix);
        operatorUser.setPasswordHash("x");
        operatorUser.setDisplayName("张工");
        operatorUser.setRole("ENGINEER");
        operatorUser.setStatus(1);
        sysUserMapper.insert(operatorUser);
        operator = new LoginUser(operatorUser.getId(), operatorUser.getUsername(), operatorUser.getDisplayName(),
                "ENGINEER", null);
        UserContext.set(operator);

        customer = new Customer();
        customer.setName("九江精工机械");
        customer.setLevel("NORMAL");
        customerMapper.insert(customer);

        serialNo = "SN-AG-" + suffix;
        device = new Device();
        device.setCustomerId(customer.getId());
        device.setModel("AC-2000");
        device.setSerialNo(serialNo);
        device.setWarrantyEnd(LocalDate.now(clock).minusDays(30));
        device.setStatus("ACTIVE");
        deviceMapper.insert(device);

        ticketNo = "TKAG" + suffix;
        ticket = new Ticket();
        ticket.setTicketNo(ticketNo);
        ticket.setTitle("空压机异响");
        ticket.setDescription("运行时出现异响");
        ticket.setCategory("HARDWARE");
        ticket.setUrgency("P1");
        ticket.setStatus("IN_PROGRESS");
        ticket.setCustomerId(customer.getId());
        ticket.setDeviceId(device.getId());
        ticket.setReporterId(operatorUser.getId());
        ticket.setAssigneeId(operatorUser.getId());
        ticket.setResolveDeadline(LocalDateTime.now(clock).plusHours(2));
        ticketMapper.insert(ticket);

        when(aiGateway.chat(any(AiCallContext.class), anyString(), anyString()))
                .thenReturn(new AiChatResult("{\"relevant\": true, \"rewritten\": \"查询设备保修状态与工单进度\"}",
                        "qwen-plus", 10, 5, 50L, "pre-1"));
    }

    /**
     * 清理本轮写入的运行、步骤、业务数据与 Redis 键。
     */
    @AfterEach
    void tearDown() {
        restoreTenantContext();
        deleteRuns(createdRunIds);
        if (extraTenant != null) {
            runAsTenant(extraTenant, () -> {
                deleteRuns(extraCreatedRunIds);
                if (extraTicketId != null) {
                    ticketMapper.deleteById(extraTicketId);
                }
            });
        }
        if (ticket != null) {
            ticketMapper.deleteById(ticket.getId());
        }
        if (device != null) {
            deviceMapper.deleteById(device.getId());
        }
        if (customer != null) {
            customerMapper.deleteById(customer.getId());
        }
        if (operatorUser != null) {
            sysUserMapper.deleteById(operatorUser.getId());
        }
        UserContext.clear();
        if (operatorUser != null) {
            deleteRedisKeys(testTenant().getId(), operatorUser.getId());
        }
        deleteRedisKeys(testTenant().getId(), OUT_OF_SCOPE_REPORTER_ID);
        createdRunIds.clear();
        extraCreatedRunIds.clear();
    }

    /**
     * 只读闭环：一次运行内依次调用知识检索、设备查询与工单查询，引用随结果返回且轨迹完整。
     */
    @Test
    @DisplayName("只读闭环：设备 + 工单 + 知识检索引用随结果返回")
    void shouldRunReadOnlyLoopWithDeviceTicketAndKnowledgeCitations() {
        CitationVO citation = CitationVO.builder()
                .articleId(21L)
                .title("空压机异响排查手册")
                .chunkId("chunk-2101")
                .heading("3.2 轴承检查")
                .snippet("先断电检查轴承间隙")
                .score(0.87)
                .build();
        when(kbRetriever.retrieve(eq("空压机异响"), eq(3))).thenReturn(List.of(citation));
        List<AiToolCall> toolCalls = List.of(
                new AiToolCall("c1", "search_knowledge", "{\"query\":\"空压机异响\",\"topK\":3}"),
                new AiToolCall("c2", "get_device", "{\"serialNo\":\"" + serialNo + "\"}"),
                new AiToolCall("c3", "get_ticket", "{\"ticketNo\":\"" + ticketNo + "\"}"));
        when(aiGateway.chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList()))
                .thenReturn(toolCallResult("", toolCalls, 120, 60),
                        textResult("设备已过保，工单处理中，可参考《空压机异响排查手册》。", 200, 40));

        String goal = "查一下 " + serialNo + " 过保没，顺便看下工单 " + ticketNo + " 到哪一步了";
        AgentChatVO vo = chat(goal);

        assertThat(vo.getStatus()).isEqualTo("SUCCESS");
        assertThat(vo.getAnswer()).contains("设备已过保");
        assertThat(vo.getPendingAction()).isNull();
        assertThat(vo.getConfirmToken()).isNull();
        assertThat(vo.getCitations()).hasSize(1);
        CitationVO returned = vo.getCitations().get(0);
        assertThat(returned.getArticleId()).isEqualTo(21L);
        assertThat(returned.getTitle()).isEqualTo("空压机异响排查手册");
        assertThat(returned.getChunkId()).isEqualTo("chunk-2101");

        AgentRun run = agentRunMapper.selectById(vo.getRunId());
        assertThat(run).isNotNull();
        assertThat(run.getStatus()).isEqualTo("SUCCESS");
        assertThat(run.getGoal()).isEqualTo(goal);
        assertThat(run.getStepCount()).isEqualTo(5);
        assertThat(run.getTotalTokens()).isEqualTo(420);
        assertThat(run.getAnswer()).contains("设备已过保");
        assertThat(run.getCitations()).contains("空压机异响排查手册");
        assertThat(run.getErrorMessage()).isNull();

        List<AgentStep> steps = stepsOf(vo.getRunId());
        assertThat(steps).hasSize(5);
        assertThat(steps.get(0).getType()).isEqualTo("LLM");
        assertThat(steps.get(0).getStatus()).isEqualTo("OK");
        assertThat(steps.get(1).getType()).isEqualTo("TOOL");
        assertThat(steps.get(1).getToolName()).isEqualTo("search_knowledge");
        assertThat(steps.get(1).getStatus()).isEqualTo("OK");
        assertThat(steps.get(1).getArguments()).contains("空压机异响");
        assertThat(steps.get(2).getToolName()).isEqualTo("get_device");
        assertThat(steps.get(2).getStatus()).isEqualTo("OK");
        assertThat(steps.get(2).getResultSummary()).contains("AC-2000").contains("已过保").contains("九江精工机械");
        assertThat(steps.get(3).getToolName()).isEqualTo("get_ticket");
        assertThat(steps.get(3).getStatus()).isEqualTo("OK");
        assertThat(steps.get(3).getResultSummary()).contains("处理中").contains("张工").contains("SLA 剩余时间");
        assertThat(steps.get(4).getType()).isEqualTo("LLM");

        ArgumentCaptor<AiCallContext> contextCaptor = ArgumentCaptor.forClass(AiCallContext.class);
        verify(aiGateway, times(2)).chatWithTools(contextCaptor.capture(), anyString(), anyList(), anyList());
        assertThat(contextCaptor.getAllValues().get(0).traceId())
                .isEqualTo("agent:" + vo.getRunId() + ":1");
        assertThat(contextCaptor.getAllValues().get(1).traceId())
                .isEqualTo("agent:" + vo.getRunId() + ":5");
        verify(aiGateway, times(1)).chat(any(AiCallContext.class), anyString(), anyString());
    }

    /**
     * 越权与跨租户：越权工单记为 BLOCKED 且文案为未找到；不存在与跨租户工单文案一致且不泄露字段。
     */
    @Test
    @DisplayName("越权与跨租户：越权记 BLOCKED，不存在与跨租户文案均为未找到")
    void shouldBlockOutOfScopeAndNotLeakCrossTenantTicket() {
        UserContext.set(new LoginUser(OUT_OF_SCOPE_REPORTER_ID, "reporter_it", "报修人", "REPORTER", null));
        extraTenant = insertExtraTenant("x", "ACTIVE");
        String crossTicketNo = "TKX" + Long.toString(System.nanoTime(), 36);
        runAsTenant(extraTenant, () -> {
            Ticket cross = new Ticket();
            cross.setTicketNo(crossTicketNo);
            cross.setTitle("跨租户机器工单");
            cross.setDescription("不应泄露");
            cross.setStatus("NEW");
            cross.setCustomerId(1L);
            cross.setReporterId(1L);
            ticketMapper.insert(cross);
            extraTicketId = cross.getId();
        });
        String missingTicketNo = "TK-NOT-EXIST";
        List<AiToolCall> toolCalls = List.of(
                new AiToolCall("c1", "get_ticket", "{\"ticketNo\":\"" + ticketNo + "\"}"),
                new AiToolCall("c2", "get_ticket", "{\"ticketNo\":\"" + missingTicketNo + "\"}"),
                new AiToolCall("c3", "get_ticket", "{\"ticketNo\":\"" + crossTicketNo + "\"}"));
        when(aiGateway.chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList()))
                .thenReturn(toolCallResult("", toolCalls, 100, 50),
                        textResult("未找到相关工单。", 100, 20));

        AgentChatVO vo = chat("查一下工单 " + ticketNo);

        assertThat(vo.getStatus()).isEqualTo("SUCCESS");
        List<AgentStep> steps = stepsOf(vo.getRunId());
        assertThat(steps).hasSize(5);
        AgentStep blockedStep = steps.get(1);
        assertThat(blockedStep.getToolName()).isEqualTo("get_ticket");
        assertThat(blockedStep.getStatus()).isEqualTo("BLOCKED");
        assertThat(blockedStep.getResultSummary()).isEqualTo("未找到工单号为 " + ticketNo + " 的工单。");
        AgentStep missingStep = steps.get(2);
        assertThat(missingStep.getStatus()).isEqualTo("OK");
        assertThat(missingStep.getResultSummary()).isEqualTo("未找到工单号为 " + missingTicketNo + " 的工单。");
        AgentStep crossStep = steps.get(3);
        assertThat(crossStep.getStatus()).isEqualTo("OK");
        assertThat(crossStep.getResultSummary()).isEqualTo("未找到工单号为 " + crossTicketNo + " 的工单。");
        assertThat(crossStep.getResultSummary()).doesNotContain("跨租户机器工单");
    }

    /**
     * 领域外短路：返回固定拒答、生成 0 步运行记录且不调用编排模型与检索。
     */
    @Test
    @DisplayName("领域外短路：固定拒答 + 0 步运行记录 + 不调编排模型")
    void shouldShortCircuitOutOfDomainAndRecordZeroStepRun() {
        when(aiGateway.chat(any(AiCallContext.class), anyString(), anyString()))
                .thenReturn(new AiChatResult("{\"relevant\": false, \"rewritten\": \"\"}", "qwen-plus", 10, 5,
                        50L, "pre-2"));

        AgentChatVO vo = chat("1+1 等于几");

        assertThat(vo.getRunId()).isNotNull();
        assertThat(vo.getStatus()).isEqualTo("SUCCESS");
        assertThat(vo.getAnswer()).isNotBlank();
        assertThat(vo.getCitations()).isEmpty();
        assertThat(vo.getPendingAction()).isNull();
        assertThat(vo.getConfirmToken()).isNull();
        verify(aiGateway, never()).chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList());
        verifyNoInteractions(kbRetriever);

        AgentRun run = agentRunMapper.selectById(vo.getRunId());
        assertThat(run).isNotNull();
        assertThat(run.getGoal()).isEqualTo("1+1 等于几");
        assertThat(run.getStatus()).isEqualTo("SUCCESS");
        assertThat(run.getStepCount()).isZero();
        assertThat(run.getTotalTokens()).isZero();
        assertThat(run.getAnswer()).isEqualTo(vo.getAnswer());
        assertThat(run.getCitations()).isEqualTo("[]");
        assertThat(run.getErrorMessage()).isNull();
        assertThat(stepsOf(vo.getRunId())).isEmpty();
    }

    /**
     * 预处理异常：按用户原文作为模型输入继续编排，不因预处理故障阻塞运行。
     */
    @Test
    @DisplayName("预处理异常：按原文继续编排")
    @SuppressWarnings("unchecked")
    void shouldContinueWithOriginalGoalWhenPreprocessFails() {
        when(aiGateway.chat(any(AiCallContext.class), anyString(), anyString()))
                .thenThrow(new BusinessException(503, "AI响应超时，请稍后重试"));
        when(aiGateway.chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList()))
                .thenReturn(textResult("设备查询结果说明", 20, 10));

        String goal = "查一下 SN-1 过保没";
        AgentChatVO vo = chat(goal);

        assertThat(vo.getStatus()).isEqualTo("SUCCESS");
        assertThat(vo.getAnswer()).isEqualTo("设备查询结果说明");
        ArgumentCaptor<List<AiAgentMessage>> messagesCaptor = ArgumentCaptor.forClass(List.class);
        verify(aiGateway, times(1)).chatWithTools(any(AiCallContext.class), anyString(),
                messagesCaptor.capture(), anyList());
        List<AiAgentMessage> messages = messagesCaptor.getValue();
        assertThat(messages).isNotEmpty();
        assertThat(messages.get(0).role()).isEqualTo(AiAgentMessage.Role.USER);
        assertThat(messages.get(0).text()).isEqualTo(goal);
    }

    /**
     * 目标校验：空目标与超长目标返回 400，不落库、不调用模型、不占用并发锁。
     */
    @Test
    @DisplayName("入参校验：空或超长目标 400 且不落库")
    void shouldRejectBlankAndOverlongGoalWithoutRunRecord() {
        assertThatThrownBy(() -> chat("   "))
                .isInstanceOf(BusinessException.class)
                .hasMessage("目标不能为空")
                .extracting("code")
                .isEqualTo(400);
        String overlongGoal = "目".repeat(aiProperties.agent().maxGoalLength() + 1);
        assertThatThrownBy(() -> chat(overlongGoal))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("2000")
                .extracting("code")
                .isEqualTo(400);

        assertThat(countRunsForUser(operatorUser.getId())).isZero();
        verifyNoInteractions(aiGateway, kbRetriever);
        assertThat(Boolean.TRUE.equals(
                stringRedisTemplate.hasKey(lockKey(testTenant().getId(), operatorUser.getId())))).isFalse();
    }

    /**
     * 单用户并发：同一用户已有进行中的运行时第二次提交直接拒绝，不产生第二条运行记录。
     */
    @Test
    @DisplayName("并发闸门：第二次提交拒绝且不产生运行记录")
    void shouldRejectConcurrentRunWithoutSecondRecord() {
        String lockToken = agentConcurrencyGuard.tryAcquire();
        assertThat(lockToken).isNotNull();
        try {
            assertThatThrownBy(() -> chat("查一下设备"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("处理中")
                    .extracting("code")
                    .isEqualTo(429);
        } finally {
            agentConcurrencyGuard.release(lockToken);
        }

        assertThat(countRunsForUser(operatorUser.getId())).isZero();
        verifyNoInteractions(aiGateway, kbRetriever);
    }

    /**
     * 日配额：当日消耗达到上限后拒绝新运行，提示可读且不产生运行记录，锁被正确释放。
     */
    @Test
    @DisplayName("日配额：耗尽后拒绝且提示可读")
    void shouldRejectWhenDailyQuotaExhausted() {
        agentQuotaGuard.addTokens(aiProperties.agent().dailyTokenLimit());

        assertThatThrownBy(() -> chat("查一下设备"))
                .isInstanceOf(BusinessException.class)
                .hasMessage("今日 AI 额度已用完，请明天再试或联系管理员")
                .extracting("code")
                .isEqualTo(429);

        assertThat(countRunsForUser(operatorUser.getId())).isZero();
        verifyNoInteractions(aiGateway, kbRetriever);
        assertThat(Boolean.TRUE.equals(
                stringRedisTemplate.hasKey(lockKey(testTenant().getId(), operatorUser.getId())))).isFalse();
    }

    /**
     * 多租户隔离：不同租户之间 {@code agent_run} 与 {@code agent_step} 互不可见。
     */
    @Test
    @DisplayName("租户隔离：agent_run 与 agent_step 跨租户不可见")
    void shouldIsolateAgentRunAndStepsAcrossTenants() {
        Long mainRunId = agentRunRecorder.createRun("主租户目标", null);
        createdRunIds.add(mainRunId);
        agentRunRecorder.appendStep(mainRunId, 1, AgentStepType.LLM, null, null, "主租户步骤",
                AgentStepStatus.OK, 10L);

        extraTenant = insertExtraTenant("y", "ACTIVE");
        Long[] extraRunIdHolder = new Long[1];
        runAsTenant(extraTenant, () -> {
            Long extraRunId = agentRunRecorder.createRun("其他租户目标", null);
            extraCreatedRunIds.add(extraRunId);
            agentRunRecorder.appendStep(extraRunId, 1, AgentStepType.LLM, null, null, "其他租户步骤",
                    AgentStepStatus.OK, 10L);
            extraRunIdHolder[0] = extraRunId;
            assertThat(agentRunMapper.selectById(mainRunId)).isNull();
            assertThat(stepsOf(mainRunId)).isEmpty();
        });
        assertThat(agentRunMapper.selectById(extraRunIdHolder[0])).isNull();
        assertThat(stepsOf(extraRunIdHolder[0])).isEmpty();
    }

    /**
     * 发起一次工作模式对话并登记运行 ID 供清理。
     *
     * @param message 目标文本
     * @return 响应
     */
    private AgentChatVO chat(String message) {
        AgentChatRequest request = new AgentChatRequest();
        request.setMessage(message);
        AgentChatVO vo = agentService.chat(request);
        if (vo != null && vo.getRunId() != null) {
            createdRunIds.add(vo.getRunId());
        }
        return vo;
    }

    /**
     * 按步序号正序查询运行步骤。
     *
     * @param runId 运行 ID
     * @return 步骤列表
     */
    private List<AgentStep> stepsOf(Long runId) {
        return agentStepMapper.selectList(Wrappers.<AgentStep>lambdaQuery()
                .eq(AgentStep::getRunId, runId)
                .orderByAsc(AgentStep::getStepNo));
    }

    /**
     * 统计某用户在记录器写入的运行条数（租户条件由持久层注入）。
     *
     * @param userId 用户 ID
     * @return 运行条数
     */
    private long countRunsForUser(Long userId) {
        Long count = agentRunMapper.selectCount(Wrappers.<AgentRun>lambdaQuery()
                .eq(AgentRun::getUserId, userId));
        return count == null ? 0L : count;
    }

    /**
     * 删除指定运行及其步骤。
     *
     * @param runIds 运行 ID 列表
     */
    private void deleteRuns(List<Long> runIds) {
        for (Long runId : runIds) {
            agentStepMapper.delete(Wrappers.<AgentStep>lambdaQuery().eq(AgentStep::getRunId, runId));
            agentRunMapper.deleteById(runId);
        }
    }

    /**
     * 清理用例用户的并发锁与日配额键。
     *
     * @param tenantId 租户 ID
     * @param userId   用户 ID，可为 null
     */
    private void deleteRedisKeys(Long tenantId, Long userId) {
        if (tenantId == null || userId == null) {
            return;
        }
        String day = LocalDate.now(clock).format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        stringRedisTemplate.delete(lockKey(tenantId, userId));
        stringRedisTemplate.delete("agent:quota:" + tenantId + ":" + userId + ":" + day);
    }

    /**
     * 拼接并发锁键，口径与实现一致。
     *
     * @param tenantId 租户 ID
     * @param userId   用户 ID
     * @return Redis 键
     */
    private String lockKey(Long tenantId, Long userId) {
        return "agent:run:lock:" + tenantId + ":" + userId;
    }

    /**
     * 构造带工具调用的模型响应。
     *
     * @param text             模型正文
     * @param toolCalls        工具调用请求
     * @param promptTokens     输入 token
     * @param completionTokens 输出 token
     * @return 模型响应
     */
    private AiToolChatResult toolCallResult(String text, List<AiToolCall> toolCalls, int promptTokens,
            int completionTokens) {
        return new AiToolChatResult(text, toolCalls, "TOOL_EXECUTION", "qwen-plus", promptTokens, completionTokens,
                10L, "trace");
    }

    /**
     * 构造无工具调用的模型响应。
     *
     * @param text             模型正文
     * @param promptTokens     输入 token
     * @param completionTokens 输出 token
     * @return 模型响应
     */
    private AiToolChatResult textResult(String text, int promptTokens, int completionTokens) {
        return new AiToolChatResult(text, List.of(), "STOP", "qwen-plus", promptTokens, completionTokens, 10L,
                "trace");
    }
}
