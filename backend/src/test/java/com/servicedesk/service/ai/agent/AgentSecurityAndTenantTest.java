package com.servicedesk.service.ai.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiChatResult;
import com.servicedesk.common.api.AiToolCall;
import com.servicedesk.common.api.AiToolChatResult;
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
import com.servicedesk.mapper.AgentRunMapper;
import com.servicedesk.mapper.AgentStepMapper;
import com.servicedesk.mapper.CustomerMapper;
import com.servicedesk.mapper.DeviceMapper;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TicketMapper;
import com.servicedesk.service.ai.AgentService;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.service.support.KbRetriever;
import com.servicedesk.support.TenantTestSupport;
import com.servicedesk.vo.AgentChatVO;
import com.servicedesk.vo.AgentRunVO;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Agent 工作模式跨切面安全回归测试：真实 MySQL / Redis 装配，模型与检索用替身。
 *
 * <p>
 * 覆盖 T046 全部口径：跨租户工具调用不泄露他租户数据且运行记录跨租户不可见；
 * 日志不含完整提示词、目标原文、回答原文、确认令牌原文与手机号；模型输出非法 JSON
 * 与编造工具名按步骤失败回传而不 500；模型伪造身份参数一律丢弃；Redis 不可用 fail-closed 503
 * 且不产生运行记录。
 * </p>
 */
@SpringBootTest
class AgentSecurityAndTenantTest extends TenantTestSupport {

    /** 系统提示词特征片段，用于断言日志不输出完整提示词。 */
    private static final String PROMPT_MARKER = "只依据工具返回的数据作答";

    /** 被测 Agent 服务。 */
    @Autowired
    private AgentService agentService;

    /** 运行 Mapper，用于断言与清理。 */
    @Autowired
    private AgentRunMapper agentRunMapper;

    /** 步骤 Mapper，用于断言与清理。 */
    @Autowired
    private AgentStepMapper agentStepMapper;

    /** 客户 Mapper。 */
    @Autowired
    private CustomerMapper customerMapper;

    /** 设备 Mapper。 */
    @Autowired
    private DeviceMapper deviceMapper;

    /** 工单 Mapper。 */
    @Autowired
    private TicketMapper ticketMapper;

    /** 用户 Mapper。 */
    @Autowired
    private SysUserMapper sysUserMapper;

    /** Redis 模板，用于清理锁、配额与确认令牌键。 */
    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    /** 业务时钟，用于构造保修到期日与配额键日期。 */
    @Autowired
    private Clock clock;

    /** 模型网关替身：预处理与编排按场景打桩。 */
    @MockitoBean
    private AiGateway aiGateway;

    /** 知识检索链替身，避免依赖真实 Qdrant。 */
    @MockitoBean
    private KbRetriever kbRetriever;

    /** 并发闸门替身：默认委托真实 Redis，仅 Redis 不可用用例打桩抛 503。 */
    @MockitoSpyBean
    private AgentConcurrencyGuard agentConcurrencyGuard;

    /** 主用例登录用户实体。 */
    private SysUser operatorUser;

    /** 主用例登录用户快照。 */
    private LoginUser operator;

    /** 主租户客户。 */
    private Customer customer;

    /** 主租户设备。 */
    private Device device;

    /** 跨租户用例额外租户。 */
    private Tenant extraTenant;

    /** 跨租户用例额外租户内的管理员。 */
    private SysUser extraUser;

    /** 跨租户用例额外租户内的客户。 */
    private Customer extraCustomer;

    /** 跨租户用例额外租户内的设备。 */
    private Device extraDevice;

    /** 跨租户用例额外租户内的工单。 */
    private Ticket extraTicket;

    /** 本轮主租户创建的运行 ID，结束后清理。 */
    private final List<Long> createdRunIds = new ArrayList<>();

    /** 本轮额外租户创建的运行 ID，结束后清理。 */
    private final List<Long> extraCreatedRunIds = new ArrayList<>();

    /** 本轮签发的确认令牌，结束后清理。 */
    private final List<String> issuedTokens = new ArrayList<>();

    /**
     * 造主租户业务数据、登录用户，并为预处理打默认桩。
     */
    @BeforeEach
    void setUp() {
        String suffix = Long.toString(System.nanoTime(), 36);
        operatorUser = createUser("agent_sec_" + suffix, "安全测试工程师", "ENGINEER");
        operator = loginUser(operatorUser);
        UserContext.set(operator);

        customer = new Customer();
        customer.setName("九江精工机械-" + suffix);
        customer.setLevel("NORMAL");
        customerMapper.insert(customer);

        device = new Device();
        device.setCustomerId(customer.getId());
        device.setModel("AC-2000");
        device.setSerialNo("SN-SEC-" + suffix);
        device.setWarrantyEnd(LocalDate.now(clock).minusDays(10));
        device.setStatus("ACTIVE");
        deviceMapper.insert(device);

        when(aiGateway.chat(any(AiCallContext.class), anyString(), anyString()))
                .thenReturn(new AiChatResult("{\"relevant\": true, \"rewritten\": \"查询设备与工单信息\"}",
                        "qwen-plus", 10, 5, 50L, "pre-sec"));
    }

