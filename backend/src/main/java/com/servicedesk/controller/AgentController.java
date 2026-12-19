package com.servicedesk.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.servicedesk.common.api.Result;
import com.servicedesk.dto.request.ai.AgentChatRequest;
import com.servicedesk.dto.request.ai.AgentConfirmRequest;
import com.servicedesk.service.ai.AgentService;
import com.servicedesk.vo.AgentChatVO;
import com.servicedesk.vo.AgentConfirmVO;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Agent 工作模式入口（接口文档 7.4 / 7.5）。
 *
 * <p>
 * 属于接口层，只做参数绑定、{@code @Valid} 校验与响应包装。
 * 路径前缀由 {@code server.servlet.context-path=/api} 提供，这里不再写 {@code /api}。
 * </p>
 *
 * <p>
 * 权限是「登录用户」：不标注 {@code @RequiredRole}，工具角色与数据范围由注册表与工具内部校验，
 * 平台账号访问租户业务接口由角色拦截器统一拒绝。
 * </p>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/ai/agent")
public class AgentController {

    /** Agent 工作模式业务服务 */
    private final AgentService agentService;

    /**
     * 提交自然语言目标，发起一次工作模式运行。
     *
     * <p>
     * 日志只记录目标长度与会话 ID，不打印目标原文，避免业务内容进日志。
     * </p>
     *
     * @param request 工作模式入参，message 必填且不超过 2000 字
     * @return 运行 ID、状态、最终回答/可读原因与知识引用
     */
    @PostMapping("/chat")
    public Result<AgentChatVO> chat(@RequestBody @Valid AgentChatRequest request) {
        log.debug("收到Agent工作模式请求，messageLength={}，conversationId={}",
                request.getMessage() == null ? 0 : request.getMessage().length(), request.getConversationId());
        return Result.success(agentService.chat(request));
    }

    /**
     * 确认或取消待执行的写操作。
     *
     * <p>
     * 日志只记录运行 ID 与是否确认，不打印确认令牌原文；运行归属与令牌校验在 Service 完成。
     * </p>
     *
     * @param request 确认入参，runId、confirmToken、approved 均必填
     * @return 运行 ID、终态与执行结果或取消说明
     */
    @PostMapping("/confirm")
    public Result<AgentConfirmVO> confirm(@RequestBody @Valid AgentConfirmRequest request) {
        log.debug("收到Agent写操作确认请求，runId={}，approved={}", request.getRunId(), request.getApproved());
        return Result.success(agentService.confirm(request));
    }
}
