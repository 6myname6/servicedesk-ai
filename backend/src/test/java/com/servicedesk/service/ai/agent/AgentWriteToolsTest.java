package com.servicedesk.service.ai.agent;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.entity.Customer;
import com.servicedesk.entity.Device;
import com.servicedesk.entity.SlaPolicy;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Team;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.TicketEvent;
import com.servicedesk.entity.enums.AgentStepStatus;
import com.servicedesk.mapper.CustomerMapper;
import com.servicedesk.mapper.DeviceMapper;
import com.servicedesk.mapper.SlaPolicyMapper;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TeamMapper;
import com.servicedesk.mapper.TicketEventMapper;
import com.servicedesk.mapper.TicketMapper;
import com.servicedesk.service.ai.agent.tool.AgentToolContext;
import com.servicedesk.service.ai.agent.tool.AgentToolRegistry;
import com.servicedesk.service.ai.agent.tool.AgentToolRegistry.ValidatedToolCall;
import com.servicedesk.service.ai.agent.tool.AgentToolResult;
import com.servicedesk.service.ai.agent.tool.AssignTicketTool;
import com.servicedesk.service.ai.agent.tool.CreateTicketTool;
import com.servicedesk.service.ai.agent.tool.EscalateTicketTool;
import com.servicedesk.support.TenantTestSupport;

/**
 * 三个写工具集成测试：真实 MySQL 装配，覆盖角色拦截、建单冲突、派单复用规则、
 * 升级事件写入、越权拦截与身份参数丢弃。
 */
@SpringBootTest
class AgentWriteToolsTest extends TenantTestSupport {

    /** 被测建单工具。 */
    @Autowired
    private CreateTicketTool createTicketTool;

    /** 被测派单工具。 */
    @Autowired
    private AssignTicketTool assignTicketTool;

    /** 被测升级工具。 */
    @Autowired
    private EscalateTicketTool escalateTicketTool;

    /** 工具注册表，用于角色拦截与参数归一化测试。 */
    @Autowired
    private AgentToolRegistry agentToolRegistry;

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

    /** 团队 Mapper。 */
    @Autowired
    private TeamMapper teamMapper;

    /** SLA 策略 Mapper。 */
    @Autowired
    private SlaPolicyMapper slaPolicyMapper;

    /** JSON 解析器。 */
    @Autowired
    private ObjectMapper objectMapper;

    /** 主用例工程师（属于主管管理的团队）。 */
    private SysUser engineer;

    /** 主用例主管（管理团队）。 */
    private SysUser supervisor;

    /** 主用例报修人。 */
    private SysUser reporter;

    /** 其他工程师，用于构造越权场景。 */
    private SysUser otherEngineer;

    /** 主用例团队。 */
    private Team team;

    /** 主用例客户。 */
    private Customer customer;

    /** 主用例设备。 */
    private Device device;

    /** 另一客户，用于构造设备归属冲突。 */
    private Customer otherCustomer;

    /** 另一客户下的设备。 */
    private Device otherDevice;

    /** 启用中的 P1 SLA 策略。 */
    private SlaPolicy slaPolicy;

    /** 待派单工单（NEW、无团队）。 */
    private Ticket assignableTicket;

    /** 指派给主工程师的处理中工单。 */
    private Ticket engineerTicket;

    /** 指派给其他工程师的处理中工单，用于越权拦截。 */
    private Ticket otherEngineerTicket;

    /** 本轮额外通过工具创建的工单 ID，用于清理。 */
    private final List<Long> createdTicketIds = new ArrayList<>();

