package com.servicedesk.entity.enums;

/**
 * Agent 运行状态（4 种），枚举名即 {@code agent_run.status} 的存储值。
 *
 * <p>
 * 属于枚举字典层。取值与开发文档 12.1、数据库设计第 6 节、接口文档附录 A.16 保持一致；
 * 只允许新增，不允许重命名或删值。状态与返回内容必须一致：待确认时返回 pendingAction，
 * 成功时返回 answer，失败时返回可读原因。
 * </p>
 */
public enum AgentRunStatus {

    /** 运行中，编排循环尚未收敛 */
    RUNNING,

    /** 成功收敛，已有最终回答 */
    SUCCESS,

    /** 失败终止，error_message 记录可读原因 */
    FAILED,

    /** 写操作待人工确认，凭证有效期内可确认或取消 */
    NEED_CONFIRM
}
