package com.servicedesk.vo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Agent 写操作确认结果视图（接口文档 7.5.3）。
 *
 * <p>
 * 属于响应对象。状态与内容必须一致：{@code SUCCESS} 时 {@code answer} 为执行结果说明
 * （如工单号）；{@code FAILED} 时为可读失败或取消说明。
 * </p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AgentConfirmVO {

    /** 运行 ID */
    private Long runId;

    /** 运行状态：SUCCESS / FAILED */
    private String status;

    /** 执行结果或取消/失败说明 */
    private String answer;
}
