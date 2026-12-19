package com.servicedesk.vo;

import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Agent 工作模式响应（接口文档 7.4.3）。
 *
 * <p>
 * 属于响应对象，非流式结构化结果。状态与返回内容必须一致：{@code SUCCESS} 时返回最终回答
 * （失败时为可读原因）与引用列表；{@code NEED_CONFIRM} 时返回待确认动作与一次性确认令牌；
 * 未调用知识检索或领域外短路时引用为空数组。
 * </p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AgentChatVO {

    /** 运行 ID，用于轨迹回放（7.6）与确认/取消（7.5） */
    private Long runId;

    /** 运行状态：SUCCESS / FAILED / NEED_CONFIRM */
    private String status;

    /** 最终回答；失败时为可读失败原因，领域外短路时为固定拒答 */
    private String answer;

    /** 知识引用列表，结构同接口文档附录 A.14；未调用知识检索时为空数组 */
    private List<CitationVO> citations;

    /** 待确认动作，仅 NEED_CONFIRM 时返回 */
    private AgentPendingActionVO pendingAction;

    /** 一次性确认令牌，仅 NEED_CONFIRM 时返回 */
    private String confirmToken;
}
