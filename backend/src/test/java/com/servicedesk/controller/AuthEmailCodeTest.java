package com.servicedesk.controller;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicedesk.common.tenant.TenantResolver;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Tenant;
import com.servicedesk.entity.enums.EmailCodeScene;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.security.EmailCodeStore;
import com.servicedesk.support.TenantTestSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 邮箱验证码登录的集成测试（接口文档 1.4 / 1.5，开发文档 7.10.1 / 7.10.2）。
 *
 * <p>
 * 属于接口层测试，走真实拦截器、MySQL 与 Redis。用例覆盖发送与登录的主流程，以及
 * 冷却、错误码、复用、错误次数作废、防枚举、停用账号、企业不存在与一处登录等关键口径。
 * </p>
 *
 * <p>
 * 测试环境启用固定验证码开关（application-dev.yml），因此不依赖任何邮件通道；
 * 凡是需要绕过 60 秒冷却的用例，直接调用 {@link EmailCodeStore#save} 写入验证码，
 * 避免用例之间靠 sleep 互相等待。
 * </p>
 *
 * <p>
 * 数据库由 {@code @Transactional} 回滚；Redis 键按「租户 + 邮箱」精确清理，
 * 有效登录指纹按用户 ID 删除，避免污染开发环境。
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class AuthEmailCodeTest extends TenantTestSupport {

  /** 开发固定验证码，与 application-dev.yml 的 dev-fixed-code 保持一致。 */
  private static final String FIXED_CODE = "123456";

  /** 验证码缓存键前缀，与 EmailCodeStore 保持一致。 */
  private static final String CODE_KEY_PREFIX = "auth:emailCode:code:";

  /** 错误次数缓存键前缀，与 EmailCodeStore 保持一致。 */
  private static final String FAIL_KEY_PREFIX = "auth:emailCode:fail:";

  /** 发送冷却缓存键前缀，与 EmailCodeStore 保持一致。 */
  private static final String COOLDOWN_KEY_PREFIX = "auth:emailCode:cooldown:";

  /** 小时配额键前缀，与 EmailCodeStore 保持一致。 */
  private static final String HOUR_KEY_PREFIX = "auth:emailCode:hour:";

  /** 天配额键前缀，与 EmailCodeStore 保持一致。 */
  private static final String DAY_KEY_PREFIX = "auth:emailCode:day:";

  /** 有效登录指纹键前缀，与 ActiveLoginStore 保持一致。 */
  private static final String ACTIVE_LOGIN_PREFIX = "auth:active:";

  /** 验证码无效的统一提示，四种失败原因必须完全一致。 */
  private static final String INVALID_CODE_MESSAGE = "验证码无效或已过期";

  /** MockMvc 入口。 */
  @Autowired
  private MockMvc mockMvc;

  /** JSON 解析器，用于从响应中取 token 与用户 ID。 */
  @Autowired
  private ObjectMapper objectMapper;

  /** 用户 Mapper，用于造数。 */
  @Autowired
  private SysUserMapper sysUserMapper;

  /** 密码编码器，造数时生成 BCrypt 哈希。 */
  @Autowired
  private PasswordEncoder passwordEncoder;

  /** Redis 模板，用于断言验证码键与清理测试键。 */
  @Autowired
  private StringRedisTemplate stringRedisTemplate;

  /** 验证码存储，用于绕过冷却直接写入验证码。 */
  @Autowired
  private EmailCodeStore emailCodeStore;

  /** 本次用例登录成功的用户 ID，结束后清理有效登录指纹。 */
  private final List<Long> loggedInUserIds = new ArrayList<>();

  /** 本次用例涉及的「租户 ID + 邮箱」，结束后清理对应验证码、错误次数与冷却键。 */
  private final List<String> touchedEmailScopes = new ArrayList<>();

  /** 用例内的启用账号。 */
  private SysUser activeUser;

  /**
   * 每个用例准备一个启用中的报修人账号，邮箱带纳秒后缀保证租户内唯一。
   */
  @BeforeEach
  void setUp() {
    String email = uniqueEmail();
    activeUser = insertUser(email, 1);
    trackEmail(testTenant(), email);
  }

  /**
   * 清理有效登录指纹与验证码相关缓存键，避免污染开发环境。
   */
  @AfterEach
  void clearRedisKeys() {
    for (Long userId : loggedInUserIds) {
      stringRedisTemplate.delete(ACTIVE_LOGIN_PREFIX + userId);
    }
    loggedInUserIds.clear();

    for (String scope : touchedEmailScopes) {
      for (String scene : List.of(EmailCodeScene.LOGIN.name(), EmailCodeScene.REGISTER.name())) {
        stringRedisTemplate.delete(CODE_KEY_PREFIX + scene + ":" + scope);
        stringRedisTemplate.delete(FAIL_KEY_PREFIX + scene + ":" + scope);
      }
      stringRedisTemplate.delete(COOLDOWN_KEY_PREFIX + scope);
      deleteByPattern(HOUR_KEY_PREFIX + scope + ":*");
      deleteByPattern(DAY_KEY_PREFIX + scope + ":*");
    }
    touchedEmailScopes.clear();
  }

  /**
   * 发送 LOGIN 验证码后，用正确验证码登录成功，并回填租户身份。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("验证码登录：发送后用固定码登录成功")
  void shouldSendCodeAndLoginByEmail() throws Exception {
    mockMvc.perform(post("/auth/email/code")
            .contentType(MediaType.APPLICATION_JSON)
            .content(sendCodeBody(testTenant().getCode(), activeUser.getEmail(), EmailCodeScene.LOGIN)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(200))
        .andExpect(jsonPath("$.data.expiresIn").value(300))
        .andExpect(jsonPath("$.data.cooldownSeconds").value(60));

    String body = mockMvc.perform(post("/auth/login/email")
            .contentType(MediaType.APPLICATION_JSON)
            .content(emailLoginBody(testTenant().getCode(), activeUser.getEmail(), FIXED_CODE)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(200))
        .andExpect(jsonPath("$.data.token").isNotEmpty())
        .andExpect(jsonPath("$.data.user.username").value(activeUser.getUsername()))
        .andExpect(jsonPath("$.data.user.tenantId").value(testTenant().getId().intValue()))
        .andExpect(jsonPath("$.data.user.tenantCode").value(testTenant().getCode()))
        .andReturn()
        .getResponse()
        .getContentAsString(StandardCharsets.UTF_8);
    loggedInUserIds.add(userIdOf(body));
  }

  /**
   * 60 秒内重复发送返回 429。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("发送频控：60 秒内重复发送返回 429")
  void shouldRejectSecondSendWithinCooldown() throws Exception {
    sendCode(testTenant().getCode(), activeUser.getEmail());

    mockMvc.perform(post("/auth/email/code")
            .contentType(MediaType.APPLICATION_JSON)
            .content(sendCodeBody(testTenant().getCode(), activeUser.getEmail(), EmailCodeScene.LOGIN)))
        .andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.code").value(429));
  }

  /**
   * 验证码错误返回统一 400 提示。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("验证码登录：错误验证码返回统一 400")
  void shouldRejectWrongCode() throws Exception {
    sendCode(testTenant().getCode(), activeUser.getEmail());

    mockMvc.perform(post("/auth/login/email")
            .contentType(MediaType.APPLICATION_JSON)
            .content(emailLoginBody(testTenant().getCode(), activeUser.getEmail(), "000000")))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value(400))
        .andExpect(jsonPath("$.message").value(INVALID_CODE_MESSAGE));
  }

  /**
   * 验证码使用一次后立即失效，重复提交返回 400。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("验证码登录：同一验证码不可重复使用")
  void shouldRejectReusedCode() throws Exception {
    sendCode(testTenant().getCode(), activeUser.getEmail());

    String body = mockMvc.perform(post("/auth/login/email")
            .contentType(MediaType.APPLICATION_JSON)
            .content(emailLoginBody(testTenant().getCode(), activeUser.getEmail(), FIXED_CODE)))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString(StandardCharsets.UTF_8);
    loggedInUserIds.add(userIdOf(body));

    mockMvc.perform(post("/auth/login/email")
            .contentType(MediaType.APPLICATION_JSON)
            .content(emailLoginBody(testTenant().getCode(), activeUser.getEmail(), FIXED_CODE)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value(INVALID_CODE_MESSAGE));
  }

  /**
   * 连续输错 5 次后验证码作废，即使之后输入正确也返回 400。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("验证码登录：连续 5 次错误后验证码作废")
  void shouldInvalidateCodeAfterFiveFailures() throws Exception {
    sendCode(testTenant().getCode(), activeUser.getEmail());

    for (int i = 0; i < 5; i++) {
      mockMvc.perform(post("/auth/login/email")
              .contentType(MediaType.APPLICATION_JSON)
              .content(emailLoginBody(testTenant().getCode(), activeUser.getEmail(), "000000")))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.message").value(INVALID_CODE_MESSAGE));
    }

    mockMvc.perform(post("/auth/login/email")
            .contentType(MediaType.APPLICATION_JSON)
            .content(emailLoginBody(testTenant().getCode(), activeUser.getEmail(), FIXED_CODE)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value(INVALID_CODE_MESSAGE));
  }

  /**
   * LOGIN 场景下未注册邮箱同样返回 200，但不写验证码；登录仍返回统一 400。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("防枚举：未注册邮箱发送返回 200 且不写验证码")
  void shouldHideUnknownEmailOnSend() throws Exception {
    String unknownEmail = uniqueEmail();
    trackEmail(testTenant(), unknownEmail);

    mockMvc.perform(post("/auth/email/code")
            .contentType(MediaType.APPLICATION_JSON)
            .content(sendCodeBody(testTenant().getCode(), unknownEmail, EmailCodeScene.LOGIN)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(200));

    String codeKey = CODE_KEY_PREFIX + EmailCodeScene.LOGIN.name() + ":"
        + testTenant().getId() + ":" + unknownEmail;
    assertThat(stringRedisTemplate.opsForValue().get(codeKey)).isNull();

    mockMvc.perform(post("/auth/login/email")
            .contentType(MediaType.APPLICATION_JSON)
            .content(emailLoginBody(testTenant().getCode(), unknownEmail, FIXED_CODE)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value(INVALID_CODE_MESSAGE));
  }

  /**
   * 停用账号即使拿到有效验证码也返回 403。
   *
   * <p>
   * 正常链路不会给停用账号投递验证码，这里直接写入缓存模拟「发码后账号被停用」的窗口。
   * </p>
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("验证码登录：停用账号返回 403")
  void shouldRejectDisabledAccount() throws Exception {
    String email = uniqueEmail();
    trackEmail(testTenant(), email);
    insertUser(email, 0);
    emailCodeStore.save(EmailCodeScene.LOGIN, testTenant().getId(), email, FIXED_CODE);

    mockMvc.perform(post("/auth/login/email")
            .contentType(MediaType.APPLICATION_JSON)
            .content(emailLoginBody(testTenant().getCode(), email, FIXED_CODE)))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value(403));
  }

  /**
   * 企业编码不存在：发送返回 400，登录返回 401。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("企业编码不存在：发送 400、登录 401")
  void shouldRejectUnknownTenantCode() throws Exception {
    mockMvc.perform(post("/auth/email/code")
            .contentType(MediaType.APPLICATION_JSON)
            .content(sendCodeBody("no-such-tenant", activeUser.getEmail(), EmailCodeScene.LOGIN)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("企业不存在或已停用"));

    mockMvc.perform(post("/auth/login/email")
            .contentType(MediaType.APPLICATION_JSON)
            .content(emailLoginBody("no-such-tenant", activeUser.getEmail(), FIXED_CODE)))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.message").value("企业编码或账号密码错误"));
  }

  /**
   * 租户停用：发送返回 400，登录返回 403。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("租户停用：发送 400、登录 403")
  void shouldRejectSuspendedTenant() throws Exception {
    Tenant suspended = insertExtraTenant("s", TenantResolver.STATUS_SUSPENDED);

    mockMvc.perform(post("/auth/email/code")
            .contentType(MediaType.APPLICATION_JSON)
            .content(sendCodeBody(suspended.getCode(), activeUser.getEmail(), EmailCodeScene.LOGIN)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("企业不存在或已停用"));

    mockMvc.perform(post("/auth/login/email")
            .contentType(MediaType.APPLICATION_JSON)
            .content(emailLoginBody(suspended.getCode(), activeUser.getEmail(), FIXED_CODE)))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.message").value("企业已停用，请联系平台管理员"));
  }

  /**
   * 邮箱验证码登录遵循一处登录规则：后登录顶掉旧 token。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("一处登录：新登录使旧 token 立即失效")
  void shouldKickOldTokenAfterSecondEmailLogin() throws Exception {
    emailCodeStore.save(EmailCodeScene.LOGIN, testTenant().getId(), activeUser.getEmail(), FIXED_CODE);
    String firstBody = mockMvc.perform(post("/auth/login/email")
            .contentType(MediaType.APPLICATION_JSON)
            .content(emailLoginBody(testTenant().getCode(), activeUser.getEmail(), FIXED_CODE)))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString(StandardCharsets.UTF_8);
    loggedInUserIds.add(userIdOf(firstBody));
    String firstToken = tokenOf(firstBody);

    emailCodeStore.save(EmailCodeScene.LOGIN, testTenant().getId(), activeUser.getEmail(), FIXED_CODE);
    String secondBody = mockMvc.perform(post("/auth/login/email")
            .contentType(MediaType.APPLICATION_JSON)
            .content(emailLoginBody(testTenant().getCode(), activeUser.getEmail(), FIXED_CODE)))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString(StandardCharsets.UTF_8);
    String secondToken = tokenOf(secondBody);

    mockMvc.perform(get("/auth/me").header("Authorization", "Bearer " + firstToken))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.message").value("账号已在其他设备登录，请重新登录"));

    mockMvc.perform(get("/auth/me").header("Authorization", "Bearer " + secondToken))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.id").value(activeUser.getId().intValue()));
  }

  /**
   * 注册成功后直接返回 token，角色固定报修人、无团队，且验证码已删除。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("邮箱注册：注册成功直接登录且角色为报修人")
  void shouldRegisterAndLoginDirectly() throws Exception {
    String email = uniqueEmail();
    String username = uniqueUsername();
    trackEmail(testTenant(), email);

    mockMvc.perform(post("/auth/email/code")
            .contentType(MediaType.APPLICATION_JSON)
            .content(sendCodeBody(testTenant().getCode(), email, EmailCodeScene.REGISTER)))
        .andExpect(status().isOk());

    String body = mockMvc.perform(post("/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(registerBody(testTenant().getCode(), email, FIXED_CODE, username)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(200))
        .andExpect(jsonPath("$.data.token").isNotEmpty())
        .andExpect(jsonPath("$.data.user.username").value(username))
        .andExpect(jsonPath("$.data.user.role").value("REPORTER"))
        .andExpect(jsonPath("$.data.user.tenantCode").value(testTenant().getCode()))
        .andReturn()
        .getResponse()
        .getContentAsString(StandardCharsets.UTF_8);
    loggedInUserIds.add(userIdOf(body));

    // 团队与客户都是 null，注册不接受客户端指定
    assertThat(objectMapper.readTree(body).path("data").path("user").path("teamId").isNull()).isTrue();
    assertThat(objectMapper.readTree(body).path("data").path("user").path("customerId").isNull()).isTrue();

    mockMvc.perform(get("/auth/me").header("Authorization", "Bearer " + tokenOf(body)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.username").value(username));

    String codeKey = CODE_KEY_PREFIX + EmailCodeScene.REGISTER.name() + ":"
        + testTenant().getId() + ":" + email;
    assertThat(stringRedisTemplate.opsForValue().get(codeKey)).isNull();
  }

  /**
   * 已注册邮箱：发送注册验证码与提交注册都返回 409。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("邮箱注册：邮箱已注册返回 409")
  void shouldRejectRegisterForExistingEmail() throws Exception {
    mockMvc.perform(post("/auth/email/code")
            .contentType(MediaType.APPLICATION_JSON)
            .content(sendCodeBody(testTenant().getCode(), activeUser.getEmail(), EmailCodeScene.REGISTER)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.message").value("邮箱已被注册"));

    mockMvc.perform(post("/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(registerBody(testTenant().getCode(), activeUser.getEmail(), FIXED_CODE, uniqueUsername())))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.message").value("邮箱已被注册"));
  }

  /**
   * 用户名在该租户内已存在时注册返回 409，且不消费验证码。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("邮箱注册：用户名已存在返回 409")
  void shouldRejectDuplicateUsername() throws Exception {
    String email = uniqueEmail();
    trackEmail(testTenant(), email);
    emailCodeStore.save(EmailCodeScene.REGISTER, testTenant().getId(), email, FIXED_CODE);

    mockMvc.perform(post("/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(registerBody(testTenant().getCode(), email, FIXED_CODE, activeUser.getUsername())))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.message").value("用户名已存在"));

    String codeKey = CODE_KEY_PREFIX + EmailCodeScene.REGISTER.name() + ":"
        + testTenant().getId() + ":" + email;
    assertThat(stringRedisTemplate.opsForValue().get(codeKey)).isEqualTo(FIXED_CODE);
  }

  /**
   * 用 LOGIN 场景签发的验证码注册，按验证码无效处理。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("邮箱注册：LOGIN 场景验证码不可用于注册")
  void shouldRejectLoginSceneCodeForRegister() throws Exception {
    String email = uniqueEmail();
    trackEmail(testTenant(), email);
    emailCodeStore.save(EmailCodeScene.LOGIN, testTenant().getId(), email, FIXED_CODE);

    mockMvc.perform(post("/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(registerBody(testTenant().getCode(), email, FIXED_CODE, uniqueUsername())))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value(INVALID_CODE_MESSAGE));
  }

  /**
   * 平台租户不接受注册，返回 400。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("邮箱注册：平台租户返回 400")
  void shouldRejectRegisterOnPlatformTenant() throws Exception {
    mockMvc.perform(post("/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(registerBody("platform", uniqueEmail(), FIXED_CODE, uniqueUsername())))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("平台租户不支持注册"));
  }

  /**
   * 企业编码不存在时注册返回 400。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("邮箱注册：企业编码不存在返回 400")
  void shouldRejectUnknownTenantOnRegister() throws Exception {
    mockMvc.perform(post("/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(registerBody("no-such-tenant", uniqueEmail(), FIXED_CODE, uniqueUsername())))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("企业不存在或已停用"));
  }

  /**
   * 同一邮箱可以在两个租户分别注册，互不冲突。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("邮箱注册：跨租户同名邮箱可分别注册")
  void shouldRegisterSameEmailInDifferentTenants() throws Exception {
    Tenant extra = insertExtraTenant("r", TenantResolver.STATUS_ACTIVE);
    String email = uniqueEmail();
    trackEmail(testTenant(), email);
    trackEmail(extra, email);
    emailCodeStore.save(EmailCodeScene.REGISTER, testTenant().getId(), email, FIXED_CODE);
    emailCodeStore.save(EmailCodeScene.REGISTER, extra.getId(), email, FIXED_CODE);

    String firstBody = mockMvc.perform(post("/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(registerBody(testTenant().getCode(), email, FIXED_CODE, uniqueUsername())))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.user.tenantId").value(testTenant().getId().intValue()))
        .andReturn()
        .getResponse()
        .getContentAsString(StandardCharsets.UTF_8);
    loggedInUserIds.add(userIdOf(firstBody));

    String secondBody = mockMvc.perform(post("/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(registerBody(extra.getCode(), email, FIXED_CODE, uniqueUsername())))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.user.tenantId").value(extra.getId().intValue()))
        .andReturn()
        .getResponse()
        .getContentAsString(StandardCharsets.UTF_8);
    loggedInUserIds.add(userIdOf(secondBody));
  }

  /**
   * 同一邮箱一小时内第 6 次发送返回 429。
   *
   * <p>
   * 每次发送后主动清掉冷却键，模拟 60 秒已过去，让第 6 次请求真的走到小时配额判断，
   * 而不是被冷却拦下。
   * </p>
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("发送频控：同一邮箱每小时最多 5 次")
  void shouldRejectSixthSendWithinHour() throws Exception {
    for (int i = 0; i < 5; i++) {
      sendCode(testTenant().getCode(), activeUser.getEmail());
      clearCooldown(testTenant(), activeUser.getEmail());
    }

    mockMvc.perform(post("/auth/email/code")
            .contentType(MediaType.APPLICATION_JSON)
            .content(sendCodeBody(testTenant().getCode(), activeUser.getEmail(), EmailCodeScene.LOGIN)))
        .andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.code").value(429));
  }

  /**
   * 同一邮箱当天第 11 次发送返回 429。
   *
   * <p>
   * 同时清掉冷却与小时配额键，让前 10 次只累计天配额；第 11 次被天上限拦下。
   * </p>
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("发送频控：同一邮箱每天最多 10 次")
  void shouldRejectEleventhSendWithinDay() throws Exception {
    String scope = emailScope(testTenant(), activeUser.getEmail());
    for (int i = 0; i < 10; i++) {
      sendCode(testTenant().getCode(), activeUser.getEmail());
      clearCooldown(testTenant(), activeUser.getEmail());
      deleteByPattern(HOUR_KEY_PREFIX + scope + ":*");
    }

    mockMvc.perform(post("/auth/email/code")
            .contentType(MediaType.APPLICATION_JSON)
            .content(sendCodeBody(testTenant().getCode(), activeUser.getEmail(), EmailCodeScene.LOGIN)))
        .andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.code").value(429));
  }

  /**
   * 配额键的 TTL 分别不超过 1 小时与 1 天，到期自动归零。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("发送频控：小时与天配额键按窗口设置过期时间")
  void shouldExpireQuotaKeysAtWindowBoundary() throws Exception {
    sendCode(testTenant().getCode(), activeUser.getEmail());
    String scope = emailScope(testTenant(), activeUser.getEmail());

    String hourKey = stringRedisTemplate.keys(HOUR_KEY_PREFIX + scope + ":*").iterator().next();
    String dayKey = stringRedisTemplate.keys(DAY_KEY_PREFIX + scope + ":*").iterator().next();

    assertThat(stringRedisTemplate.getExpire(hourKey)).isBetween(1L, 3600L);
    assertThat(stringRedisTemplate.getExpire(dayKey)).isBetween(1L, 86400L);
  }

  /**
   * 跨天后天配额重新可用：删除当天键等同于进入次日（次日会生成新的日期键）。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("发送频控：跨天后天配额重新计算")
  void shouldResetDailyQuotaAfterDateChanges() throws Exception {
    String scope = emailScope(testTenant(), activeUser.getEmail());
    for (int i = 0; i < 10; i++) {
      sendCode(testTenant().getCode(), activeUser.getEmail());
      clearCooldown(testTenant(), activeUser.getEmail());
      deleteByPattern(HOUR_KEY_PREFIX + scope + ":*");
    }

    // 删掉当天的天键与冷却、小时键，等价于「时间进入次日」后的可用状态
    deleteByPattern(DAY_KEY_PREFIX + scope + ":*");
    clearCooldown(testTenant(), activeUser.getEmail());

    sendCode(testTenant().getCode(), activeUser.getEmail());
  }

  /**
   * 发送验证码的响应只包含有效期与冷却时间，不携带验证码原文。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("发送验证码：响应不含验证码原文")
  void shouldNotLeakCodeInSendResponse() throws Exception {
    String body = mockMvc.perform(post("/auth/email/code")
            .contentType(MediaType.APPLICATION_JSON)
            .content(sendCodeBody(testTenant().getCode(), activeUser.getEmail(), EmailCodeScene.LOGIN)))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString(StandardCharsets.UTF_8);

    assertThat(objectMapper.readTree(body).path("data").size()).isEqualTo(2);
    assertThat(body).doesNotContain(FIXED_CODE);
  }

  /**
   * 发送 LOGIN 验证码并断言成功。
   *
   * @param tenantCode 企业编码
   * @param email      邮箱
   * @throws Exception MockMvc 调用异常
   */
  private void sendCode(String tenantCode, String email) throws Exception {
    mockMvc.perform(post("/auth/email/code")
            .contentType(MediaType.APPLICATION_JSON)
            .content(sendCodeBody(tenantCode, email, EmailCodeScene.LOGIN)))
        .andExpect(status().isOk());
  }

  /**
   * 插入一个测试账号，用户名与邮箱均带纳秒后缀。
   *
   * @param email  邮箱
   * @param status 状态：1 启用 / 0 停用
   * @return 已落库的账号
   */
  private SysUser insertUser(String email, int status) {
    SysUser user = new SysUser();
    user.setUsername("u" + Long.toString(System.nanoTime(), 36));
    user.setPasswordHash(passwordEncoder.encode("Passw0rd!"));
    user.setDisplayName("邮箱验证码测试账号");
    user.setRole("REPORTER");
    user.setEmail(email);
    user.setStatus(status);
    sysUserMapper.insert(user);
    return user;
  }

  /**
   * 拼接「租户 ID + 邮箱」的缓存键中段。
   *
   * @param tenant 邮箱所属租户
   * @param email  邮箱
   * @return 形如 {@code 12:u1@example.com}
   */
  private String emailScope(Tenant tenant, String email) {
    return tenant.getId() + ":" + email;
  }

  /**
   * 清掉发送冷却键，模拟 60 秒冷却已过去。
   *
   * @param tenant 邮箱所属租户
   * @param email  邮箱
   */
  private void clearCooldown(Tenant tenant, String email) {
    stringRedisTemplate.delete(COOLDOWN_KEY_PREFIX + emailScope(tenant, email));
  }

  /**
   * 按通配符删除缓存键，仅用于测试清理与模拟跨窗口。
   *
   * @param pattern 键模式
   */
  private void deleteByPattern(String pattern) {
    var keys = stringRedisTemplate.keys(pattern);
    if (keys != null && !keys.isEmpty()) {
      stringRedisTemplate.delete(keys);
    }
  }

  /**
   * 记录用例涉及的租户与邮箱，供结束后清理缓存键。
   *
   * @param tenant 邮箱所属租户
   * @param email  邮箱
   */
  private void trackEmail(Tenant tenant, String email) {
    touchedEmailScopes.add(tenant.getId() + ":" + email);
  }

  /**
   * 生成租户内唯一的测试邮箱。
   *
   * @return 邮箱
   */
  private String uniqueEmail() {
    return "u" + Long.toString(System.nanoTime(), 36) + "@example.com";
  }

  /**
   * 生成租户内唯一的测试用户名。
   *
   * @return 用户名
   */
  private String uniqueUsername() {
    return "u" + Long.toString(System.nanoTime(), 36);
  }

  /**
   * 拼接邮箱注册请求体，密码固定为满足强度要求的明文。
   *
   * @param tenantCode 企业编码
   * @param email      邮箱
   * @param code       验证码
   * @param username   用户名
   * @return JSON 字符串
   */
  private String registerBody(String tenantCode, String email, String code, String username) {
    return "{\"tenantCode\":\"" + tenantCode + "\",\"email\":\"" + email
        + "\",\"code\":\"" + code + "\",\"username\":\"" + username
        + "\",\"password\":\"Passw0rd!\",\"displayName\":\"注册测试用户\"}";
  }

  /**
   * 拼接发送验证码请求体。
   *
   * @param tenantCode 企业编码
   * @param email      邮箱
   * @param scene      使用场景
   * @return JSON 字符串
   */
  private String sendCodeBody(String tenantCode, String email, EmailCodeScene scene) {
    return "{\"tenantCode\":\"" + tenantCode + "\",\"email\":\"" + email
        + "\",\"scene\":\"" + scene.name() + "\"}";
  }

  /**
   * 拼接邮箱验证码登录请求体。
   *
   * @param tenantCode 企业编码
   * @param email      邮箱
   * @param code       验证码
   * @return JSON 字符串
   */
  private String emailLoginBody(String tenantCode, String email, String code) {
    return "{\"tenantCode\":\"" + tenantCode + "\",\"email\":\"" + email
        + "\",\"code\":\"" + code + "\"}";
  }

  /**
   * 从登录响应中取用户 ID。
   *
   * @param body 响应体
   * @return 用户 ID
   * @throws Exception JSON 解析异常
   */
  private long userIdOf(String body) throws Exception {
    return objectMapper.readTree(body).path("data").path("user").path("id").asLong();
  }

  /**
   * 从登录响应中取 token。
   *
   * @param body 响应体
   * @return JWT 原文
   * @throws Exception JSON 解析异常
   */
  private String tokenOf(String body) throws Exception {
    return objectMapper.readTree(body).path("data").path("token").asText();
  }
}
