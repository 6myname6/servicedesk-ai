package com.servicedesk.service.ai.agent.tool;

import java.util.Objects;

import com.servicedesk.common.context.LoginUser;

/**
 * 工具执行上下文：一次工具调用可用的服务端身份与运行定位信息。
 *
 * <p>
 * 属于 AI 编排层的工具契约。由编排层在每次派发工具时构造并传入，
 * 工具只能从这里取租户与当前用户，不得信任模型参数中的身份字段。
 * </p>
 *
 * @param tenantId 当前租户 ID，来自服务端租户上下文，不能为空
 * @param runId    所属运行 ID，用于审计与轨迹关联，可为 null
 * @param stepNo   当前步序号，从 1 起
 * @param operator 当前登录用户快照，来自服务端用户上下文，不能为空
 */
public record AgentToolContext(Long tenantId, Long runId, int stepNo, LoginUser operator) {

    /**
     * 紧凑构造器：租户与操作人不能为空，避免工具在无身份状态下访问数据。
     */
    public AgentToolContext {
        Objects.requireNonNull(tenantId, "租户 ID 不能为空");
        Objects.requireNonNull(operator, "操作人不能为空");
    }
}
