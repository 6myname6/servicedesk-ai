package com.servicedesk.service.ai.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.servicedesk.common.api.AiAgentMessage;
import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiToolCall;
import com.servicedesk.common.api.AiToolChatResult;
import com.servicedesk.common.api.AiToolSpec;
import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.entity.enums.AgentRunStatus;
import com.servicedesk.entity.enums.AgentStepStatus;
import com.servicedesk.entity.enums.AgentStepType;
import com.servicedesk.entity.enums.AiScene;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.service.ai.agent.AgentRunner.Outcome;
import com.servicedesk.service.ai.agent.AgentRunner.RunInput;
import com.servicedesk.service.ai.agent.AgentRunner.TenantSnapshot;
import com.servicedesk.service.ai.agent.tool.AgentTool;
import com.servicedesk.service.ai.agent.tool.AgentToolContext;
import com.servicedesk.service.ai.agent.tool.AgentToolRegistry;
import com.servicedesk.service.ai.agent.tool.AgentToolResult;
import com.servicedesk.service.ai.impl.AgentRunRecorder;
import com.servicedesk.service.ai.impl.PromptLoader;
import com.servicedesk.vo.CitationVO;

/**
 * Agent 编排器单元测试：不启动 Spring，模型、注册表、落库与提示词均为替身。
 *
 * <p>
 * 覆盖步数上限 5、墙钟超时、累计 token 12k、连续两败终止、无工具调用即收敛、
 * 只读工具失败 observation 回传模型、工具结果截断与早期步骤折叠、引用汇总与
 * {@code finally} 清理租户/用户上下文。
 * </p>
 */
class AgentRunnerTest {

    /** 用例运行 ID。 */
    private static final Long RUN_ID = 7001L;

    /** 用例租户 ID。 */
    private static final Long TENANT_ID = 101L;

    /** 用例登录用户。 */
    private static final LoginUser OPERATOR = new LoginUser(9001L, "eng_ut", "张工", "ENGINEER", 2L);

    /** 用例租户快照。 */
    private static final TenantSnapshot TENANT = new TenantSnapshot(TENANT_ID, "TENANT", "t1");

    /** 模型网关替身。 */
    private AiGateway aiGateway;

    /** 工具注册表替身。 */
    private AgentToolRegistry agentToolRegistry;

    /** 运行落库记录器替身。 */
    private AgentRunRecorder agentRunRecorder;

    /** 确认令牌存储替身。 */
    private AgentConfirmTokenStore agentConfirmTokenStore;

    /** 提示词装载器替身。 */
    private PromptLoader promptLoader;

    /** JSON 解析器。 */
    private ObjectMapper objectMapper;

    /** 只读设备工具替身。 */
    private StubTool getDeviceTool;

    /** 只读知识工具替身。 */
    private StubTool searchKnowledgeTool;

    /** 被测编排器（默认配置：墙钟 60s、5 步、12k token、连续两败、摘要 800）。 */
    private AgentRunner runner;

    /** 每次模型调用时传入的消息副本，按调用顺序记录。 */
    private final List<List<AiAgentMessage>> capturedMessages = new ArrayList<>();

    /** 每次模型调用时传入的调用上下文，按调用顺序记录。 */
    private final List<AiCallContext> capturedContexts = new ArrayList<>();

