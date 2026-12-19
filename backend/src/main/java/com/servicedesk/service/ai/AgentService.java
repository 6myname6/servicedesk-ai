package com.servicedesk.service.ai;

import com.servicedesk.dto.request.ai.AgentChatRequest;
import com.servicedesk.dto.request.ai.AgentConfirmRequest;
import com.servicedesk.vo.AgentChatVO;
import com.servicedesk.vo.AgentConfirmVO;
import com.servicedesk.vo.AgentRunVO;

/**
 * Agent 工作模式业务接口（AI-03，接口 7.4 / 7.5 / 7.6）。
 *
 * <p>
 * 属于业务接口层。工作模式每次运行相互独立，不做跨轮记忆，响应为非流式结构化结果；
 * 写操作先挂起为待确认，确认/取消通过 {@link #confirm(AgentConfirmRequest)} 消费一次性凭证。
 * </p>
 */
public interface AgentService {

    /**
     * 提交自然语言目标并发起一次 Agent 工作模式运行。
     *
     * <p>
     * 编排顺序：目标校验 → 单用户并发闸门 → 日配额闸门 → 共用预处理（领域外/无意义目标短路为
     * 0 步运行记录）→ 创建运行记录 → 有界 ReAct 只读工具循环 → 写终态与回答/引用 → 释放锁。
     * 参数非法、并发占用、配额耗尽与依赖不可用时不产生运行记录。
     * </p>
     *
     * @param request 工作模式入参，message 必填且不超过 2000 字，conversationId 仅透传
     * @return 运行 ID、状态、最终回答/可读原因与知识引用
     * @throws com.servicedesk.common.exception.BusinessException 未登录 401、目标为空或超长 400、
     *                                                             并发运行或日配额耗尽 429、依赖不可用 503
     */
    AgentChatVO chat(AgentChatRequest request);

    /**
     * 确认或取消待执行的写操作（接口 7.5）。
     *
     * <p>
     * 判定顺序固定：运行存在且属于当前用户（否则统一 404）→ 原子消费并校验令牌
     * （过期/已用/参数被篡改 409，他人令牌 404）→ {@code approved=false} 条件更新为
     * {@code FAILED} 且不写业务数据；{@code approved=true} 条件抢占运行、做同参数幂等占位、
     * 在服务端身份上下文执行写工具，追加 {@code TOOL} 步骤并写入终态。
     * 本方法不加数据库事务：写工具自身事务在 {@code TicketService} 内，运行落库走独立事务。
     * </p>
     *
     * @param request 确认入参，runId、confirmToken、approved 均必填
     * @return 运行 ID、终态与执行结果或取消说明
     * @throws com.servicedesk.common.exception.BusinessException 未登录 401、参数非法 400、
     *                                                             运行不存在或他人令牌 404、
     *                                                             重复/并发/过期/篡改 409、Redis 不可用 503
     */
    AgentConfirmVO confirm(AgentConfirmRequest request);

    /**
     * 查询一次工作模式运行的轨迹详情（接口 7.6）。
     *
     * <p>
     * 仅运行发起人与 {@code ADMIN} 可查看；运行不存在、跨租户、非管理员查询他人运行
     * 统一返回同一「运行不存在」404，不泄露运行存在性。步骤按 {@code step_no} 正序装配；
     * 领域外短路产生的 0 步记录同样可查询，{@code steps} 为空数组、引用为空数组。
     * </p>
     *
     * @param runId 运行 ID
     * @return 运行详情，含目标、状态、步数、token 总量、耗时、回答、引用与步骤明细
     * @throws com.servicedesk.common.exception.BusinessException 未登录 401、运行不存在或无权查看 404
     */
    AgentRunVO getRun(Long runId);
}
