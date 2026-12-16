package com.servicedesk.controller;

import com.servicedesk.support.TenantTestSupport;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.security.ActiveLoginStore;
import com.servicedesk.security.JwtUtil;
import com.servicedesk.service.ai.AiClassifyService;
import com.servicedesk.vo.ClassificationResultVO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Set;
import java.util.HashSet;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 建单分类接口的集成测试（接口文档 7.1）。
 *
 * <p>
 * 走真实拦截器与参数校验，业务服务用 {@link MockitoBean} 替身，
 * 避免接口测试依赖真实模型账号与网络。断言只覆盖对外契约：
 * 鉴权 401、参数校验 400、正常出参字段、AI 不可用 503。
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
class AiClassifyControllerTest extends TenantTestSupport {

  /** MockMvc 入口。 */
  @Autowired
  private MockMvc mockMvc;

  /** 用于直接签发登录态 token，绕开登录流程。 */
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

  /** 分类服务替身。 */
  @MockitoBean
  private AiClassifyService aiClassifyService;

  /**
   * 未携带 token 返回 401。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("分类接口：未登录返回 401")
  void shouldRejectAnonymous() throws Exception {
    mockMvc.perform(post("/ai/tickets/classify")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"title\":\"空压机异响\",\"description\":\"金属摩擦声\"}"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value(401));
  }

  /**
   * 标题为空白时参数校验拦截，返回 400 且不进入服务层。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("分类接口：标题为空返回 400")
  void shouldRejectBlankTitle() throws Exception {
    mockMvc.perform(post("/ai/tickets/classify")
            .header("Authorization", bearer())
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"title\":\"  \",\"description\":\"金属摩擦声\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value(400));

    verify(aiClassifyService, never()).classify(any());
  }

  /**
   * 图片超过 5 张由入参校验拦截，返回 400。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("分类接口：图片超过 5 张返回 400")
  void shouldRejectTooManyImages() throws Exception {
    String body = """
        {"title":"空压机异响","description":"金属摩擦声",
         "imageUrls":["https://a/1.jpg","https://a/2.jpg","https://a/3.jpg",
                      "https://a/4.jpg","https://a/5.jpg","https://a/6.jpg"]}
        """;

    mockMvc.perform(post("/ai/tickets/classify")
            .header("Authorization", bearer())
            .contentType(MediaType.APPLICATION_JSON)
            .content(body))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value(400));

    verify(aiClassifyService, never()).classify(any());
  }

  /**
   * 正常请求返回附录 A.15 的七个字段。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("分类接口：正常返回分类结果")
  void shouldReturnClassification() throws Exception {
    when(aiClassifyService.classify(any())).thenReturn(new ClassificationResultVO(
        "HARDWARE", "P1", "AC-2000", "空压机开机后出现金属摩擦异响。",
        0.82, "描述含金属摩擦声。", false));

    mockMvc.perform(post("/ai/tickets/classify")
            .header("Authorization", bearer())
            .contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"title":"空压机运行异响","description":"开机 10 分钟后金属摩擦声。","deviceId":9001}
                """))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(200))
        .andExpect(jsonPath("$.data.category").value("HARDWARE"))
        .andExpect(jsonPath("$.data.urgency").value("P1"))
        .andExpect(jsonPath("$.data.deviceModel").value("AC-2000"))
        .andExpect(jsonPath("$.data.summary").isNotEmpty())
        .andExpect(jsonPath("$.data.confidence").value(0.82))
        .andExpect(jsonPath("$.data.reason").isNotEmpty())
        .andExpect(jsonPath("$.data.needReview").value(false));

    verify(aiClassifyService).classify(any());
  }

  /**
   * AI 不可用时服务层抛 503，接口原样返回，前端可提示稍后重试。
   *
   * @throws Exception MockMvc 调用异常
   */
  @Test
  @DisplayName("分类接口：AI 不可用返回 503")
  void shouldReturnServiceUnavailableWhenAiDown() throws Exception {
    when(aiClassifyService.classify(any()))
        .thenThrow(new BusinessException(503, "AI 服务暂时不可用，请稍后重试"));

    mockMvc.perform(post("/ai/tickets/classify")
            .header("Authorization", bearer())
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"title\":\"空压机异响\",\"description\":\"金属摩擦声\"}"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.code").value(503));
  }

  /**
   * 签发一个报修人登录态。
   *
   * @return 形如 {@code Bearer xxx} 的请求头取值
   */
  private String bearer() {
    LoginUser user = new LoginUser(7L, "ut_classify", "分类测试账号", Role.REPORTER.name(), null);
    String token = jwtUtil.generate(user, testTenant().getId(), testTenant().getType(), testTenant().getCode());
    activeLoginStore.bind(user.id(), token);
    activeLoginUserIds.add(user.id());
    return "Bearer " + token;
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
