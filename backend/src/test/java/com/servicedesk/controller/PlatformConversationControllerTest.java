package com.servicedesk.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.Tenant;
import com.servicedesk.entity.enums.ConversationType;
import com.servicedesk.mapper.ConversationMapper;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TenantMapper;
import com.servicedesk.storage.FileStorageService;
import com.servicedesk.support.TenantTestSupport;

/**
 * 平台会话接口测试（F-08 / 接口文档 10.5）。
 *
 * <p>
 * 属于接口层测试，走真实拦截器、MySQL 与 Redis。覆盖四件事：平台发起会话后企业侧可见并可回复、
 * 重复发起幂等、平台与企业两侧的权限边界（互相 403）、停用租户后只读且发送 409。
 * </p>
 *
 * <p>
 * 数据依赖 {@code @Transactional} 回滚；Redis 中的有效登录指纹在 {@link #cleanup()} 中按 ID 清理。
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class PlatformConversationControllerTest extends TenantTestSupport {

    /** 种子平台管理员登录名，与 V16 种子脚本一致。 */
    private static final String PLATFORM_USERNAME = "admin";

    /** 种子平台管理员明文密码。 */
    private static final String PLATFORM_PASSWORD = "Sd123456";

    /** 种子平台管理员的租户编码。 */
    private static final String PLATFORM_CODE = "platform";

    /** 企业联系人明文密码，用例不校验强度但登录需要。 */
    private static final String CONTACT_PASSWORD = "Passw0rd!";

    /** 有效登录指纹键前缀，与 ActiveLoginStore 保持一致。 */
    private static final String ACTIVE_LOGIN_PREFIX = "auth:active:";

    /** MockMvc 入口。 */
    @Autowired
    private MockMvc mockMvc;

    /** JSON 解析器。 */
    @Autowired
    private ObjectMapper objectMapper;

    /** 用户 Mapper，写入企业联系人。 */
    @Autowired
    private SysUserMapper sysUserMapper;

    /** 会话 Mapper，构造非平台类型会话用于越权用例。 */
    @Autowired
    private ConversationMapper conversationMapper;

    /** 租户 Mapper，变更租户状态。 */
    @Autowired
    private TenantMapper tenantMapper;

    /** 密码编码器。 */
    @Autowired
    private PasswordEncoder passwordEncoder;

    /** Redis 模板，仅用于清理有效登录指纹。 */
    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    /** 存储服务，用于拼接合法的图片消息地址。 */
    @Autowired
    private FileStorageService fileStorageService;

    /** 平台管理员 token。 */
    private String platformToken;

    /** 企业联系人 token。 */
    private String contactToken;

    /** 本用例登录成功的用户 ID，结束后清理登录指纹。 */
    private final Set<Long> loggedInUserIds = new HashSet<>();

    /**
     * 准备企业联系人与两侧 token。
     *
     * @throws Exception MockMvc 调用异常
     */
    @BeforeEach
    void setUp() throws Exception {
        String contactUsername = "contact_" + Long.toString(System.nanoTime(), 36);
        sysUserMapper.insertTenantAdmin(testTenant().getId(), contactUsername,
                passwordEncoder.encode(CONTACT_PASSWORD), "企业联系人", "ADMIN", 1);
        platformToken = loginToken(PLATFORM_CODE, PLATFORM_USERNAME, PLATFORM_PASSWORD);
        contactToken = loginToken(testTenant().getCode(), contactUsername, CONTACT_PASSWORD);
    }

    /**
     * 清理登录指纹，避免自增 ID 复用时读到上一轮的有效登录。
     */
    @AfterEach
    void cleanup() {
        for (Long userId : loggedInUserIds) {
            stringRedisTemplate.delete(ACTIVE_LOGIN_PREFIX + userId);
        }
        loggedInUserIds.clear();
    }

    @Test
    @DisplayName("平台发起会话：幂等，企业侧可见可回复，平台侧可读回复")
    void shouldStartPlatformConversationAndExchangeMessages() throws Exception {
        long conversationId = startConversation();

        mockMvc.perform(post("/platform/conversations")
                .header("Authorization", "Bearer " + platformToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"tenantId\":" + testTenant().getId() + "}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.id").value(conversationId))
            .andExpect(jsonPath("$.data.type").value("PLATFORM"));

        mockMvc.perform(post("/platform/conversations/{id}/messages", conversationId)
                .header("Authorization", "Bearer " + platformToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"type\":\"TEXT\",\"content\":\"平台通知\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.content").value("平台通知"));

        mockMvc.perform(get("/conversations")
                .header("Authorization", "Bearer " + contactToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.records[?(@.id == " + conversationId + ")].type")
                .value("PLATFORM"))
            .andExpect(jsonPath("$.data.records[?(@.id == " + conversationId + ")].peerRole")
                .value("PLATFORM_ADMIN"));

        mockMvc.perform(get("/conversations/unread")
                .header("Authorization", "Bearer " + contactToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.conversationIds[0]").value(conversationId));

        mockMvc.perform(post("/conversations/{id}/messages", conversationId)
                .header("Authorization", "Bearer " + contactToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"type\":\"TEXT\",\"content\":\"企业回复\"}"))
            .andExpect(status().isOk());

        MvcResult messages = mockMvc.perform(
                get("/platform/conversations/{id}/messages", conversationId)
                    .header("Authorization", "Bearer " + platformToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.total").value(2))
            .andExpect(jsonPath("$.data.records[0].content").value("企业回复"))
            .andReturn();
        Number lastMessageId = JsonPath.read(
            messages.getResponse().getContentAsString(StandardCharsets.UTF_8),
            "$.data.records[0].id");

        mockMvc.perform(post("/platform/conversations/{id}/read", conversationId)
                .header("Authorization", "Bearer " + platformToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"lastMessageId\":" + lastMessageId + "}"))
            .andExpect(status().isOk());

        mockMvc.perform(get("/platform/conversations")
                .header("Authorization", "Bearer " + platformToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.records[0].id").value(conversationId))
            .andExpect(jsonPath("$.data.records[0].tenantId").value(testTenant().getId()))
            .andExpect(jsonPath("$.data.records[0].peerName").value("企业联系人"))
            .andExpect(jsonPath("$.data.records[0].lastMessage.content").value("企业回复"))
            .andExpect(jsonPath("$.data.records[0].readonly").value(false));
    }

    @Test
    @DisplayName("企业侧发起：企业联系人可主动联系平台，平台侧列表与企业侧可联系人同步可见")
    void shouldStartPlatformConversationFromTenantSide() throws Exception {
        MvcResult started = mockMvc.perform(post("/conversations/platform")
                .header("Authorization", "Bearer " + contactToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.type").value("PLATFORM"))
            .andExpect(jsonPath("$.data.peerRole").value("PLATFORM_ADMIN"))
            .andExpect(jsonPath("$.data.readonly").value(false))
            .andReturn();
        long conversationId = objectMapper.readTree(
                started.getResponse().getContentAsString(StandardCharsets.UTF_8))
            .path("data").path("id").asLong();

        mockMvc.perform(post("/conversations/platform")
                .header("Authorization", "Bearer " + contactToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.id").value(conversationId));

        mockMvc.perform(get("/platform/conversations")
                .header("Authorization", "Bearer " + platformToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.records[?(@.id == " + conversationId + ")].tenantId")
                .value(testTenant().getId().intValue()));

        mockMvc.perform(get("/conversations/contacts")
                .header("Authorization", "Bearer " + contactToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data[?(@.kind == 'PLATFORM')]").isNotEmpty())
            .andExpect(jsonPath("$.data[?(@.kind == 'PLATFORM')].conversationId")
                .value((int) conversationId));
    }

    @Test
    @DisplayName("企业侧发起：非企业联系人（第二个管理员）404")
    void shouldRejectNonContactAdminFromTenantSide() throws Exception {
        String otherUsername = "second_" + Long.toString(System.nanoTime(), 36);
        sysUserMapper.insertTenantAdmin(testTenant().getId(), otherUsername,
                passwordEncoder.encode(CONTACT_PASSWORD), "第二管理员", "ADMIN", 1);
        String otherToken = loginToken(testTenant().getCode(), otherUsername, CONTACT_PASSWORD);

        mockMvc.perform(post("/conversations/platform")
                .header("Authorization", "Bearer " + otherToken))
            .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("平台会话支持图片消息：平台侧发送后企业侧可读")
    void shouldSendImageInPlatformConversation() throws Exception {
        long conversationId = startConversation();
        String imageUrl = fileStorageService.publicUrlPrefix() + "tenants/1/message/demo.jpg";

        mockMvc.perform(post("/platform/conversations/{id}/messages", conversationId)
                .header("Authorization", "Bearer " + platformToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"type\":\"IMAGE\",\"imageUrl\":\"" + imageUrl + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.type").value("IMAGE"))
            .andExpect(jsonPath("$.data.imageUrl").value(imageUrl));

        mockMvc.perform(get("/conversations/{id}/messages", conversationId)
                .header("Authorization", "Bearer " + contactToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.records[0].imageUrl").value(imageUrl));
    }

    @Test
    @DisplayName("权限边界：租户角色调平台接口 403，平台管理员调租户会话接口 403")
    void shouldRejectCrossSideAccess() throws Exception {
        mockMvc.perform(get("/platform/conversations")
                .header("Authorization", "Bearer " + contactToken))
            .andExpect(status().isForbidden());

        mockMvc.perform(get("/conversations")
                .header("Authorization", "Bearer " + platformToken))
            .andExpect(status().isForbidden());

        mockMvc.perform(post("/platform/conversations")
                .header("Authorization", "Bearer " + contactToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"tenantId\":" + testTenant().getId() + "}"))
            .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("非平台类型的会话：平台管理员访问 404，与不存在不区分")
    void shouldRejectNonPlatformConversation() throws Exception {
        Conversation direct = new Conversation();
        direct.setType(ConversationType.DIRECT.name());
        direct.setConversationKey("D:1:2");
        direct.setParticipantAId(1L);
        direct.setParticipantBId(2L);
        conversationMapper.insert(direct);

        mockMvc.perform(get("/platform/conversations/{id}/messages", direct.getId())
                .header("Authorization", "Bearer " + platformToken))
            .andExpect(status().isNotFound());

        mockMvc.perform(get("/platform/conversations/{id}/messages", 99_999_999L)
                .header("Authorization", "Bearer " + platformToken))
            .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("停用租户：会话只读，平台侧发送 409")
    void shouldFreezeConversationWhenTenantSuspended() throws Exception {
        long conversationId = startConversation();

        tenantMapper.update(null, new LambdaUpdateWrapper<Tenant>()
            .eq(Tenant::getId, testTenant().getId())
            .set(Tenant::getStatus, "SUSPENDED"));

        mockMvc.perform(get("/platform/conversations")
                .header("Authorization", "Bearer " + platformToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.records[0].readonly").value(true));

        mockMvc.perform(post("/platform/conversations/{id}/messages", conversationId)
                .header("Authorization", "Bearer " + platformToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"type\":\"TEXT\",\"content\":\"停用后发送\"}"))
            .andExpect(status().isConflict());
    }

    /**
     * 发起与本用例企业租户的平台会话。
     *
     * @return 会话 ID
     * @throws Exception MockMvc 调用异常
     */
    private long startConversation() throws Exception {
        String body = mockMvc.perform(post("/platform/conversations")
                .header("Authorization", "Bearer " + platformToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"tenantId\":" + testTenant().getId() + "}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.tenantName").value(testTenant().getName()))
            .andExpect(jsonPath("$.data.tenantId").value(testTenant().getId()))
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long conversationId = objectMapper.readTree(body).path("data").path("id").asLong();
        assertThat(conversationId).isPositive();
        return conversationId;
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
    private String loginToken(String tenantCode, String username, String password)
            throws Exception {
        String body = mockMvc.perform(post("/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"tenantCode\":\"" + tenantCode + "\",\"username\":\"" + username
                        + "\",\"password\":\"" + password + "\"}"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        loggedInUserIds.add(objectMapper.readTree(body).path("data").path("user").path("id").asLong());
        return objectMapper.readTree(body).path("data").path("token").asText();
    }
}
