package com.servicedesk.controller;

import com.servicedesk.support.TenantTestSupport;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Team;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TeamMapper;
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
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.Set;
import java.util.HashSet;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 可派工程师接口的集成测试（接口文档 3.7）。
 *
 * <p>
 * 属于接口层测试：启动完整上下文，走真实拦截器与 MySQL，数据由用例自建并依赖
 * {@code @Transactional} 回滚。重点守住四件事：角色（主管/管理员以外的角色 403）、
 * 主管只看到所管理团队、管理员不受团队限制、停用与未入团队的工程师不出现在候选列表。
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class EngineerControllerTest extends TenantTestSupport {

  /** 测试用明文密码，满足 sys_user 的存储要求，用例不校验密码。 */
  private static final String RAW_PASSWORD = "Passw0rd!";

  /** MockMvc 入口。 */
  @Autowired
  private MockMvc mockMvc;

  /** 用于直接签发指定角色的 token。 */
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

  /** 密码编码器。 */
  @Autowired
  private PasswordEncoder passwordEncoder;

  /** 管理员。 */
  private SysUser admin;

  /** 管理一组的主管。 */
  private SysUser supervisor;

  /** 未管理任何团队的主管。 */
  private SysUser idleSupervisor;

  /** 一组。 */
  private Team teamOne;

  /** 二组。 */
  private Team teamTwo;

  /**
   * 每个用例前准备两个团队、两个主管与四种工程师样本。
   */
  @BeforeEach
  void setUp() {
    admin = insertUser(Role.ADMIN, null, "管理员", 1);
    supervisor = insertUser(Role.SUPERVISOR, null, "主管一", 1);
    idleSupervisor = insertUser(Role.SUPERVISOR, null, "主管二", 1);
    teamOne = insertTeam("候选人一组", supervisor.getId());
    teamTwo = insertTeam("候选人二组", admin.getId());
  }

  /**
   * 管理员不受团队限制，能看到全部启用且已入团队的工程师。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("管理员：返回全部启用工程师，含团队名")
  void shouldListAllEnabledEngineersForAdmin() throws Exception {
    SysUser engineerOne = insertUser(Role.ENGINEER, teamOne.getId(), "张工", 1);
    SysUser engineerTwo = insertUser(Role.ENGINEER, teamTwo.getId(), "陈工", 1);
    SysUser disabled = insertUser(Role.ENGINEER, teamOne.getId(), "停用工程师", 0);
    SysUser teamless = insertUser(Role.ENGINEER, null, "未入团队工程师", 1);

    mockMvc.perform(get("/engineers").header("Authorization", bearerOf(admin, Role.ADMIN)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(200))
        .andExpect(jsonPath("$.data[?(@.id == " + engineerOne.getId() + ")].displayName")
            .value(hasItem("张工")))
        .andExpect(jsonPath("$.data[?(@.id == " + engineerOne.getId() + ")].teamName")
            .value(hasItem(teamOne.getName())))
        .andExpect(jsonPath("$.data[?(@.id == " + engineerTwo.getId() + ")].displayName")
            .value(hasItem("陈工")))
        .andExpect(jsonPath("$.data[?(@.id == " + disabled.getId() + ")]").isEmpty())
        .andExpect(jsonPath("$.data[?(@.id == " + teamless.getId() + ")]").isEmpty());
  }

  /**
   * 主管只看到所管理团队的工程师，其他团队与未入团队的账号都不返回。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("主管：只返回所管理团队的工程师")
  void shouldLimitToManagedTeamsForSupervisor() throws Exception {
    SysUser ownEngineer = insertUser(Role.ENGINEER, teamOne.getId(), "本组工程师", 1);
    SysUser otherEngineer = insertUser(Role.ENGINEER, teamTwo.getId(), "外组工程师", 1);
    SysUser teamless = insertUser(Role.ENGINEER, null, "未入团队工程师", 1);

    mockMvc.perform(get("/engineers").header("Authorization", bearerOf(supervisor, Role.SUPERVISOR)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[?(@.id == " + ownEngineer.getId() + ")].displayName")
            .value(hasItem("本组工程师")))
        .andExpect(jsonPath("$.data[?(@.id == " + otherEngineer.getId() + ")]").isEmpty())
        .andExpect(jsonPath("$.data[?(@.id == " + teamless.getId() + ")]").isEmpty());
  }

  /**
   * 未管理任何团队的主管返回空数组，不能退化成全量。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("主管：未管理团队时返回空数组")
  void shouldReturnEmptyWhenSupervisorManagesNoTeam() throws Exception {
    insertUser(Role.ENGINEER, teamOne.getId(), "一组工程师", 1);

    mockMvc.perform(get("/engineers").header("Authorization", bearerOf(idleSupervisor, Role.SUPERVISOR)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(200))
        .andExpect(jsonPath("$.data").isEmpty());
  }

  /**
   * 报修人与工程师不能查询候选人，接口级角色校验返回 403。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("权限：报修人与工程师访问返回 403")
  void shouldForbidReporterAndEngineer() throws Exception {
    SysUser reporter = insertUser(Role.REPORTER, null, "报修人", 1);
    SysUser engineer = insertUser(Role.ENGINEER, teamOne.getId(), "工程师", 1);

    mockMvc.perform(get("/engineers").header("Authorization", bearerOf(reporter, Role.REPORTER)))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value(403));

    mockMvc.perform(get("/engineers").header("Authorization", bearerOf(engineer, Role.ENGINEER)))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value(403));
  }

  /**
   * 未登录访问先被鉴权拦截器拦下，返回 401 而不是 403。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("鉴权：未登录返回 401")
  void shouldRejectAnonymous() throws Exception {
    mockMvc.perform(get("/engineers"))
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
   * 直接插入一个账号，绕过接口，用于造数。
   *
   * @param role     角色
   * @param teamId   团队 ID，可为 null
   * @param name     显示名
   * @param status   状态：1 启用 / 0 停用
   * @return 插入后的账号实体
   */
  private SysUser insertUser(Role role, Long teamId, String name, int status) {
    SysUser user = new SysUser();
    user.setUsername("ut_engineer_" + System.nanoTime());
    user.setPasswordHash(passwordEncoder.encode(RAW_PASSWORD));
    user.setDisplayName(name);
    user.setRole(role.name());
    user.setTeamId(teamId);
    user.setStatus(status);
    sysUserMapper.insert(user);
    return user;
  }

  /**
   * 直接插入一个团队，绕过接口，用于造数。
   *
   * @param name         团队名
   * @param supervisorId 主管 ID
   * @return 插入后的团队实体
   */
  private Team insertTeam(String name, Long supervisorId) {
    Team team = new Team();
    team.setName(name + "-" + System.nanoTime());
    team.setSupervisorId(supervisorId);
    teamMapper.insert(team);
    return team;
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
