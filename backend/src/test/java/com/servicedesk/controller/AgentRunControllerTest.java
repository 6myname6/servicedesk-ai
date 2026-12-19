package com.servicedesk.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.security.ActiveLoginStore;
import com.servicedesk.security.JwtUtil;
import com.servicedesk.service.ai.AgentService;
import com.servicedesk.support.TenantTestSupport;
import com.servicedesk.vo.AgentRunVO;
import com.servicedesk.vo.AgentStepVO;
import com.servicedesk.vo.CitationVO;

/**
 * Agent 轨迹查询接口的接口层测试（接口文档 7.6）。
 *
 * <p>
 * 走真实拦截器与参数绑定，业务服务用 {@link MockitoBean} 替身，避免接口测试依赖真实运行数据。
 * 断言只覆盖对外契约：未登录 401、正常出参字段与附录 A.16 一致、运行不存在 404 原样透出。
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
class AgentRunControllerTest extends TenantTestSupport {

    /** MockMvc 入口 */
    @Autowired
    private MockMvc mockMvc;

    /** 用于直接签发登录态 token，绕开登录流程 */
    @Autowired
    private JwtUtil jwtUtil;

    /** 有效登录指纹存储，测试造 token 后需登记为当前有效登录 */
    @Autowired
    private ActiveLoginStore activeLoginStore;

    /** Redis 模板，仅用于用例结束后清理有效登录指纹 */
    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    /** 本用例登记过有效登录的用户 ID，结束后清理，避免残留键顶掉同 ID 的真实账号 */
    private final Set<Long> activeLoginUserIds = new HashSet<>();

    /** Agent 服务替身 */
    @MockitoBean
    private AgentService agentService;

    /**
     * 未携带 token 返回 401，不进入服务层。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("轨迹查询接口：未登录返回 401")
    void shouldRejectAnonymous() throws Exception {
        mockMvc.perform(get("/ai/runs/{runId}", 7001L))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        verify(agentService, never()).getRun(any());
    }

    /**
     * 正常请求返回运行详情：字段与附录 A.16 / A.16.1 逐项一致。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("轨迹查询接口：正常返回运行详情与步骤")
    void shouldReturnRunDetailWithSteps() throws Exception {
        when(agentService.getRun(7001L)).thenReturn(AgentRunVO.builder()
                .runId(7001L)
                .goal("查 SN-2024-001 过保没")
                .status("SUCCESS")
                .stepCount(2)
                .totalTokens(1830)
                .latencyMs(4200)
                .answer("SN-2024-001 型号 AC-2000，已过保。")
                .citations(List.of(CitationVO.builder()
                        .articleId(21L)
                        .title("SLA 管理办法")
                        .chunkId("chunk-2101")
                        .heading("2. 分级标准")
                        .snippet("P1：30 分钟响应")
                        .score(0.91)
                        .build()))
                .steps(List.of(
                        AgentStepVO.builder()
                                .stepNo(1)
                                .type("TOOL")
                                .toolName("get_device")
                                .arguments(Map.of("serialNo", "SN-2024-001"))
                                .resultSummary("AC-2000，已过保")
                                .status("OK")
                                .latencyMs(35)
                                .build(),
                        AgentStepVO.builder()
                                .stepNo(2)
                                .type("LLM")
                                .arguments(Map.of())
                                .resultSummary("生成最终回答")
                                .status("OK")
                                .latencyMs(1200)
                                .build()))
                .build());

        mockMvc.perform(get("/ai/runs/{runId}", 7001L)
                .header("Authorization", bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.runId").value(7001))
                .andExpect(jsonPath("$.data.goal").value("查 SN-2024-001 过保没"))
                .andExpect(jsonPath("$.data.status").value("SUCCESS"))
                .andExpect(jsonPath("$.data.stepCount").value(2))
                .andExpect(jsonPath("$.data.totalTokens").value(1830))
                .andExpect(jsonPath("$.data.latencyMs").value(4200))
                .andExpect(jsonPath("$.data.answer").value("SN-2024-001 型号 AC-2000，已过保。"))
                .andExpect(jsonPath("$.data.citations[0].articleId").value(21))
                .andExpect(jsonPath("$.data.citations[0].title").value("SLA 管理办法"))
                .andExpect(jsonPath("$.data.steps[0].stepNo").value(1))
                .andExpect(jsonPath("$.data.steps[0].type").value("TOOL"))
                .andExpect(jsonPath("$.data.steps[0].toolName").value("get_device"))
                .andExpect(jsonPath("$.data.steps[0].arguments.serialNo").value("SN-2024-001"))
                .andExpect(jsonPath("$.data.steps[0].resultSummary").value("AC-2000，已过保"))
                .andExpect(jsonPath("$.data.steps[0].status").value("OK"))
                .andExpect(jsonPath("$.data.steps[0].latencyMs").value(35))
                .andExpect(jsonPath("$.data.steps[1].stepNo").value(2))
                .andExpect(jsonPath("$.data.steps[1].type").value("LLM"));

        verify(agentService).getRun(7001L);
    }

    /**
     * 运行不存在或无权查看：服务层统一抛 404，接口原样返回且不泄露存在性。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("轨迹查询接口：运行不存在返回 404")
    void shouldReturnNotFoundWhenRunMissing() throws Exception {
        when(agentService.getRun(7001L)).thenThrow(new BusinessException(404, "运行不存在"));

        mockMvc.perform(get("/ai/runs/{runId}", 7001L)
                .header("Authorization", bearer()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value("运行不存在"));
    }

    /**
     * 签发一个工程师登录态。
     *
     * @return 形如 {@code Bearer xxx} 的请求头取值
     */
    private String bearer() {
        LoginUser user = new LoginUser(7L, "ut_agent_run", "轨迹测试账号", Role.ENGINEER.name(), null);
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
