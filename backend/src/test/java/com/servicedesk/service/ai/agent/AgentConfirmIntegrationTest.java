package com.servicedesk.service.ai.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiChatResult;
import com.servicedesk.common.api.AiToolCall;
import com.servicedesk.common.api.AiToolChatResult;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.dto.request.ai.AgentChatRequest;
import com.servicedesk.dto.request.ai.AgentConfirmRequest;
import com.servicedesk.entity.AgentRun;
import com.servicedesk.entity.AgentStep;
import com.servicedesk.entity.Customer;
import com.servicedesk.entity.Device;
import com.servicedesk.entity.SlaPolicy;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.TicketEvent;
import com.servicedesk.mapper.AgentRunMapper;
import com.servicedesk.mapper.AgentStepMapper;
import com.servicedesk.mapper.CustomerMapper;
import com.servicedesk.mapper.DeviceMapper;
import com.servicedesk.mapper.SlaPolicyMapper;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TicketEventMapper;
import com.servicedesk.mapper.TicketMapper;
import com.servicedesk.service.ai.AgentService;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.service.support.KbRetriever;
import com.servicedesk.support.TenantTestSupport;
import com.servicedesk.vo.AgentChatVO;
import com.servicedesk.vo.AgentConfirmVO;

/**
 * 写操作确认闭环集成测试：真实 MySQL / Redis 装配，模型与检索用替身。
 *
 * <p>
 * 覆盖 T034 全部口径：待确认阶段不写业务数据；确认后按既有规则建单并返回工单号；
 * 同一凭证重复确认拒绝且只有一张工单；取消零副作用且运行 FAILED；过期凭证提示失效；
 * 他人使用凭证 404；并发确认只有一次执行；角色不足直接 BLOCKED 不进入确认；
 * 同用户同工具同参数新凭证不产生第二份业务数据。
 * </p>
 */
@SpringBootTest
class AgentConfirmIntegrationTest extends TenantTestSupport {

    /** 被测 Agent 服务。 */
    @Autowired
    private AgentService agentService;

    /** 运行 Mapper，用于核对落库状态。 */
    @Autowired
    private AgentRunMapper agentRunMapper;

    /** 步骤 Mapper，用于核对轨迹。 */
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

    /** 工单事件 Mapper。 */
    @Autowired
    private TicketEventMapper ticketEventMapper;

    /** 用户 Mapper。 */
    @Autowired
    private SysUserMapper sysUserMapper;

    /** SLA 策略 Mapper。 */
    @Autowired
    private SlaPolicyMapper slaPolicyMapper;

    /** Redis 模板，用于清理锁、配额、令牌与幂等占位键。 */
    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    /** 业务时钟，用于拼接配额键日期。 */
    @Autowired
    private Clock clock;

    /** 模型网关替身：预处理与工作模式编排按场景打桩。 */
    @MockitoBean
    private AiGateway aiGateway;

    /** 知识检索链替身，避免确认测试依赖真实 Qdrant。 */
    @MockitoBean
    private KbRetriever kbRetriever;

    /** 主用例工程师，作为运行发起人与建单人。 */
    private SysUser operatorUser;

    /** 主用例登录用户快照。 */
    private LoginUser operator;

    /** 同租户另一用户，用于验证他人使用凭证。 */
    private SysUser otherUser;

    /** 主用例客户。 */
    private Customer customer;

    /** 主用例设备。 */
    private Device device;

    /** 启用中的 P1 SLA 策略。 */
    private SlaPolicy slaPolicy;

    /** 本轮创建的运行 ID，结束后清理。 */
    private final List<Long> createdRunIds = new ArrayList<>();

    /** 本轮签发的确认令牌，结束后清理。 */
    private final List<String> issuedTokens = new ArrayList<>();

