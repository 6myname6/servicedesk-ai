package com.servicedesk.controller;

import com.servicedesk.support.TenantTestSupport;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.entity.kb.KbArticle;
import com.servicedesk.mapper.KbArticleMapper;
import com.servicedesk.mapper.SysUserMapper;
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
import org.springframework.transaction.annotation.Transactional;

import java.util.Set;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 知识文章管理接口的集成测试（K-01）。
 *
 * <p>
 * 属于接口层测试，启动完整上下文并走真实拦截器与 MySQL；数据由用例自建，
 * 依靠 {@code @Transactional} 回滚。每个用例开始前清空文章表，避免开发库现有
 * 数据影响列表断言（事务内删除，回滚后恢复）。
 * </p>
 *
 * <p>
 * 重点覆盖四类风险：越权（工程师 403、未登录 401）、状态回落（正文/分类变化才回
 * PENDING）、可空字段清空（分类能真正写成 null）、以及列表不返回正文。
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class KbArticleControllerTest extends TenantTestSupport {

    /** 测试用明文密码，用例不校验密码，只需满足 BCrypt 存储约定。 */
    private static final String RAW_PASSWORD = "Passw0rd!";

    /** MockMvc 入口。 */
    @Autowired
    private MockMvc mockMvc;

    /** JSON 解析与构造工具。 */
    @Autowired
    private ObjectMapper objectMapper;

    /** 用于直接签发指定角色的 token，绕开登录流程。 */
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

    /** 用户 Mapper，用于造账号数据。 */
    @Autowired
    private SysUserMapper sysUserMapper;

    /** 文章 Mapper，用于造数与断言落库结果。 */
    @Autowired
    private KbArticleMapper kbArticleMapper;

    /** 密码编码器，保证造出的账号密码列符合 BCrypt 存储约定。 */
    @Autowired
    private PasswordEncoder passwordEncoder;

    /** 本次用例新建的管理员账号。 */
    private SysUser admin;

    /** 本次用例新建的主管账号，接口允许其管理文章。 */
    private SysUser supervisor;

    /** 本次用例新建的工程师账号，用于验证越权。 */
    private SysUser engineer;

    /**
     * 每个用例前清空文章表并准备三种角色账号。
     */
    @BeforeEach
    void setUp() {
        kbArticleMapper.delete(Wrappers.<KbArticle>lambdaQuery().isNotNull(KbArticle::getId));
        admin = insertUser(Role.ADMIN, "管理员");
        supervisor = insertUser(Role.SUPERVISOR, "王主管");
        engineer = insertUser(Role.ENGINEER, "李工");
    }

    /**
     * 未登录访问列表返回 401。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("列表：未登录返回 401")
    void shouldRejectListWithoutToken() throws Exception {
        mockMvc.perform(get("/kb/articles"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
    }

    /**
     * 工程师访问列表返回 403，文章管理只对主管与管理员开放。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("列表：工程师返回 403")
    void shouldRejectListByEngineer() throws Exception {
        mockMvc.perform(get("/kb/articles")
                .header("Authorization", bearerOf(engineer.getId(), Role.ENGINEER)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
    }

    /**
     * 状态筛选不区分大小写，且列表项不返回正文。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("列表：小写状态可命中且不返回正文")
    void shouldFilterByStatusAndHideContent() throws Exception {
        insertArticle("空压机异响排查手册", "设备手册", "## 常见原因", "READY", 1, null);
        insertArticle("待索引的手册", null, "## 草稿", "PENDING", 1, null);

        mockMvc.perform(get("/kb/articles").param("status", "ready")
                .header("Authorization", bearerOf(supervisor.getId(), Role.SUPERVISOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.records[0].title").value("空压机异响排查手册"))
                .andExpect(jsonPath("$.data.records[0].content").doesNotExist());
    }

    /**
     * 每页条数超过 100 被参数校验拦下，返回 400。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("列表：size 超过 100 返回 400")
    void shouldRejectOversizedPage() throws Exception {
        mockMvc.perform(get("/kb/articles").param("size", "101")
                .header("Authorization", bearerOf(admin.getId(), Role.ADMIN)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    /**
     * 新增成功：状态 PENDING、分块数 0、版本 1，且创建时间已被数据库填充。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("新增：返回 PENDING 且时间戳非空")
    void shouldCreateArticleAsPending() throws Exception {
        mockMvc.perform(post("/kb/articles")
                .contentType(MediaType.APPLICATION_JSON)
                .content(saveBody("空压机异响排查手册", "设备手册", "## 常见原因", "厂商手册 V2"))
                .header("Authorization", bearerOf(admin.getId(), Role.ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").isNumber())
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.chunkCount").value(0))
                .andExpect(jsonPath("$.data.version").value(1))
                .andExpect(jsonPath("$.data.createdAt").isNotEmpty())
                .andExpect(jsonPath("$.data.updatedAt").isNotEmpty());

        KbArticle saved = findByTitle("空压机异响排查手册");
        assertThat(saved).isNotNull();
        assertThat(saved.getStatus()).isEqualTo("PENDING");
    }

    /**
     * 标题为纯空白时被 {@code @NotBlank} 拦下，返回 400。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("新增：标题纯空白返回 400")
    void shouldRejectBlankTitle() throws Exception {
        mockMvc.perform(post("/kb/articles")
                .contentType(MediaType.APPLICATION_JSON)
                .content(saveBody("   ", null, "正文", null))
                .header("Authorization", bearerOf(admin.getId(), Role.ADMIN)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    /**
     * 分类超过 32 个字符返回 400。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("新增：分类超过 32 字符返回 400")
    void shouldRejectTooLongCategory() throws Exception {
        mockMvc.perform(post("/kb/articles")
                .contentType(MediaType.APPLICATION_JSON)
                .content(saveBody("手册", "分类".repeat(17), "正文", null))
                .header("Authorization", bearerOf(admin.getId(), Role.ADMIN)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    /**
     * 详情返回正文，与列表接口形成对照。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("详情：返回正文")
    void shouldReturnDetailWithContent() throws Exception {
        KbArticle article = insertArticle("空压机异响排查手册", "设备手册", "## 常见原因", "READY", 1, null);

        mockMvc.perform(get("/kb/articles/{id}", article.getId())
                .header("Authorization", bearerOf(admin.getId(), Role.ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(article.getId()))
                .andExpect(jsonPath("$.data.content").value("## 常见原因"));
    }

    /**
     * 详情查询不存在的文章返回 404。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("详情：文章不存在返回 404")
    void shouldReturn404WhenDetailMissingArticle() throws Exception {
        mockMvc.perform(get("/kb/articles/{id}", 999_999_999L)
                .header("Authorization", bearerOf(admin.getId(), Role.ADMIN)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value("知识文章不存在"));
    }

    /**
     * 正文变化：状态回到 PENDING、版本加一、失败原因清空。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("修改：正文变化回到 PENDING 且版本加一")
    void shouldResetStatusWhenContentChanged() throws Exception {
        KbArticle article = insertArticle("空压机手册", "设备手册", "## 旧正文", "FAILED", 2, "PDF 已加密");

        mockMvc.perform(put("/kb/articles/{id}", article.getId())
                .contentType(MediaType.APPLICATION_JSON)
                .content(saveBody("空压机手册", "设备手册", "## 新正文", null))
                .header("Authorization", bearerOf(admin.getId(), Role.ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.version").value(3));

        KbArticle saved = kbArticleMapper.selectById(article.getId());
        assertThat(saved.getStatus()).isEqualTo("PENDING");
        assertThat(saved.getVersion()).isEqualTo(3);
        assertThat(saved.getErrorMessage()).isNull();
    }

    /**
     * 分类变化同样触发重新索引。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("修改：分类变化回到 PENDING")
    void shouldResetStatusWhenCategoryChanged() throws Exception {
        KbArticle article = insertArticle("空压机手册", "设备手册", "## 正文", "READY", 1, null);

        mockMvc.perform(put("/kb/articles/{id}", article.getId())
                .contentType(MediaType.APPLICATION_JSON)
                .content(saveBody("空压机手册", "历史工单", "## 正文", null))
                .header("Authorization", bearerOf(admin.getId(), Role.ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.version").value(2));
    }

    /**
     * 仅改标题与来源：状态与版本保持不变，不触发重新索引。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("修改：仅改标题不回 PENDING")
    void shouldKeepStatusWhenOnlyTitleChanged() throws Exception {
        KbArticle article = insertArticle("空压机手册", "设备手册", "## 正文", "READY", 3, null);

        mockMvc.perform(put("/kb/articles/{id}", article.getId())
                .contentType(MediaType.APPLICATION_JSON)
                .content(saveBody("空压机手册（V2）", "设备手册", "## 正文", "厂商手册 V3"))
                .header("Authorization", bearerOf(admin.getId(), Role.ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("空压机手册（V2）"))
                .andExpect(jsonPath("$.data.status").value("READY"))
                .andExpect(jsonPath("$.data.version").value(3));
    }

    /**
     * 分类允许被清空，验证更新使用显式 set 而不是跳过 null 的 updateById。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("修改：分类可以清空")
    void shouldClearCategory() throws Exception {
        KbArticle article = insertArticle("空压机手册", "设备手册", "## 正文", "READY", 1, null);

        mockMvc.perform(put("/kb/articles/{id}", article.getId())
                .contentType(MediaType.APPLICATION_JSON)
                .content(saveBody("空压机手册", null, "## 正文", null))
                .header("Authorization", bearerOf(admin.getId(), Role.ADMIN)))
                .andExpect(status().isOk());

        assertThat(kbArticleMapper.selectById(article.getId()).getCategory()).isNull();
    }

    /**
     * 修改不存在的文章返回 404。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("修改：文章不存在返回 404")
    void shouldReturn404WhenUpdateMissingArticle() throws Exception {
        mockMvc.perform(put("/kb/articles/{id}", 999_999_999L)
                .contentType(MediaType.APPLICATION_JSON)
                .content(saveBody("任意文章", null, "正文", null))
                .header("Authorization", bearerOf(admin.getId(), Role.ADMIN)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    /**
     * 删除成功：返回 200，库中不再存在该记录。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("删除：成功删除")
    void shouldDeleteArticle() throws Exception {
        KbArticle article = insertArticle("空压机手册", "设备手册", "## 正文", "READY", 1, null);

        mockMvc.perform(delete("/kb/articles/{id}", article.getId())
                .header("Authorization", bearerOf(admin.getId(), Role.ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        assertThat(kbArticleMapper.selectById(article.getId())).isNull();
    }

    /**
     * 删除不存在的文章返回 404。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("删除：文章不存在返回 404")
    void shouldReturn404WhenDeleteMissingArticle() throws Exception {
        mockMvc.perform(delete("/kb/articles/{id}", 999_999_999L)
                .header("Authorization", bearerOf(admin.getId(), Role.ADMIN)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    /**
     * 工程师删除文章返回 403，文章不被改动。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("删除：工程师返回 403")
    void shouldRejectDeleteByEngineer() throws Exception {
        KbArticle article = insertArticle("空压机手册", "设备手册", "## 正文", "READY", 1, null);

        mockMvc.perform(delete("/kb/articles/{id}", article.getId())
                .header("Authorization", bearerOf(engineer.getId(), Role.ENGINEER)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));

        assertThat(kbArticleMapper.selectById(article.getId())).isNotNull();
    }

    /**
     * 构造新增/修改请求体。
     *
     * @param title    标题
     * @param category 分类，可为 null
     * @param content  正文
     * @param source   来源，可为 null
     * @return JSON 字符串
     * @throws Exception JSON 序列化异常
     */
    private String saveBody(String title, String category, String content, String source)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", title);
        body.put("category", category);
        body.put("content", content);
        body.put("source", source);
        return objectMapper.writeValueAsString(body);
    }

    /**
     * 为指定用户与角色签发鉴权请求头。
     *
     * @param userId 用户 ID
     * @param role   角色
     * @return 形如 {@code Bearer xxx} 的请求头取值
     */
    private String bearerOf(Long userId, Role role) {
        LoginUser user = new LoginUser(userId, "ut_operator", "操作员", role.name(), null);
        String token = jwtUtil.generate(user, testTenant().getId(), testTenant().getType(), testTenant().getCode());
        activeLoginStore.bind(user.id(), token);
        activeLoginUserIds.add(user.id());
        return "Bearer " + token;
    }

    /**
     * 直接插入一条账号，绕过接口，用于造数。
     *
     * @param role 角色
     * @param name 显示名
     * @return 插入后的账号实体（含自增 ID）
     */
    private SysUser insertUser(Role role, String name) {
        SysUser user = new SysUser();
        user.setUsername("ut_kb_" + System.nanoTime());
        user.setPasswordHash(passwordEncoder.encode(RAW_PASSWORD));
        user.setDisplayName(name);
        user.setRole(role.name());
        user.setStatus(1);
        sysUserMapper.insert(user);
        return user;
    }

    /**
     * 直接插入一篇文章，绕过接口，用于造数。
     *
     * @param title        标题
     * @param category     分类，可为 null
     * @param content      正文
     * @param status       索引状态
     * @param version      内容版本
     * @param errorMessage 失败原因，可为 null
     * @return 插入后的文章实体（含自增 ID）
     */
    private KbArticle insertArticle(String title, String category, String content, String status,
            int version, String errorMessage) {
        KbArticle article = new KbArticle();
        article.setTitle(title);
        article.setCategory(category);
        article.setContent(content);
        article.setStatus(status);
        article.setChunkCount(18);
        article.setVersion(version);
        article.setErrorMessage(errorMessage);
        kbArticleMapper.insert(article);
        return article;
    }

    /**
     * 按标题查询文章，用于断言落库结果。
     *
     * @param title 标题
     * @return 文章实体，不存在时为 null
     */
    private KbArticle findByTitle(String title) {
        return kbArticleMapper.selectOne(Wrappers.<KbArticle>lambdaQuery()
                .eq(KbArticle::getTitle, title));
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
