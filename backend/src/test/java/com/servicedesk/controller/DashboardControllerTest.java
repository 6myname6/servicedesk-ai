package com.servicedesk.controller;

import com.servicedesk.support.TenantTestSupport;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.entity.Customer;
import com.servicedesk.entity.Device;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Team;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.DeviceStatus;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.mapper.CustomerMapper;
import com.servicedesk.mapper.DeviceMapper;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TeamMapper;
import com.servicedesk.mapper.TicketMapper;
import com.servicedesk.security.ActiveLoginStore;
import com.servicedesk.security.JwtUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Set;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 工作台聚合接口的集成测试（R-02，接口文档 8.3）。
 *
 * <p>
 * 属于接口层测试：启动完整上下文，走真实拦截器与 MySQL，数据由用例自建并依赖
 * {@code @Transactional} 回滚。重点守住四件事：四角色数据范围、指标口径、
 * 告警与待办的排序上限、无数据时的空状态。
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class DashboardControllerTest extends TenantTestSupport {

  /** 测试用明文密码，满足 sys_user 的存储要求，用例不校验密码。 */
  private static final String RAW_PASSWORD = "Passw0rd!";

  /** 业务时区，与 TimeConfig 保持一致。 */
  private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

  /** MockMvc 入口。 */
  @Autowired
  private MockMvc mockMvc;

  /** 用于直接签发指定角色的 token。 */
  @Autowired
  private JwtUtil jwtUtil;

  /** 有效登录指纹存储，测试造 token 后需登记为当前有效登录。 */
  @Autowired
  private ActiveLoginStore activeLoginStore;

  /** Redis 模板，仅用于用例结束后清理有效登录指纹。 */
  @Autowired
  private StringRedisTemplate stringRedisTemplate;

  /** 本用例登记过有效登录的用户 ID，结束后清理，避免残留键顶掉同 ID 的真实账号。 */
  private final Set<Long> activeLoginUserIds = new HashSet<>();

  /** 工单 Mapper。 */
  @Autowired
  private TicketMapper ticketMapper;

  /** 用户 Mapper。 */
  @Autowired
  private SysUserMapper sysUserMapper;

  /** 团队 Mapper。 */
  @Autowired
  private TeamMapper teamMapper;

  /** 客户 Mapper。 */
  @Autowired
  private CustomerMapper customerMapper;

  /** 设备 Mapper。 */
  @Autowired
  private DeviceMapper deviceMapper;

  /** 密码编码器。 */
  @Autowired
  private PasswordEncoder passwordEncoder;

  /** 报修人 A。 */
  private SysUser reporterA;

  /** 报修人 B。 */
  private SysUser reporterB;

  /** 工程师 A，团队 A。 */
  private SysUser engineerA;

  /** 工程师 B，团队 B。 */
  private SysUser engineerB;

  /** 主管 A，管理团队 A。 */
  private SysUser supervisorA;

  /** 管理员。 */
  private SysUser admin;

  /** 团队 A。 */
  private Team teamA;

  /** 团队 B。 */
  private Team teamB;

  /** 客户。 */
  private Customer customer;

  /** 设备。 */
  private Device device;

  /** 今天 00:00。 */
  private LocalDateTime todayStart;

  /** 本次用例的基准时刻，向今天上午靠拢。 */
  private LocalDateTime now;

  /**
   * 每个用例前清空工单，准备两套团队与四类账号。
   */
  @BeforeEach
  void setUp() {
    ticketMapper.delete(null);
    now = LocalDateTime.now(BUSINESS_ZONE).withNano(0);
    todayStart = LocalDate.now(BUSINESS_ZONE).atStartOfDay();

    reporterA = insertUser(Role.REPORTER, null, "赵报修");
    reporterB = insertUser(Role.REPORTER, null, "孙报修");
    engineerA = insertUser(Role.ENGINEER, null, "张工");
    engineerB = insertUser(Role.ENGINEER, null, "刘工");
    supervisorA = insertUser(Role.SUPERVISOR, null, "王主管");
    admin = insertUser(Role.ADMIN, null, "系统管理员");

    teamA = insertTeam("华东售后一组", supervisorA.getId());
    teamB = insertTeam("华东售后二组", null);
    engineerA.setTeamId(teamA.getId());
    engineerB.setTeamId(teamB.getId());
    sysUserMapper.updateById(engineerA);
    sysUserMapper.updateById(engineerB);

    customer = insertCustomer("九江精工机械");
    device = insertDevice(customer.getId());
  }

  /**
   * 报修人只看自己的工单，待办为「待我验收 + 我最近提交」。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("数据范围：报修人只看自己的工单")
  void shouldAggregateForReporter() throws Exception {
    seedTickets();

    mockMvc.perform(get("/dashboard").header("Authorization", bearerOf(reporterA, Role.REPORTER)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.kpis.pendingCount").value(2))
        .andExpect(jsonPath("$.data.kpis.newToday").value(2))
        .andExpect(jsonPath("$.data.kpis.dueSoonCount").value(0))
        .andExpect(jsonPath("$.data.kpis.breachedCount").value(0))
        .andExpect(jsonPath("$.data.kpis.resolvedToday").value(1))
        .andExpect(jsonPath("$.data.kpis.slaMetCount").value(1))
        .andExpect(jsonPath("$.data.kpis.slaTotalCount").value(1))
        .andExpect(jsonPath("$.data.kpis.slaRate").value(1.0))
        .andExpect(jsonPath("$.data.slaAlerts.length()").value(2))
        .andExpect(jsonPath("$.data.todos[0].meta").value("待我验收"))
        .andExpect(jsonPath("$.data.todos[*].meta").value(hasItem("我最近提交")))
        .andExpect(jsonPath("$.data.statusDistribution[?(@.status == 'NEW')].count")
            .value(hasItem(1)))
        .andExpect(jsonPath("$.data.statusDistribution[?(@.status == 'RESOLVED')].count")
            .value(hasItem(1)))
        .andExpect(jsonPath("$.data.trend.length()").value(7))
        .andExpect(jsonPath("$.data.trend[6].created").value(2))
        .andExpect(jsonPath("$.data.trend[6].resolved").value(1));
  }

  /**
   * 主管看本团队 + 待派单池，待办为待派单与待验收。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("数据范围：主管看本团队与待派单池")
  void shouldAggregateForSupervisor() throws Exception {
    seedTickets();

    mockMvc.perform(get("/dashboard").header("Authorization", bearerOf(supervisorA, Role.SUPERVISOR)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.kpis.pendingCount").value(5))
        .andExpect(jsonPath("$.data.kpis.newToday").value(7))
        .andExpect(jsonPath("$.data.kpis.dueSoonCount").value(1))
        .andExpect(jsonPath("$.data.kpis.breachedCount").value(1))
        .andExpect(jsonPath("$.data.kpis.resolvedToday").value(3))
        .andExpect(jsonPath("$.data.kpis.slaRate").value(0.6667))
        .andExpect(jsonPath("$.data.slaAlerts.length()").value(5))
        .andExpect(jsonPath("$.data.slaAlerts[0].remainingMinutes").value(-5))
        .andExpect(jsonPath("$.data.slaAlerts[1].remainingMinutes").value(10))
        .andExpect(jsonPath("$.data.slaAlerts[0].assigneeName").value("张工"))
        .andExpect(jsonPath("$.data.todos.length()").value(3))
        .andExpect(jsonPath("$.data.todos[0].meta").value("待派单"))
        .andExpect(jsonPath("$.data.todos[1].meta").value("待验收 · 张工"))
        .andExpect(jsonPath("$.data.statusDistribution[?(@.status == 'NEW')].count")
            .value(hasItem(2)))
        .andExpect(jsonPath("$.data.trend[6].created").value(7));
  }

  /**
   * 工程师只看指派给自己的工单，待办为待接单与处理中。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("数据范围：工程师只看指派给自己的工单")
  void shouldAggregateForEngineer() throws Exception {
    seedTickets();

    mockMvc.perform(get("/dashboard").header("Authorization", bearerOf(engineerA, Role.ENGINEER)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.kpis.pendingCount").value(3))
        .andExpect(jsonPath("$.data.kpis.newToday").value(5))
        .andExpect(jsonPath("$.data.kpis.dueSoonCount").value(1))
        .andExpect(jsonPath("$.data.kpis.breachedCount").value(1))
        .andExpect(jsonPath("$.data.kpis.resolvedToday").value(3))
        .andExpect(jsonPath("$.data.slaAlerts.length()").value(3))
        .andExpect(jsonPath("$.data.todos.length()").value(2))
        .andExpect(jsonPath("$.data.todos[0].meta").value("待接单"))
        .andExpect(jsonPath("$.data.todos[1].meta").value("处理中"));
  }

  /**
   * 管理员不受团队限制，看到全量数据。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("数据范围：管理员全量")
  void shouldAggregateForAdmin() throws Exception {
    seedTickets();

    mockMvc.perform(get("/dashboard").header("Authorization", bearerOf(admin, Role.ADMIN)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.kpis.pendingCount").value(6))
        .andExpect(jsonPath("$.data.kpis.newToday").value(8))
        .andExpect(jsonPath("$.data.kpis.dueSoonCount").value(2))
        .andExpect(jsonPath("$.data.kpis.breachedCount").value(1))
        .andExpect(jsonPath("$.data.kpis.resolvedToday").value(3))
        .andExpect(jsonPath("$.data.kpis.slaRate").value(0.6667))
        .andExpect(jsonPath("$.data.slaAlerts.length()").value(6))
        .andExpect(jsonPath("$.data.todos.length()").value(3))
        .andExpect(jsonPath("$.data.statusDistribution[?(@.status == 'IN_PROGRESS')].count")
            .value(hasItem(2)))
        .andExpect(jsonPath("$.data.trend[6].created").value(8))
        .andExpect(jsonPath("$.data.trend[6].resolved").value(3));
  }

  /**
   * 无数据时返回 0 与空数组，SLA 达成率为 null。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("空状态：无工单时返回 0 与空数组")
  void shouldReturnEmptyDashboard() throws Exception {
    mockMvc.perform(get("/dashboard").header("Authorization", bearerOf(admin, Role.ADMIN)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.kpis.pendingCount").value(0))
        .andExpect(jsonPath("$.data.kpis.slaRate").value(nullValue()))
        .andExpect(jsonPath("$.data.slaAlerts").isEmpty())
        .andExpect(jsonPath("$.data.todos").isEmpty())
        .andExpect(jsonPath("$.data.trend.length()").value(7))
        .andExpect(jsonPath("$.data.trend[0].created").value(0))
        .andExpect(jsonPath("$.data.statusDistribution.length()").value(5));
  }

  /**
   * 未登录访问先被鉴权拦截器拦下，返回 401。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("鉴权：未登录返回 401")
  void shouldRejectAnonymous() throws Exception {
    mockMvc.perform(get("/dashboard"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value(401));
  }

  /**
   * 造 8 张覆盖各状态、团队与处理人的工单。
   *
   * <p>
   * 所有工单都创建于今天，已解决的三张也解决于今天，保证「今日」与「本月」
   * 断言不受跨月边界影响。
   * </p>
   */
  private void seedTickets() {
    insertTicket("待派单池", "NEW", "P1", reporterA.getId(), null, null,
        todayStart.plusMinutes(5), null, now.plusMinutes(60));
    insertTicket("本团队处理中", "IN_PROGRESS", "P1", reporterB.getId(), engineerA.getId(),
        teamA.getId(), todayStart.plusMinutes(10), null, now.plusMinutes(10).plusSeconds(30));
    insertTicket("本团队已超时", "ASSIGNED", "P0", reporterB.getId(), engineerA.getId(),
        teamA.getId(), todayStart.plusMinutes(15), null, now.minusMinutes(5));
    insertTicket("我的待验收", "RESOLVED", "P2", reporterA.getId(), engineerA.getId(),
        teamA.getId(), todayStart.plusMinutes(20), todayStart.plusMinutes(50),
        now.plusMinutes(120));
    insertTicket("按时完成", "CLOSED", "P2", reporterB.getId(), engineerA.getId(),
        teamA.getId(), todayStart.plusMinutes(25), todayStart.plusMinutes(55),
        now.plusMinutes(180));
    insertTicket("超时完成", "CLOSED", "P3", reporterB.getId(), engineerA.getId(),
        teamA.getId(), todayStart.plusMinutes(30), todayStart.plusMinutes(60),
        todayStart.plusMinutes(40));
    insertTicket("二组处理中", "IN_PROGRESS", "P2", reporterB.getId(), engineerB.getId(),
        teamB.getId(), todayStart.plusMinutes(35), null, now.plusMinutes(20));
    insertTicket("他人待派单", "NEW", "P3", reporterB.getId(), null, null,
        todayStart.plusMinutes(40), null, now.plusMinutes(40));
  }

  /**
   * 直接插入一张工单，绕过接口。
   *
   * @param title           标题
   * @param status          状态
   * @param urgency         紧急度
   * @param reporterId      报修人 ID
   * @param assigneeId      处理人 ID，可为 null
   * @param teamId          团队 ID，可为 null
   * @param createdAt       创建时间
   * @param resolvedAt      解决时间，可为 null
   * @param resolveDeadline 解决截止时间
   * @return 插入后的工单
   */
  private Ticket insertTicket(String title, String status, String urgency, Long reporterId,
      Long assigneeId, Long teamId, LocalDateTime createdAt, LocalDateTime resolvedAt,
      LocalDateTime resolveDeadline) {
    Ticket ticket = new Ticket();
    ticket.setTicketNo("TK" + System.nanoTime());
    ticket.setTitle(title);
    ticket.setDescription("工作台测试描述");
    ticket.setCategory("HARDWARE");
    ticket.setUrgency(urgency);
    ticket.setStatus(status);
    ticket.setCustomerId(customer.getId());
    ticket.setDeviceId(device.getId());
    ticket.setReporterId(reporterId);
    ticket.setAssigneeId(assigneeId);
    ticket.setTeamId(teamId);
    ticket.setCreatedAt(createdAt);
    ticket.setResolvedAt(resolvedAt);
    ticket.setResolveDeadline(resolveDeadline);
    ticket.setResponseDeadline(createdAt.plusMinutes(30));
    ticket.setPausedTotalMinutes(0);
    ticket.setAiCorrected(0);
    ticketMapper.insert(ticket);
    return ticket;
  }

  /**
   * 为指定用户与角色签发鉴权请求头。
   *
   * @param user 账号
   * @param role 角色
   * @return 形如 {@code Bearer xxx} 的请求头取值
   */
  private String bearerOf(SysUser user, Role role) {
    LoginUser loginUser = new LoginUser(user.getId(), user.getUsername(), user.getDisplayName(),
        role.name(), user.getTeamId());
    String token = jwtUtil.generate(loginUser, testTenant().getId(), testTenant().getType(), testTenant().getCode());
    activeLoginStore.bind(loginUser.id(), token);
    activeLoginUserIds.add(loginUser.id());
    return "Bearer " + token;
  }

  /**
   * 直接插入一个账号。
   *
   * @param role 角色
   * @param teamId 团队 ID，可为 null
   * @param name 显示名
   * @return 插入后的账号
   */
  private SysUser insertUser(Role role, Long teamId, String name) {
    SysUser user = new SysUser();
    user.setUsername("ut_dashboard_" + System.nanoTime());
    user.setPasswordHash(passwordEncoder.encode(RAW_PASSWORD));
    user.setDisplayName(name);
    user.setRole(role.name());
    user.setTeamId(teamId);
    user.setStatus(1);
    sysUserMapper.insert(user);
    return user;
  }

  /**
   * 直接插入一个团队。
   *
   * @param name 团队名
   * @param supervisorId 主管 ID
   * @return 插入后的团队
   */
  private Team insertTeam(String name, Long supervisorId) {
    Team team = new Team();
    team.setName(name + "-" + System.nanoTime());
    team.setSupervisorId(supervisorId);
    teamMapper.insert(team);
    return team;
  }

  /**
   * 直接插入一个客户。
   *
   * @param name 客户名
   * @return 插入后的客户
   */
  private Customer insertCustomer(String name) {
    Customer entity = new Customer();
    entity.setName(name + "-" + System.nanoTime());
    entity.setPhone("0792-0000000");
    entity.setLevel("NORMAL");
    customerMapper.insert(entity);
    return entity;
  }

  /**
   * 直接插入一台设备。
   *
   * @param customerId 所属客户 ID
   * @return 插入后的设备
   */
  private Device insertDevice(Long customerId) {
    Device entity = new Device();
    entity.setCustomerId(customerId);
    entity.setModel("AC-2000");
    entity.setSerialNo("SN-DASH-" + System.nanoTime());
    entity.setStatus(DeviceStatus.ACTIVE.name());
    deviceMapper.insert(entity);
    return entity;
  }

  /**
   * 清理本用例写入的有效登录指纹，避免残留键把同 ID 的真实账号顶下线。
   */
  @AfterEach
  void clearActiveLogins() {
    for (Long userId : activeLoginUserIds) {
      stringRedisTemplate.delete("auth:active:" + userId);
    }
    activeLoginUserIds.clear();
  }
}
