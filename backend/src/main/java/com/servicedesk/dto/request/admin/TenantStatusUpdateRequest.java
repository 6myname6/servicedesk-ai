package com.servicedesk.dto.request.admin;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

/**
 * 启用 / 停用租户的入参，对应接口文档 10.4 与契约 C4。
 *
 * <p>属于接口入参层，只接受两个枚举值；状态未变化时 Service 幂等返回。</p>
 */
@Data
public class TenantStatusUpdateRequest {

    /** 目标状态：ACTIVE 启用 / SUSPENDED 停用。 */
    @NotBlank(message = "状态不能为空")
    @Pattern(regexp = "ACTIVE|SUSPENDED", message = "状态只能是 ACTIVE 或 SUSPENDED")
    private String status;
}
