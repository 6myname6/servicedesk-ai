package com.servicedesk.common.api;

/**
 * 模型请求的一次工具调用。
 *
 * <p>
 * 属于公共契约层。{@code id} 用于把工具结果与本次调用配对回传模型；
 * {@code arguments} 是模型输出的 JSON 文本，必须由工具注册表做 Schema 校验后再执行，
 * 不得直接信任或拼进 SQL / 提示词。
 * </p>
 *
 * @param id        工具调用 ID，由模型生成，用于配对工具结果消息
 * @param name      模型请求的工具名，可能不存在，需要注册表校验
 * @param arguments 工具入参 JSON 文本，可能非法或缺失必填字段
 */
public record AiToolCall(String id, String name, String arguments) {
}
