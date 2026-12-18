package com.servicedesk.entity;

import java.time.LocalDateTime;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;

/**
 * Agent 运行记录实体，对应表 {@code agent_run}。
 *
 * <p>
 * 属于持久化层。字段与 {@code docs/数据库设计.md} 4.11 一一对应；
 * 一次工作模式目标产生一条运行记录，承载状态、步数、token 总量、耗时、最终回答与引用，
 * 供轨迹回放（接口 7.6）与审计使用。
 * </p>
 *
 * <p>
 * {@code answer} 与 {@code citations} 由 V17 脚本新增；{@code citations} 存结构化 JSON 文本，
 * 解析与装配统一在 VO 层完成，本层不感知具体引用结构。
 * {@code conversation_id} 仅透传，不参与工作模式编排。
 * </p>
 */
@Data
@TableName("agent_run")
public class AgentRun {

    /** 主键，数据库自增。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属租户 ID，逻辑外键 tenant.id；由租户拦截器自动注入。 */
    private Long tenantId;

    /** 发起人 ID，逻辑外键 sys_user.id；执行身份只取服务端上下文。 */
    private Long userId;

    /** 会话 ID，仅透传，不参与工作模式编排，可空。 */
    private String conversationId;

    /** 用户目标原文，保留原始表述供审计与回放，可空。 */
    private String goal;

    /** 运行状态：RUNNING / SUCCESS / FAILED / NEED_CONFIRM，取值见 {@code AgentRunStatus}。 */
    private String status;

    /** 实际步数，LLM 与 TOOL 步骤均计入。 */
    private Integer stepCount;

    /** 累计 token 总量，用于日配额统计与轨迹展示。 */
    private Integer totalTokens;

    /** 总耗时（毫秒），从受理到终态。 */
    private Integer latencyMs;

    /** 最终回答，工作模式收敛或领域外短路时写入，可空。 */
    private String answer;

    /** 知识引用列表 JSON 文本，结构同接口文档 A.14；未调用知识检索时为空数组。 */
    private String citations;

    /** 失败原因，只记可读摘要，不落完整 prompt 或响应，可空。 */
    private String errorMessage;

    /** 创建时间，数据库默认值填充。 */
    private LocalDateTime createdAt;

    /** 更新时间，数据库 ON UPDATE 维护。 */
    private LocalDateTime updatedAt;
}