    /**
     * 组装默认被测对象与替身桩。
     */
    @BeforeEach
    void setUp() {
        aiGateway = mock(AiGateway.class);
        agentToolRegistry = mock(AgentToolRegistry.class);
        agentRunRecorder = mock(AgentRunRecorder.class);
        agentConfirmTokenStore = mock(AgentConfirmTokenStore.class);
        promptLoader = mock(PromptLoader.class);
        objectMapper = new ObjectMapper();
        getDeviceTool = new StubTool("get_device");
        searchKnowledgeTool = new StubTool("search_knowledge");
        when(promptLoader.loadSection(any(AiScene.class), any(PromptLoader.Section.class)))
                .thenReturn("你是售后工作助手");
        when(agentToolRegistry.listSpecs(any(LoginUser.class))).thenReturn(List.of(
                new AiToolSpec("search_knowledge", "知识检索", "{\"type\":\"object\"}"),
                new AiToolSpec("get_device", "设备查询", "{\"type\":\"object\"}")));
        when(agentToolRegistry.validateAndNormalize(any(), any())).thenAnswer(invocation -> {
            String toolName = invocation.getArgument(0);
            JsonNode arguments = invocation.getArgument(1);
            AgentTool tool = "search_knowledge".equals(toolName) ? searchKnowledgeTool : getDeviceTool;
            ObjectNode normalized = arguments != null && arguments.isObject()
                    ? ((ObjectNode) arguments).deepCopy()
                    : objectMapper.createObjectNode();
            return AgentToolRegistry.ValidatedToolCall.valid(tool, normalized);
        });
        when(agentToolRegistry.execute(any(), any(AgentToolContext.class), any())).thenAnswer(invocation -> {
            String toolName = invocation.getArgument(0);
            AgentToolContext context = invocation.getArgument(1);
            JsonNode arguments = invocation.getArgument(2);
            AgentTool tool = "search_knowledge".equals(toolName) ? searchKnowledgeTool : getDeviceTool;
            return tool.execute(context, arguments);
        });
        runner = newRunner(properties(Duration.ofSeconds(60), 5, 12000, 2, 800),
                Clock.fixed(Instant.parse("2026-12-19T02:00:00Z"), ZoneId.of("Asia/Shanghai")));
    }

    /**
     * 步数上限：模型持续请求工具时，LLM 与 TOOL 步骤合计到 5 步立即终止。
     */
    @Test
    @DisplayName("步数上限：LLM 与 TOOL 合计达到 5 步终止")
    void shouldStopWhenMaxStepsReached() {
        when(aiGateway.chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList()))
                .thenReturn(toolCallResult("", List.of(
                        new AiToolCall("c1", "get_device", "{\"serialNo\":\"SN-1\"}")), 100, 50));
        getDeviceTool.result = AgentToolResult.ok("AC-2000，已过保");

        Outcome outcome = runner.run(input("查一下 SN-1 过保没"));

