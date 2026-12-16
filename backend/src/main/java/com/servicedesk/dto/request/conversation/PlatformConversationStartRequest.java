package com.servicedesk.dto.request.conversation;

import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 发起平台会话入参，对应接口文档 10.5。
 *
 * <p>
 * 属于接口入参层。企业联系人由服务端按「该租户首个 ADMIN 账号」定位，
 * 客户端只能指定租户，不能指定联系人，避免平台管理员直接给任意账号发信。
 * </p>
 */
@Data
public class PlatformConversationStartRequest {

    /** 目标企业租户 ID。 */
    @NotNull(message = "租户 ID 不能为空")
    private Long tenantId;
}