    /**
     * 造基础业务数据：用户、团队、客户、设备、SLA 策略与三张工单。
     */
    @BeforeEach
    void setUp() {
        String suffix = Long.toString(System.nanoTime(), 36);
        supervisor = createUser("sup_" + suffix, "主管", "SUPERVISOR", null);
        team = new Team();
        team.setName("售后一组-" + suffix);
        team.setSupervisorId(supervisor.getId());
        teamMapper.insert(team);
        supervisor.setTeamId(team.getId());
        sysUserMapper.updateById(supervisor);
        engineer = createUser("eng_" + suffix, "张工", "ENGINEER", team.getId());
        otherEngineer = createUser("eng2_" + suffix, "李工", "ENGINEER", team.getId());
        reporter = createUser("rep_" + suffix, "王报修", "REPORTER", null);

        customer = new Customer();
        customer.setName("九江精工机械");
        customer.setLevel("NORMAL");
        customerMapper.insert(customer);
        device = new Device();
        device.setCustomerId(customer.getId());
        device.setModel("AC-2000");
        device.setSerialNo("SN-WT-" + suffix);
        device.setStatus("ACTIVE");
        deviceMapper.insert(device);

        otherCustomer = new Customer();
        otherCustomer.setName("另一客户");
        otherCustomer.setLevel("NORMAL");
        customerMapper.insert(otherCustomer);
        otherDevice = new Device();
        otherDevice.setCustomerId(otherCustomer.getId());
        otherDevice.setModel("AC-1000");
        otherDevice.setSerialNo("SN-OTHER-" + suffix);
        otherDevice.setStatus("ACTIVE");
        deviceMapper.insert(otherDevice);

        slaPolicy = new SlaPolicy();
        slaPolicy.setName("P1 标准-" + suffix);
        slaPolicy.setPriority("P1");
        slaPolicy.setResponseMinutes(30);
        slaPolicy.setResolveMinutes(240);
        slaPolicy.setEnabled(1);
        slaPolicyMapper.insert(slaPolicy);

        assignableTicket = createTicket("TKA" + suffix, "待派单工单", "NEW", reporter.getId(), null, null);
        engineerTicket = createTicket("TKB" + suffix, "处理中工单", "IN_PROGRESS", reporter.getId(),
                engineer.getId(), team.getId());
        otherEngineerTicket = createTicket("TKC" + suffix, "他人处理工单", "IN_PROGRESS", reporter.getId(),
                otherEngineer.getId(), team.getId());
    }

    /**
     * 清理本轮写入的工单、事件、基础数据与上下文。
     */
    @AfterEach
    void tearDown() {
        List<Long> allTicketIds = new ArrayList<>(createdTicketIds);
        allTicketIds.add(assignableTicket.getId());
        allTicketIds.add(engineerTicket.getId());
        allTicketIds.add(otherEngineerTicket.getId());
        for (Long ticketId : allTicketIds) {
            ticketEventMapper.delete(Wrappers.<TicketEvent>lambdaQuery().eq(TicketEvent::getTicketId, ticketId));
            ticketMapper.deleteById(ticketId);
        }
        createdTicketIds.clear();
        deviceMapper.deleteById(device.getId());
        deviceMapper.deleteById(otherDevice.getId());
        customerMapper.deleteById(customer.getId());
        customerMapper.deleteById(otherCustomer.getId());
        slaPolicyMapper.deleteById(slaPolicy.getId());
        sysUserMapper.deleteById(engineer.getId());
        sysUserMapper.deleteById(otherEngineer.getId());
        sysUserMapper.deleteById(supervisor.getId());
        sysUserMapper.deleteById(reporter.getId());
        teamMapper.deleteById(team.getId());
        UserContext.clear();
    }

