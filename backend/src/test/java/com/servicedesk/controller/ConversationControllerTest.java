package com.servicedesk.controller;

import com.servicedesk.support.TenantTestSupport;

import com.jayway.jsonpath.JsonPath;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Team;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.entity.enums.TicketStatus;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TeamMapper;
import com.servicedesk.mapper.TicketMapper;
import com.servicedesk.security.ActiveLoginStore;
import com.servicedesk.security.JwtUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.util.Set;
import java.util.HashSet;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 私信接口的集成测试（接口文档 3.5 / 3.6 / 3.8 / 3.10 / 3.11 / 3.12 / 3.13 / 3.14 / 3.15）。
 *
 * <p>
 * 属于接口层测试：启动完整上下文，走真实拦截器、Service 与 MySQL，数据由用例自建并
 * 依赖 {@code @Transactional} 回滚。重点守三件事：工单双方可读写、非参与方 404、
 * 组织直聊只在关系白名单内成立。
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class ConversationControllerTest extends TenantTestSupport {

  /** 测试用明文密码，用例不校验密码。 */
  private static final String RAW_PASSWORD = "Passw0rd!";

  /** MockMvc 入口。 */
  @Autowired
  private MockMvc mockMvc;

  /** 用于签发指定角色的 token。 */
  @Autowired
  private JwtUtil jwtUtil;

  /** 有效登录指纹存储，测试造 token 后需登记为当前有效登录。 */
  @Autowired
  private ActiveLoginStore activeLoginStore;

  /** 本用例登记过有效登录的用户 ID，结束后清理，避免残留键顶掉同 ID 的真实账号。 */
  private final Set<Long> activeLoginUserIds = new HashSet<>();

  /** Redis 模板，仅用于用例结束后清理有效登录指纹。 */
  @Autowired
  private StringRedisTemplate stringRedisTemplate;

  /** 用户 Mapper。 */
  @Autowired
  private SysUserMapper sysUserMapper;

  /** 团队 Mapper。 */
  @Autowired
  private TeamMapper teamMapper;

  /** 工单 Mapper。 */
  @Autowired
  private TicketMapper ticketMapper;

  /** 密码编码器。 */
  @Autowired
  private PasswordEncoder passwordEncoder;

  /** 主管。 */
  private SysUser supervisor;

  /** 工程师。 */
  private SysUser engineer;

  /** 报修人。 */
  private SysUser reporter;

  /** 管理员。 */
  private SysUser admin;

  /** 团队。 */
  private Team team;

  /**
   * 每个用例前准备一个团队与四类账号。
   */
  @BeforeEach
  void setUp() {
    supervisor = insertUser(Role.SUPERVISOR, null, "王主管");
    team = insertTeam("私信组", supervisor.getId());
    engineer = insertUser(Role.ENGINEER, team.getId(), "张工");
    reporter = insertUser(Role.REPORTER, null, "李报修");
    admin = insertUser(Role.ADMIN, null, "管理员");
  }

  @Test
  @DisplayName("工单私信：报修人发送与读取，工程师可回复，主管 404")
  void shouldSendAndReadTicketMessages() throws Exception {
    Ticket ticket = insertTicket(TicketStatus.IN_PROGRESS, reporter, engineer, team);

    MvcResult sent = mockMvc.perform(post("/tickets/{id}/messages", ticket.getId())
            .header("Authorization", bearerOf(reporter, Role.REPORTER))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"type\":\"TEXT\",\"content\":\"你好\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.type").value("TEXT"))
        .andExpect(jsonPath("$.data.content").value("你好"))
        .andReturn();
    int conversationId = JsonPath.read(sent.getResponse().getContentAsString(),
        "$.data.conversationId");

    mockMvc.perform(get("/tickets/{id}/messages", ticket.getId())
            .header("Authorization", bearerOf(reporter, Role.REPORTER)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.total").value(1))
        .andExpect(jsonPath("$.data.records[0].content").value("你好"));

    mockMvc.perform(get("/tickets/{id}/messages", ticket.getId())
            .header("Authorization", bearerOf(supervisor, Role.SUPERVISOR)))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value(404));

    mockMvc.perform(post("/conversations/{id}/messages", conversationId)
            .header("Authorization", bearerOf(engineer, Role.ENGINEER))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"type\":\"TEXT\",\"content\":\"收到\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.senderName").value("张工"));
  }

  @Test
  @DisplayName("组织直聊：工程师联系人含主管，可发起；报修人不能直聊工程师")
  void shouldStartDirectChatOnlyWithinWhitelist() throws Exception {
    mockMvc.perform(get("/conversations/contacts")
            .header("Authorization", bearerOf(engineer, Role.ENGINEER)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[?(@.kind == 'DIRECT')].userId")
            .value(hasItem(supervisor.getId().intValue())));

    mockMvc.perform(post("/conversations/direct")
            .header("Authorization", bearerOf(engineer, Role.ENGINEER))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"targetUserId\":" + supervisor.getId() + "}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.type").value("DIRECT"))
        .andExpect(jsonPath("$.data.peerId").value(supervisor.getId().intValue()));

    mockMvc.perform(post("/conversations/direct")
            .header("Authorization", bearerOf(reporter, Role.REPORTER))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"targetUserId\":" + engineer.getId() + "}"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value(404));
  }

  @Test
  @DisplayName("未派单读取工单私信：409")
  void shouldRejectReadingUnassignedTicketMessages() throws Exception {
    Ticket ticket = insertTicket(TicketStatus.NEW, reporter, null, null);

    mockMvc.perform(get("/tickets/{id}/messages", ticket.getId())
            .header("Authorization", bearerOf(reporter, Role.REPORTER)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value(409));
  }

  @Test
  @DisplayName("会话列表：管理员看不到他人会话")
  void shouldHideOthersConversationFromAdmin() throws Exception {
    Ticket ticket = insertTicket(TicketStatus.IN_PROGRESS, reporter, engineer, team);
    MvcResult sent = mockMvc.perform(post("/tickets/{id}/messages", ticket.getId())
            .header("Authorization", bearerOf(reporter, Role.REPORTER))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"type\":\"TEXT\",\"content\":\"你好\"}"))
        .andExpect(status().isOk())
        .andReturn();
    int conversationId = JsonPath.read(sent.getResponse().getContentAsString(),
        "$.data.conversationId");

    mockMvc.perform(get("/conversations/{id}/messages", conversationId)
            .header("Authorization", bearerOf(admin, Role.ADMIN)))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value(404));
  }

  @Test
  @DisplayName("未读汇总与标记已读：对方消息计未读，读后清空且幂等")
  void shouldSummarizeUnreadAndMarkRead() throws Exception {
    Ticket ticket = insertTicket(TicketStatus.IN_PROGRESS, reporter, engineer, team);
    MvcResult sent = mockMvc.perform(post("/tickets/{id}/messages", ticket.getId())
            .header("Authorization", bearerOf(reporter, Role.REPORTER))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"type\":\"TEXT\",\"content\":\"请尽快处理\"}"))
        .andExpect(status().isOk())
        .andReturn();
    int conversationId = JsonPath.read(sent.getResponse().getContentAsString(),
        "$.data.conversationId");
    int messageId = JsonPath.read(sent.getResponse().getContentAsString(), "$.data.id");

    mockMvc.perform(get("/conversations/unread")
            .header("Authorization", bearerOf(engineer, Role.ENGINEER)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.hasUnread").value(true))
        .andExpect(jsonPath("$.data.conversationIds[0]").value(conversationId));

    mockMvc.perform(post("/conversations/{id}/read", conversationId)
            .header("Authorization", bearerOf(engineer, Role.ENGINEER))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"lastMessageId\":" + messageId + "}"))
        .andExpect(status().isOk());

    mockMvc.perform(get("/conversations/unread")
            .header("Authorization", bearerOf(engineer, Role.ENGINEER)))
        .andExpect(jsonPath("$.data.hasUnread").value(false))
        .andExpect(jsonPath("$.data.conversationIds").isEmpty());

    mockMvc.perform(get("/conversations/unread")
            .header("Authorization", bearerOf(reporter, Role.REPORTER)))
        .andExpect(jsonPath("$.data.hasUnread").value(false));

    mockMvc.perform(post("/conversations/{id}/read", conversationId)
            .header("Authorization", bearerOf(engineer, Role.ENGINEER))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"lastMessageId\":" + messageId + "}"))
        .andExpect(status().isOk());
  }

  @Test
  @DisplayName("标记已读：非参与方 404，消息不属于会话 400")
  void shouldRejectInvalidMarkRead() throws Exception {
    Ticket firstTicket = insertTicket(TicketStatus.IN_PROGRESS, reporter, engineer, team);
    MvcResult firstSent = mockMvc.perform(post("/tickets/{id}/messages", firstTicket.getId())
            .header("Authorization", bearerOf(reporter, Role.REPORTER))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"type\":\"TEXT\",\"content\":\"会话一\"}"))
        .andExpect(status().isOk())
        .andReturn();
    int firstConversationId = JsonPath.read(firstSent.getResponse().getContentAsString(),
        "$.data.conversationId");

    Ticket secondTicket = insertTicket(TicketStatus.IN_PROGRESS, reporter, engineer, team);
    MvcResult secondSent = mockMvc.perform(post("/tickets/{id}/messages", secondTicket.getId())
            .header("Authorization", bearerOf(reporter, Role.REPORTER))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"type\":\"TEXT\",\"content\":\"会话二\"}"))
        .andExpect(status().isOk())
        .andReturn();
    int secondMessageId = JsonPath.read(secondSent.getResponse().getContentAsString(), "$.data.id");

    mockMvc.perform(post("/conversations/{id}/read", firstConversationId)
            .header("Authorization", bearerOf(admin, Role.ADMIN))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"lastMessageId\":" + secondMessageId + "}"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value(404));

    mockMvc.perform(post("/conversations/{id}/read", firstConversationId)
            .header("Authorization", bearerOf(engineer, Role.ENGINEER))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"lastMessageId\":" + secondMessageId + "}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value(400))
        .andExpect(jsonPath("$.message").value("消息不属于该会话"));
  }

  @Test
  @DisplayName("WebSocket 票据：登录用户可换取一次性票据，未登录取 401")
  void shouldIssueWsTicket() throws Exception {
    MvcResult result = mockMvc.perform(post("/ws/tickets")
            .header("Authorization", bearerOf(engineer, Role.ENGINEER)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.ticket").isNotEmpty())
        .andExpect(jsonPath("$.data.expiresIn").value(60))
        .andReturn();
    String ticket = JsonPath.read(result.getResponse().getContentAsString(), "$.data.ticket");
    stringRedisTemplate.delete("ws:ticket:" + ticket);

    mockMvc.perform(post("/ws/tickets"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value(401));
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
   * 直接插入账号。
   *
   * @param role   角色
   * @param teamId 团队 ID，可为 null
   * @param name   显示名
   * @return 插入后的账号
   */
  private SysUser insertUser(Role role, Long teamId, String name) {
    SysUser user = new SysUser();
    user.setUsername("ut_conv_" + System.nanoTime());
    user.setPasswordHash(passwordEncoder.encode(RAW_PASSWORD));
    user.setDisplayName(name);
    user.setRole(role.name());
    user.setTeamId(teamId);
    user.setStatus(1);
    sysUserMapper.insert(user);
    return user;
  }

  /**
   * 直接插入团队。
   *
   * @param name         团队名
   * @param supervisorId 主管 ID
   * @return 插入后的团队
   */
  private Team insertTeam(String name, Long supervisorId) {
    Team entity = new Team();
    entity.setName(name + "-" + System.nanoTime());
    entity.setSupervisorId(supervisorId);
    teamMapper.insert(entity);
    return entity;
  }

  /**
   * 直接插入工单。
   *
   * @param status   工单状态
   * @param reporter 报修人
   * @param assignee 接单工程师，可为 null
   * @param team     归属团队，可为 null
   * @return 插入后的工单
   */
  private Ticket insertTicket(TicketStatus status, SysUser reporter, SysUser assignee, Team team) {
    Ticket ticket = new Ticket();
    ticket.setTicketNo("TK" + System.nanoTime());
    ticket.setTitle("私信测试工单");
    ticket.setDescription("用于接口集成测试");
    ticket.setCategory("OTHER");
    ticket.setUrgency("P2");
    ticket.setStatus(status.name());
    ticket.setCustomerId(1L);
    ticket.setReporterId(reporter.getId());
    ticket.setAssigneeId(assignee == null ? null : assignee.getId());
    ticket.setTeamId(team == null ? null : team.getId());
    ticket.setVersion(0);
    ticketMapper.insert(ticket);
    return ticket;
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