    /**
     * 造主租户基础数据并为预处理打默认桩。
     */
    @BeforeEach
    void setUp() {
        String suffix = Long.toString(System.nanoTime(), 36);
        operatorUser = createUser("agent_confirm_it_" + suffix, "张工", "ENGINEER");
        operator = loginUser(operatorUser);
        UserContext.set(operator);
        otherUser = createUser("agent_confirm_other_" + suffix, "李工", "ENGINEER");

        customer = new Customer();
        customer.setName("九江精工机械");
        customer.setLevel("NORMAL");
        customerMapper.insert(customer);

        device = new Device();
        device.setCustomerId(customer.getId());
        device.setModel("AC-2000");
        device.setSerialNo("SN-CF-" + suffix);
        device.setStatus("ACTIVE");
        deviceMapper.insert(device);

        slaPolicy = new SlaPolicy();
        slaPolicy.setName("P1 标准-" + suffix);
        slaPolicy.setPriority("P1");
        slaPolicy.setResponseMinutes(30);
        slaPolicy.setResolveMinutes(240);
        slaPolicy.setEnabled(1);
        slaPolicyMapper.insert(slaPolicy);

        when(aiGateway.chat(any(AiCallContext.class), anyString(), anyString()))
                .thenReturn(new AiChatResult("{\"relevant\": true, \"rewritten\": \"为客户创建设备报修工单\"}",
                        "qwen-plus", 10, 5, 50L, "pre-" + suffix));
    }

    /**
     * 清理本轮运行、步骤、工单、事件、基础数据与 Redis 键。
     */
    @AfterEach
    void tearDown() {
        restoreTenantContext();
        for (Long runId : createdRunIds) {
            agentStepMapper.delete(Wrappers.<AgentStep>lambdaQuery().eq(AgentStep::getRunId, runId));
            agentRunMapper.deleteById(runId);
        }
        createdRunIds.clear();
        List<Ticket> tickets = ticketMapper.selectList(Wrappers.<Ticket>lambdaQuery()
                .eq(Ticket::getCustomerId, customer.getId()));
        for (Ticket ticket : tickets) {
            ticketEventMapper.delete(Wrappers.<TicketEvent>lambdaQuery()
                    .eq(TicketEvent::getTicketId, ticket.getId()));
            ticketMapper.deleteById(ticket.getId());
        }
        if (customer != null) {
            customerMapper.deleteById(customer.getId());
        }
        if (device != null) {
            deviceMapper.deleteById(device.getId());
        }
        if (slaPolicy != null) {
            slaPolicyMapper.deleteById(slaPolicy.getId());
        }
        if (operatorUser != null) {
            sysUserMapper.deleteById(operatorUser.getId());
        }
        if (otherUser != null) {
            sysUserMapper.deleteById(otherUser.getId());
        }
        Long tenantId = testTenant().getId();
        for (String token : issuedTokens) {
            stringRedisTemplate.delete("agent:confirm:" + token);
        }
        issuedTokens.clear();
        clearRedisKeys(tenantId, operatorUser == null ? null : operatorUser.getId());
        clearRedisKeys(tenantId, otherUser == null ? null : otherUser.getId());
        UserContext.clear();
    }

