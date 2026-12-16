package com.servicedesk.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.Device;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Tenant;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.entity.kb.KbArticle;
import com.servicedesk.mapper.ConversationMapper;
import com.servicedesk.mapper.DeviceMapper;
import com.servicedesk.mapper.KbArticleMapper;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TicketMapper;
import com.servicedesk.security.ActiveLoginStore;
import com.servicedesk.security.JwtUtil;
import com.servicedesk.support.TenantTestSupport;

/**
 * 跨租户接口隔离：用租户 A 的登录态访问租户 B 的资源，全部返回 404。
 *
 * <p>
 * 属于接口层测试。越权与不存在必须同码同文案，否则等于对外暴露「这个 ID 真实存在」；
 * 本类覆盖工单详情、时间线、SLA、知识文章详情、会话消息与后台用户/设备修改七类接口。
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class TenantIsolationControllerTest extends TenantTestSupport {

    /** MockMvc 客户端。 */
    @Autowired
    private MockMvc mockMvc;

    /** JWT 工具，用于给用例账号签发租户 token。 */
    @Autowired
    private JwtUtil jwtUtil;

    /** 有效登录指纹存储，拦截器会校验，签完 token 必须登记。 */
    @Autowired
    private ActiveLoginStore activeLoginStore;

    /** Redis 模板，用例结束清理登录指纹。 */
    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    /** 账号 Mapper。 */
    @Autowired
    private SysUserMapper sysUserMapper;

    /** 工单 Mapper，造对方租户数据。 */
    @Autowired
    private TicketMapper ticketMapper;

    /** 知识文章 Mapper，造对方租户数据。 */
    @Autowired
    private KbArticleMapper kbArticleMapper;

    /** 会话 Mapper，造对方租户数据。 */
    @Autowired
    private ConversationMapper conversationMapper;

    /** 设备 Mapper，造对方租户数据。 */
    @Autowired
    private DeviceMapper deviceMapper;

    /** 本租户管理员，所有请求都以他的身份发起。 */
    private SysUser admin;

    /** 已登记指纹的用户 ID，用例结束清理。 */
    private final Set<Long> activeLoginUserIds = new HashSet<>();

    /** 对方租户的工单 ID。 */
    private Long otherTicketId;

    /** 对方租户的知识文章 ID。 */
    private Long otherArticleId;

    /** 对方租户的会话 ID。 */
    private Long otherConversationId;

    /** 对方租户的账号 ID。 */
    private Long otherUserId;

    /** 对方租户的设备 ID。 */
    private Long otherDeviceId;

    /**
     * 造本租户管理员与对方租户的一整套资源。
     */
    @BeforeEach
    void setUp() {
        admin = insertAdmin();
        Tenant other = insertExtraTenant("x", "ACTIVE");
        runAsTenant(other, this::seedOtherTenant);
    }

    /**
     * 清理有效登录指纹，避免残留键把真实账号顶下线。
     */
    @AfterEach
    void clearActiveLogins() {
        for (Long userId : activeLoginUserIds) {
            stringRedisTemplate.delete("auth:active:" + userId);
        }
        activeLoginUserIds.clear();
    }

    /**
     * 工单详情：跨租户按 404 处理。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("租户隔离：读取其他租户工单详情返回 404")
    void shouldReturn404ForOtherTenantTicket() throws Exception {
        mockMvc.perform(get("/tickets/{id}", otherTicketId).header("Authorization", bearerOf(admin)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    /**
     * 工单时间线：跨租户按 404 处理。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("租户隔离：读取其他租户工单时间线返回 404")
    void shouldReturn404ForOtherTenantTimeline() throws Exception {
        mockMvc.perform(get("/tickets/{id}/events", otherTicketId).header("Authorization", bearerOf(admin)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    /**
     * 工单 SLA：跨租户按 404 处理。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("租户隔离：读取其他租户工单 SLA 返回 404")
    void shouldReturn404ForOtherTenantSla() throws Exception {
        mockMvc.perform(get("/tickets/{id}/sla", otherTicketId).header("Authorization", bearerOf(admin)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    /**
     * 知识文章详情：跨租户按 404 处理。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("租户隔离：读取其他租户知识文章返回 404")
    void shouldReturn404ForOtherTenantKbArticle() throws Exception {
        mockMvc.perform(get("/kb/articles/{id}", otherArticleId).header("Authorization", bearerOf(admin)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    /**
     * 会话消息：跨租户按 404 处理。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("租户隔离：读取其他租户会话消息返回 404")
    void shouldReturn404ForOtherTenantConversationMessages() throws Exception {
        mockMvc.perform(get("/conversations/{id}/messages", otherConversationId)
                .param("page", "1").param("size", "20")
                .header("Authorization", bearerOf(admin)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    /**
     * 后台用户修改：跨租户按 404 处理。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("租户隔离：修改其他租户账号返回 404")
    void shouldReturn404ForOtherTenantUserUpdate() throws Exception {
        mockMvc.perform(put("/admin/users/{id}", otherUserId)
                .header("Authorization", bearerOf(admin))
                .contentType("application/json")
                .content("{\"displayName\":\"越权修改\",\"role\":\"REPORTER\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    /**
     * 后台设备修改：跨租户按 404 处理。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("租户隔离：修改其他租户设备返回 404")
    void shouldReturn404ForOtherTenantDeviceUpdate() throws Exception {
        mockMvc.perform(put("/admin/devices/{id}", otherDeviceId)
                .header("Authorization", bearerOf(admin))
                .contentType("application/json")
                .content("{\"customerId\":1,\"serialNo\":\"X-OVERWRITE-001\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    /**
     * 在对方租户上下文下造工单、文章、会话、账号与设备。
     */
    private void seedOtherTenant() {
        Ticket ticket = new Ticket();
        ticket.setTicketNo("TK20991230" + String.format("%06d", System.nanoTime() % 1_000_000));
        ticket.setTitle("租户B工单");
        ticket.setDescription("仅用于跨租户接口隔离");
        ticket.setCustomerId(1L);
        ticket.setReporterId(900001L);
        ticketMapper.insert(ticket);
        otherTicketId = ticket.getId();

        KbArticle article = new KbArticle();
        article.setTitle("租户B知识文章");
        article.setContent("租户B正文");
        kbArticleMapper.insert(article);
        otherArticleId = article.getId();

        Conversation conversation = new Conversation();
        conversation.setType("DIRECT");
        conversation.setConversationKey("X-D-" + System.nanoTime());
        conversation.setParticipantAId(900001L);
        conversation.setParticipantBId(900002L);
        conversationMapper.insert(conversation);
        otherConversationId = conversation.getId();

        SysUser user = new SysUser();
        user.setUsername("x_b_" + Long.toString(System.nanoTime(), 36));
        user.setPasswordHash("$2a$10$test");
        user.setDisplayName("租户B账号");
        user.setRole(Role.REPORTER.name());
        user.setStatus(1);
        sysUserMapper.insert(user);
        otherUserId = user.getId();

        Device device = new Device();
        device.setCustomerId(1L);
        device.setSerialNo("X-DEV-" + System.nanoTime());
        deviceMapper.insert(device);
        otherDeviceId = device.getId();
    }

    /**
     * 在本租户下插入一个管理员账号。
     *
     * @return 已落库的账号
     */
    private SysUser insertAdmin() {
        SysUser user = new SysUser();
        user.setUsername("x_admin_" + System.nanoTime());
        user.setPasswordHash("$2a$10$test");
        user.setDisplayName("隔离用例管理员");
        user.setRole(Role.ADMIN.name());
        user.setStatus(1);
        sysUserMapper.insert(user);
        return user;
    }

    /**
     * 为本租户管理员签发并登记有效登录态。
     *
     * @param user 账号
     * @return 形如 {@code Bearer xxx} 的请求头
     */
    private String bearerOf(SysUser user) {
        LoginUser loginUser = new LoginUser(user.getId(), user.getUsername(), user.getDisplayName(),
                user.getRole(), user.getTeamId());
        String token = jwtUtil.generate(loginUser, testTenant().getId(), testTenant().getType(),
                testTenant().getCode());
        activeLoginStore.bind(loginUser.id(), token);
        activeLoginUserIds.add(loginUser.id());
        return "Bearer " + token;
    }
}
