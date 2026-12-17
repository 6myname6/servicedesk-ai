package com.servicedesk.controller;

import com.servicedesk.support.TenantTestSupport;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Set;
import java.util.HashSet;
import java.util.List;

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

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.security.ActiveLoginStore;
import com.servicedesk.security.JwtUtil;
import com.servicedesk.service.ai.AiRagService;
import com.servicedesk.vo.AiRagChatVO;
import com.servicedesk.vo.CitationVO;

/**
 * 知识库问答接口的集成测试（接口文档 7.3）。
 *
 * <p>
 * 走真实拦截器与参数校验，业务服务用 {@link MockitoBean} 替身，
 * 避免接口测试依赖真实模型账号与网络。断言只覆盖对外契约：
 * 鉴权 401、参数校验 400、会话 404、正常出参字段、AI 不可用 503。
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
class AiRagControllerTest extends TenantTestSupport {

    /** MockMvc 入口 */
    @Autowired
    private MockMvc mockMvc;

    /** 用于直接签发登录态 token，绕开登录流程 */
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

    /** 问答服务替身 */
    @MockitoBean
    private AiRagService aiRagService;

    /**
     * 未携带 token 返回 401。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("问答接口：未登录返回 401")
    void shouldRejectAnonymous() throws Exception {
        mockMvc.perform(post("/ai/rag/chat")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"P1 响应时限？\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
    }

    /**
     * 问题为空白时参数校验拦截，返回 400 且不进入服务层。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("问答接口：空白问题返回 400")
    void shouldRejectBlankQuestion() throws Exception {
        mockMvc.perform(post("/ai/rag/chat")
                .header("Authorization", bearer())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        verify(aiRagService, never()).chat(any());
    }

    /**
     * 问题超过 2000 字由入参校验拦截，返回 400。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("问答接口：问题超过 2000 字返回 400")
    void shouldRejectTooLongQuestion() throws Exception {
        mockMvc.perform(post("/ai/rag/chat")
                .header("Authorization", bearer())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"" + "问".repeat(2001) + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        verify(aiRagService, never()).chat(any());
    }

    /**
     * 正常请求返回会话 ID、答案、引用与无命中标记。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("问答接口：正常返回答案与引用")
    void shouldReturnAnswerWithCitations() throws Exception {
        when(aiRagService.chat(any())).thenReturn(AiRagChatVO.builder()
                .conversationId("conv-1")
                .answer("P1 要求 30 分钟内首次响应 [1]")
                .citations(List.of(CitationVO.builder()
                        .articleId(21L)
                        .title("SLA 管理办法")
                        .chunkId("chunk-2101")
                        .heading("2. 分级标准")
                        .snippet("P1：30 分钟响应，4 小时解决")
                        .score(0.91)
                        .build()))
                .noAnswer(false)
                .build());

        mockMvc.perform(post("/ai/rag/chat")
                .header("Authorization", bearer())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"P1 工单的响应时限是多少？\",\"topK\":5}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.conversationId").value("conv-1"))
                .andExpect(jsonPath("$.data.answer").isNotEmpty())
                .andExpect(jsonPath("$.data.citations[0].articleId").value(21))
                .andExpect(jsonPath("$.data.citations[0].title").value("SLA 管理办法"))
                .andExpect(jsonPath("$.data.citations[0].score").value(0.91))
                .andExpect(jsonPath("$.data.noAnswer").value(false));

        verify(aiRagService).chat(any());
    }

    /**
     * 会话不存在 / 过期 / 不属于本人：服务层抛 404，接口原样返回。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("问答接口：会话不存在返回 404")
    void shouldReturnNotFoundWhenConversationMissing() throws Exception {
        when(aiRagService.chat(any()))
                .thenThrow(new BusinessException(404, "会话不存在或已过期"));

        mockMvc.perform(post("/ai/rag/chat")
                .header("Authorization", bearer())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"问题\",\"conversationId\":\"conv-x\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    /**
     * AI 不可用时服务层抛 503，接口原样返回，前端可提示稍后重试。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("问答接口：AI 不可用返回 503")
    void shouldReturnServiceUnavailableWhenAiDown() throws Exception {
        when(aiRagService.chat(any()))
                .thenThrow(new BusinessException(503, "AI服务暂不可用，请稍后重试"));

        mockMvc.perform(post("/ai/rag/chat")
                .header("Authorization", bearer())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"P1 响应时限？\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(503));
    }

    /**
     * 签发一个工程师登录态。
     *
     * @return 形如 {@code Bearer xxx} 的请求头取值
     */
    private String bearer() {
        LoginUser user = new LoginUser(7L, "ut_rag", "问答测试账号", Role.ENGINEER.name(), null);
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
