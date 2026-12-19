package com.servicedesk.vo;

import java.util.Map;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Agent 待确认动作视图（接口文档 7.4.3）。
 *
 * <p>
 * 属于响应对象，仅在运行状态为 {@code NEED_CONFIRM} 时返回，描述将要执行的写工具、
 * 已归一化（丢弃身份字段）的入参与人类可读的影响说明。
 * </p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AgentPendingActionVO {

    /** 工具名，例如 create_ticket / assign_ticket / escalate_ticket */
    private String toolName;

    /** 工具参数，已丢弃模型传入的身份字段 */
    private Map<String, Object> arguments;

    /** 人类可读的影响说明，供待确认卡片展示 */
    private String summary;
}