    /**
     * 建单：prepare 生成影响说明，execute 复用既有规则建单并写 CREATE 事件。
     */
    @Test
    @DisplayName("建单：影响说明完整，执行后生成 NEW 工单与双 deadline")
    void shouldCreateTicketThroughExistingRules() {
        ObjectNode args = createTicketArgs(customer.getId(), device.getId(), "空压机异响（Agent）", "P1");
        AgentToolContext context = as(engineer);

        AgentToolResult prepared = createTicketTool.prepare(context, args);
        assertThat(prepared.status()).isEqualTo(AgentStepStatus.OK);
        assertThat(prepared.summary()).contains("九江精工机械").contains("P1").contains(device.getSerialNo())
                .contains("空压机异响（Agent）");

        AgentToolResult result = createTicketTool.execute(context, args);

        assertThat(result.status()).isEqualTo(AgentStepStatus.OK);
        assertThat(result.summary()).contains("已创建工单 TK");
        List<Ticket> created = ticketMapper.selectList(Wrappers.<Ticket>lambdaQuery()
                .eq(Ticket::getTitle, "空压机异响（Agent）"));
        assertThat(created).hasSize(1);
        Ticket ticket = created.get(0);
        createdTicketIds.add(ticket.getId());
        assertThat(ticket.getStatus()).isEqualTo("NEW");
        assertThat(ticket.getReporterId()).isEqualTo(engineer.getId());
        assertThat(ticket.getCustomerId()).isEqualTo(customer.getId());
        assertThat(ticket.getDeviceId()).isEqualTo(device.getId());
        assertThat(ticket.getResponseDeadline()).isNotNull();
        assertThat(ticket.getResolveDeadline()).isNotNull();
        assertThat(ticketEventMapper.selectCount(Wrappers.<TicketEvent>lambdaQuery()
                .eq(TicketEvent::getTicketId, ticket.getId())
                .eq(TicketEvent::getType, "CREATE"))).isEqualTo(1L);
    }

    /**
     * 建单参数冲突：设备不属于客户时返回 FAILED observation，不落半张工单。
     */
    @Test
    @DisplayName("建单冲突：设备不属于客户返回 FAILED 且不落库")
    void shouldFailWhenDeviceNotBelongToCustomer() {
        ObjectNode args = createTicketArgs(customer.getId(), otherDevice.getId(), "冲突工单", "P1");
        AgentToolContext context = as(engineer);
        long before = ticketMapper.selectCount(null);

        AgentToolResult prepared = createTicketTool.prepare(context, args);

        assertThat(prepared.status()).isEqualTo(AgentStepStatus.FAILED);
        assertThat(prepared.summary()).contains("设备不存在或不属于该客户");
        long after = ticketMapper.selectCount(null);
        assertThat(after).isEqualTo(before);
    }

    /**
     * 角色校验：报修人调用派单工具在注册表层被拦截为 BLOCKED。
     */
    @Test
    @DisplayName("角色不足：报修人调用派单工具返回 BLOCKED")
    void shouldBlockAssignByRole() {
        LoginUser reporterUser = loginUser(reporter);
        UserContext.set(reporterUser);
        AgentToolContext context = new AgentToolContext(TenantContext.getRequiredId(), 7201L, 1, reporterUser);
        ObjectNode args = assignArgs(assignableTicket.getId(), engineer.getId());

        AgentToolResult prepared = agentToolRegistry.prepare("assign_ticket", context, args);
        AgentToolResult executed = agentToolRegistry.execute("assign_ticket", context, args);

        assertThat(prepared.status()).isEqualTo(AgentStepStatus.BLOCKED);
        assertThat(prepared.summary()).contains("无权使用工具");
        assertThat(executed.status()).isEqualTo(AgentStepStatus.BLOCKED);
        assertThat(assignTicketTool.name()).isEqualTo("assign_ticket");
    }

    /**
     * 身份参数丢弃：模型传入的 userId/tenantId/reporterId 在归一化阶段被移除。
     */
    @Test
    @DisplayName("身份参数：模型传入的用户与租户字段被丢弃")
    void shouldDiscardIdentityParameters() {
        ObjectNode args = createTicketArgs(customer.getId(), device.getId(), "身份参数测试", "P1");
        args.put("userId", 1L);
        args.put("tenantId", 999L);
        args.put("reporterId", 123L);
        args.put("operatorId", 456L);

        ValidatedToolCall validated = agentToolRegistry.validateAndNormalize("create_ticket", args);

        assertThat(validated.isValid()).isTrue();
        assertThat(validated.arguments().has("userId")).isFalse();
        assertThat(validated.arguments().has("tenantId")).isFalse();
        assertThat(validated.arguments().has("reporterId")).isFalse();
        assertThat(validated.arguments().has("operatorId")).isFalse();
        assertThat(validated.arguments().get("customerId").asLong()).isEqualTo(customer.getId());
    }

