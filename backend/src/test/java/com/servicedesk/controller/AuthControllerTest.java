package com.servicedesk.controller;

import com.servicedesk.support.TenantTestSupport;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Team;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TeamMapper;
import com.servicedesk.security.TokenBlackList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 登录、登出、当前用户接口的集成测试。
 *
 * <p>
 * 属于接口层测试，启动完整上下文并走真实拦截器与 MySQL；Redis 用本地容器，
 * 测试产生的黑名单键在 {@link #tearDown()} 中按 token 精确删除，避免污染开发环境。
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class AuthControllerTest extends TenantTestSupport {

  /** 测试账号的明文密码，长度满足 8-32 位校验。 */
  private static final String RAW_PASSWORD = "Passw0rd!";

  /** 黑名单键前缀，与 TokenBlackList 保持一致。 */
  private static final String BLACKLIST_PREFIX = "auth:blacklist:";

  /** 登录失败计数的账号维度键前缀，与 LoginRateLimiter 保持一致。 */
  private static final String LOGIN_FAIL_USER_PREFIX = "auth:loginFail:user:";

  /** 登录失败计数的 IP 维度键前缀，与 LoginRateLimiter 保持一致。 */
  private static final String LOGIN_FAIL_IP_PREFIX = "auth:loginFail:ip:";

  /** 有效登录指纹键前缀，与 ActiveLoginStore 保持一致。 */
  private static final String ACTIVE_LOGIN_PREFIX = "auth:active:";

  /**
   * MockMvc 模拟请求的默认客户端地址。
   *
   * <p>
   * 所有用例共用这一个地址，若不清理，跨用例、跨轮次的失败次数会在 5 分钟窗口内累加，
   * 累计到阈值后整套用例会被 IP 维度限流打成 429，形成难以复现的随机失败。
   * </p>
   */
  private static final String MOCK_CLIENT_IP = "127.0.0.1";

  /** MockMvc 入口。 */
  @Autowired
  private MockMvc mockMvc;

  /** JSON 解析器，用于从登录响应中取 token。 */
  @Autowired
  private ObjectMapper objectMapper;

  /** 用户 Mapper，用于造数。 */
  @Autowired
  private SysUserMapper sysUserMapper;

  /** 团队 Mapper，用于造数。 */
  @Autowired
  private TeamMapper teamMapper;

  /** 密码编码器，造数时生成 BCrypt 哈希。 */
  @Autowired
  private PasswordEncoder passwordEncoder;

  /** Redis 模板，仅用于清理测试产生的黑名单键。 */
  @Autowired
  private StringRedisTemplate stringRedisTemplate;

  /** 本次测试签发的 token，结束后逐个清理黑名单键。 */
  private final List<String> issuedTokens = new ArrayList<>();

  /** 可用账号。 */
  private SysUser activeUser;

  /** 已停用账号。 */
  private SysUser disabledUser;

  /**
   * 每个用例前准备一个团队与两个账号（启用、停用），用户名带纳秒后缀避免唯一键冲突。
   */
  @BeforeEach
  void setUp() {
    Team team = new Team();
    team.setName("测试团队-" + System.nanoTime());
    teamMapper.insert(team);

    activeUser = buildUser("login_a_" + System.nanoTime(), team.getId(), 1);
    disabledUser = buildUser("login_d_" + System.nanoTime(), team.getId(), 0);
    sysUserMapper.insert(activeUser);
    sysUserMapper.insert(disabledUser);
  }

  /**
   * 清理测试产生的 Redis 黑名单键，DB 数据由 {@code @Transactional} 回滚。
   */
  @AfterEach
  void tearDown() {
    for (String token : issuedTokens) {
      stringRedisTemplate.delete(BLACKLIST_PREFIX + TokenBlackList.sha256Hex(token));
    }
    issuedTokens.clear();
    if (activeUser != null) {
      stringRedisTemplate.delete(ACTIVE_LOGIN_PREFIX + activeUser.getId());
    }
    clearLoginFailCounters();
  }

  /**
   * 清理登录失败计数的两个维度，避免用例之间与跨轮次累积。
   *
   * <p>
   * 两个维度都必须清：账号维度不清理会让后续用例一开始就接近锁定阈值；
   * IP 维度不清理则会在 5 分钟窗口内跨轮次累加，最终把整个测试类打成 429。
   * </p>
   */
  private void clearLoginFailCounters() {
    stringRedisTemplate.delete(LOGIN_FAIL_IP_PREFIX + MOCK_CLIENT_IP);
    if (activeUser != null) {
      stringRedisTemplate.delete(LOGIN_FAIL_USER_PREFIX + activeUser.getUsername());
    }
    if (disabledUser != null) {
      stringRedisTemplate.delete(LOGIN_FAIL_USER_PREFIX + disabledUser.getUsername());
    }
  }

  /**
   * 正确用户名密码登录，返回 token 与用户信息。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("登录成功：返回 token、expiresIn 与用户信息")
  void shouldLoginSuccessfully() throws Exception {
    mockMvc.perform(post("/auth/login")
        .contentType(MediaType.APPLICATION_JSON)
        .content(loginBody(activeUser.getUsername(), RAW_PASSWORD)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(200))
        .andExpect(jsonPath("$.data.token").isNotEmpty())
        .andExpect(jsonPath("$.data.expiresIn").value(604800))
        .andExpect(jsonPath("$.data.user.username").value(activeUser.getUsername()))
        .andExpect(jsonPath("$.data.user.role").value("ENGINEER"))
        .andExpect(jsonPath("$.data.user.teamName").isNotEmpty());
  }

  /**
   * 密码错误返回 401，提示不区分「用户不存在」。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("密码错误：401 且提示用户名或密码错误")
  void shouldRejectWrongPassword() throws Exception {
    mockMvc.perform(post("/auth/login")
        .contentType(MediaType.APPLICATION_JSON)
        .content(loginBody(activeUser.getUsername(), "WrongPass1")))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value(401))
        .andExpect(jsonPath("$.message").value("企业编码或账号密码错误"));
  }

  /**
   * 用户名不存在返回与密码错误一致的 401，避免用户名枚举。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("用户不存在：401 且提示与密码错误一致")
  void shouldRejectUnknownUser() throws Exception {
    mockMvc.perform(post("/auth/login")
        .contentType(MediaType.APPLICATION_JSON)
        .content(loginBody("no_such_user", RAW_PASSWORD)))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.message").value("企业编码或账号密码错误"));
  }

  /**
   * 换用户名撞库：同一 IP 用 20 个不存在的用户名各失败一次，第 21 次必须被 IP 维度拦下。
   *
   * <p>
   * 这条用例同时验证两件事：接口层确实把客户端 IP 解析并传给了服务层；
   * IP 维度的判定发生在密码校验之前——最后一次请求用的是完全正确的账号密码，
   * 仍然应当拿到 429 而不是 200。
   * </p>
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("IP 维度限流：同一 IP 连续 20 次失败后返回 429")
  void shouldLockIpAfterManyFailures() throws Exception {
    // 先清掉可能来自上一轮执行或手工联调的残留计数，保证从 0 开始累计，避免用例随机失败
    stringRedisTemplate.delete(LOGIN_FAIL_IP_PREFIX + MOCK_CLIENT_IP);

    for (int i = 0; i < 20; i++) {
      mockMvc.perform(post("/auth/login")
          .contentType(MediaType.APPLICATION_JSON)
          .content(loginBody("no_such_user_" + i, "WrongPass1")))
          .andExpect(status().isUnauthorized());
    }

    mockMvc.perform(post("/auth/login")
        .contentType(MediaType.APPLICATION_JSON)
        .content(loginBody(activeUser.getUsername(), RAW_PASSWORD)))
        .andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.code").value(429));
  }

  /**
   * 停用账号即使密码正确也不能登录。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("账号停用：403 且提示联系管理员")
  void shouldRejectDisabledUser() throws Exception {
    mockMvc.perform(post("/auth/login")
        .contentType(MediaType.APPLICATION_JSON)
        .content(loginBody(disabledUser.getUsername(), RAW_PASSWORD)))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value(403))
        .andExpect(jsonPath("$.message").value("账号已停用，请联系管理员"));
  }

  /**
   * 不携带 token 访问当前用户接口应 401。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("当前用户：未携带 token 返回 401")
  void shouldRejectMeWithoutToken() throws Exception {
    mockMvc.perform(get("/auth/me"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value(401))
        .andExpect(jsonPath("$.message").value("未登录"));
  }

  /**
   * 携带登录拿到的 token 应返回当前用户信息。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("当前用户：带 token 返回本人信息")
  void shouldReturnCurrentUser() throws Exception {
    String token = loginAndGetToken(activeUser.getUsername(), RAW_PASSWORD);

    mockMvc.perform(get("/auth/me").header("Authorization", "Bearer " + token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.username").value(activeUser.getUsername()))
        .andExpect(jsonPath("$.data.displayName").value(activeUser.getDisplayName()));
  }

  /**
   * 登出后同一 token 立即失效，再访问当前用户接口应 401。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("登出：token 进入黑名单后立即失效")
  void shouldInvalidateTokenAfterLogout() throws Exception {
    String token = loginAndGetToken(activeUser.getUsername(), RAW_PASSWORD);

    mockMvc.perform(post("/auth/logout").header("Authorization", "Bearer " + token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(200));

    mockMvc.perform(get("/auth/me").header("Authorization", "Bearer " + token))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.message").value("登录已失效，请重新登录"));

    assertThat(stringRedisTemplate.hasKey(BLACKLIST_PREFIX + TokenBlackList.sha256Hex(token))).isTrue();
  }

  /**
   * 同一账号二次登录后，旧 token 在下一次请求立即失效，新 token 正常可用。
   *
   * <p>
   * 这条用例覆盖「一处登录」的核心口径：后登录顶掉先登录，且被顶掉的旧端拿到
   * 与普通失效不同的提示语，前端据此区分「过期」与「在别处登录」。
   * </p>
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("一处登录：二次登录后旧 token 401，新 token 正常")
  void shouldKickOldTokenAfterSecondLogin() throws Exception {
    String oldToken = loginAndGetToken(activeUser.getUsername(), RAW_PASSWORD);
    String newToken = loginAndGetToken(activeUser.getUsername(), RAW_PASSWORD);

    // 两次登录签发的是不同 token，否则「顶号」无从区分
    assertThat(newToken).isNotEqualTo(oldToken);

    mockMvc.perform(get("/auth/me").header("Authorization", "Bearer " + oldToken))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value(401))
        .andExpect(jsonPath("$.message").value("账号已在其他设备登录，请重新登录"));

    mockMvc.perform(get("/auth/me").header("Authorization", "Bearer " + newToken))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.username").value(activeUser.getUsername()));
  }

  /**
   * 同一 token 多次请求视为同一处登录，不触发顶号。
   *
   * <p>
   * 模拟同一浏览器多个标签页共享 token：校验只读不续期，任何一次请求都不应
   * 把同一 token 判成第二处登录。
   * </p>
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("一处登录：同一 token 反复请求均视为同一处登录")
  void shouldTreatSameTokenRequestsAsOneLogin() throws Exception {
    String token = loginAndGetToken(activeUser.getUsername(), RAW_PASSWORD);

    for (int i = 0; i < 3; i++) {
      mockMvc.perform(get("/auth/me").header("Authorization", "Bearer " + token))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data.username").value(activeUser.getUsername()));
    }
  }

  /**
   * 登出时解绑有效登录指纹，避免残留指纹让已登出的旧 token 在下次登录前保持有效。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("登出：删除有效登录指纹")
  void shouldRemoveActiveLoginOnLogout() throws Exception {
    String token = loginAndGetToken(activeUser.getUsername(), RAW_PASSWORD);
    String activeKey = ACTIVE_LOGIN_PREFIX + activeUser.getId();
    assertThat(stringRedisTemplate.hasKey(activeKey)).isTrue();

    mockMvc.perform(post("/auth/logout").header("Authorization", "Bearer " + token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(200));

    assertThat(stringRedisTemplate.hasKey(activeKey)).isFalse();
  }

  /**
   * 登录并提取 token，同时登记以便测试结束后清理黑名单。
   *
   * @param username 登录名
   * @param password 明文密码
   * @return 签发的 JWT
   * @throws Exception MockMvc 调用异常
   */
  private String loginAndGetToken(String username, String password) throws Exception {
    String body = mockMvc.perform(post("/auth/login")
        .contentType(MediaType.APPLICATION_JSON)
        .content(loginBody(username, password)))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString(StandardCharsets.UTF_8);

    String token = objectMapper.readTree(body).path("data").path("token").asText();
    issuedTokens.add(token);
    return token;
  }

  /**
   * 拼接登录请求体。
   *
   * @param username 登录名
   * @param password 明文密码
   * @return JSON 字符串
   */
  private String loginBody(String username, String password) {
    return "{\"tenantCode\":\"" + testTenant().getCode() + "\",\"username\":\"" + username
        + "\",\"password\":\"" + password + "\"}";
  }

  /**
   * 构造测试用户。
   *
   * @param username 登录名
   * @param teamId   团队 ID
   * @param status   1 启用 / 0 停用
   * @return 未持久化的用户实体
   */
  private SysUser buildUser(String username, Long teamId, int status) {
    SysUser user = new SysUser();
    user.setUsername(username);
    user.setPasswordHash(passwordEncoder.encode(RAW_PASSWORD));
    user.setDisplayName("测试工程师");
    user.setRole("ENGINEER");
    user.setTeamId(teamId);
    user.setStatus(status);
    return user;
  }
}
