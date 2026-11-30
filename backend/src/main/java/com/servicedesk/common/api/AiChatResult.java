package com.servicedesk.common.api;

/**
 * AiChatResult 调用AI模型的响应结果
 * 
 * @param context          调用上下文
 * @param model            模型名称
 * @param promptTokens     提示词token数
 * @param completionTokens 完成token数
 * @param latencyMs        响应延迟时间
 * @param traceId          跟踪ID
 */
public record AiChatResult(String context, String model, int promptTokens,
                int completionTokens, long latencyMs, String traceId) {

}