    /**
     * 派单：复用既有派单规则，更新状态/处理人/团队并写入 ASSIGN 事件；非法工程师预校验失败。
     */
    @Test
    @DisplayName("派单：复用既有规则并写 ASSIGN 事件，非法工程师被预校验拦截")
    void shouldAssignTicketThroughExistingRules() {
        AgentToolContext context = as(supervisor);
        ObjectNode args = assignArgs(assignableTicket.getId(), engineer.getId());

        ObjectNode invalidArgs = assignArgs(assignableTicket.getId(), reporter.getId());
        AgentToolResult invalid = assignTicketTool.prepare(context, invalidArgs);
        assertThat(invalid.status()).isEqualTo(AgentStepStatus.FAILED);
        assertThat(invalid.summary()).contains("只能派给工程师");

        AgentToolResult prepared = assignTicketTool.prepare(context, args);
        assertThat(prepared.status()).isEqualTo(AgentStepStatus.OK);
        assertThat(prepared.summary()).contains(assignableTicket.getTicketNo()).contains("张工")
                .contains(team.getName());

        AgentToolResult result = assignTicketTool.execute(context, args);
        assertThat(result.status()).isEqualTo(AgentStepStatus.OK);
        assertThat(result.summary()).contains(assignableTicket.getTicketNo());

        Ticket updated = ticketMapper.selectById(assignableTicket.getId());
        assertThat(updated.getStatus()).isEqualTo("ASSIGNED");
        assertThat(updated.getAssigneeId()).isEqualTo(engineer.getId());
        assertThat(updated.getTeamId()).isEqualTo(team.getId());
        assertThat(updated.getVersion()).isEqualTo(1);
        List<TicketEvent> events = ticketEventMapper.selectList(Wrappers.<TicketEvent>lambdaQuery()
                .eq(TicketEvent::getTicketId, assignableTicket.getId())
                .eq(TicketEvent::getType, "ASSIGN"));
        assertThat(events).hasSize(1);
        assertThat(events.get(0).getOperatorId()).isEqualTo(supervisor.getId());
    }

    /**
     * 升级：写入人工 ESCALATE 事件且不改状态；越权工单返回 BLOCKED 未找到且不写事件。
     */
    @Test
    @DisplayName("升级：写入 MANUAL 事件，越权拦截为 BLOCKED 且不泄露存在性")
    void shouldEscalateWithManualEventAndBlockOutOfScope() {
        AgentToolContext context = as(engineer);
        ObjectNode args = objectMapper.createObjectNode();
        args.put("ticketId", engineerTicket.getId());
        args.put("reason", "客户现场影响生产，需优先处理");

        AgentToolResult prepared = escalateTicketTool.prepare(context, args);
        assertThat(prepared.status()).isEqualTo(AgentStepStatus.OK);
        assertThat(prepared.summary()).contains(engineerTicket.getTicketNo()).contains("客户现场影响生产");

        AgentToolResult result = escalateTicketTool.execute(context, args);
        assertThat(result.status()).isEqualTo(AgentStepStatus.OK);
        List<TicketEvent> events = ticketEventMapper.selectList(Wrappers.<TicketEvent>lambdaQuery()
                .eq(TicketEvent::getTicketId, engineerTicket.getId())
                .eq(TicketEvent::getType, "ESCALATE"));
        assertThat(events).hasSize(1);
        TicketEvent event = events.get(0);
        assertThat(event.getOperatorId()).isEqualTo(engineer.getId());
        assertThat(event.getContent()).contains("客户现场影响生产");
        assertThat(event.getMetadata()).contains("MANUAL").contains("客户现场影响生产");
        assertThat(ticketMapper.selectById(engineerTicket.getId()).getStatus()).isEqualTo("IN_PROGRESS");

        ObjectNode outOfScopeArgs = objectMapper.createObjectNode();
        outOfScopeArgs.put("ticketId", otherEngineerTicket.getId());
        outOfScopeArgs.put("reason", "尝试越权升级");
        AgentToolResult blockedPrepare = escalateTicketTool.prepare(context, outOfScopeArgs);
        AgentToolResult blockedExecute = escalateTicketTool.execute(context, outOfScopeArgs);
        assertThat(blockedPrepare.status()).isEqualTo(AgentStepStatus.BLOCKED);
        assertThat(blockedPrepare.summary()).isEqualTo("未找到该工单。");
        assertThat(blockedExecute.status()).isEqualTo(AgentStepStatus.BLOCKED);
        assertThat(ticketEventMapper.selectCount(Wrappers.<TicketEvent>lambdaQuery()
                .eq(TicketEvent::getTicketId, otherEngineerTicket.getId())
                .eq(TicketEvent::getType, "ESCALATE"))).isZero();
    }

