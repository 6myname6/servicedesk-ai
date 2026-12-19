package com.servicedesk.service.ai.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicedesk.common.api.AiToolCall;
import com.servicedesk.common.api.AiToolSpec;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.entity.enums.AgentStepStatus;
import com.servicedesk.service.ai.agent.tool.AgentToolContext;
import com.servicedesk.service.ai.agent.tool.AgentToolRegistry;
import com.servicedesk.service.ai.agent.tool.AgentToolResult;
import com.servicedesk.vo.AgentPendingActionVO;
import com.servicedesk.vo.CitationVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Agent 工具调用处理器：向模型提供按角色裁剪的工具清单，解析并校验模型请求的工具入参，
 * 派发只读工具执行，或为写工具生成影响说明并签发待确认令牌。
 *
 * <p>
 * 属于 AI 编排层的工具调用支撑组件。职责边界：不判断步数、墙钟、token 与连续失败闸门，
 * 不写运行终态与步骤落库，这些由 {@link AgentRunner} 负责。三条硬约束：
 * </p>
 *
 * <ul>
 * <li>非法 JSON、未知工具、缺失必填、类型不符、枚举非法一律返回 {@code FAILED} 结果作为
 * observation 回传模型，不抛 500、不直接暴露给用户；</li>
 * <li>写工具只做参数与角色预校验并签发一次性确认令牌，绝不直接执行写库；</li>
 * <li>工具结果回填前按 {@code resultMaxLength} 截断并标记截断，知识引用以结构化列表返回。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentToolCallHandler {

    /** 工具结果截断标记 */
    private static final String TRUNCATED_MARKER = "…（结果已截断）";

    /** 工具注册表，负责按角色裁剪、参数校验与派发 */
    private final AgentToolRegistry agentToolRegistry;

    /** 写操作确认令牌存储，负责签发一次性确认凭证 */
    private final AgentConfirmTokenStore agentConfirmTokenStore;

    /** JSON 解析器，解析模型工具入参并转换待确认动作入参 */
    private final ObjectMapper objectMapper;

    /**
     * 按当前登录用户角色裁剪暴露给模型的工具清单。
     *
     * @param operator 当前登录用户快照
     * @return 工具定义列表
     */
    public List<AiToolSpec> listSpecs(LoginUser operator) {
        return agentToolRegistry.listSpecs(operator);
    }

    /**
     * 解析、校验并执行（或挂起）单次工具调用。
     *
     * <p>
     * 非法 JSON、参数校验失败均返回 {@code FAILED} 观察结果且不抛异常；角色不足由注册表返回
     * {@code BLOCKED}；写工具先经注册表预校验并生成影响说明，通过后签发确认令牌并返回待确认动作，
     * 绝不直接执行写库；预校验失败时把拒绝原因作为 observation 回传模型。只读工具成功且带
     * 结构化引用时随结果返回引用列表，由调用方按 {@code chunkId} 去重汇总。
     * </p>
     *
     * @param call            模型请求的工具调用
     * @param toolContext     工具执行上下文（租户、运行 ID、步序号与操作者快照）
     * @param resultMaxLength 工具结果摘要长度上限
     * @return 工具调用处理结果
     */
    public ToolCallResolution handle(AiToolCall call, AgentToolContext toolContext, int resultMaxLength) {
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
                    "参数校验失败（400）：工具入参不是合法 JSON", 0L, null, null, List.of());
        }
        AgentToolRegistry.ValidatedToolCall validated = agentToolRegistry.validateAndNormalize(call.name(),
                argumentsNode);
        if (!validated.isValid()) {
            return new ToolCallResolution(AgentStepStatus.FAILED, argumentsJson,
                    "参数校验失败（400）：" + validated.error(), 0L, null, null, List.of());
        }
        if (validated.tool().isWrite()) {
            return prepareWriteToolCall(call, toolContext, validated, resultMaxLength);
        }
        long toolStart = System.nanoTime();
        AgentToolResult result;
        try {
            result = agentToolRegistry.execute(call.name(), toolContext, validated.arguments());
        } catch (RuntimeException e) {
            log.error("Agent工具执行异常，runId={}，stepNo={}，tool={}", toolContext.runId(), toolContext.stepNo(),
                    call.name(), e);
            result = AgentToolResult.failed("工具执行失败，请稍后重试。", "工具执行异常");
        }
        long toolLatency = elapsedMs(toolStart);
        List<CitationVO> citations = new ArrayList<>();
        if (result.status() == AgentStepStatus.OK && result.structured() instanceof List<?> structured) {
            for (Object item : structured) {
                if (item instanceof CitationVO citation) {
                    citations.add(citation);
                }
            }
        }
        String observation = truncate(result.summary(), resultMaxLength);
        return new ToolCallResolution(result.status(), validated.arguments().toString(), observation, toolLatency,
                null, null, citations);
    }

    /**
     * 处理写工具调用：预校验通过后签发一次性确认令牌并返回待确认动作，不执行写库。
     *
     * @param call            模型请求的工具调用
     * @param toolContext     工具执行上下文
     * @param validated       已通过参数校验的工具调用
     * @param resultMaxLength 工具结果摘要长度上限
     * @return 工具调用处理结果；待确认时携带待确认动作与令牌
     */
    private ToolCallResolution prepareWriteToolCall(AiToolCall call, AgentToolContext toolContext,
            AgentToolRegistry.ValidatedToolCall validated, int resultMaxLength) {
        long prepareStart = System.nanoTime();
        AgentToolResult prepared = agentToolRegistry.prepare(call.name(), toolContext, validated.arguments());
        long prepareLatency = elapsedMs(prepareStart);
        if (prepared.status() != AgentStepStatus.OK) {
            return new ToolCallResolution(prepared.status(), validated.arguments().toString(),
                    truncate(prepared.summary(), resultMaxLength), prepareLatency, null, null, List.of());
        }
        String confirmToken;
        try {
            confirmToken = agentConfirmTokenStore.issue(toolContext.runId(), call.name(), validated.arguments());
        } catch (RuntimeException e) {
            log.error("Agent确认令牌签发失败，runId={}，stepNo={}，tool={}", toolContext.runId(),
                    toolContext.stepNo(), call.name(), e);
            return new ToolCallResolution(AgentStepStatus.FAILED, validated.arguments().toString(),
                    "确认流程暂不可用，请稍后重试", prepareLatency, null, null, List.of());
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
                prepareLatency, pendingAction, confirmToken, List.of());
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
     * 计算工具预处理或执行耗时。
     *
     * @param startNanos 起始纳秒
     * @return 耗时毫秒
     */
    private long elapsedMs(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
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
     * @param citations     只读工具返回的结构化引用，未命中时为空列表
     */
    public record ToolCallResolution(AgentStepStatus status, String argumentsJson, String observation,
            long latencyMs, AgentPendingActionVO pendingAction, String confirmToken, List<CitationVO> citations) {
    }
}
