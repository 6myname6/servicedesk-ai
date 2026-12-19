package com.servicedesk.service.ai.impl;

import org.springframework.stereotype.Service;

import com.servicedesk.dto.request.ai.AgentChatRequest;
import com.servicedesk.dto.request.ai.AgentConfirmRequest;
import com.servicedesk.service.ai.AgentService;
import com.servicedesk.service.ai.agent.AgentChatOrchestrator;
import com.servicedesk.service.ai.agent.AgentConfirmExecutor;
import com.servicedesk.service.ai.agent.AgentRunQueryService;
import com.servicedesk.vo.AgentChatVO;
import com.servicedesk.vo.AgentConfirmVO;
import com.servicedesk.vo.AgentRunVO;

import lombok.RequiredArgsConstructor;

/**
 * Agent 工作模式服务实现（AI-03，接口 7.4 / 7.5 / 7.6）。
 *
 * <p>
 * 属于业务接口实现层。本类只做门面转发，按职责把三个动作委托给 AI 编排层组件：
 * 发起运行交给 {@link AgentChatOrchestrator}，写操作确认交给 {@link AgentConfirmExecutor}，
 * 轨迹查询交给 {@link AgentRunQueryService}。这样每个组件的依赖都控制在 7 个以内，
 * 也避免单类同时承担入口编排、确认流转与查询装配三种职责。
 * </p>
 */
@Service
@RequiredArgsConstructor
public class AgentServiceImpl implements AgentService {

    /** 工作模式对话编排组件：准入、闸门、预处理短路与 ReAct 编排 */
    private final AgentChatOrchestrator agentChatOrchestrator;

    /** 写操作确认执行组件：令牌消费、幂等占位与写工具派发 */
    private final AgentConfirmExecutor agentConfirmExecutor;

    /** 运行轨迹查询组件：权限校验与运行/步骤装配 */
    private final AgentRunQueryService agentRunQueryService;

    @Override
    public AgentChatVO chat(AgentChatRequest request) {
        return agentChatOrchestrator.chat(request);
    }

    @Override
    public AgentConfirmVO confirm(AgentConfirmRequest request) {
        return agentConfirmExecutor.confirm(request);
    }

    @Override
    public AgentRunVO getRun(Long runId) {
        return agentRunQueryService.getRun(runId);
    }
}