    /**
     * 构造建单入参。
     *
     * @param customerId 客户 ID
     * @param deviceId   设备 ID
     * @param title      标题
     * @param urgency    紧急度
     * @return 入参 JSON
     */
    private ObjectNode createTicketArgs(Long customerId, Long deviceId, String title, String urgency) {
        ObjectNode args = objectMapper.createObjectNode();
        args.put("customerId", customerId);
        args.put("deviceId", deviceId);
        args.put("title", title);
        args.put("description", "设备运行异常，需要尽快检查处理。");
        args.put("category", "HARDWARE");
        args.put("urgency", urgency);
        return args;
    }

    /**
     * 构造派单入参。
     *
     * @param ticketId   工单 ID
     * @param assigneeId 目标工程师 ID
     * @return 入参 JSON
     */
    private ObjectNode assignArgs(Long ticketId, Long assigneeId) {
        ObjectNode args = objectMapper.createObjectNode();
        args.put("ticketId", ticketId);
        args.put("assigneeId", assigneeId);
        return args;
    }

    /**
     * 把当前用户写入线程上下文并构造工具上下文。
     *
     * @param user 当前用户
     * @return 工具上下文
     */
    private AgentToolContext as(SysUser user) {
        LoginUser loginUser = loginUser(user);
        UserContext.set(loginUser);
        return new AgentToolContext(TenantContext.getRequiredId(), 7201L, 1, loginUser);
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
     * 插入用例用户。
     *
     * @param username    登录名
     * @param displayName 显示名
     * @param role        角色
     * @param teamId      团队 ID，可为 null
     * @return 已落库用户
     */
    private SysUser createUser(String username, String displayName, String role, Long teamId) {
        SysUser user = new SysUser();
        user.setUsername(username);
        user.setPasswordHash("x");
        user.setDisplayName(displayName);
        user.setRole(role);
        user.setTeamId(teamId);
        user.setStatus(1);
        sysUserMapper.insert(user);
        return user;
    }

    /**
     * 插入用例工单。
     *
     * @param ticketNo   工单号
     * @param title      标题
     * @param status     状态
     * @param reporterId 报修人 ID
     * @param assigneeId 处理人 ID，可为 null
     * @param teamId     团队 ID，可为 null
     * @return 已落库工单
     */
    private Ticket createTicket(String ticketNo, String title, String status, Long reporterId, Long assigneeId,
            Long teamId) {
        Ticket ticket = new Ticket();
        ticket.setTicketNo(ticketNo);
        ticket.setTitle(title);
        ticket.setDescription("测试工单描述");
        ticket.setCategory("HARDWARE");
        ticket.setUrgency("P1");
        ticket.setStatus(status);
        ticket.setCustomerId(customer.getId());
        ticket.setReporterId(reporterId);
        ticket.setAssigneeId(assigneeId);
        ticket.setTeamId(teamId);
        ticketMapper.insert(ticket);
        return ticket;
    }
}
