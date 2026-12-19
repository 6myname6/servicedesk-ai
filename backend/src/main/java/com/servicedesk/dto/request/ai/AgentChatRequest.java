package com.servicedesk.dto.request.ai;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import lombok.Data;

/**
 * Agent 工作模式对话入参（接口文档 7.4）。
 *
 * <p>
 * 属于接口入参层，只做格式校验：{@code message} 非空且不超过 2000 字由注解拦下，
 * 越界统一走全局异常处理返回 400，且不产生运行记录。
 * </p>
 */
@Data
public class AgentChatRequest {

    /** 用户自然语言目标，必填，去空白后非空，≤2000 */
    @NotBlank(message = "目标不能为空")
    @Size(max = 2000, message = "目标不能超过 2000 字")
    private String message;

    /** 会话 ID，可空，仅透传记录，不参与工作模式编排与记忆 */
    private String conversationId;
}
