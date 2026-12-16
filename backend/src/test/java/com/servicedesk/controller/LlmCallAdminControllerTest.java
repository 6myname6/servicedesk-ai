package com.servicedesk.controller;

import com.servicedesk.support.TenantTestSupport;

import java.util.Set;
import java.util.HashSet;
import java.time.LocalDateTime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.entity.LlmCall;
import com.servicedesk.entity.enums.AiScene;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.mapper.LlmCallMapper;
import com.servicedesk.security.ActiveLoginStore;
import com.servicedesk.security.JwtUtil;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 模型调用记录接口的集成测试（接口 9.14）。
 *
 * <p>
 * 属于接口层测试，启动完整上下文并走真实拦截器与 MySQL；数据由用例自建，
 * 依靠 {@code @Transactional} 回滚，不污染开发库。
 * </p>
 *
 * <p>
 * 重点覆盖四类风险：越权（非管理员 403、未登录 401）、时间兜底（不传时间只看近 7 天）、
 * 条件校验（场景/状态非法、时间区间颠倒一律 400），以及出参不泄露成本字段。
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class LlmCallAdminControllerTest extends TenantTestSupport {

  /** MockMvc 入口。 */
  @Autowired
  private MockMvc mockMvc;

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

  /** 计量表 Mapper，用于造数与断言。 */
  @Autowired
  private LlmCallMapper llmCallMapper;

  /**
   * 按链路 ID 过滤：返回完整字段，且响应里没有成本。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("列表：按 traceId 过滤并返回计量字段")
  void shouldPageByTraceId() throws Exception {
    String traceId = "ut-trace-" + System.nanoTime();
    insertCall(traceId, AiScene.RAG, "qwen-plus", "OK", 0, LocalDateTime.now().minusMinutes(1));
    insertCall("ut-other-" + System.nanoTime(), AiScene.RAG, "qwen-plus", "OK", 0,
        LocalDateTime.now().minusMinutes(1));

    mockMvc.perform(get("/admin/llm-calls")
            .param("traceId", traceId)
            .header("Authorization", bearerOf(1L, Role.ADMIN)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(200))
        .andExpect(jsonPath("$.data.total").value(1))
        .andExpect(jsonPath("$.data.records[0].traceId").value(traceId))
        .andExpect(jsonPath("$.data.records[0].scene").value(AiScene.RAG.name()))
        .andExpect(jsonPath("$.data.records[0].model").value("qwen-plus"))
        .andExpect(jsonPath("$.data.records[0].status").value("OK"))
        .andExpect(jsonPath("$.data.records[0].promptTokens").value(100))
        .andExpect(jsonPath("$.data.records[0].completionTokens").value(50))
        .andExpect(jsonPath("$.data.records[0].latencyMs").value(800))
        .andExpect(jsonPath("$.data.records[0].cacheHit").value(0))
        .andExpect(jsonPath("$.data.records[0].createdAt").exists())
        .andExpect(jsonPath("$.data.records[0].cost").doesNotExist());
  }

  /**
   * 不传时间时只看近 7 天，8 天前的记录必须被排除。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("时间：不传时间默认近 7 天")
  void shouldDefaultToRecentSevenDays() throws Exception {
    String model = "ut-model-" + System.nanoTime();
    insertCall("ut-trace-old-" + System.nanoTime(), AiScene.CLASSIFY, model, "OK", 0,
        LocalDateTime.now().minusDays(8));
    insertCall("ut-trace-new-" + System.nanoTime(), AiScene.CLASSIFY, model, "OK", 0,
        LocalDateTime.now().minusDays(1));

    mockMvc.perform(get("/admin/llm-calls")
            .param("model", model)
            .header("Authorization", bearerOf(1L, Role.ADMIN)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.total").value(1));
  }

  /**
   * 非法场景直接 400，不能被带到 SQL 里当成「查不到」。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("校验：非法场景返回 400")
  void shouldRejectInvalidScene() throws Exception {
    mockMvc.perform(get("/admin/llm-calls")
            .param("scene", "NOT_A_SCENE")
            .header("Authorization", bearerOf(1L, Role.ADMIN)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value(400));
  }

  /**
   * 非法状态直接 400。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("校验：非法状态返回 400")
  void shouldRejectInvalidStatus() throws Exception {
    mockMvc.perform(get("/admin/llm-calls")
            .param("status", "PENDING")
            .header("Authorization", bearerOf(1L, Role.ADMIN)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value(400));
  }

  /**
   * 开始时间晚于结束时间直接 400，不能返回空列表让调用方误判为「没有数据」。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("校验：开始时间晚于结束时间返回 400")
  void shouldRejectReversedTimeRange() throws Exception {
    mockMvc.perform(get("/admin/llm-calls")
            .param("startTime", "2026-12-09T12:00:00")
            .param("endTime", "2026-12-09T10:00:00")
            .header("Authorization", bearerOf(1L, Role.ADMIN)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value(400));
  }

  /**
   * 每页条数超过 100 直接 400，不静默截断。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("校验：每页条数超过 100 返回 400")
  void shouldRejectOversizedPage() throws Exception {
    mockMvc.perform(get("/admin/llm-calls")
            .param("size", "101")
            .header("Authorization", bearerOf(1L, Role.ADMIN)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value(400));
  }

  /**
   * 非管理员访问必须 403。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("权限：工程师访问返回 403")
  void shouldRejectNonAdmin() throws Exception {
    mockMvc.perform(get("/admin/llm-calls")
            .header("Authorization", bearerOf(1L, Role.ENGINEER)))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value(403));
  }

  /**
   * 未登录先被鉴权拦截器拦下，返回 401 而不是 403。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("权限：未登录返回 401")
  void shouldRejectWithoutToken() throws Exception {
    mockMvc.perform(get("/admin/llm-calls"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value(401));
  }

  /**
   * 签发指定角色的 token。
   *
   * @param userId 用户 ID
   * @param role   角色
   * @return Authorization 头
   */
  private String bearerOf(Long userId, Role role) {
    LoginUser user = new LoginUser(userId, "ut_operator", "操作员", role.name(), null);
    String token = jwtUtil.generate(user, testTenant().getId(), testTenant().getType(), testTenant().getCode());
    activeLoginStore.bind(user.id(), token);
    activeLoginUserIds.add(user.id());
    return "Bearer " + token;
  }

  /**
   * 直接插入一条计量记录，绕过网关。
   *
   * @param traceId   链路 ID
   * @param scene     场景
   * @param model     模型名
   * @param status    状态
   * @param cacheHit  是否命中缓存
   * @param createdAt 调用时间
   */
  private void insertCall(String traceId, AiScene scene, String model, String status, int cacheHit,
      LocalDateTime createdAt) {
    LlmCall call = new LlmCall();
    call.setTraceId(traceId);
    call.setUserId(1L);
    call.setScene(scene.name());
    call.setModel(model);
    call.setPromptTokens(100);
    call.setCompletionTokens(50);
    call.setLatencyMs(800);
    call.setCacheHit(cacheHit);
    call.setStatus(status);
    call.setCreatedAt(createdAt);
    llmCallMapper.insert(call);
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
