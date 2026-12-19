package com.servicedesk.service.ai.agent;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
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
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.service.ai.agent.tool.AgentToolContext;
import com.servicedesk.service.ai.agent.tool.AgentToolRegistry;
import com.servicedesk.service.ai.agent.tool.AgentToolResult;
import com.servicedesk.service.ai.impl.AgentRunRecorder;
import com.servicedesk.service.ai.impl.PromptLoader;
import com.servicedesk.vo.AgentPendingActionVO;
import com.servicedesk.vo.CitationVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Agent 工作模式编排器：有界 ReAct 循环（只读直执 + 写操作挂起待确认）。
 *
 * <p>
 * 属于 AI 编排层。职责边界：循环内做墙钟 / 步数 / token / 连续失败闸门检查，调
 * {@link AiGateway#chatWithTools} 获取模型决策，按需校验并派发只读工具；模型请求写工具时
 * 先做参数与角色校验并生成影响说明，通过后签发确认令牌并挂起为 {@code NEED_CONFIRM}，
 * 绝不直接写库。每一步（LLM 与 TOOL）交给 {@link AgentRunRecorder} 落库，最后返回结构化结果；
 * 不写 {@code agent_run} 终态、不释放并发锁、不记账日配额，这些由 {@code AgentServiceImpl} 负责。
 * </p>
 *
 * <p>
 * IO 与依赖：每次循环 1 次模型调用，每个工具调用 1 次工具执行与 1 次步骤落库；依赖
 * {@link AiGateway}、{@link AgentToolRegistry}、{@link AgentRunRecorder}、{@link PromptLoader}、
 * {@link AiProperties}、{@link ObjectMapper} 与 {@link Clock}。不依赖任何业务 Service。
 * </p>
 *
 * <p>
 * 四条硬约束：
 * </p>
 * <ul>
 * <li>入口线程抓取租户与用户快照，执行前显式写入 {@link TenantContext} / {@link UserContext}，
 * {@code finally} 中恢复进入前的上下文（进入前为空则清理），不依赖 ThreadLocal 自动继承；</li>
 * <li>步数上限同时计入 LLM 与 TOOL 步骤；墙钟、token、连续失败任一超限立即终止并返回可读原因，
 * 已完成步骤全部保留；</li>
 * <li>模型输出的非法 JSON、未知工具、缺失必填、类型不符、枚举非法一律作为 observation 回传模型，
 * 不抛 500、不直接暴露给用户；</li>
 * <li>工具结果回填前按 {@code ai.agent.tool-result-max-length} 截断并标记截断；存在多轮工具结果时，
 * 除最近一轮外的早期观察结果折叠为要点摘要，避免上下文与 token 膨胀。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentRunner {

    /** 早期步骤折叠后的保留长度（字符数） */
    private static final int FOLD_SUMMARY_LENGTH = 120;

    /** 工具结果截断标记 */
    private static final String TRUNCATED_MARKER = "…（结果已截断）";

    /** 早期步骤折叠标记 */
    private static final String FOLDED_MARKER = "…（已折叠）";

    /** 无引用时的空数组 JSON，与接口文档 A.16 一致 */
    private static final String EMPTY_CITATIONS = "[]";

    /** 模型调用链路 ID 前缀，完整格式 {@code agent:{runId}:{stepNo}} */
    private static final String TRACE_PREFIX = "agent:";

    /** 工具结果摘要默认长度上限，配置缺失时兜底 */
    private static final int DEFAULT_TOOL_RESULT_MAX_LENGTH = 800;

    /** AI 网关，统一超时、降级与 llm_call 计量 */
    private final AiGateway aiGateway;

    /** 工具注册表，负责按角色裁剪、参数校验与派发 */
    private final AgentToolRegistry agentToolRegistry;

    /** 运行与步骤落库记录器 */
    private final AgentRunRecorder agentRunRecorder;

    /** 写操作确认令牌存储，负责签发一次性确认凭证 */
    private final AgentConfirmTokenStore agentConfirmTokenStore;

    /** 提示词装载器，读取 prompts/agent.md 的 system 段 */
    private final PromptLoader promptLoader;

    /** AI 配置，提供 Agent 编排硬限制 */
    private final AiProperties aiProperties;

    /** JSON 解析器，解析模型工具入参并汇总引用 JSON */
    private final ObjectMapper objectMapper;

    /** 业务时钟，用于墙钟上限判定，测试可注入可控时钟 */
    private final Clock clock;

    /**
     * 运行入参：一次工作模式运行编排所需的全部服务端快照。
     *
     * @param runId         运行 ID，不能为空，用于步骤落库与模型调用 traceId
     * @param rawGoal       用户目标原文，仅用于日志与审计定位
     * @param rewrittenGoal 预处理改写后的目标，作为首条 user 消息送入模型
     * @param operator      当前登录用户快照，来自服务端上下文
     * @param tenant        租户上下文快照，来自服务端上下文
     */
    public record RunInput(Long runId, String rawGoal, String rewrittenGoal, LoginUser operator,
            TenantSnapshot tenant) {
    }

    /**
     * 租户上下文快照：显式传递给执行线程，禁止依赖 ThreadLocal 自动继承。
     *
     * @param tenantId   租户 ID，不能为空
     * @param tenantType 租户类型：PLATFORM / TENANT
     * @param tenantCode 企业编码
     */
    public record TenantSnapshot(Long tenantId, String tenantType, String tenantCode) {

        /**
         * 紧凑构造器：租户 ID 不能为空。
         */
        public TenantSnapshot {
            Objects.requireNonNull(tenantId, "租户 ID 不能为空");
        }
    }

    /**
     * 运行编排结果：由服务层写入 {@code agent_run} 终态并装配响应。
     *
     * @param status      终态：SUCCESS / FAILED / NEED_CONFIRM
     * @param answer      最终回答；失败时为可读原因，待确认时为 null
     * @param citations   汇总后的知识引用列表，无引用时为空列表
     * @param citationsJson 引用列表 JSON 文本，无引用时为 {@code []}
     * @param stepCount   实际步数，LLM 与 TOOL 步骤均计入
     * @param totalTokens 累计 token 总量
     * @param latencyMs   总耗时（毫秒）
     * @param errorMessage 失败原因，成功或待确认时为 null
     * @param pendingAction 待确认动作，仅 NEED_CONFIRM 时有值
     * @param confirmToken 一次性确认令牌，仅 NEED_CONFIRM 时有值
     */
    public record Outcome(AgentRunStatus status, String answer, List<CitationVO> citations,
            String citationsJson, int stepCount, int totalTokens, long latencyMs, String errorMessage,
            AgentPendingActionVO pendingAction, String confirmToken) {

        /**
         * 构造失败结果，answer 与 errorMessage 同为可读原因。
         *
         * @param reason       可读失败原因
         * @param stepCount    已完成步数
         * @param totalTokens  已消耗 token
         * @param latencyMs    总耗时
         * @param citations    已汇总引用
         * @param citationsJson 引用 JSON 文本
         * @return FAILED 结果
         */
        public static Outcome failure(String reason, int stepCount, int totalTokens, long latencyMs,
                List<CitationVO> citations, String citationsJson) {
            return new Outcome(AgentRunStatus.FAILED, reason, citations == null ? List.of() : List.copyOf(citations),
                    citationsJson == null ? EMPTY_CITATIONS : citationsJson, stepCount, totalTokens, latencyMs,
                    reason, null, null);
        }

        /**
         * 构造待确认结果：不写业务数据，仅返回待确认动作与一次性凭证。
         *
         * @param pendingAction 待确认动作
         * @param confirmToken  确认令牌
         * @param citations     已汇总引用
         * @param citationsJson 引用 JSON 文本
         * @param stepCount     已完成步数
         * @param totalTokens   累计 token
         * @param latencyMs     总耗时
         * @return NEED_CONFIRM 结果
         */
        public static Outcome pending(AgentPendingActionVO pendingAction, String confirmToken,
                List<CitationVO> citations, String citationsJson, int stepCount, int totalTokens,
                long latencyMs) {
            return new Outcome(AgentRunStatus.NEED_CONFIRM, null,
                    citations == null ? List.of() : List.copyOf(citations),
                    citationsJson == null ? EMPTY_CITATIONS : citationsJson, stepCount, totalTokens, latencyMs,
                    null, pendingAction, confirmToken);
        }
    }

    /**
     * 执行一次有界 ReAct 运行（只读闭环）。
     *
     * @param input 运行入参，不能为空；runId 与 rewrittenGoal 不能为空
     * @return 运行结果，不会返回 null
     */
    public Outcome run(RunInput input) {
        Objects.requireNonNull(input, "Agent 运行入参不能为空");
        Objects.requireNonNull(input.runId(), "运行 ID 不能为空");
        Objects.requireNonNull(input.operator(), "当前登录用户不能为空");
        Objects.requireNonNull(input.tenant(), "租户快照不能为空");
        Long previousTenantId = TenantContext.get();
        String previousTenantType = TenantContext.getType();
        String previousTenantCode = TenantContext.getCode();
        LoginUser previousUser = UserContext.get();
        TenantContext.set(input.tenant().tenantId(), input.tenant().tenantType(), input.tenant().tenantCode());
        UserContext.set(input.operator());
        long startNanos = System.nanoTime();
        int stepNo = 0;
        int totalTokens = 0;
        int consecutiveFailures = 0;
        List<CitationVO> citations = new ArrayList<>();
        Set<String> citationKeys = new HashSet<>();
        try {
            String systemPrompt;
            try {
                systemPrompt = promptLoader.loadSection(AiScene.AGENT, PromptLoader.Section.SYSTEM);
            } catch (BusinessException e) {
                log.warn("Agent系统提示词加载失败，runId={}，reason={}", input.runId(), e.getMessage());
                return Outcome.failure("AI 服务暂不可用，请稍后重试", 0, 0, elapsedMs(startNanos), citations,
                        EMPTY_CITATIONS);
            }
            AiProperties.Agent config = aiProperties.agent();
            int maxSteps = config.maxSteps();
            int maxTokens = config.maxTokens();
            int failureLimit = config.consecutiveFailureLimit();
            int resultMaxLength = config.toolResultMaxLength() <= 0 ? DEFAULT_TOOL_RESULT_MAX_LENGTH
                    : config.toolResultMaxLength();
            Instant deadline = clock.instant().plus(config.wallClock());
            List<AiToolSpec> toolSpecs = agentToolRegistry.listSpecs(input.operator());
            List<AiAgentMessage> messages = new ArrayList<>();
            messages.add(AiAgentMessage.user(input.rewrittenGoal() == null ? "" : input.rewrittenGoal()));

            while (true) {
                if (!clock.instant().isBefore(deadline)) {
                    return fail("处理超时，请稍后重试", input.runId(), stepNo, totalTokens, startNanos, citations);
                }
                if (stepNo >= maxSteps) {
                    return fail("问题较复杂，已达最大处理步数，请拆分为更具体的问题后重试",
                            input.runId(), stepNo, totalTokens, startNanos, citations);
                }
                int llmStepNo = stepNo + 1;
                AiCallContext callContext = new AiCallContext(AiScene.AGENT, input.operator().id(),
                        TRACE_PREFIX + input.runId() + ":" + llmStepNo);
                AiToolChatResult modelResult;
                long llmStart = System.nanoTime();
                try {
                    modelResult = aiGateway.chatWithTools(callContext, systemPrompt, foldEarlierRounds(messages),
                            toolSpecs);
                } catch (BusinessException e) {
                    stepNo = llmStepNo;
                    agentRunRecorder.appendStep(input.runId(), stepNo, AgentStepType.LLM, null, null,
                            e.getMessage(), AgentStepStatus.FAILED, elapsedMs(llmStart));
                    consecutiveFailures++;
                    if (consecutiveFailures >= failureLimit) {
                        return fail(e.getMessage(), input.runId(), stepNo, totalTokens, startNanos, citations);
                    }
                    continue;
                } catch (RuntimeException e) {
                    log.error("Agent模型调用异常，runId={}，stepNo={}", input.runId(), llmStepNo, e);
                    stepNo = llmStepNo;
                    agentRunRecorder.appendStep(input.runId(), stepNo, AgentStepType.LLM, null, null,
                            "AI 服务暂时不可用，请稍后重试", AgentStepStatus.FAILED, elapsedMs(llmStart));
                    consecutiveFailures++;
                    if (consecutiveFailures >= failureLimit) {
                        return fail("AI 服务暂时不可用，请稍后重试", input.runId(), stepNo, totalTokens,
                                startNanos, citations);
                    }
                    continue;
                }
                long llmLatency = elapsedMs(llmStart);
                stepNo = llmStepNo;
                totalTokens += Math.max(0, modelResult.promptTokens()) + Math.max(0, modelResult.completionTokens());
                String llmSummary = modelResult.hasToolCalls()
                        ? "请求调用工具：" + modelResult.toolCalls().stream()
                                .map(call -> call.name() == null ? "" : call.name())
                                .collect(Collectors.joining("、"))
                        : "生成最终回答";
                agentRunRecorder.appendStep(input.runId(), stepNo, AgentStepType.LLM, null, null, llmSummary,
                        AgentStepStatus.OK, llmLatency);
                consecutiveFailures = 0;
                if (totalTokens > maxTokens) {
                    return fail("本次处理消耗超出限制，请拆分为更具体的问题后重试",
                            input.runId(), stepNo, totalTokens, startNanos, citations);
                }
                if (!clock.instant().isBefore(deadline)) {
                    return fail("处理超时，请稍后重试", input.runId(), stepNo, totalTokens, startNanos, citations);
                }
                if (!modelResult.hasToolCalls()) {
                    String answer = modelResult.text() == null ? "" : modelResult.text().strip();
                    if (answer.isEmpty()) {
                        return fail("AI 未生成有效回答，请稍后重试", input.runId(), stepNo, totalTokens,
                                startNanos, citations);
                    }
                    return success(answer, citations, stepNo, totalTokens, elapsedMs(startNanos));
                }
                messages.add(AiAgentMessage.assistant(modelResult.text(), modelResult.toolCalls()));
                for (AiToolCall call : modelResult.toolCalls()) {
                    if (!clock.instant().isBefore(deadline)) {
                        return fail("处理超时，请稍后重试", input.runId(), stepNo, totalTokens, startNanos, citations);
                    }
                    if (stepNo >= maxSteps) {
                        return fail("问题较复杂，已达最大处理步数，请拆分为更具体的问题后重试",
                                input.runId(), stepNo, totalTokens, startNanos, citations);
                    }
                    stepNo++;
                    ToolCallResolution resolution = processToolCall(input, call, stepNo, citations, citationKeys,
                            resultMaxLength);
                    agentRunRecorder.appendStep(input.runId(), stepNo, AgentStepType.TOOL, call.name(),
                            resolution.argumentsJson(), resolution.observation(), resolution.status(),
                            resolution.latencyMs());
                    if (resolution.pendingAction() != null) {
                        // 写操作挂起：本轮立即停止，不再继续调用模型或后续工具，等待人工确认
                        return Outcome.pending(resolution.pendingAction(), resolution.confirmToken(),
                                citations, citationsJson(citations), stepNo, totalTokens,
                                elapsedMs(startNanos));
                    }
                    messages.add(AiAgentMessage.tool(call.id(), call.name(), resolution.observation()));
                    if (resolution.status() == AgentStepStatus.OK) {
                        consecutiveFailures = 0;
                    } else {
                        consecutiveFailures++;
                        if (consecutiveFailures >= failureLimit) {
                            return fail("工具连续执行失败，请稍后重试", input.runId(), stepNo, totalTokens,
                                    startNanos, citations);
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            log.error("Agent运行出现未预期异常，runId={}", input.runId(), e);
            return Outcome.failure("AI 处理出现异常，请稍后重试", stepNo, totalTokens, elapsedMs(startNanos),
                    citations, citationsJson(citations));
        } finally {
            restoreContext(previousTenantId, previousTenantType, previousTenantCode, previousUser);
        }
    }

    /**
     * 解析、校验并执行单次工具调用。
     *
     * <p>
     * 非法 JSON、参数校验失败均返回 {@code FAILED} 观察结果且不抛异常；角色不足由注册表返回
     * {@code BLOCKED}；写工具先经注册表预校验并生成影响说明，通过后签发确认令牌并返回待确认动作，
     * 绝不直接执行写库；预校验失败时把拒绝原因作为 observation 回传模型。只读工具成功且带
     * 结构化引用时按 chunkId 去重后收入汇总列表。
     * </p>
     *
     * @param input         运行入参
     * @param call          模型请求的工具调用
     * @param toolStepNo    本次工具步骤序号
     * @param citations     引用汇总列表，命中时追加
     * @param citationKeys  已收录引用的去重键
     * @param resultMaxLength 工具结果摘要长度上限
     * @return 工具调用处理结果
     */
    private ToolCallResolution processToolCall(RunInput input, AiToolCall call, int toolStepNo,
            List<CitationVO> citations, Set<String> citationKeys, int resultMaxLength) {
        JsonNode argumentsNode;
        String argumentsJson = null;
        String rawArguments = call.arguments();
        try {
            if (rawArguments == null || rawArguments.isBlank()) {
                argumentsNode = objectMapper.createObjectNode();
            } else {
                argumentsNode = objectMapper.readTree(rawArguments);
            }
            if (argumentsNode != null && !argumentsNode.isNull()) {
                argumentsJson = argumentsNode.toString();
            }
        } catch (JsonProcessingException e) {
            return new ToolCallResolution(AgentStepStatus.FAILED, null,
                    "参数校验失败（400）：工具入参不是合法 JSON", 0L, null, null);
        }
        AgentToolRegistry.ValidatedToolCall validated = agentToolRegistry.validateAndNormalize(call.name(),
                argumentsNode);
        if (!validated.isValid()) {
            return new ToolCallResolution(AgentStepStatus.FAILED, argumentsJson,
                    "参数校验失败（400）：" + validated.error(), 0L, null, null);
        }
        AgentToolContext toolContext = new AgentToolContext(input.tenant().tenantId(), input.runId(), toolStepNo,
                input.operator());
        if (validated.tool().isWrite()) {
            return prepareWriteToolCall(input, call, toolContext, validated, resultMaxLength);
        }
        long toolStart = System.nanoTime();
        AgentToolResult result;
        try {
            result = agentToolRegistry.execute(call.name(), toolContext, validated.arguments());
        } catch (RuntimeException e) {
            log.error("Agent工具执行异常，runId={}，stepNo={}，tool={}", input.runId(), toolStepNo, call.name(), e);
            result = AgentToolResult.failed("工具执行失败，请稍后重试。", "工具执行异常");
        }
        long toolLatency = elapsedMs(toolStart);
        if (result.status() == AgentStepStatus.OK && result.structured() instanceof List<?> structured) {
            for (Object item : structured) {
                if (item instanceof CitationVO citation
                        && (citation.getChunkId() == null || citationKeys.add(citation.getChunkId()))) {
                    citations.add(citation);
                }
            }
        }
        String observation = truncate(result.summary(), resultMaxLength);
        return new ToolCallResolution(result.status(), validated.arguments().toString(), observation, toolLatency,
                null, null);
    }

    /**
     * 处理写工具调用：预校验通过后签发一次性确认令牌并返回待确认动作，不执行写库。
     *
     * @param input           运行入参
     * @param call            模型请求的工具调用
     * @param toolContext     工具执行上下文
     * @param validated       已通过参数校验的工具调用
     * @param resultMaxLength 工具结果摘要长度上限
     * @return 工具调用处理结果；待确认时携带待确认动作与令牌
     */
    private ToolCallResolution prepareWriteToolCall(RunInput input, AiToolCall call, AgentToolContext toolContext,
            AgentToolRegistry.ValidatedToolCall validated, int resultMaxLength) {
        long prepareStart = System.nanoTime();
        AgentToolResult prepared = agentToolRegistry.prepare(call.name(), toolContext, validated.arguments());
        long prepareLatency = elapsedMs(prepareStart);
        if (prepared.status() != AgentStepStatus.OK) {
            return new ToolCallResolution(prepared.status(), validated.arguments().toString(),
                    truncate(prepared.summary(), resultMaxLength), prepareLatency, null, null);
        }
        String confirmToken;
        try {
            confirmToken = agentConfirmTokenStore.issue(input.runId(), call.name(), validated.arguments());
        } catch (RuntimeException e) {
            log.error("Agent确认令牌签发失败，runId={}，stepNo={}，tool={}", input.runId(), toolContext.stepNo(),
                    call.name(), e);
            return new ToolCallResolution(AgentStepStatus.FAILED, validated.arguments().toString(),
                    "确认流程暂不可用，请稍后重试", prepareLatency, null, null);
        }
        Map<String, Object> argumentsMap = objectMapper.convertValue(validated.arguments(),
                new TypeReference<Map<String, Object>>() {
                });
        AgentPendingActionVO pendingAction = AgentPendingActionVO.builder()
                .toolName(call.name())
                .arguments(argumentsMap)
                .summary(prepared.summary())
                .build();
        String observation = truncate("等待人工确认：" + prepared.summary(), resultMaxLength);
        return new ToolCallResolution(AgentStepStatus.OK, validated.arguments().toString(), observation,
                prepareLatency, pendingAction, confirmToken);
    }

    /**
     * 折叠早期步骤：保留最近一轮工具往返完整内容，更早的 assistant 正文与工具结果裁剪为要点摘要。
     *
     * <p>
     * 只缩短文本，不删除 assistant 的 toolCalls 与对应 TOOL 消息，保证模型协议中调用 ID 配对完整。
     * </p>
     *
     * @param messages 当前完整消息列表
     * @return 折叠后的消息列表；不足两轮工具往返回原列表
     */
    private List<AiAgentMessage> foldEarlierRounds(List<AiAgentMessage> messages) {
        List<Integer> roundStarts = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            AiAgentMessage message = messages.get(i);
            if (message.role() == AiAgentMessage.Role.ASSISTANT && !message.toolCalls().isEmpty()) {
                roundStarts.add(i);
            }
        }
        if (roundStarts.size() <= 1) {
            return messages;
        }
        int lastRoundStart = roundStarts.get(roundStarts.size() - 1);
        List<AiAgentMessage> folded = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            AiAgentMessage message = messages.get(i);
            if (i < lastRoundStart && message.role() == AiAgentMessage.Role.TOOL) {
                folded.add(AiAgentMessage.tool(message.toolCallId(), message.toolName(), foldText(message.text())));
            } else if (i < lastRoundStart && message.role() == AiAgentMessage.Role.ASSISTANT) {
                folded.add(AiAgentMessage.assistant(foldText(message.text()), message.toolCalls()));
            } else {
                folded.add(message);
            }
        }
        return folded;
    }

    /**
     * 把文本裁剪为折叠摘要长度并追加折叠标记。
     *
     * @param text 原文，可为 null
     * @return 折叠后的文本
     */
    private String foldText(String text) {
        if (text == null) {
            return "";
        }
        String stripped = text.strip();
        if (stripped.length() <= FOLD_SUMMARY_LENGTH) {
            return stripped;
        }
        return stripped.substring(0, FOLD_SUMMARY_LENGTH) + FOLDED_MARKER;
    }

    /**
     * 按上限截断工具结果摘要并追加截断标记。
     *
     * @param text      原摘要，可为 null
     * @param maxLength 上限长度，须为正数
     * @return 截断后的摘要
     */
    private String truncate(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        if (maxLength <= 0 || text.length() <= maxLength) {
            return text;
        }
        return text.substring(0, maxLength) + TRUNCATED_MARKER;
    }

    /**
     * 构造成功结果并序列化引用列表。
     *
     * @param answer     最终回答
     * @param citations  引用列表
     * @param stepCount  实际步数
     * @param totalTokens 累计 token
     * @param latencyMs  总耗时
     * @return SUCCESS 结果
     */
    private Outcome success(String answer, List<CitationVO> citations, int stepCount, int totalTokens,
            long latencyMs) {
        return new Outcome(AgentRunStatus.SUCCESS, answer, List.copyOf(citations), citationsJson(citations),
                stepCount, totalTokens, latencyMs, null, null, null);
    }

    /**
     * 构造失败结果并记录终止日志。
     *
     * @param reason     可读终止原因
     * @param runId      运行 ID
     * @param stepCount  已完成步数
     * @param totalTokens 已消耗 token
     * @param startNanos 起始纳秒
     * @param citations  已汇总引用
     * @return FAILED 结果
     */
    private Outcome fail(String reason, Long runId, int stepCount, int totalTokens, long startNanos,
            List<CitationVO> citations) {
        log.warn("Agent运行终止，runId={}，stepCount={}，totalTokens={}，reason={}", runId, stepCount, totalTokens,
                reason);
        return Outcome.failure(reason, stepCount, totalTokens, elapsedMs(startNanos), citations,
                citationsJson(citations));
    }

    /**
     * 序列化引用列表为 JSON 文本；序列化失败按空数组兜底，不打断已完成的运行。
     *
     * @param citations 引用列表
     * @return JSON 文本
     */
    private String citationsJson(List<CitationVO> citations) {
        if (citations == null || citations.isEmpty()) {
            return EMPTY_CITATIONS;
        }
        try {
            return objectMapper.writeValueAsString(citations);
        } catch (JsonProcessingException e) {
            log.warn("Agent引用序列化失败，按空数组兜底，error={}", e.getClass().getSimpleName());
            return EMPTY_CITATIONS;
        }
    }

    /**
     * 计算从起始纳秒到现在的毫秒数。
     *
     * @param startNanos 起始纳秒
     * @return 耗时毫秒
     */
    private long elapsedMs(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    /**
     * 恢复进入前的线程上下文；进入前为空时清理，避免线程复用时串租户或串身份。
     *
     * @param tenantId   进入前租户 ID，可为 null
     * @param tenantType 进入前租户类型
     * @param tenantCode 进入前企业编码
     * @param user       进入前登录用户，可为 null
     */
    private void restoreContext(Long tenantId, String tenantType, String tenantCode, LoginUser user) {
        if (tenantId == null) {
            TenantContext.clear();
        } else {
            TenantContext.set(tenantId, tenantType, tenantCode);
        }
        if (user == null) {
            UserContext.clear();
        } else {
            UserContext.set(user);
        }
    }

    /**
     * 单次工具调用的处理结果。
     *
     * @param status        步骤状态：OK / FAILED / BLOCKED
     * @param argumentsJson 归一化后的入参 JSON，非法 JSON 时为 null
     * @param observation   回填模型并落库的观察摘要
     * @param latencyMs     工具预处理或执行耗时（毫秒）
     * @param pendingAction 待确认动作，仅挂起写工具时有值
     * @param confirmToken  一次性确认令牌，仅挂起写工具时有值
     */
    private record ToolCallResolution(AgentStepStatus status, String argumentsJson, String observation,
            long latencyMs, AgentPendingActionVO pendingAction, String confirmToken) {
    }
}
