package com.servicedesk.common.api;

import java.util.Objects;

/**
 * 工具定义：向模型暴露的能力说明与参数 Schema。
 *
 * <p>
 * 属于公共契约层，是 {@code AiGateway#chatWithTools} 的入参元素。
 * 只描述工具名、用途与参数结构，不携带执行逻辑与只读/写属性；
 * 只读/写与角色校验由 Agent 工具注册表负责，不进入模型协议。
 * </p>
 *
 * @param name             工具名，例如 search_knowledge / create_ticket
 * @param description      用途说明，供模型判断何时调用
 * @param parametersSchema 参数 JSON Schema 文本，必须是 JSON 对象；为空时由网关按无参对象处理
 */
public record AiToolSpec(String name, String description, String parametersSchema) {

    /**
     * 紧凑构造器：工具名与用途说明不能为空，避免把非法工具定义发给模型。
     */
    public AiToolSpec {
        Objects.requireNonNull(name, "工具名不能为空");
        if (name.isBlank()) {
            throw new IllegalArgumentException("工具名不能为空白");
        }
        description = description == null ? "" : description;
    }
}
