package com.servicedesk.entity.enums;

/**
 * Agent 步骤状态（3 种），枚举名即 {@code agent_step.status} 的存储值。
 *
 * <p>
 * 属于枚举字典层。取值与开发文档 12.1、数据库设计第 6 节、接口文档附录 A.16.1 保持一致；
 * 只允许新增，不允许重命名或删值。
 * </p>
 */
public enum AgentStepStatus {

    /** 步骤执行成功 */
    OK,

    /** 步骤执行失败，错误摘要作为 observation 回传模型 */
    FAILED,

    /** 越权、跨租户或角色不足被拦截，对外文案与「未找到」一致 */
    BLOCKED
}
