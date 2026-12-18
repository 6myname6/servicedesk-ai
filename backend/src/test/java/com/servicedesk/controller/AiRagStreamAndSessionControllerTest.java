package com.servicedesk.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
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
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.security.ActiveLoginStore;
import com.servicedesk.security.JwtUtil;
import com.servicedesk.service.ai.AiRagStreamService;
import com.servicedesk.service.support.QdrantMemoryStore;
import com.servicedesk.service.support.QdrantMemoryStore.MemoryWrite;
import com.servicedesk.service.support.RagChatHistoryStore;
import com.servicedesk.support.TenantTestSupport;

/**
 * 对话模式流式问答与历史会话接口集成测试（接口文档 7.7 / 7.8 / 7.9 / 7.10）。
 *
 * <p>
 * 走真实拦截器、参数校验、MySQL 与 Qdrant；流式问答服务用替身避免依赖真实模型，
 * 历史会话与清空记忆走真实服务与存储。断言只覆盖对外契约：
 * 7.7 的 401/400/404/SSE 事件序列、7.8 分页与仅本人、7.9 越权 404、7.10 清空记忆成功且保留会话。
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
class AiRagStreamAndSessionControllerTest extends TenantTestSupport {

    /** 当前用户 ID。 */
    private static final long USER_ID = 931L;

    /** 其他用户 ID，用于验证仅本人与越权 404。 */
    private static final long OTHER_USER_ID = 932L;

    /** MockMvc 入口。 */
    @Autowired
    private MockMvc mockMvc;

    /** 签发登录态 token。 */
    @Autowired
    private JwtUtil jwtUtil;

    /** 有效登录指纹存储。 */
    @Autowired
    private ActiveLoginStore activeLoginStore;

    /** Redis 模板，仅用于清理有效登录指纹。 */
    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    /** 历史会话存储，用于造数与断言。 */
    @Autowired
    private RagChatHistoryStore ragChatHistoryStore;

    /** 长期记忆向量存储，用于造数与验证清空结果。 */
    @Autowired
    private QdrantMemoryStore qdrantMemoryStore;

    /** 流式问答服务替身。 */
    @MockitoBean
    private AiRagStreamService aiRagStreamService;

    /** 本用例登记过有效登录的用户 ID，结束后清理。 */
    private final Set<Long> activeLoginUserIds = new HashSet<>();

    /**
     * 清理有效登录指纹与 Qdrant 测试记忆。
     */
    @AfterEach
    void cleanUp() {
        for (Long userId : activeLoginUserIds) {
            stringRedisTemplate.delete("auth:active:" + userId);
        }
        activeLoginUserIds.clear();
        if (testTenant() != null) {
            qdrantMemoryStore.clearByUser(testTenant().getId(), USER_ID);
            qdrantMemoryStore.clearByUser(testTenant().getId(), OTHER_USER_ID);
        }
    }

    /**
     * 7.7 未登录返回 401。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("流式问答：未登录返回 401")
    void shouldRejectAnonymousStream() throws Exception {
        mockMvc.perform(post("/ai/rag/chat/stream")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"空压机异响怎么排查\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
        verify(aiRagStreamService, never()).stream(any());
    }

    /**
     * 7.7 空白问题返回 400 且不进入服务层。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("流式问答：空白问题返回 400")
    void shouldRejectBlankStreamQuestion() throws Exception {
        mockMvc.perform(post("/ai/rag/chat/stream")
                .header("Authorization", bearerOf(USER_ID))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
        verify(aiRagStreamService, never()).stream(any());
    }

    /**
     * 7.7 topK 越界在首帧前返回普通 400。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("流式问答：topK 越界返回 400")
    void shouldRejectInvalidStreamTopK() throws Exception {
        when(aiRagStreamService.stream(any())).thenThrow(new BusinessException(400, "topK 取值范围为 1-10"));

        mockMvc.perform(post("/ai/rag/chat/stream")
                .header("Authorization", bearerOf(USER_ID))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"问题\",\"topK\":11}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    /**
     * 7.7 会话不存在在首帧前返回普通 404。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("流式问答：会话不存在返回 404")
    void shouldReturn404WhenStreamConversationMissing() throws Exception {
        when(aiRagStreamService.stream(any())).thenThrow(new BusinessException(404, "会话不存在或已过期"));

        mockMvc.perform(post("/ai/rag/chat/stream")
                .header("Authorization", bearerOf(USER_ID))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"问题\",\"conversationId\":\"conv-x\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    /**
     * 7.7 正常流：SSE 事件顺序为 citations → delta → done。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("流式问答：SSE 事件顺序为 citations → delta → done")
    void shouldEmitSseEventsInOrder() throws Exception {
        when(aiRagStreamService.stream(any())).thenAnswer(invocation -> {
            SseEmitter emitter = new SseEmitter(70_000L);
            emitter.send(SseEmitter.event().name("citations")
                    .data(Map.of("citations", List.of(), "noAnswer", false), MediaType.APPLICATION_JSON));
            emitter.send(SseEmitter.event().name("delta")
                    .data(Map.of("text", "先断电检查轴承间隙"), MediaType.APPLICATION_JSON));
            emitter.send(SseEmitter.event().name("done")
                    .data(Map.of("conversationId", "conv-1", "noAnswer", false), MediaType.APPLICATION_JSON));
            emitter.complete();
            return emitter;
        });

        MvcResult mvcResult = mockMvc.perform(post("/ai/rag/chat/stream")
                .header("Authorization", bearerOf(USER_ID))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"空压机异响怎么排查\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        MvcResult completed = mockMvc.perform(asyncDispatch(mvcResult))
                .andExpect(status().isOk())
                .andReturn();
        String content = completed.getResponse().getContentAsString(StandardCharsets.UTF_8);

        int citationsIndex = content.indexOf("event:citations");
        int deltaIndex = content.indexOf("event:delta");
        int doneIndex = content.indexOf("event:done");
        assertThat(citationsIndex).isGreaterThanOrEqualTo(0);
        assertThat(deltaIndex).isGreaterThan(citationsIndex);
        assertThat(doneIndex).isGreaterThan(deltaIndex);
        assertThat(content).contains("先断电检查轴承间隙").contains("conv-1");
    }

    /**
     * 7.8 历史会话列表：仅返回本人会话、支持分页，分页越界返回 400。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("历史会话：分页、仅本人且 size 越界返回 400")
    void shouldListOnlyOwnSessionsWithPagination() throws Exception {
        ragChatHistoryStore.appendRound(USER_ID, "conv-own-1", "问题一", "回答一", List.of(), false);
        ragChatHistoryStore.appendRound(USER_ID, "conv-own-2", "问题二", "回答二", List.of(), false);
        ragChatHistoryStore.appendRound(OTHER_USER_ID, "conv-other-1", "他人问题", "他人回答", List.of(), false);

        mockMvc.perform(get("/ai/rag/sessions")
                .header("Authorization", bearerOf(USER_ID))
                .param("page", "1")
                .param("size", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.records.length()").value(2));

        mockMvc.perform(get("/ai/rag/sessions")
                .header("Authorization", bearerOf(USER_ID))
                .param("page", "1")
                .param("size", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.records.length()").value(1));

        mockMvc.perform(get("/ai/rag/sessions")
                .header("Authorization", bearerOf(USER_ID))
                .param("size", "101"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    /**
     * 7.9 会话消息：本人可查且按时间正序，越权与不存在统一 404。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("会话消息：本人可查，越权或不存在统一 404")
    void shouldListOwnMessagesAndRejectOtherUserWith404() throws Exception {
        ragChatHistoryStore.appendRound(USER_ID, "conv-own-msgs", "空压机异响怎么排查？", "先断电检查轴承间隙 [1]",
                List.of(), false);
        ragChatHistoryStore.appendRound(OTHER_USER_ID, "conv-other-msgs", "他人问题", "他人回答", List.of(), false);

        mockMvc.perform(get("/ai/rag/sessions/conv-own-msgs/messages")
                .header("Authorization", bearerOf(USER_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].role").value("USER"))
                .andExpect(jsonPath("$.data[0].content").value("空压机异响怎么排查？"))
                .andExpect(jsonPath("$.data[1].role").value("ASSISTANT"))
                .andExpect(jsonPath("$.data[1].content").value("先断电检查轴承间隙 [1]"));

        mockMvc.perform(get("/ai/rag/sessions/conv-other-msgs/messages")
                .header("Authorization", bearerOf(USER_ID)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));

        mockMvc.perform(get("/ai/rag/sessions/conv-not-exist/messages")
                .header("Authorization", bearerOf(USER_ID)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    /**
     * 7.10 清空记忆：删除当前用户 Qdrant 记忆，不影响历史会话与消息。
     *
     * @throws Exception MockMvc 调用异常
     */
    @Test
    @DisplayName("清空记忆：删除当前用户记忆且保留历史会话")
    void shouldClearMemoryAndKeepHistory() throws Exception {
        long tenantId = testTenant().getId();
        ragChatHistoryStore.appendRound(USER_ID, "conv-keep", "问题", "回答", List.of(), false);
        seedMemory(tenantId, USER_ID);
        seedMemory(tenantId, OTHER_USER_ID);
        assertThat(qdrantMemoryStore.countByUser(tenantId, USER_ID)).isEqualTo(1);

        mockMvc.perform(delete("/ai/rag/memory")
                .header("Authorization", bearerOf(USER_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        assertThat(qdrantMemoryStore.countByUser(tenantId, USER_ID)).isZero();
        assertThat(qdrantMemoryStore.countByUser(tenantId, OTHER_USER_ID)).isEqualTo(1);
        mockMvc.perform(get("/ai/rag/sessions")
                .header("Authorization", bearerOf(USER_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1));
    }

    /**
     * 写入一条测试长期记忆。
     *
     * @param tenantId 租户 ID
     * @param userId   用户 ID
     */
    private void seedMemory(long tenantId, long userId) {
        float[] vector = new float[1024];
        Arrays.fill(vector, 0.1F);
        qdrantMemoryStore.save(new MemoryWrite(tenantId, userId, "conv-memory", 1L, "测试记忆", vector,
                1_700_000_100L));
    }

    /**
     * 签发指定用户的登录态。
     *
     * @param userId 用户 ID
     * @return 形如 {@code Bearer xxx} 的请求头取值
     */
    private String bearerOf(long userId) {
        LoginUser user = new LoginUser(userId, "ut_rag_" + userId, "问答测试账号", Role.ENGINEER.name(), null);
        String token = jwtUtil.generate(user, testTenant().getId(), testTenant().getType(), testTenant().getCode());
        activeLoginStore.bind(userId, token);
        activeLoginUserIds.add(userId);
        return "Bearer " + token;
    }
}
