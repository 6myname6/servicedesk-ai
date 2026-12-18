package com.servicedesk.common.api;

import java.util.List;
import java.util.Objects;

/**
 * Agent 多步编排中的一条消息，用于在模型与工具之间往返。
 *
 * <p>
 * 属于公共契约层，屏蔽底层模型 SDK 的消息类型。角色与字段对应关系：
 * </p>
 * <ul>
 * <li>{@link Role#SYSTEM}：系统提示词，只放 {@code text}；</li>
 * <li>{@link Role#USER}：用户目标或工具观察结果之外的用户输入，只放 {@code text}；</li>
 * <li>{@link Role#ASSISTANT}：模型输出，{@code text} 与 {@code toolCalls} 至少一项；</li>
 * <li>{@link Role#TOOL}：工具执行结果，{@code toolCallId} 对应发起调用的 ID，{@code toolName} 为工具名，
 * {@code text} 为摘要后的观察结果。</li>
 * </ul>
 *
 * @param role       消息角色，不能为空
 * @param text       消息正文，TOOL 角色为工具结果摘要，可空
 * @param toolCallId 工具调用 ID，仅 TOOL 角色使用
 * @param toolName   工具名，仅 TOOL 角色使用
 * @param toolCalls  模型请求的工具调用列表，仅 ASSISTANT 角色使用，为空时归一为空列表
 */
public record AiAgentMessage(Role role, String text, String toolCallId, String toolName,
        List<AiToolCall> toolCalls) {

    /**
     * 消息角色（4 种），与模型协议中的角色一一对应。
     */
    public enum Role {

        /** 系统提示词 */
        SYSTEM,

        /** 用户输入 */
        USER,

        /** 模型输出，可携带工具调用请求 */
        ASSISTANT,

        /** 工具执行结果 */
        TOOL
    }

    /**
     * 紧凑构造器：角色不能为空，工具调用列表归一为不可变列表。
     */
    public AiAgentMessage {
        Objects.requireNonNull(role, "消息角色不能为空");
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }

    /**
     * 构造系统消息。
     *
     * @param text 系统提示词
     * @return SYSTEM 角色消息
     */
    public static AiAgentMessage system(String text) {
        return new AiAgentMessage(Role.SYSTEM, text, null, null, List.of());
    }

    /**
     * 构造用户消息。
     *
     * @param text 用户输入
     * @return USER 角色消息
     */
    public static AiAgentMessage user(String text) {
        return new AiAgentMessage(Role.USER, text, null, null, List.of());
    }

    /**
     * 构造模型输出消息。
     *
     * @param text      模型正文，可为空
     * @param toolCalls 模型请求的工具调用列表，可为空
     * @return ASSISTANT 角色消息
     */
    public static AiAgentMessage assistant(String text, List<AiToolCall> toolCalls) {
        return new AiAgentMessage(Role.ASSISTANT, text, null, null, toolCalls);
    }

    /**
     * 构造工具结果消息。
     *
     * @param toolCallId 对应发起调用的 ID
     * @param toolName   工具名
     * @param text       工具结果摘要
     * @return TOOL 角色消息
     */
    public static AiAgentMessage tool(String toolCallId, String toolName, String text) {
        return new AiAgentMessage(Role.TOOL, text, toolCallId, toolName, List.of());
    }
}
