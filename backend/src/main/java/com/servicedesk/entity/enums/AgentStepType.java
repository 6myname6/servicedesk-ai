package com.servicedesk.entity.enums;

/**
 * Agent 步骤类型（2 种），枚举名即 {@code agent_step.type} 的存储值。
 *
 * <p>
 * 属于枚举字典层。取值与开发文档 12.1、数据库设计第 6 节、接口文档附录 A.16.1 保持一致；
 * 只允许新增，不允许重命名或删值。
 * </p>
 */
public enum AgentStepType {

    /** 模型思考步骤：一次带工具定义的模型调用 */
    LLM,

    /** 工具调用步骤：一次只读工具执行或经确认后的写工具执行 */
    TOOL
}
