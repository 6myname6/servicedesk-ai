package com.servicedesk.service.ai.agent.tool;

import java.util.List;
import java.util.Set;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.servicedesk.common.config.AiProperties;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.service.support.KbRetriever;
import com.servicedesk.vo.CitationVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 知识检索只读工具（{@code search_knowledge}，接口文档附录 A.19）。
 *
 * <p>
 * 属于 Agent 工具层，只读、可直接执行。复用 005 交付的知识检索链 {@link KbRetriever}，
 * 不直接持有 Qdrant 客户端：命中引用放入 {@link AgentToolResult#structured()} 供编排层汇总到
 * {@code agent_run.citations}，{@code summary} 只放标题与片段摘要回填模型并落步骤摘要。
 * </p>
 *
 * <p>
 * IO 与失败口径：每次调用执行一次向量化与 Qdrant 混合检索；检索服务不可用（异常 / 503）时返回
 * {@code FAILED} 并附「知识检索暂不可用」observation，不使整次 Agent 运行 500。
 * 参数非法（query 空白、topK 越界或非正整数）按 400 observation 回传模型，不抛异常。
 * </p>
 *
 * <p>
 * 依赖方向：只依赖 {@link KbRetriever}、{@link AiProperties}，不依赖业务 Service，不写库。
 * </p>
 */
@Slf4j
@Component
@Order(1)
@RequiredArgsConstructor
public class SearchKnowledgeTool implements AgentTool {

    /** 工具名，与接口文档附录 A.19 一致 */
    public static final String TOOL_NAME = "search_knowledge";

    /** 默认返回条数，与接口文档 7.3 口径一致 */
    private static final int DEFAULT_TOP_K = 5;

    /** 检索服务不可用时回传模型与落库的摘要 */
    private static final String UNAVAILABLE_SUMMARY = "知识检索暂不可用，请稍后重试或转人工处理。";

    /** 知识检索链，负责向量化与 Qdrant 混合检索 */
    private final KbRetriever kbRetriever;

    /** AI 配置，提供知识检索工具允许的最大 topK */
    private final AiProperties aiProperties;

    @Override
    public String name() {
        return TOOL_NAME;
    }

    @Override
    public String description() {
        return "检索售后服务知识库，覆盖设备手册、处理流程、SLA 规则与政策条款；"
                + "涉及这些内容的问题必须先调用本工具再作答。";
    }

    @Override
    public String parametersSchema() {
        int maxTopK = aiProperties.agent().maxToolTopK();
        return """
                {
                  "type": "object",
                  "properties": {
                    "query": {"type": "string", "description": "检索问题，保留设备型号、错误码、工单号等专业术语"},
                    "topK": {"type": "number", "description": "返回条数，默认 5，取值 1-__MAX__"}
                  },
                  "required": ["query"]
                }
                """.replace("__MAX__", String.valueOf(maxTopK));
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
        JsonNode queryNode = arguments.get("query");
        String query = queryNode != null && queryNode.isTextual() ? queryNode.asText().strip() : "";
        if (query.isEmpty()) {
            return AgentToolResult.failed("参数校验失败（400）：query 不能为空", "query 为空");
        }
        int topK = DEFAULT_TOP_K;
        JsonNode topKNode = arguments.get("topK");
        if (topKNode != null && !topKNode.isNull()) {
            if (!topKNode.isNumber() || topKNode.asDouble() != Math.floor(topKNode.asDouble())) {
                return AgentToolResult.failed("参数校验失败（400）：topK 必须为正整数", "topK 非正整数");
            }
            topK = topKNode.asInt();
            int maxTopK = aiProperties.agent().maxToolTopK();
            if (topK < 1 || topK > maxTopK) {
                return AgentToolResult.failed(
                        "参数校验失败（400）：topK 取值范围为 1-" + maxTopK + "，当前值：" + topK,
                        "topK 越界");
            }
        }
        List<CitationVO> citations;
        try {
            citations = kbRetriever.retrieve(query, topK);
        } catch (RuntimeException e) {
            // 检索链不可用按 observation 返回，不让工具异常把整次运行打成 500
            log.warn("知识检索工具执行失败，按不可用返回，runId={}，stepNo={}", context.runId(), context.stepNo(), e);
            return AgentToolResult.failed(UNAVAILABLE_SUMMARY, "知识检索服务不可用");
        }
        if (citations == null) {
            citations = List.of();
        }
        if (citations.isEmpty()) {
            return AgentToolResult.ok("知识库未检索到与「" + query + "」相关的内容。", citations);
        }
        StringBuilder summary = new StringBuilder("知识库命中 ").append(citations.size()).append(" 条资料：");
        int index = 1;
        for (CitationVO citation : citations) {
            summary.append('\n').append(index++).append(". 《").append(citation.getTitle()).append("》");
            if (citation.getHeading() != null && !citation.getHeading().isBlank()) {
                summary.append(' ').append(citation.getHeading());
            }
            if (citation.getSnippet() != null && !citation.getSnippet().isBlank()) {
                summary.append('：').append(citation.getSnippet());
            }
        }
        return AgentToolResult.ok(summary.toString(), citations);
    }
}
