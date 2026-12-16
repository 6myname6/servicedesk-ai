package com.servicedesk.dto.request.admin;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

/**
 * 租户列表查询条件，对应接口文档 10.1 与契约 C1。
 *
 * <p>
 * 属于接口入参层，通过 queryString 绑定。关键字同时匹配企业编码与名称，
 * 状态为空表示不过滤；分页参数带默认值，上限与分页插件保持一致。
 * </p>
 */
@Data
public class TenantQueryRequest {

    /** 关键字，模糊匹配企业编码或名称，可为空。 */
    private String keyword;

    /** 状态过滤：ACTIVE / SUSPENDED，为空表示不过滤。 */
    @Pattern(regexp = "ACTIVE|SUSPENDED", message = "状态只能是 ACTIVE 或 SUSPENDED")
    private String status;

    /** 页码，从 1 开始，默认 1。 */
    @Min(value = 1, message = "页码不能小于 1")
    private Integer page = 1;

    /** 每页条数，默认 10，最大 100。 */
    @Min(value = 1, message = "每页条数不能小于 1")
    @Max(value = 100, message = "每页条数不能超过 100")
    private Integer size = 10;
}