    /**
     * 待确认不落业务数据；确认后按既有规则创建工单并返回工单号。
     */
    @Test
    @DisplayName("待确认与确认：确认前无工单，确认后建单成功并写入轨迹")
    void shouldSuspendThenCreateTicketOnConfirm() {
        String title = "空压机异响（Agent确认）";
        AgentChatVO vo = createPending(title);

        assertThat(vo.getStatus()).isEqualTo("NEED_CONFIRM");
        assertThat(vo.getAnswer()).isNull();
        assertThat(vo.getConfirmToken()).startsWith("cf_");
        assertThat(vo.getPendingAction()).isNotNull();
        assertThat(vo.getPendingAction().getToolName()).isEqualTo("create_ticket");
        assertThat(((Number) vo.getPendingAction().getArguments().get("customerId")).longValue())
                .isEqualTo(customer.getId());
        assertThat(vo.getPendingAction().getSummary()).contains("九江精工机械").contains("P1")
                .contains(device.getSerialNo());
        assertThat(countTicketsByTitle(title)).isZero();
        AgentRun pendingRun = agentRunMapper.selectById(vo.getRunId());
        assertThat(pendingRun.getStatus()).isEqualTo("NEED_CONFIRM");
        assertThat(pendingRun.getAnswer()).isNull();

        AgentConfirmVO confirmed = agentService.confirm(confirmRequest(vo.getRunId(), vo.getConfirmToken(), true));

        assertThat(confirmed.getRunId()).isEqualTo(vo.getRunId());
        assertThat(confirmed.getStatus()).isEqualTo("SUCCESS");
        assertThat(confirmed.getAnswer()).contains("已创建工单 TK");
        List<Ticket> tickets = ticketMapper.selectList(Wrappers.<Ticket>lambdaQuery().eq(Ticket::getTitle, title));
        assertThat(tickets).hasSize(1);
        Ticket ticket = tickets.get(0);
        assertThat(ticket.getStatus()).isEqualTo("NEW");
        assertThat(ticket.getReporterId()).isEqualTo(operatorUser.getId());
        assertThat(ticket.getDeviceId()).isEqualTo(device.getId());
        assertThat(ticket.getResponseDeadline()).isNotNull();
        assertThat(ticket.getResolveDeadline()).isNotNull();
        assertThat(confirmed.getAnswer()).contains(ticket.getTicketNo());

        AgentRun finishedRun = agentRunMapper.selectById(vo.getRunId());
        assertThat(finishedRun.getStatus()).isEqualTo("SUCCESS");
        assertThat(finishedRun.getAnswer()).contains(ticket.getTicketNo());
        assertThat(finishedRun.getErrorMessage()).isNull();
        assertThat(finishedRun.getStepCount()).isEqualTo(3);
        List<AgentStep> steps = stepsOf(vo.getRunId());
        assertThat(steps).hasSize(3);
        assertThat(steps.get(0).getType()).isEqualTo("LLM");
        assertThat(steps.get(1).getType()).isEqualTo("TOOL");
        assertThat(steps.get(1).getToolName()).isEqualTo("create_ticket");
        assertThat(steps.get(1).getResultSummary()).contains("等待人工确认");
        assertThat(steps.get(2).getType()).isEqualTo("TOOL");
        assertThat(steps.get(2).getToolName()).isEqualTo("create_ticket");
        assertThat(steps.get(2).getStatus()).isEqualTo("OK");
        assertThat(steps.get(2).getResultSummary()).contains(ticket.getTicketNo());
    }

