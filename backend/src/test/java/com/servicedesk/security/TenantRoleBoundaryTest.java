package com.servicedesk.security;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.support.TenantTestSupport;

/**
 * 平台与租户的接口边界测试（T044）。
 *
 * <p>
 * 属于安全层测试：平台管理员只能走 {@code /platform/**}，租户内任何角色都不能访问
 * 平台接口。两组边界都必须在拦截器层直接 403，不能依赖业务层「查不到就 404」兜底，
 * 否则平台 token 可以借业务接口探测租户数据。
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class TenantRoleBoundaryTest extends TenantTestSupport {

    /** 种子管理员明文密码，与 V16 种子脚本注释一致。 */
    private static final String SEED_ADMIN_PASSWORD = "Sd123456";

    /** 有效登录指纹键前缀。 */
    private static final String ACTIVE_LOGIN_PREFIX = "auth:active:";

    /** MockMvc 入口。 */
    @Autowired
    private MockMvc mockMvc;

    /** JSON 解析器。 */
    @Autowired
    private ObjectMapper objectMapper;

    /** 账号 Mapper，造租户内管理员。 */
    @Autowired
    private SysUserMapper sysUserMapper;

    /** JWT 工具。 */
    @Autowired
    private JwtUtil jwtUtil;

    /** 有效登录指纹存储。 */
    @Autowired
    private ActiveLoginStore activeLoginStore;

    /** Redis 模板。 */
    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    /** 平台管理员 token。 */
    private String platformToken;

    /** 租户管理员 token。 */
    private String tenantAdminToken;

    /** 本用例登录成功的用户 ID，结束后清理登录指纹。 */
    private final Set<Long> loggedInUserIds = new HashSet<>();

    /**
     * 准备平台管理员与租户管理员两套登录态。
     *
     * @throws Exception MockMvc 调用异常
     */
    @BeforeEach
    void setUp() throws Exception {
        platformToken = loginPlatformAdmin();
        tenantAdminToken = loginTenantAdmin();
    }

    /**
     * 清理有效登录指纹。
     */
    @AfterEach
    void cleanup() {
        for (Long userId : loggedInUserIds) {
            stringRedisTemplate.delete(ACTIVE_LOGIN_PREFIX + userId);
        }
        loggedInUserIds.clear();
    }

    /**
     * 平台管理员访问租户业务接口返回 403。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("角色边界：平台 token 调用租户业务接口返回 403")
    void shouldRejectPlatformTokenOnTenantApi() throws Exception {
        mockMvc.perform(get("/tickets").header("Authorization", "Bearer " + platformToken))
                .andExpect(status().isForbidden());
    }

    /**
     * 平台管理员访问平台接口正常。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("角色边界：平台 token 可访问平台接口")
    void shouldAllowPlatformTokenOnPlatformApi() throws Exception {
        mockMvc.perform(get("/platform/tenants").header("Authorization", "Bearer " + platformToken))
                .andExpect(status().isOk());
    }

    /**
     * 租户管理员访问平台接口返回 403。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("角色边界：租户管理员调用平台接口返回 403")
    void shouldRejectTenantAdminOnPlatformApi() throws Exception {
        mockMvc.perform(get("/platform/tenants").header("Authorization", "Bearer " + tenantAdminToken))
                .andExpect(status().isForbidden());
    }

    /**
     * 租户管理员访问租户业务接口正常。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("角色边界：租户管理员可访问租户业务接口")
    void shouldAllowTenantAdminOnTenantApi() throws Exception {
        mockMvc.perform(get("/tickets").header("Authorization", "Bearer " + tenantAdminToken))
                .andExpect(status().isOk());
    }

    /**
     * 用种子管理员登录，返回平台 token。
     *
     * @return 平台 token
     * @throws Exception MockMvc 调用异常
     */
    private String loginPlatformAdmin() throws Exception {
        String body = mockMvc.perform(post("/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"tenantCode\":\"platform\",\"username\":\"admin\",\"password\":\""
                        + SEED_ADMIN_PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        loggedInUserIds.add(objectMapper.readTree(body).path("data").path("user").path("id").asLong());
        return objectMapper.readTree(body).path("data").path("token").asText();
    }

    /**
     * 在测试租户内造一个管理员并直接签发 token。
     *
     * @return 租户管理员 token
     */
    private String loginTenantAdmin() {
        SysUser user = new SysUser();
        user.setUsername("role_" + Long.toString(System.nanoTime(), 36));
        user.setPasswordHash("$2a$10$test");
        user.setDisplayName("角色边界管理员");
        user.setRole(Role.ADMIN.name());
        user.setStatus(1);
        sysUserMapper.insert(user);

        LoginUser loginUser = new LoginUser(user.getId(), user.getUsername(), user.getDisplayName(),
                user.getRole(), user.getTeamId());
        String token = jwtUtil.generate(loginUser, testTenant().getId(), testTenant().getType(),
                testTenant().getCode());
        activeLoginStore.bind(loginUser.id(), token);
        loggedInUserIds.add(loginUser.id());
        return token;
    }
}
