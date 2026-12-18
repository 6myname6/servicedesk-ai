package com.servicedesk.entity;

import java.time.LocalDateTime;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;

/**
 * Agent 步骤明细实体，对应表 {@code agent_step}。
 *
 * <p>
 * 属于持久化层。字段与 {@code docs/数据库设计.md} 4.12 一一对应；
 * 一次运行中的每个模型思考步骤（LLM）或工具调用步骤（TOOL）各落一行，按 {@code step_no} 正序回放。
 * </p>
 *
 * <p>
 * {@code run_id} 是逻辑外键，不建物理 FK；{@code arguments} 存 JSON 文本，由上层序列化与解析；
 * {@code result_summary} 只存摘要，不落完整工具响应，避免敏感信息与上下文膨胀。
 * </p>
 */
@Data
@TableName("agent_step")
public class AgentStep {

    /** 主键，数据库自增。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属租户 ID，逻辑外键 tenant.id；由租户拦截器自动注入。 */
    private Long tenantId;

    /** 所属运行 ID，逻辑外键 agent_run.id。 */
    private Long runId;

    /** 步序号，从 1 起，同一运行内连续递增。 */
    private Integer stepNo;

    /** 步骤类型：LLM / TOOL，取值见 {@code AgentStepType}。 */
    private String type;

    /** 工具名，LLM 步骤为 null。 */
    private String toolName;

    /** 工具入参 JSON 文本，LLM 步骤为 null；模型传入的身份参数必须已丢弃。 */
    private String arguments;

    /** 结果摘要或错误摘要，不落完整响应与敏感信息。 */
    private String resultSummary;

    /** 步骤状态：OK / FAILED / BLOCKED，取值见 {@code AgentStepStatus}。 */
    private String status;

    /** 步骤耗时（毫秒），模型调用或工具执行的实际耗时。 */
    private Integer latencyMs;

    /** 创建时间，数据库默认值填充。 */
    private LocalDateTime createdAt;
}
