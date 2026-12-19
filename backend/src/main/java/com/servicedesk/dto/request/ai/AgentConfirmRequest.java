package com.servicedesk.dto.request.ai;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import lombok.Data;

/**
 * Agent 写操作确认/取消入参（接口文档 7.5）。
 *
 * <p>
 * 属于接口入参层，只做格式校验：运行 ID、确认令牌与是否执行均为必填；
 * 运行归属与令牌绑定校验由 Service 负责，不通过时分别返回 404 / 409。
 * </p>
 */
@Data
public class AgentConfirmRequest {

    /** 运行 ID，必填 */
    @NotNull(message = "运行 ID 不能为空")
    private Long runId;

    /** 一次性确认令牌，必填，来自 7.4 响应中的 confirmToken */
    @NotBlank(message = "确认令牌不能为空")
    private String confirmToken;

    /** 是否执行：true 确认执行 / false 取消，必填 */
    @NotNull(message = "是否确认不能为空")
    private Boolean approved;
}
