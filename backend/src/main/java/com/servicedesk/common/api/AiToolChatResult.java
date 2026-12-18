package com.servicedesk.common.api;

import java.util.List;

/**
 * 带工具定义的模型调用结果。
 *
 * <p>
 * 属于公共契约层，是 {@code AiGateway#chatWithTools} 的返回值。
 * {@code text} 为模型正文，{@code toolCalls} 为模型请求的工具调用；
 * 两者可能同时存在，由编排层判断：有工具调用先执行工具，无工具调用即视为收敛。
 * </p>
 *
 * @param text             模型输出正文，可为空
 * @param toolCalls        模型请求的工具调用列表，无调用时为空列表
 * @param finishReason     模型结束原因，例如 STOP / TOOL_EXECUTION，可空
 * @param model            实际调用的模型名
 * @param promptTokens     输入 token 数，未知时为 0
 * @param completionTokens 输出 token 数，未知时为 0
 * @param latencyMs        调用耗时（毫秒）
 * @param traceId          链路 ID，原样回传调用上下文的值
 */
public record AiToolChatResult(String text, List<AiToolCall> toolCalls, String finishReason, String model,
        int promptTokens, int completionTokens, long latencyMs, String traceId) {

    /**
     * 紧凑构造器：工具调用列表归一为不可变列表，无调用时为空列表。
     */
    public AiToolChatResult {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }

    /**
     * 判断本次模型响应是否请求了工具调用。
     *
     * @return true 表示存在至少一个工具调用
     */
    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }
}
