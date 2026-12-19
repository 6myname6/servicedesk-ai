package com.servicedesk.service.ai.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.AgentRun;
import com.servicedesk.entity.AgentStep;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.service.ai.AgentService;
import com.servicedesk.service.ai.impl.AgentRunRecorder;
import com.servicedesk.vo.AgentRunVO;
import com.servicedesk.vo.AgentStepVO;
import com.servicedesk.vo.CitationVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Agent 运行轨迹查询组件：按运行 ID 校验访问权限并装配运行详情与步骤明细。
 *
 * <p>
 * 属于 AI 编排层的查询组件，承接 {@link AgentService#getRun(Long)}：运行发起人与 {@code ADMIN}
 * 可查看；运行不存在、跨租户、非管理员查询他人运行统一 404，不泄露运行存在性。
 * 引用 JSON 与步骤入参 JSON 在此解析为结构化对象，解析失败按空值容错，不向上抛 500。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentRunQueryService {

    /** 运行与步骤落库记录器，提供运行与步骤的租户内查询 */
    private final AgentRunRecorder agentRunRecorder;

    /** JSON 解析器，用于解析运行引用与步骤入参的落库 JSON 文本 */
    private final ObjectMapper objectMapper;

    /**
     * 查询一次工作模式运行的轨迹详情（接口 7.6）。
     *
     * @param runId 运行 ID
     * @return 运行详情，含目标、状态、步数、token 总量、耗时、回答、引用与步骤明细
     * @throws BusinessException 未登录 401、运行不存在或无权查看 404
     */
    public AgentRunVO getRun(Long runId) {
        LoginUser operator = UserContext.getRequired();
        AgentRun run = agentRunRecorder.findRun(runId);
        boolean admin = Role.ADMIN.name().equals(operator.role());
        if (run == null || (!admin && !Objects.equals(run.getUserId(), operator.id()))) {
            // 不存在、跨租户、非管理员查他人运行统一 404，不泄露运行存在性
            throw new BusinessException(404, "运行不存在");
        }
        List<AgentStep> steps = agentRunRecorder.listSteps(run.getId());
        List<AgentStepVO> stepVOs = new ArrayList<>(steps.size());
        for (AgentStep step : steps) {
            stepVOs.add(toStepVO(step));
        }
        return AgentRunVO.builder()
                .runId(run.getId())
                .goal(run.getGoal())
                .status(run.getStatus())
                .stepCount(run.getStepCount() == null ? 0 : run.getStepCount())
                .totalTokens(run.getTotalTokens() == null ? 0 : run.getTotalTokens())
                .latencyMs(run.getLatencyMs() == null ? 0 : run.getLatencyMs())
                .answer(run.getAnswer())
                .citations(parseCitations(run.getCitations()))
                .steps(stepVOs)
                .build();
    }

    /**
     * 把步骤实体装配为步骤视图：入参 JSON 解析为对象，其余字段原样透出。
     *
     * @param step 步骤实体，不会为 null
     * @return 步骤视图
     */
    private AgentStepVO toStepVO(AgentStep step) {
        return AgentStepVO.builder()
                .stepNo(step.getStepNo())
                .type(step.getType())
                .toolName(step.getToolName())
                .arguments(parseArguments(step.getArguments()))
                .resultSummary(step.getResultSummary())
                .status(step.getStatus())
                .latencyMs(step.getLatencyMs())
                .build();
    }

    /**
     * 解析引用列表 JSON 文本，空值、非数组或解析失败按空列表返回。
     *
     * <p>
     * 逐字段用 JSON 节点构造 {@link CitationVO}，不依赖响应对象的反序列化构造器，
     * 避免解析行为随 VO 注解变化而失效。
     * </p>
     *
     * @param json 引用列表 JSON 文本，可为 null
     * @return 引用列表，不会为 null
     */
    private List<CitationVO> parseCitations(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            if (root == null || !root.isArray()) {
                return List.of();
            }
            List<CitationVO> citations = new ArrayList<>(root.size());
            for (JsonNode node : root) {
                citations.add(CitationVO.builder()
                        .articleId(node.hasNonNull("articleId") ? node.get("articleId").asLong() : null)
                        .title(node.hasNonNull("title") ? node.get("title").asText() : null)
                        .chunkId(node.hasNonNull("chunkId") ? node.get("chunkId").asText() : null)
                        .heading(node.hasNonNull("heading") ? node.get("heading").asText() : null)
                        .snippet(node.hasNonNull("snippet") ? node.get("snippet").asText() : null)
                        .score(node.hasNonNull("score") ? node.get("score").asDouble() : null)
                        .build());
            }
            return citations;
        } catch (Exception e) {
            log.warn("agent_run引用JSON解析失败，按空列表返回，error={}", e.getClass().getSimpleName());
            return List.of();
        }
    }

    /**
     * 解析工具入参 JSON 文本为对象，空值、非对象或解析失败按空对象返回。
     *
     * @param json 入参 JSON 文本，可为 null
     * @return 入参对象，不会为 null
     */
    private Map<String, Object> parseArguments(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> arguments = objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {
            });
            return arguments == null ? Map.of() : arguments;
        } catch (Exception e) {
            log.warn("agent_step入参JSON解析失败，按空对象返回，error={}", e.getClass().getSimpleName());
            return Map.of();
        }
    }
}
