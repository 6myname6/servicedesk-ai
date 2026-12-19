package com.servicedesk.vo;

import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Agent 运行轨迹详情视图（接口文档 7.6.3、附录 A.16）。
 *
 * <p>
 * 属于响应对象，用于回放一次工作模式运行。字段与附录 A.16 逐项一致：
 * {@code citations} 未调用知识检索或无引用时为空数组，{@code steps} 按步序号正序排列；
 * 领域外短路的 0 步记录同样返回，此时 {@code steps} 为空数组、{@code answer} 为固定拒答文案。
 * </p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AgentRunVO {

    /** 运行 ID */
    private Long runId;

    /** 用户目标原文 */
    private String goal;

    /** 运行状态：RUNNING / SUCCESS / FAILED / NEED_CONFIRM */
    private String status;

    /** 步数，LLM 与 TOOL 步骤均计入；0 步短路记录为 0 */
    private Integer stepCount;

    /** 累计 token 总量 */
    private Integer totalTokens;

    /** 总耗时（毫秒） */
    private Integer latencyMs;

    /** 最终回答；失败时为可读失败原因，短路时为固定拒答 */
    private String answer;

    /** 知识引用列表，结构同附录 A.14；无引用时为空数组 */
    private List<CitationVO> citations;

    /** 按步序号正序排列的步骤明细，见附录 A.16.1；0 步记录为空数组 */
    private List<AgentStepVO> steps;
}
