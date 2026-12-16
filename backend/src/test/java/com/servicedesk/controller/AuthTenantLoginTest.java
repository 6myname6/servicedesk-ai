package com.servicedesk.controller;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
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
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.support.TenantTestSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 按企业编码登录的集成测试（需求变化 RC-010，接口文档 1.1）。
 *
 * <p>
 * 属于接口层测试，走真实拦截器、MySQL 与 Redis。覆盖四条关键口径：平台管理员用
 * {@code platform} 登录成功、企业编码不存在与密码错误统一 401（避免枚举企业编码）、
 * 租户停用 403、相同用户名在不同租户下互不影响。
 * </p>
 *
 * <p>
 * 除种子管理员外，租户与账号由用例动态创建，数据由 {@code @Transactional} 回滚；
 * Redis 中的有效登录指纹在 {@link #clearActiveLogins()} 中按用户精确删除。
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class AuthTenantLoginTest extends TenantTestSupport {

  /** 种子管理员的明文密码，与 V16 种子脚本注释一致。 */
  private static final String SEED_ADMIN_PASSWORD = "Sd123456";

  /** 租户内测试账号的明文密码。 */
  private static final String RAW_PASSWORD = "Passw0rd!";

  /** 有效登录指纹键前缀，与 ActiveLoginStore 保持一致。 */
  private static final String ACTIVE_LOGIN_PREFIX = "auth:active:";

  /** MockMvc 入口。 */
  @Autowired
  private MockMvc mockMvc;

  /** JSON 解析器，用于从登录响应中取 token 与用户字段。 */
  @Autowired
  private ObjectMapper objectMapper;

  /** 用户 Mapper，用于跨租户造同名账号。 */
  @Autowired
  private SysUserMapper sysUserMapper;

  /** 密码编码器，造数时生成 BCrypt 哈希。 */
  @Autowired
  private PasswordEncoder passwordEncoder;

  /** Redis 模板，仅用于清理有效登录指纹。 */
  @Autowired
  private StringRedisTemplate stringRedisTemplate;

  /** 本次用例登录成功的用户 ID，结束后清理有效登录指纹。 */
  private final Set<Long> loggedInUserIds = new HashSet<>();

  /**
   * 清理用例产生的有效登录指纹，避免残留键把真实账号顶下线。
   */
  @AfterEach
  void clearActiveLogins() {
    for (Long userId : loggedInUserIds) {
      stringRedisTemplate.delete(ACTIVE_LOGIN_PREFIX + userId);
    }
    loggedInUserIds.clear();
  }

  /**
   * 种子管理员按 {@code platform} 登录成功，响应回填平台租户身份。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("平台登录：种子管理员按 platform 编码登录成功")
  void shouldLoginPlatformAdmin() throws Exception {
    String body = mockMvc.perform(post("/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content(loginBody("platform", "admin", SEED_ADMIN_PASSWORD)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(200))
        .andExpect(jsonPath("$.data.token").isNotEmpty())
        .andExpect(jsonPath("$.data.user.username").value("admin"))
        .andExpect(jsonPath("$.data.user.role").value("PLATFORM_ADMIN"))
        .andExpect(jsonPath("$.data.user.tenantCode").value("platform"))
        .andReturn()
        .getResponse()
        .getContentAsString(StandardCharsets.UTF_8);

    long adminUserId = objectMapper.readTree(body).path("data").path("user").path("id").asLong();
    loggedInUserIds.add(adminUserId);
  }

  /**
   * 企业编码不存在时返回 401，且提示与账号密码错误完全一致，避免被用来枚举企业编码。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("企业编码不存在：401 且提示与账号密码错误一致")
  void shouldRejectUnknownTenantCode() throws Exception {
    mockMvc.perform(post("/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content(loginBody("no-such-tenant", "admin", SEED_ADMIN_PASSWORD)))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value(401))
        .andExpect(jsonPath("$.message").value("企业编码或账号密码错误"));
  }

  /**
   * 租户停用后即使账号密码正确也返回 403，提示联系平台管理员。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("租户停用：403 且提示联系平台管理员")
  void shouldRejectSuspendedTenant() throws Exception {
    Tenant suspended = insertExtraTenant("s", TenantResolver.STATUS_SUSPENDED);

    mockMvc.perform(post("/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content(loginBody(suspended.getCode(), "anyone", RAW_PASSWORD)))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value(403))
        .andExpect(jsonPath("$.message").value("企业已停用，请联系平台管理员"));
  }

  /**
   * 相同用户名分属两个租户时可以分别登录，且各自回填自己的租户身份。
   *
   * <p>
   * 这是「共享库 + 行级隔离」的核心验收点：唯一键是 {@code (tenant_id, username)}，
   * 同名账号互不影响；若登录仍按用户名全局查账号，后登录的租户会拿到别人的身份。
   * </p>
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("跨租户同名账号：分别登录并各自回填租户")
  void shouldLoginSameUsernameInDifferentTenants() throws Exception {
    Tenant first = insertExtraTenant("a", TenantResolver.STATUS_ACTIVE);
    Tenant second = insertExtraTenant("b", TenantResolver.STATUS_ACTIVE);
    String username = "dup_" + Long.toString(System.nanoTime(), 36);

    SysUser firstUser = new SysUser();
    firstUser.setUsername(username);
    firstUser.setPasswordHash(passwordEncoder.encode(RAW_PASSWORD));
    firstUser.setDisplayName("租户 A 的账号");
    firstUser.setRole("ADMIN");
    firstUser.setStatus(1);
    runAsTenant(first, () -> sysUserMapper.insert(firstUser));

    SysUser secondUser = new SysUser();
    secondUser.setUsername(username);
    secondUser.setPasswordHash(passwordEncoder.encode(RAW_PASSWORD));
    secondUser.setDisplayName("租户 B 的账号");
    secondUser.setRole("ADMIN");
    secondUser.setStatus(1);
    runAsTenant(second, () -> sysUserMapper.insert(secondUser));

    assertThat(firstUser.getId()).isNotEqualTo(secondUser.getId());

    mockMvc.perform(post("/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content(loginBody(first.getCode(), username, RAW_PASSWORD)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.user.tenantId").value(first.getId().intValue()))
        .andExpect(jsonPath("$.data.user.tenantCode").value(first.getCode()))
        .andExpect(jsonPath("$.data.user.displayName").value("租户 A 的账号"));

    mockMvc.perform(post("/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content(loginBody(second.getCode(), username, RAW_PASSWORD)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.user.tenantId").value(second.getId().intValue()))
        .andExpect(jsonPath("$.data.user.tenantCode").value(second.getCode()))
        .andExpect(jsonPath("$.data.user.displayName").value("租户 B 的账号"));

    loggedInUserIds.add(firstUser.getId());
    loggedInUserIds.add(secondUser.getId());
  }

  /**
   * 租户生命周期：停用后登录 403、旧 token 下一次请求 401，重新启用后登录恢复。
   *
   * <p>
   * 走完整平台接口而不是直接改库：状态变更必须同时失效状态缓存，
   * 否则旧 token 会在缓存过期前继续放行，这条用例正是守这个口径。
   * </p>
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("租户生命周期：停用后登录 403、旧 token 401，重新启用后恢复")
  void shouldSuspendAndReactivateTenant() throws Exception {
    Tenant tenant = insertExtraTenant("life", TenantResolver.STATUS_ACTIVE);
    SysUser admin = new SysUser();
    admin.setUsername("life_" + Long.toString(System.nanoTime(), 36));
    admin.setPasswordHash(passwordEncoder.encode(RAW_PASSWORD));
    admin.setDisplayName("生命周期管理员");
    admin.setRole("ADMIN");
    admin.setStatus(1);
    runAsTenant(tenant, () -> sysUserMapper.insert(admin));

    String tenantToken = loginAndGetToken(tenant.getCode(), admin.getUsername(), RAW_PASSWORD);
    String platformToken = loginAndGetToken("platform", "admin", SEED_ADMIN_PASSWORD);

    mockMvc.perform(patch("/platform/tenants/{id}/status", tenant.getId())
            .header("Authorization", "Bearer " + platformToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"SUSPENDED\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status").value("SUSPENDED"));

    mockMvc.perform(post("/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content(loginBody(tenant.getCode(), admin.getUsername(), RAW_PASSWORD)))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value(403));

    mockMvc.perform(get("/auth/me").header("Authorization", "Bearer " + tenantToken))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value(401));

    mockMvc.perform(patch("/platform/tenants/{id}/status", tenant.getId())
            .header("Authorization", "Bearer " + platformToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"ACTIVE\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status").value("ACTIVE"));

    mockMvc.perform(post("/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content(loginBody(tenant.getCode(), admin.getUsername(), RAW_PASSWORD)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.user.tenantId").value(tenant.getId()));
  }

  /**
   * 登录并返回 token，同时登记用户 ID 以便清理有效登录指纹。
   *
   * @param tenantCode 企业编码
   * @param username   登录名
   * @param password   明文密码
   * @return token
   * @throws Exception MockMvc 调用异常
   */
  private String loginAndGetToken(String tenantCode, String username, String password) throws Exception {
    String body = mockMvc.perform(post("/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content(loginBody(tenantCode, username, password)))
        .andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    loggedInUserIds.add(objectMapper.readTree(body).path("data").path("user").path("id").asLong());
    return objectMapper.readTree(body).path("data").path("token").asText();
  }

  /**
   * 拼接登录请求体，企业编码为必填项。
   *
   * @param tenantCode 企业编码
   * @param username   登录名
   * @param password   明文密码
   * @return JSON 字符串
   */
  private String loginBody(String tenantCode, String username, String password) {
    return "{\"tenantCode\":\"" + tenantCode + "\",\"username\":\"" + username
        + "\",\"password\":\"" + password + "\"}";
  }
}
