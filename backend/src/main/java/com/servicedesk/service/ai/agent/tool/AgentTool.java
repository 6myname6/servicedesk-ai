package com.servicedesk.service.ai.agent.tool;

import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.servicedesk.entity.enums.Role;

/**
 * Agent 工具契约：一个工具的能力声明与执行入口。
 *
 * <p>
 * 属于 AI 编排层的工具抽象，由六个具体工具实现（只读：search_knowledge / get_device /
 * get_ticket；写：create_ticket / assign_ticket / escalate_ticket）。
 * 工具只通过参数声明自身，不直接接触模型协议；暴露裁剪、参数校验与派发统一由
 * {@link AgentToolRegistry} 负责。
 * </p>
 *
 * <p>
 * 实现约束：
 * </p>
 * <ul>
 * <li>参数中的身份字段由注册表统一丢弃，工具内部只使用 {@link AgentToolContext} 中的
 * 服务端身份，不得从 {@code arguments} 读取 userId / tenantId；</li>
 * <li>业务失败、越权或数据范围拦截通过返回 {@link AgentToolResult} 表达，
 * 不向上抛业务异常；越权与跨租户统一返回「未找到」文案；</li>
 * <li>写工具只负责在确认后执行真实写操作，不自行决定是否进入待确认。</li>
 * </ul>
 */
public interface AgentTool {

    /**
     * 工具名，全局唯一，模型按该名称发起调用。
     *
     * @return 工具名，例如 search_knowledge
     */
    String name();

    /**
     * 用途说明，供模型判断何时调用。
     *
     * @return 简洁的中文用途说明
     */
    String description();

    /**
     * 参数 JSON Schema 文本，必须是 JSON 对象。
     *
     * <p>
     * 注册表据此校验模型入参并原样作为 {@code AiToolSpec.parametersSchema} 暴露给模型。
     * </p>
     *
     * @return 参数 JSON Schema 文本
     */
    String parametersSchema();

    /**
     * 是否为写工具。
     *
     * @return true 表示写操作，必须经人工确认后执行；false 表示只读，可直接执行
     */
    boolean isWrite();

    /**
     * 允许调用该工具的角色集合。
     *
     * @return 角色集合，至少包含一个角色
     */
    Set<Role> allowedRoles();

    /**
     * 写工具挂起前预校验并生成人类可读影响说明。
     *
     * <p>
     * 只对写工具在签发确认令牌前调用，禁止写库：返回 {@code OK} 时 {@code summary} 作为待确认卡片
     * 的影响说明；返回 {@code FAILED} 或 {@code BLOCKED} 时说明不进入确认环节，摘要作为
     * observation 回传模型。只读工具不调用本方法。
     * </p>
     *
     * @param context   工具执行上下文，提供租户、运行与当前登录用户快照
     * @param arguments 已校验并丢弃身份参数后的入参 JSON 对象
     * @return 预校验结果；默认返回通用的待确认说明
     */
    default AgentToolResult prepare(AgentToolContext context, JsonNode arguments) {
        return AgentToolResult.ok("即将执行写操作：" + name());
    }

    /**
     * 执行工具。
     *
     * @param context   工具执行上下文，提供租户、运行与当前登录用户快照
     * @param arguments 已校验并丢弃身份参数后的入参 JSON 对象
     * @return 工具结果，状态为 OK / FAILED / BLOCKED
     */
    AgentToolResult execute(AgentToolContext context, JsonNode arguments);
}