    /**
     * 同一凭证重复确认：第二次返回 409，且业务数据只有一张工单。
     */
    @Test
    @DisplayName("重复确认：同一凭证第二次拒绝且只有一张工单")
    void shouldRejectDuplicateConfirmAndKeepSingleTicket() {
        String title = "重复确认测试工单";
        AgentChatVO vo = createPending(title);
        agentService.confirm(confirmRequest(vo.getRunId(), vo.getConfirmToken(), true));

        assertThatThrownBy(
                () -> agentService.confirm(confirmRequest(vo.getRunId(), vo.getConfirmToken(), true)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("失效或已使用")
                .extracting("code")
                .isEqualTo(409);
        assertThat(countTicketsByTitle(title)).isEqualTo(1L);
    }

    /**
     * 取消：运行置 FAILED（原因为已取消），业务数据零变化，凭证不可再用。
     */
    @Test
    @DisplayName("取消：运行 FAILED 且不产生工单")
    void shouldCancelWithoutSideEffect() {
        String title = "取消测试工单";
        AgentChatVO vo = createPending(title);

        AgentConfirmVO cancelled = agentService.confirm(confirmRequest(vo.getRunId(), vo.getConfirmToken(), false));

        assertThat(cancelled.getStatus()).isEqualTo("FAILED");
        assertThat(cancelled.getAnswer()).isEqualTo("已取消执行");
        assertThat(countTicketsByTitle(title)).isZero();
        AgentRun run = agentRunMapper.selectById(vo.getRunId());
        assertThat(run.getStatus()).isEqualTo("FAILED");
        assertThat(run.getAnswer()).isEqualTo("已取消执行");
        assertThat(run.getErrorMessage()).isEqualTo("用户取消执行");
        assertThatThrownBy(
                () -> agentService.confirm(confirmRequest(vo.getRunId(), vo.getConfirmToken(), true)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("失效或已使用")
                .extracting("code")
                .isEqualTo(409);
        assertThat(countTicketsByTitle(title)).isZero();
    }

    /**
     * 过期凭证：令牌键消失后确认返回 409 可读提示。
     */
    @Test
    @DisplayName("过期凭证：返回 409 提示失效")
    void shouldRejectExpiredToken() {
        String title = "过期凭证测试工单";
        AgentChatVO vo = createPending(title);
        stringRedisTemplate.delete("agent:confirm:" + vo.getConfirmToken());

        assertThatThrownBy(
                () -> agentService.confirm(confirmRequest(vo.getRunId(), vo.getConfirmToken(), true)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("确认凭证已失效")
                .extracting("code")
                .isEqualTo(409);
        assertThat(countTicketsByTitle(title)).isZero();
    }

    /**
     * 他人使用凭证：运行归属校验先拦截，统一返回 404。
     */
    @Test
    @DisplayName("他人凭证：返回 404 运行不存在且不执行写操作")
    void shouldRejectOtherUserWith404() {
        String title = "他人凭证测试工单";
        AgentChatVO vo = createPending(title);
        UserContext.set(loginUser(otherUser));

        assertThatThrownBy(
                () -> agentService.confirm(confirmRequest(vo.getRunId(), vo.getConfirmToken(), true)))
                .isInstanceOf(BusinessException.class)
                .hasMessage("运行不存在")
                .extracting("code")
                .isEqualTo(404);
        assertThat(countTicketsByTitle(title)).isZero();
        assertThat(stringRedisTemplate.hasKey("agent:confirm:" + vo.getConfirmToken())).isTrue();
        UserContext.set(operator);
    }

    /**
     * 并发确认：同一凭证被两个线程同时提交，只有一次执行成功。
     *
     * @throws Exception 并发执行异常
     */
    @Test
    @DisplayName("并发确认：只有一次执行成功且只创建一张工单")
    void shouldExecuteOnlyOnceWhenConcurrentConfirm() throws Exception {
        String title = "并发确认测试工单";
        AgentChatVO vo = createPending(title);
        AgentConfirmRequest request = confirmRequest(vo.getRunId(), vo.getConfirmToken(), true);
        Long tenantId = testTenant().getId();
        String tenantType = testTenant().getType();
        String tenantCode = testTenant().getCode();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<Object> first = pool.submit(
                    () -> invokeConfirm(request, tenantId, tenantType, tenantCode, ready, start));
            Future<Object> second = pool.submit(
                    () -> invokeConfirm(request, tenantId, tenantType, tenantCode, ready, start));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            Object firstResult = first.get(20, TimeUnit.SECONDS);
            Object secondResult = second.get(20, TimeUnit.SECONDS);
            long successCount = java.util.stream.Stream.of(firstResult, secondResult)
                    .filter(AgentConfirmVO.class::isInstance)
                    .map(AgentConfirmVO.class::cast)
                    .filter(result -> "SUCCESS".equals(result.getStatus()))
                    .count();
            long rejectedCount = java.util.stream.Stream.of(firstResult, secondResult)
                    .filter(BusinessException.class::isInstance)
                    .count();
            assertThat(successCount).isEqualTo(1L);
            assertThat(rejectedCount).isEqualTo(1L);
            assertThat(countTicketsByTitle(title)).isEqualTo(1L);
            assertThat(agentRunMapper.selectById(vo.getRunId()).getStatus()).isEqualTo("SUCCESS");
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 角色不足：模型请求无权限写工具时直接记录 BLOCKED 并回传模型，不签发令牌、不进入待确认。
     */
    @Test
    @DisplayName("角色不足：直接 BLOCKED 不进入确认")
    void shouldBlockInsufficientRoleWithoutConfirm() {
        when(aiGateway.chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList()))
                .thenReturn(toolCallResult("", List.of(new AiToolCall("c1", "assign_ticket",
                        "{\"ticketId\":1,\"assigneeId\":2}")), 100, 50),
                        textResult("当前角色无权派单，请联系主管处理。", 100, 20));
        AgentChatRequest request = new AgentChatRequest();
        request.setMessage("把这个工单派给张工");

        AgentChatVO vo = agentService.chat(request);
        createdRunIds.add(vo.getRunId());

        assertThat(vo.getStatus()).isEqualTo("SUCCESS");
        assertThat(vo.getAnswer()).contains("无权派单");
        assertThat(vo.getPendingAction()).isNull();
        assertThat(vo.getConfirmToken()).isNull();
        List<AgentStep> steps = stepsOf(vo.getRunId());
        assertThat(steps).hasSize(3);
        assertThat(steps.get(1).getType()).isEqualTo("TOOL");
        assertThat(steps.get(1).getToolName()).isEqualTo("assign_ticket");
        assertThat(steps.get(1).getStatus()).isEqualTo("BLOCKED");
    }

    /**
     * 同参数新凭证：第二次同参数确认被幂等占位拒绝，不产生第二张工单。
     */
    @Test
    @DisplayName("同参数新凭证：拒绝重复写库且业务数据只有一份")
    void shouldRejectSameArgsWithNewToken() {
        String title = "同参数幂等测试工单";
        AgentChatVO first = createPending(title);
        agentService.confirm(confirmRequest(first.getRunId(), first.getConfirmToken(), true));
        assertThat(countTicketsByTitle(title)).isEqualTo(1L);

        AgentChatVO second = createPending(title);
        assertThat(second.getStatus()).isEqualTo("NEED_CONFIRM");
        assertThat(second.getConfirmToken()).isNotEqualTo(first.getConfirmToken());

        assertThatThrownBy(
                () -> agentService.confirm(confirmRequest(second.getRunId(), second.getConfirmToken(), true)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("相同操作已执行")
                .extracting("code")
                .isEqualTo(409);
        assertThat(countTicketsByTitle(title)).isEqualTo(1L);
        AgentRun failedRun = agentRunMapper.selectById(second.getRunId());
        assertThat(failedRun.getStatus()).isEqualTo("FAILED");
        assertThat(failedRun.getErrorMessage()).contains("相同操作已执行");
    }

    /**
     * 线程内调用确认接口，通过并发栅栏尽量同时发起。
     *
     * @param request    确认入参
     * @param tenantId   租户 ID
     * @param tenantType 租户类型
     * @param tenantCode 企业编码
     * @param ready      已就绪计数器
     * @param start      放行信号
     * @return 成功结果或业务异常对象
     */
    private Object invokeConfirm(AgentConfirmRequest request, Long tenantId, String tenantType, String tenantCode,
            CountDownLatch ready, CountDownLatch start) {
        TenantContext.set(tenantId, tenantType, tenantCode);
        UserContext.set(operator);
        try {
            ready.countDown();
            start.await(10, TimeUnit.SECONDS);
            return agentService.confirm(request);
        } catch (BusinessException e) {
            return e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return e;
        } finally {
            UserContext.clear();
            TenantContext.clear();
        }
    }

    /**
     * 发起一次写操作待确认的运行并登记清理。
     *
     * @param title 工单标题
     * @return 待确认响应
     */
    private AgentChatVO createPending(String title) {
        String args = "{\"customerId\":" + customer.getId() + ",\"deviceId\":" + device.getId()
                + ",\"title\":\"" + title + "\",\"description\":\"现场设备运行异响\",\"urgency\":\"P1\"}";
        when(aiGateway.chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList()))
                .thenReturn(toolCallResult("", List.of(new AiToolCall("c1", "create_ticket", args)), 100, 50));
        AgentChatRequest request = new AgentChatRequest();
        request.setMessage("为设备 " + device.getSerialNo() + " 创建 P1 工单：" + title);
        AgentChatVO vo = agentService.chat(request);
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
     * 构造确认入参。
     *
     * @param runId        运行 ID
     * @param confirmToken 确认令牌
     * @param approved     是否确认
     * @return 确认入参
     */
    private AgentConfirmRequest confirmRequest(Long runId, String confirmToken, boolean approved) {
        AgentConfirmRequest request = new AgentConfirmRequest();
        request.setRunId(runId);
        request.setConfirmToken(confirmToken);
        request.setApproved(approved);
        return request;
    }

    /**
     * 按标题统计本租户工单数。
     *
     * @param title 工单标题
     * @return 工单数
     */
    private long countTicketsByTitle(String title) {
        Long count = ticketMapper.selectCount(Wrappers.<Ticket>lambdaQuery().eq(Ticket::getTitle, title));
        return count == null ? 0L : count;
    }

    /**
     * 按运行 ID 查步骤并按序号升序返回。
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
     * 清理指定用户在用例租户下的 Redis 锁、配额、令牌与同参数占位键。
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
        java.util.Set<String> doneKeys = stringRedisTemplate
                .keys("agent:confirm:done:" + tenantId + ":" + userId + ":*");
        if (doneKeys != null && !doneKeys.isEmpty()) {
            stringRedisTemplate.delete(doneKeys);
        }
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
