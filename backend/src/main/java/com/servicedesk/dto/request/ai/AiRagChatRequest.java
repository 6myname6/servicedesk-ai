package com.servicedesk.dto.request.ai;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import lombok.Data;

/**
 * 知识库问答入参（接口文档 7.3）。
 *
 * <p>
 * 属于接口入参层，只做格式校验：{@code question} 非空且不超过 2000 字由注解拦下，
 * 越界统一走全局异常处理返回 400。
 * </p>
 *
 * <p>
 * {@code topK} 不加区间注解，校验放在 Service：与 7.2 一致，越界返回 400 而不是静默截断，
 * 两个接口的错误文案与口径保持同一处来源。
 * </p>
 */
@Data
public class AiRagChatRequest {

    /** 用户问题，必填，去空白后非空，≤2000 */
    @NotBlank(message = "问题不能为空")
    @Size(max = 2000, message = "问题不能超过 2000 位")
    private String question;

    /**
     * 会话 ID，可空。
     *
     * <p>
     * 为空表示新建会话，由服务端生成并随响应返回；非空时必须属于当前用户且未过期，
     * 否则统一 404，与「越权与不存在不区分」的口径一致。
     * </p>
     */
    private String conversationId;

    /** 引用条数，不传按 5 处理，合法区间 1-10 */
    private Integer topK;
}
