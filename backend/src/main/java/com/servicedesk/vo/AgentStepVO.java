package com.servicedesk.vo;

import java.util.Map;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Agent 运行步骤明细视图（接口文档附录 A.16.1）。
 *
 * <p>
 * 属于响应对象，字段与附录 A.16.1 逐项一致。{@code arguments} 由落库 JSON 文本解析为对象，
 * 缺失或解析失败时为空对象；{@code resultSummary} 只包含摘要，不返回完整工具响应。
 * LLM 步骤的 {@code toolName} 为 null、{@code arguments} 为空对象。
 * </p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AgentStepVO {

    /** 步序号，从 1 起 */
    private Integer stepNo;

    /** 步骤类型：LLM / TOOL */
    private String type;

    /** 工具名，LLM 步骤为 null */
    private String toolName;

    /** 工具入参对象，已丢弃模型传入的身份参数；缺失或解析失败时为空对象 */
    private Map<String, Object> arguments;

    /** 结果摘要或错误摘要 */
    private String resultSummary;

    /** 步骤状态：OK / FAILED / BLOCKED */
    private String status;

    /** 步骤耗时（毫秒） */
    private Integer latencyMs;
}
