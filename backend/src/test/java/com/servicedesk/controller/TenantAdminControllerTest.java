package com.servicedesk.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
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
import com.servicedesk.common.tenant.TenantResolver;
import com.servicedesk.support.TenantTestSupport;

/**
 * 平台侧租户管理接口测试（T043）。
 *
 * <p>
 * 属于接口层测试，走真实拦截器、MySQL 与 Redis。覆盖开通（含首个管理员）、
 * 编码重复与保留编码 409、详情 404、平台记录停用 403、列表只返回租户记录、状态幂等。
 * </p>
 *
 * <p>
 * 数据由 {@code @Transactional} 回滚；Redis 中的有效登录指纹与租户状态缓存
 * 在 {@link #cleanup()} 中按 ID 精确清理，避免自增 ID 复用时读到上一轮缓存。
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class TenantAdminControllerTest extends TenantTestSupport {

    /** 种子管理员明文密码，与 V16 种子脚本注释一致。 */
    private static final String SEED_ADMIN_PASSWORD = "Sd123456";

    /** 新建租户管理员的明文密码。 */
    private static final String ADMIN_PASSWORD = "Passw0rd!";

    /** 有效登录指纹键前缀，与 ActiveLoginStore 保持一致。 */
    private static final String ACTIVE_LOGIN_PREFIX = "auth:active:";

    /** MockMvc 入口。 */
    @Autowired
    private MockMvc mockMvc;

    /** JSON 解析器。 */
    @Autowired
    private ObjectMapper objectMapper;

    /** Redis 模板，用于清理登录指纹。 */
    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    /** 租户解析器，用于清理状态缓存与定位平台记录。 */
    @Autowired
    private TenantResolver tenantResolver;

    /** 平台管理员 token。 */
    private String platformToken;

    /** 本用例开通的租户 ID，结束后失效状态缓存。 */
    private final Set<Long> createdTenantIds = new HashSet<>();

    /** 本用例登录成功的用户 ID，结束后清理登录指纹。 */
    private final Set<Long> loggedInUserIds = new HashSet<>();

    /**
     * 以种子管理员身份登录，拿到平台 token。
     *
     * @throws Exception MockMvc 调用异常
     */
    @BeforeEach
    void loginPlatformAdmin() throws Exception {
        platformToken = loginToken("platform", "admin", SEED_ADMIN_PASSWORD);
    }

    /**
     * 清理登录指纹与租户状态缓存。
     */
    @AfterEach
    void cleanup() {
        for (Long userId : loggedInUserIds) {
            stringRedisTemplate.delete(ACTIVE_LOGIN_PREFIX + userId);
        }
        loggedInUserIds.clear();
        for (Long tenantId : createdTenantIds) {
            tenantResolver.evictStatus(tenantId);
        }
        createdTenantIds.clear();
    }

    /**
     * 开通租户成功，并且首个管理员能按新企业编码登录。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("开通租户：返回租户信息且首个管理员可登录")
    void shouldCreateTenantAndFirstAdmin() throws Exception {
        String code = uniqueCode();

        String body = mockMvc.perform(post("/platform/tenants")
                .header("Authorization", "Bearer " + platformToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content(createBody(code, "Acme 售后", "acmeadmin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.code").value(code))
                .andExpect(jsonPath("$.data.name").value("Acme 售后"))
                .andExpect(jsonPath("$.data.type").value("TENANT"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andExpect(jsonPath("$.data.userCount").value(1))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long tenantId = objectMapper.readTree(body).path("data").path("id").asLong();
        createdTenantIds.add(tenantId);

        mockMvc.perform(post("/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(loginBody(code, "acmeadmin", ADMIN_PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.tenantId").value(tenantId))
                .andExpect(jsonPath("$.data.user.tenantCode").value(code))
                .andExpect(jsonPath("$.data.user.role").value("ADMIN"));
    }

    /**
     * 企业编码重复与平台保留编码都返回 409。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("开通租户：重复编码与平台保留编码返回 409")
    void shouldRejectDuplicateAndReservedCode() throws Exception {
        String code = uniqueCode();
        createTenant(code);

        mockMvc.perform(post("/platform/tenants")
                .header("Authorization", "Bearer " + platformToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content(createBody(code, "重复企业", "dupadmin")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409));

        mockMvc.perform(post("/platform/tenants")
                .header("Authorization", "Bearer " + platformToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content(createBody("platform", "平台保留", "platformadmin")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409));
    }

    /**
     * 详情：不存在与平台记录统一 404；新建租户可查到且账号数为 1。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("租户详情：不存在与平台记录返回 404，租户记录返回账号数")
    void shouldReturn404ForUnknownOrPlatformTenant() throws Exception {
        long tenantId = createTenant(uniqueCode());
        long platformId = tenantResolver.findByCode("platform").getId();

        mockMvc.perform(get("/platform/tenants/{id}", tenantId)
                .header("Authorization", "Bearer " + platformToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userCount").value(1));

        mockMvc.perform(get("/platform/tenants/{id}", 999_999L)
                .header("Authorization", "Bearer " + platformToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));

        mockMvc.perform(get("/platform/tenants/{id}", platformId)
                .header("Authorization", "Bearer " + platformToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    /**
     * 停用平台记录返回 403，不改变任何状态。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("变更状态：操作平台记录返回 403")
    void shouldRejectPlatformRecordStatusChange() throws Exception {
        long platformId = tenantResolver.findByCode("platform").getId();

        mockMvc.perform(patch("/platform/tenants/{id}/status", platformId)
                .header("Authorization", "Bearer " + platformToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"SUSPENDED\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
    }

    /**
     * 列表只返回租户记录；停用后列表按状态可查，重复停用幂等返回 200。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("租户列表：只返回 TENANT 记录，停用幂等且可按状态过滤")
    void shouldListOnlyTenantRecordsAndSuspendIdempotently() throws Exception {
        String code = uniqueCode();
        long tenantId = createTenant(code);

        mockMvc.perform(get("/platform/tenants")
                .param("keyword", code)
                .header("Authorization", "Bearer " + platformToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.records[0].type").value("TENANT"))
                .andExpect(jsonPath("$.data.records[0].code").value(code));

        mockMvc.perform(patch("/platform/tenants/{id}/status", tenantId)
                .header("Authorization", "Bearer " + platformToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"SUSPENDED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUSPENDED"));

        mockMvc.perform(patch("/platform/tenants/{id}/status", tenantId)
                .header("Authorization", "Bearer " + platformToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"SUSPENDED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUSPENDED"));

        mockMvc.perform(get("/platform/tenants")
                .param("status", "SUSPENDED")
                .param("keyword", code)
                .header("Authorization", "Bearer " + platformToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.records[0].status").value("SUSPENDED"));
    }

    /**
     * 不传企业编码时由服务端生成，且生成结果可直接用于管理员登录。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("开通租户：未传企业编码时由服务端生成且管理员可登录")
    void shouldCreateTenantWithGeneratedCode() throws Exception {
        String username = "gen_" + Long.toString(System.nanoTime(), 36);

        String body = mockMvc.perform(post("/platform/tenants")
                .header("Authorization", "Bearer " + platformToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"自动编码企业\","
                        + "\"adminUsername\":\"" + username + "\","
                        + "\"adminPassword\":\"" + ADMIN_PASSWORD + "\","
                        + "\"adminDisplayName\":\"自动编码管理员\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.code").isNotEmpty())
                .andExpect(jsonPath("$.data.name").value("自动编码企业"))
                .andExpect(jsonPath("$.data.userCount").value(1))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        String code = objectMapper.readTree(body).path("data").path("code").asText();
        assertThat(code).matches("^[a-z0-9-]{3,32}$");
        long tenantId = objectMapper.readTree(body).path("data").path("id").asLong();
        createdTenantIds.add(tenantId);

        mockMvc.perform(post("/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(loginBody(code, username, ADMIN_PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.tenantId").value(tenantId))
                .andExpect(jsonPath("$.data.user.tenantCode").value(code));
    }

    /**
     * 开通一个租户并登记 ID，供多步用例复用。
     *
     * @param code 企业编码
     * @return 新租户 ID
     * @throws Exception MockMvc 调用异常
     */
    private long createTenant(String code) throws Exception {
        String body = mockMvc.perform(post("/platform/tenants")
                .header("Authorization", "Bearer " + platformToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content(createBody(code, "测试企业-" + code, "admin" + Long.toString(System.nanoTime(), 36))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long tenantId = objectMapper.readTree(body).path("data").path("id").asLong();
        createdTenantIds.add(tenantId);
        return tenantId;
    }

    /**
     * 登录并返回 token，同时登记用户 ID 以便清理登录指纹。
     *
     * @param tenantCode 企业编码
     * @param username   登录名
     * @param password   明文密码
     * @return token
     * @throws Exception MockMvc 调用异常
     */
    private String loginToken(String tenantCode, String username, String password) throws Exception {
        String body = mockMvc.perform(post("/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(loginBody(tenantCode, username, password)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        loggedInUserIds.add(objectMapper.readTree(body).path("data").path("user").path("id").asLong());
        return objectMapper.readTree(body).path("data").path("token").asText();
    }

    /**
     * 生成合法且不重复的企业编码：小写字母开头，只含小写字母与数字。
     *
     * @return 企业编码
     */
    private String uniqueCode() {
        return "t" + Long.toString(System.nanoTime(), 36);
    }

    /**
     * 拼接开通租户请求体。
     *
     * @param code          企业编码
     * @param name          企业名称
     * @param adminUsername 管理员登录名
     * @return JSON 字符串
     */
    private String createBody(String code, String name, String adminUsername) {
        return "{\"code\":\"" + code + "\",\"name\":\"" + name + "\""
                + ",\"adminUsername\":\"" + adminUsername + "\""
                + ",\"adminPassword\":\"" + ADMIN_PASSWORD + "\""
                + ",\"adminDisplayName\":\"租户管理员\"}";
    }

    /**
     * 拼接登录请求体。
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
