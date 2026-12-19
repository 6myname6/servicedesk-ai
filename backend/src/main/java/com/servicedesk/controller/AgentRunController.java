package com.servicedesk.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.servicedesk.common.api.Result;
import com.servicedesk.service.ai.AgentService;
import com.servicedesk.vo.AgentRunVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Agent 运行轨迹查询入口（接口文档 7.6）。
 *
 * <p>
 * 属于接口层，只做路径参数绑定与响应包装。路径前缀由 {@code server.servlet.context-path=/api}
 * 提供，这里不再写 {@code /api}。
 * </p>
 *
 * <p>
 * 权限是「登录用户」：不标注 {@code @RequiredRole}，运行发起人与 {@code ADMIN} 的归属判定、
 * 不存在与非管理员查他人运行统一 404 的口径全部在 Service 完成。
 * </p>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/ai/runs")
public class AgentRunController {

    /** Agent 工作模式业务服务 */
    private final AgentService agentService;

    /**
     * 按运行 ID 查询一次工作模式运行的轨迹详情。
     *
     * <p>
     * 日志只记录运行 ID，不打印目标原文、回答与步骤内容。
     * </p>
     *
     * @param runId 运行 ID，路径参数
     * @return 运行详情，含目标、状态、步数、token 总量、耗时、回答、引用与步骤明细
     */
    @GetMapping("/{runId}")
    public Result<AgentRunVO> getRun(@PathVariable Long runId) {
        log.debug("收到Agent运行轨迹查询请求，runId={}", runId);
        return Result.success(agentService.getRun(runId));
    }
}