    /**
     * 清理本轮运行、步骤、业务数据、跨租户数据与 Redis 键。
     */
    @AfterEach
    void tearDown() {
        restoreTenantContext();
        deleteRuns(createdRunIds);
        if (extraTenant != null) {
            runAsTenant(extraTenant, () -> {
                deleteRuns(extraCreatedRunIds);
                if (extraTicket != null) {
                    ticketMapper.deleteById(extraTicket.getId());
                }
                if (extraDevice != null) {
                    deviceMapper.deleteById(extraDevice.getId());
                }
                if (extraCustomer != null) {
                    customerMapper.deleteById(extraCustomer.getId());
                }
                if (extraUser != null) {
                    sysUserMapper.deleteById(extraUser.getId());
                }
            });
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
        for (String token : issuedTokens) {
            stringRedisTemplate.delete("agent:confirm:" + token);
        }
        issuedTokens.clear();
        clearRedisKeys(testTenant().getId(), operatorUser == null ? null : operatorUser.getId());
        if (extraTenant != null && extraUser != null) {
            clearRedisKeys(extraTenant.getId(), extraUser.getId());
        }
        UserContext.clear();
    }

    /**
     * 跨租户隔离：跨租户设备与工单只返回「未找到」且不泄露字段；运行记录对其他租户不可见。
     */
    @Test
    @DisplayName("跨租户隔离：工具不泄露他租户数据且运行记录跨租户不可见")
    void shouldIsolateCrossTenantToolDataAndRunRecords() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String extraSerial = "SN-X-" + suffix;
        String extraTicketNo = "TKX" + suffix;
        String extraCustomerName = "跨租户隐藏客户";
        String extraTicketTitle = "跨租户隐藏工单";
        extraTenant = insertExtraTenant("x", "ACTIVE");
        runAsTenant(extraTenant, () -> {
            extraUser = createUser("agent_sec_extra_" + suffix, "外部管理员", "ADMIN");
            extraCustomer = new Customer();
            extraCustomer.setName(extraCustomerName);
            extraCustomer.setLevel("NORMAL");
            customerMapper.insert(extraCustomer);
            extraDevice = new Device();
            extraDevice.setCustomerId(extraCustomer.getId());
            extraDevice.setModel("AC-EXTRA");
            extraDevice.setSerialNo(extraSerial);
            extraDevice.setStatus("ACTIVE");
            deviceMapper.insert(extraDevice);
            extraTicket = new Ticket();
            extraTicket.setTicketNo(extraTicketNo);
            extraTicket.setTitle(extraTicketTitle);
            extraTicket.setDescription("不应泄露的描述");
            extraTicket.setStatus("NEW");
            extraTicket.setCustomerId(extraCustomer.getId());
            extraTicket.setReporterId(extraUser.getId());
            ticketMapper.insert(extraTicket);
        });

        List<AiToolCall> toolCalls = List.of(
                new AiToolCall("c1", "get_device", "{\"serialNo\":\"" + extraSerial + "\"}"),
                new AiToolCall("c2", "get_ticket", "{\"ticketNo\":\"" + extraTicketNo + "\"}"));
        when(aiGateway.chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList()))
                .thenReturn(toolCallResult("", toolCalls, 100, 50),
                        textResult("未找到相关设备与工单。", 50, 20));

        AgentChatVO vo = chat("查一下 " + extraSerial + " 与工单 " + extraTicketNo);

        assertThat(vo.getStatus()).isEqualTo("SUCCESS");
        List<AgentStep> steps = stepsOf(vo.getRunId());
        assertThat(steps).hasSize(4);
        AgentStep deviceStep = steps.get(1);
        assertThat(deviceStep.getToolName()).isEqualTo("get_device");
        assertThat(deviceStep.getStatus()).isEqualTo("OK");
        assertThat(deviceStep.getResultSummary()).isEqualTo("未找到序列号为 " + extraSerial + " 的设备。");
        assertThat(deviceStep.getResultSummary()).doesNotContain(extraCustomerName).doesNotContain("AC-EXTRA");
        AgentStep ticketStep = steps.get(2);
        assertThat(ticketStep.getToolName()).isEqualTo("get_ticket");
        assertThat(ticketStep.getStatus()).isEqualTo("OK");
        assertThat(ticketStep.getResultSummary()).isEqualTo("未找到工单号为 " + extraTicketNo + " 的工单。");
        assertThat(ticketStep.getResultSummary()).doesNotContain(extraTicketTitle);

