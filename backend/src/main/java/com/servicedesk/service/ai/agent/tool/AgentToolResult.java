package com.servicedesk.service.ai.agent.tool;

import java.util.Objects;

import com.servicedesk.entity.enums.AgentStepStatus;

/**
 * 工具执行结果：模型可见的结果摘要与结构化数据的分离载体。
 *
 * <p>
 * 属于 AI 编排层的工具契约。{@code summary} 回填给模型并落步骤摘要；
 * {@code structured} 放引用等结构化数据，不进入模型上下文；{@code error} 为可读错误摘要，
 * 成功时为 null。状态取值复用 {@link AgentStepStatus}，保证步骤落库与对外口径一致。
 * </p>
 *
 * @param status     执行状态：OK / FAILED / BLOCKED
 * @param summary    给模型与落库的结果摘要，不落完整工具响应
 * @param structured 结构化数据，例如知识检索的引用列表，可为 null
 * @param error      可读错误摘要，成功时为 null
 */
public record AgentToolResult(AgentStepStatus status, String summary, Object structured, String error) {

    /**
     * 紧凑构造器：状态不能为空，摘要为 null 时归一为空串。
     */
    public AgentToolResult {
        Objects.requireNonNull(status, "工具结果状态不能为空");
        summary = summary == null ? "" : summary;
    }

    /**
     * 构造无结构化数据的成功结果。
     *
     * @param summary 结果摘要
     * @return OK 结果
     */
    public static AgentToolResult ok(String summary) {
        return new AgentToolResult(AgentStepStatus.OK, summary, null, null);
    }

    /**
     * 构造带结构化数据的成功结果。
     *
     * @param summary    结果摘要
     * @param structured 结构化数据，例如引用列表
     * @return OK 结果
     */
    public static AgentToolResult ok(String summary, Object structured) {
        return new AgentToolResult(AgentStepStatus.OK, summary, structured, null);
    }

    /**
     * 构造执行失败结果，错误摘要将作为 observation 回传模型。
     *
     * @param summary 给模型的结果摘要
     * @param error   可读错误摘要
     * @return FAILED 结果
     */
    public static AgentToolResult failed(String summary, String error) {
        return new AgentToolResult(AgentStepStatus.FAILED, summary, null, error);
    }

    /**
     * 构造被拦截结果，用于角色不足、越权或跨租户访问。
     *
     * @param summary 给模型的结果摘要
     * @param error   可读拦截原因
     * @return BLOCKED 结果
     */
    public static AgentToolResult blocked(String summary, String error) {
        return new AgentToolResult(AgentStepStatus.BLOCKED, summary, null, error);
    }
}