        assertThat(outcome.status()).isEqualTo(AgentRunStatus.FAILED);
        assertThat(outcome.errorMessage()).contains("最大处理步数");
        assertThat(outcome.stepCount()).isEqualTo(5);
        verify(aiGateway, times(3)).chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList());
        verify(agentRunRecorder, times(5)).appendStep(eq(RUN_ID), anyInt(), any(AgentStepType.class), any(), any(),
                anyString(), any(AgentStepStatus.class), anyLong());
    }

    /**
     * 墙钟上限：模型调用耗时超过整次墙钟后立即终止并返回可读原因。
     */
    @Test
    @DisplayName("墙钟：超过 60 秒立即终止")
    void shouldStopWhenWallClockExceeded() {
        MutableClock mutableClock = new MutableClock(Instant.parse("2026-12-19T02:00:00Z"));
        AgentRunner wallClockRunner = newRunner(properties(Duration.ofSeconds(60), 5, 12000, 2, 800),
                mutableClock);
        when(aiGateway.chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList()))
                .thenAnswer(invocation -> {
                    mutableClock.advance(Duration.ofSeconds(61));
                    return textResult("很慢的回答", 100, 20);
                });

        Outcome outcome = wallClockRunner.run(input("查一下设备"));

        assertThat(outcome.status()).isEqualTo(AgentRunStatus.FAILED);
        assertThat(outcome.errorMessage()).contains("处理超时");
        assertThat(outcome.stepCount()).isEqualTo(1);
        verify(aiGateway, times(1)).chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList());
    }

    /**
     * token 预算：累计超过 12k 立即终止，不再执行后续工具。
     */
    @Test
    @DisplayName("token 预算：累计超过 12k 终止并保留步骤")
    void shouldStopWhenTokenBudgetExceeded() {
        stubResponses(textResult("回答", 12000, 1));

        Outcome outcome = runner.run(input("查一下设备"));

        assertThat(outcome.status()).isEqualTo(AgentRunStatus.FAILED);
        assertThat(outcome.errorMessage()).contains("消耗超出限制");
        assertThat(outcome.totalTokens()).isEqualTo(12001);
        assertThat(outcome.stepCount()).isEqualTo(1);
        verify(aiGateway, times(1)).chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList());
    }

    /**
     * 连续失败：连续两次模型调用失败立即终止，不再继续消耗模型调用。
     */
    @Test
    @DisplayName("连续失败：连续两次失败终止")
    void shouldStopWhenConsecutiveFailuresReached() {
        when(aiGateway.chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList()))
                .thenThrow(new BusinessException(503, "AI响应超时，请稍后重试"));

        Outcome outcome = runner.run(input("查一下设备"));

        assertThat(outcome.status()).isEqualTo(AgentRunStatus.FAILED);
        assertThat(outcome.errorMessage()).isEqualTo("AI响应超时，请稍后重试");
        assertThat(outcome.stepCount()).isEqualTo(2);
        verify(aiGateway, times(2)).chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList());
        verify(agentRunRecorder, times(2)).appendStep(eq(RUN_ID), anyInt(), eq(AgentStepType.LLM), isNull(),
                isNull(), eq("AI响应超时，请稍后重试"), eq(AgentStepStatus.FAILED), anyLong());
    }

    /**
     * 无工具调用即收敛：返回最终回答与 token 汇总，traceId 按 agent:{runId}:{stepNo} 传递。
     */
    @Test
    @DisplayName("收敛：无工具调用直接返回最终回答")
    void shouldConvergeWhenNoToolCalls() {
        stubResponses(textResult("设备 SN-1 已过保。", 100, 20));

        Outcome outcome = runner.run(input("查一下 SN-1 过保没"));

        assertThat(outcome.status()).isEqualTo(AgentRunStatus.SUCCESS);
        assertThat(outcome.answer()).isEqualTo("设备 SN-1 已过保。");
        assertThat(outcome.stepCount()).isEqualTo(1);
        assertThat(outcome.totalTokens()).isEqualTo(120);
        assertThat(outcome.citations()).isEmpty();
        assertThat(outcome.citationsJson()).isEqualTo("[]");
        assertThat(outcome.errorMessage()).isNull();
        assertThat(capturedContexts).hasSize(1);
        assertThat(capturedContexts.get(0).scene()).isEqualTo(AiScene.AGENT);
        assertThat(capturedContexts.get(0).traceId()).isEqualTo("agent:" + RUN_ID + ":1");
        verify(agentRunRecorder).appendStep(eq(RUN_ID), eq(1), eq(AgentStepType.LLM), isNull(), isNull(),
                eq("生成最终回答"), eq(AgentStepStatus.OK), anyLong());
    }

    /**
     * 只读工具失败：失败作为 observation 回传模型，模型据此收敛回答。
     */
    @Test
    @DisplayName("工具失败：observation 回传模型且步骤记为 FAILED")
    void shouldReturnToolFailureObservationToModel() {
        getDeviceTool.result = AgentToolResult.failed("设备查询暂不可用，请稍后重试。", "设备查询失败");
        stubResponses(
                toolCallResult("", List.of(new AiToolCall("c1", "get_device", "{\"serialNo\":\"SN-1\"}")), 100, 50),
                textResult("设备查询暂不可用，请稍后重试。", 50, 20));

        Outcome outcome = runner.run(input("查一下 SN-1"));

        assertThat(outcome.status()).isEqualTo(AgentRunStatus.SUCCESS);
        assertThat(outcome.answer()).contains("暂不可用");
        assertThat(outcome.stepCount()).isEqualTo(3);
        assertThat(outcome.totalTokens()).isEqualTo(220);
        assertThat(capturedMessages).hasSize(2);
        AiAgentMessage toolMessage = capturedMessages.get(1).get(capturedMessages.get(1).size() - 1);
        assertThat(toolMessage.role()).isEqualTo(AiAgentMessage.Role.TOOL);
        assertThat(toolMessage.text()).isEqualTo("设备查询暂不可用，请稍后重试。");
        verify(agentRunRecorder).appendStep(eq(RUN_ID), eq(2), eq(AgentStepType.TOOL), eq("get_device"),
                eq("{\"serialNo\":\"SN-1\"}"), eq("设备查询暂不可用，请稍后重试。"), eq(AgentStepStatus.FAILED),
                anyLong());
    }

    /**
     * 工具结果截断、早期步骤折叠与引用汇总：仅最近一轮保持完整，更早的观察结果折叠为要点摘要。
     */
    @Test
    @DisplayName("截断与折叠：超长结果截断，早期步骤折叠，引用随结果返回")
    void shouldTruncateResultFoldEarlierRoundsAndCollectCitations() {
        AgentRunner truncateRunner = newRunner(properties(Duration.ofSeconds(60), 5, 12000, 2, 400),
                Clock.fixed(Instant.parse("2026-12-19T02:00:00Z"), ZoneId.of("Asia/Shanghai")));
        String longSummary = "长".repeat(600);
        CitationVO citation = CitationVO.builder()
                .articleId(21L)
                .title("空压机异响排查手册")
                .chunkId("chunk-2101")
                .heading("3.2 轴承检查")
                .snippet("先断电检查轴承间隙")
                .score(0.87)
                .build();
        searchKnowledgeTool.result = AgentToolResult.ok(longSummary, List.of(citation));
        getDeviceTool.result = AgentToolResult.ok("设备摘要：AC-2000");
        stubResponses(
                toolCallResult("", List.of(new AiToolCall("c1", "search_knowledge", "{\"query\":\"异响\"}")), 100, 50),
                toolCallResult("", List.of(new AiToolCall("c2", "get_device", "{\"serialNo\":\"SN-1\"}")), 100, 50),
                textResult("汇总完成", 100, 20));

        Outcome outcome = truncateRunner.run(input("查异响并看设备"));

        assertThat(outcome.status()).isEqualTo(AgentRunStatus.SUCCESS);
        assertThat(outcome.answer()).isEqualTo("汇总完成");
        assertThat(outcome.citations()).hasSize(1);
        assertThat(outcome.citations().get(0).getTitle()).isEqualTo("空压机异响排查手册");
        assertThat(outcome.citationsJson()).contains("空压机异响排查手册");
        // 第二轮调用：第一轮的超长结果已按 400 截断并标记
        String truncated = longSummary.substring(0, 400) + "…（结果已截断）";
        assertThat(capturedMessages.get(1).get(2).text()).isEqualTo(truncated);
        // 第三轮调用：更早一轮折叠为 120 字要点摘要，最近一轮保持完整
        List<AiAgentMessage> thirdCallMessages = capturedMessages.get(2);
        assertThat(thirdCallMessages.get(2).role()).isEqualTo(AiAgentMessage.Role.TOOL);
        assertThat(thirdCallMessages.get(2).text()).isEqualTo("长".repeat(120) + "…（已折叠）");
        assertThat(thirdCallMessages.get(4).text()).isEqualTo("设备摘要：AC-2000");
        verify(agentRunRecorder).appendStep(eq(RUN_ID), eq(2), eq(AgentStepType.TOOL), eq("search_knowledge"),
                eq("{\"query\":\"异响\"}"), eq(truncated), eq(AgentStepStatus.OK), anyLong());
    }

    /**
     * 线程上下文：运行期间工具线程拿到显式租户与用户快照，结束后清理不留残留。
     */
    @Test
    @DisplayName("线程上下文：工具线程携带快照，finally 清理上下文")
    void shouldSetContextForToolsAndClearInFinally() {
        TenantContext.clear();
        UserContext.clear();
        stubResponses(
                toolCallResult("", List.of(new AiToolCall("c1", "get_device", "{\"serialNo\":\"SN-1\"}")), 100, 50),
                textResult("处理完成", 50, 20));

        Outcome outcome = runner.run(input("查一下 SN-1"));

        assertThat(outcome.status()).isEqualTo(AgentRunStatus.SUCCESS);
        assertThat(getDeviceTool.capturedTenantId).isEqualTo(TENANT_ID);
        assertThat(getDeviceTool.capturedOperator).isEqualTo(OPERATOR);
        assertThat(TenantContext.get()).isNull();
        assertThat(UserContext.get()).isNull();
    }

    /**
     * 构造默认编排器或替换配置与时钟的编排器。
     *
     * @param properties 测试配置
     * @param clock      测试时钟
     * @return 编排器实例
     */
    private AgentRunner newRunner(AiProperties properties, Clock clock) {
        AgentToolCallHandler toolCallHandler = new AgentToolCallHandler(agentToolRegistry, agentConfirmTokenStore,
                objectMapper);
        return new AgentRunner(aiGateway, toolCallHandler, agentRunRecorder, promptLoader, properties, objectMapper,
                clock);
    }

    /**
     * 按用例参数构造 AI 配置，未用到的分组为 null。
     *
     * @param wallClock          墙钟上限
     * @param maxSteps           步数上限
     * @param maxTokens          token 上限
     * @param failureLimit       连续失败上限
     * @param toolResultMaxLength 工具结果摘要上限
     * @return AI 配置
     */
    private AiProperties properties(Duration wallClock, int maxSteps, int maxTokens, int failureLimit,
            int toolResultMaxLength) {
        AiProperties.Agent agent = new AiProperties.Agent(maxSteps, wallClock, maxTokens, failureLimit, 200000,
                Duration.ofMinutes(5), 2000, toolResultMaxLength, 10);
        return new AiProperties(null, null, null, null, null, null, null, null, agent);
    }

    /**
     * 按顺序为模型调用打桩，同时记录每次传入的消息与调用上下文。
     *
     * @param responses 第 1..n 次模型调用响应；超出次数后返回兜底回答
     */
    private void stubResponses(AiToolChatResult... responses) {
        AtomicInteger index = new AtomicInteger();
        when(aiGateway.chatWithTools(any(AiCallContext.class), anyString(), anyList(), anyList()))
                .thenAnswer(invocation -> {
                    capturedContexts.add(invocation.getArgument(0));
                    capturedMessages.add(new ArrayList<>(invocation.getArgument(2)));
                    int current = index.getAndIncrement();
                    if (current >= responses.length) {
                        return textResult("兜底回答", 1, 1);
                    }
                    return responses[current];
                });
    }

    /**
     * 构造运行入参。
     *
     * @param goal 用户目标
     * @return 运行入参
     */
    private RunInput input(String goal) {
        return new RunInput(RUN_ID, goal, goal, OPERATOR, TENANT);
    }

    /**
     * 构造无工具调用的模型响应。
     *
     * @param text             模型正文
     * @param promptTokens     输入 token
     * @param completionTokens 输出 token
     * @return 模型响应
     */
    private AiToolChatResult textResult(String text, int promptTokens, int completionTokens) {
        return new AiToolChatResult(text, List.of(), "STOP", "qwen-plus", promptTokens, completionTokens, 10L,
                "trace");
    }

    /**
     * 构造带工具调用的模型响应。
     *
     * @param text             模型正文
     * @param toolCalls        工具调用请求
     * @param promptTokens     输入 token
     * @param completionTokens 输出 token
     * @return 模型响应
     */
    private AiToolChatResult toolCallResult(String text, List<AiToolCall> toolCalls, int promptTokens,
            int completionTokens) {
        return new AiToolChatResult(text, toolCalls, "TOOL_EXECUTION", "qwen-plus", promptTokens, completionTokens,
                10L, "trace");
    }

    /**
     * 工具替身：返回可配置结果，并记录执行时的租户与用户快照。
     */
    private static class StubTool implements AgentTool {

        /** 工具名 */
        private final String name;

        /** 工具执行结果，默认 OK */
        private AgentToolResult result = AgentToolResult.ok("工具执行成功");

        /** 执行时观察到的租户 ID */
        private Long capturedTenantId;

        /** 执行时观察到的登录用户 */
        private LoginUser capturedOperator;

        /**
         * 构造工具替身。
         *
         * @param name 工具名
         */
        StubTool(String name) {
            this.name = name;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String description() {
            return "测试工具";
        }

        @Override
        public String parametersSchema() {
            return "{\"type\":\"object\"}";
        }

        @Override
        public boolean isWrite() {
            return false;
        }

        @Override
        public Set<Role> allowedRoles() {
            return Set.of(Role.REPORTER, Role.ENGINEER, Role.SUPERVISOR, Role.ADMIN);
        }

        @Override
        public AgentToolResult execute(AgentToolContext context, JsonNode arguments) {
            capturedTenantId = TenantContext.get();
            capturedOperator = UserContext.get();
            return result;
        }
    }

    /**
     * 可控时钟：供墙钟用例在模型调用期间推进时间。
     */
    private static class MutableClock extends Clock {

        /** 当前时刻 */
        private Instant instant;

        /**
         * 构造固定起始时刻的时钟。
         *
         * @param instant 起始时刻
         */
        MutableClock(Instant instant) {
            this.instant = instant;
        }

        /**
         * 推进时间。
         *
         * @param duration 推进时长
         */
        void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("Asia/Shanghai");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