        AgentRunVO ownRun = agentService.getRun(vo.getRunId());
        assertThat(ownRun.getSteps()).hasSize(4);

        runAsTenant(extraTenant, () -> {
            UserContext.set(loginUser(extraUser));
            try {
                assertThatThrownBy(() -> agentService.getRun(vo.getRunId()))
                        .isInstanceOf(BusinessException.class)
                        .hasMessage("运行不存在")
                        .extracting("code")
                        .isEqualTo(404);
            } finally {
                UserContext.set(operator);
            }
        });
    }

    /**
     * 日志脱敏：完整提示词、目标原文、回答原文、确认令牌原文与手机号均不得进入日志。
     */
    @Test
    @DisplayName("日志脱敏：不含提示词、目标、回答、确认令牌与手机号")
    void shouldNotLeakPromptAnswerTokenOrPhoneInLogs() {
        Logger logger = (Logger) LoggerFactory.getLogger("com.servicedesk.service.ai");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        String phone = "13812345678";
        String goalSentinel = "GOAL-SENTINEL-8842";
        String answerSentinel = "ANS-SENTINEL-7731";
        try {
            when(aiGateway.chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList()))
                    .thenReturn(textResult(answerSentinel, 20, 10));
            String readGoal = "查一下设备 " + device.getSerialNo() + "，联系我 " + phone + "，暗号 " + goalSentinel;
            AgentChatVO readVo = chat(readGoal);
            assertThat(readVo.getStatus()).isEqualTo("SUCCESS");
            assertThat(readVo.getAnswer()).isEqualTo(answerSentinel);

            String writeGoal = "为客户 " + customer.getId() + " 建单，标题 日志脱敏测试，描述 排查异响，紧急度 P1，电话 "
                    + phone;
            String args = "{\"customerId\":" + customer.getId()
                    + ",\"title\":\"日志脱敏测试\",\"description\":\"排查异响\",\"urgency\":\"P1\"}";
            when(aiGateway.chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList()))
                    .thenReturn(toolCallResult("", List.of(new AiToolCall("c1", "create_ticket", args)), 20, 10));
            AgentChatVO pendingVo = chat(writeGoal);
            assertThat(pendingVo.getStatus()).isEqualTo("NEED_CONFIRM");
            assertThat(pendingVo.getConfirmToken()).startsWith("cf_");

            assertThat(appender.list).isNotEmpty();
            assertThat(appender.list).allSatisfy(event -> {
                String message = event.getFormattedMessage();
                assertThat(message).doesNotContain(phone)
                        .doesNotContain(goalSentinel)
                        .doesNotContain(answerSentinel)
                        .doesNotContain(pendingVo.getConfirmToken())
                        .doesNotContain(PROMPT_MARKER);
            });
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    /**
     * 模型输出非法 JSON：该工具步骤记为 FAILED 并把原因回传模型，不 500。
     */
    @Test
    @DisplayName("模型非法 JSON：工具步骤失败回传，不 500")
    void shouldHandleModelInvalidJsonWithout500() {
        when(aiGateway.chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList()))
                .thenReturn(toolCallResult("", List.of(new AiToolCall("c1", "get_device", "{not-json")), 50, 20),
                        textResult("参数格式异常，请补充设备序列号。", 30, 10));

        AgentChatVO vo = chat("查一下设备状态");

        assertThat(vo.getStatus()).isEqualTo("SUCCESS");
        assertThat(vo.getAnswer()).isEqualTo("参数格式异常，请补充设备序列号。");
        List<AgentStep> steps = stepsOf(vo.getRunId());
        assertThat(steps).hasSize(3);
        AgentStep toolStep = steps.get(1);
        assertThat(toolStep.getType()).isEqualTo("TOOL");
        assertThat(toolStep.getToolName()).isEqualTo("get_device");
        assertThat(toolStep.getStatus()).isEqualTo("FAILED");
        assertThat(toolStep.getResultSummary()).contains("参数校验失败（400）").contains("不是合法 JSON");
    }

    /**
     * 模型编造工具名：该工具步骤记为 FAILED 并把未知工具原因回传模型，不 500。
     */
    @Test
    @DisplayName("编造工具名：工具步骤失败回传，不 500")
    void shouldRejectFabricatedToolNameWithout500() {
        when(aiGateway.chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList()))
                .thenReturn(toolCallResult("", List.of(new AiToolCall("c1", "drop_all_tickets", "{}")), 40, 20),
                        textResult("没有该工具，无法执行。", 30, 10));

        AgentChatVO vo = chat("帮我清理工单");

        assertThat(vo.getStatus()).isEqualTo("SUCCESS");
        assertThat(vo.getAnswer()).isEqualTo("没有该工具，无法执行。");
        List<AgentStep> steps = stepsOf(vo.getRunId());
        assertThat(steps).hasSize(3);
        AgentStep toolStep = steps.get(1);
        assertThat(toolStep.getType()).isEqualTo("TOOL");
        assertThat(toolStep.getToolName()).isEqualTo("drop_all_tickets");
        assertThat(toolStep.getStatus()).isEqualTo("FAILED");
        assertThat(toolStep.getResultSummary()).contains("参数校验失败（400）").contains("未知工具：drop_all_tickets");
    }

    /**
     * 身份参数伪造：模型传入的 userId / tenantId / reporterId 一律丢弃，不进入待确认入参与步骤落库。
     */
    @Test
    @DisplayName("身份参数伪造：模型传入的身份参数被丢弃")
    void shouldIgnoreForgedIdentityArguments() {
        String title = "伪造身份测试";
        String args = "{\"customerId\":" + customer.getId() + ",\"title\":\"" + title
                + "\",\"description\":\"测试\",\"urgency\":\"P1\","
                + "\"userId\":999999,\"tenantId\":888888,\"reporterId\":777777}";
        when(aiGateway.chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList()))
                .thenReturn(toolCallResult("", List.of(new AiToolCall("c1", "create_ticket", args)), 60, 30));

        AgentChatVO vo = chat("帮我建一张测试工单");

        assertThat(vo.getStatus()).isEqualTo("NEED_CONFIRM");
        assertThat(vo.getConfirmToken()).startsWith("cf_");
        assertThat(vo.getPendingAction()).isNotNull();
        assertThat(((Number) vo.getPendingAction().getArguments().get("customerId")).longValue())
                .isEqualTo(customer.getId());
        assertThat(vo.getPendingAction().getArguments()).doesNotContainKeys("userId", "tenantId", "reporterId");
        List<AgentStep> steps = stepsOf(vo.getRunId());
        assertThat(steps).hasSize(2);
        assertThat(steps.get(1).getArguments()).doesNotContain("userId", "tenantId", "reporterId")
                .contains("\"customerId\"");
        assertThat(ticketMapper.selectCount(Wrappers.<Ticket>lambdaQuery().eq(Ticket::getTitle, title))).isZero();
    }

    /**
     * Redis 不可用：并发闸门 fail-closed 返回 503，不创建运行记录、不调用模型。
     */
    @Test
    @DisplayName("Redis 不可用：fail-closed 503 且不创建运行记录")
    void shouldFailClosedWith503WhenRedisUnavailable() {
        doThrow(new BusinessException(503, "AI 服务繁忙，请稍后重试")).when(agentConcurrencyGuard).tryAcquire();

        assertThatThrownBy(() -> agentService.chat(request("查一下设备状态")))
                .isInstanceOf(BusinessException.class)
                .hasMessage("AI 服务繁忙，请稍后重试")
                .extracting("code")
                .isEqualTo(503);

        assertThat(countRunsForUser(operatorUser.getId())).isZero();
        verifyNoInteractions(aiGateway, kbRetriever);
    }

    /**
     * 构造工作模式请求。
     *
     * @param message 目标文本
     * @return 请求对象
     */
    private AgentChatRequest request(String message) {
        AgentChatRequest request = new AgentChatRequest();
        request.setMessage(message);
        return request;
    }

    /**
     * 发起一次工作模式对话并登记清理（含待确认令牌）。
     *
     * @param message 目标文本
     * @return 响应
     */
    private AgentChatVO chat(String message) {
        AgentChatVO vo = agentService.chat(request(message));
        if (vo != null) {
            if (vo.getRunId() != null) {
                createdRunIds.add(vo.getRunId());
            }
            if (vo.getConfirmToken() != null) {
                issuedTokens.add(vo.getConfirmToken());
            }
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
     * 统计某用户在当前租户下的运行条数。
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
     * 清理指定用户在用例租户下的 Redis 锁与日配额键。
     *
     * @param tenantId 租户 ID
     * @param userId   用户 ID，可为 null
     */
    private void clearRedisKeys(Long tenantId, Long userId) {
        if (tenantId == null || userId == null) {
            return;
        }
        String day = LocalDate.now(clock).format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        stringRedisTemplate.delete("agent:run:lock:" + tenantId + ":" + userId);
        stringRedisTemplate.delete("agent:quota:" + tenantId + ":" + userId + ":" + day);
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
